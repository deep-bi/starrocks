// Copyright 2021-present StarRocks, Inc. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     https://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

// This file is based on code available under the Apache license here:
//   https://github.com/apache/incubator-doris/blob/master/be/src/http/ev_http_server.cpp

// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

#include "platform/http/ev_http_server.h"

#include <event2/buffer.h>
#include <event2/bufferevent.h>
#include <event2/event.h>
#include <event2/http.h>
#include <event2/http_struct.h>
#include <event2/keyvalq_struct.h>

#ifdef __APPLE__
#include "starrocks_macos_libevent_shims.h"
#endif

#include <fcntl.h>
#include <openssl/pem.h>
#include <sys/socket.h>
#include <unistd.h>

#include <memory>
#include <sstream>
#include <utility>

#include "base/brpc/brpc.h"
#include "base/system/errno.h"
#include "base/testutil/sync_point.h"
#include "base/utility/defer_op.h"
#include "common/config_ingest_fwd.h"
#include "common/config_network_fwd.h"
#include "common/logging.h"
#include "common/system/backend_options.h"
#include "common/thread/thread.h"
#include "common/util/debug_util.h"
#include "platform/http/be_peer_http.h"
#include "platform/http/http_channel.h"
#include "platform/http/http_handler.h"
#include "platform/http/http_headers.h"
#include "platform/http/http_request.h"

namespace starrocks {

static int on_connection(struct evhttp_request* req, void* param);

static void on_chunked(struct evhttp_request* ev_req, void* param) {
#ifdef __APPLE__
    // macOS: use evhttp_request_get_user_data API
    auto* request = (HttpRequest*)evhttp_request_get_user_data(ev_req);
#else
    // Linux: directly access on_free_cb_arg field
    auto* request = (HttpRequest*)ev_req->on_free_cb_arg;
#endif
    request->handler()->on_chunk_data(request);
}

static void on_free(struct evhttp_request* ev_req, void* arg) {
    auto* request = (HttpRequest*)arg;
    delete request;
}

static void on_request(struct evhttp_request* ev_req, void* arg) {
#ifdef __APPLE__
    auto* server = (EvHttpServer*)arg;
    auto* request = (HttpRequest*)evhttp_request_get_user_data(ev_req);
    if (request == nullptr) {
        // Older libevent lacks evhttp_set_newreqcb(). In that case, defer the
        // per-request initialization until the generic callback runs.
        if (on_connection(ev_req, server) < 0 || server->on_header(ev_req) < 0) {
            return;
        }
        request = (HttpRequest*)evhttp_request_get_user_data(ev_req);
        if (request == nullptr) {
            return;
        }
        if (request->handler()->request_will_be_read_progressively()) {
            request->handler()->on_chunk_data(request);
        }
    }
#else
    // Linux: directly access on_free_cb_arg field
    auto request = (HttpRequest*)ev_req->on_free_cb_arg;
#endif
    if (request == nullptr) {
        // In this case, request's on_header return -1
        return;
    }
    request->handler()->handle(request);
}

static int on_header(struct evhttp_request* ev_req, void* param) {
    auto* server = (EvHttpServer*)ev_req->on_complete_cb_arg;
    return server->on_header(ev_req);
}

// param is pointer of EvHttpServer
static int on_connection(struct evhttp_request* req, void* param) {
    auto* server = (EvHttpServer*)param;
    // libevent creates a plain connection when the bufferevent callback returns nullptr,
    // so an HTTPS server refuses any request that did not arrive over TLS.
    if (server->ssl_enabled()) {
        struct bufferevent* bev = evhttp_connection_get_bufferevent(evhttp_request_get_connection(req));
        if (bufferevent_openssl_get_ssl(bev) == nullptr) {
            return -1;
        }
    }
    evhttp_request_set_header_cb(req, on_header);
    // only used on_complete_cb's argument
    evhttp_request_set_on_complete_cb(req, nullptr, param);
    return 0;
}

// Open a TCP listener bound to `point`, optionally placed in the kernel's
// SO_REUSEPORT group. SO_REUSEPORT must be set on every participating fd
// *before* bind() — Linux's man socket(7) is explicit, and the kernel only
// inserts the fd into the reuseport hash via inet_reuseport_add_sock() at
// bind() time. setsockopt() after bind() merely flips sk_reuseport without
// joining the group, so the next bind() to the same port from another fd
// gets EADDRINUSE.
//
// Mirrors butil::tcp_listen()'s SO_REUSEADDR + listen(65535) defaults so the
// primary listener behaves identically to the brpc helper it replaces.
// Returns the listening fd, or -1 with errno set on failure.
static int open_listen_socket(const butil::EndPoint& point, bool reuse_port) {
    struct sockaddr_storage serv_addr;
    socklen_t serv_addr_size = 0;
    if (butil::endpoint2sockaddr(point, &serv_addr, &serv_addr_size) != 0) {
        return -1;
    }
    int fd = ::socket(serv_addr.ss_family, SOCK_STREAM, 0);
    if (fd < 0) {
        return -1;
    }
    int yes = 1;
    bool ok = (::setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof(yes)) == 0);
#ifdef SO_REUSEPORT
    if (ok && reuse_port) {
        ok = (::setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, &yes, sizeof(yes)) == 0);
    }
#else
    (void)reuse_port;
#endif
    if (ok) {
        ok = (::bind(fd, reinterpret_cast<struct sockaddr*>(&serv_addr), serv_addr_size) == 0);
    }
    if (ok) {
        // Match butil::tcp_listen's backlog; kernel still caps at somaxconn.
        ok = (::listen(fd, 65535) == 0);
    }
    if (!ok) {
        int saved = errno;
        ::close(fd);
        errno = saved;
        return -1;
    }
    return fd;
}

EvHttpServer::EvHttpServer(int port, int num_workers) : _port(port), _num_workers(num_workers), _real_port(0) {
    _host = BackendOptions::get_service_bind_address();
    DCHECK_GT(_num_workers, 0);
    auto res = pthread_rwlock_init(&_rw_lock, nullptr);
    DCHECK_EQ(res, 0);
}

EvHttpServer::EvHttpServer(std::string host, int port, int num_workers)
        : _host(std::move(host)), _port(port), _num_workers(num_workers), _real_port(0) {
    DCHECK_GT(_num_workers, 0);
    auto res = pthread_rwlock_init(&_rw_lock, nullptr);
    DCHECK_EQ(res, 0);
}

EvHttpServer::~EvHttpServer() {
    pthread_rwlock_destroy(&_rw_lock);

    if (_ecdh != nullptr) {
        EC_KEY_free(_ecdh);
    }
    if (_ssl_ctx != nullptr) {
        SSL_CTX_free(_ssl_ctx);
    }
}

// Same rule brpc applies to ssl_certificate_path and ssl_private_key_path: a value that
// starts with "-----BEGIN" is PEM content, anything else is a file path.
static bool is_pem_content(const std::string& value) {
    size_t pos = value.find_first_not_of(" \t\r\n");
    return pos != std::string::npos && value.compare(pos, 10, "-----BEGIN") == 0;
}

// For log and error messages: the key setting may hold the private key itself.
static std::string describe_pem_source(const std::string& value) {
    return is_pem_content(value) ? "inline PEM" : value;
}

static std::string openssl_error() {
    unsigned long err = ERR_get_error();
    ERR_clear_error();
    if (err == 0) {
        return "unknown error";
    }
    char buf[256];
    ERR_error_string_n(err, buf, sizeof(buf));
    return buf;
}

// Loads the server certificate and the intermediate certificates that follow it.
static bool use_certificate_chain(SSL_CTX* ctx, const std::string& value) {
    if (!is_pem_content(value)) {
        return SSL_CTX_use_certificate_chain_file(ctx, value.c_str()) == 1;
    }
    BIO* bio = BIO_new_mem_buf(value.data(), static_cast<int>(value.size()));
    if (bio == nullptr) {
        return false;
    }
    DeferOp free_bio([bio] { BIO_free(bio); });

    X509* cert = PEM_read_bio_X509_AUX(bio, nullptr, nullptr, nullptr);
    if (cert == nullptr) {
        return false;
    }
    int ret = SSL_CTX_use_certificate(ctx, cert);
    X509_free(cert);
    if (ret != 1 || SSL_CTX_clear_chain_certs(ctx) != 1) {
        return false;
    }
    X509* ca = nullptr;
    while ((ca = PEM_read_bio_X509(bio, nullptr, nullptr, nullptr)) != nullptr) {
        if (SSL_CTX_add0_chain_cert(ctx, ca) != 1) {
            X509_free(ca);
            return false;
        }
    }
    // Reading past the last certificate fails with PEM_R_NO_START_LINE; any other error is a bad certificate.
    unsigned long err = ERR_peek_last_error();
    if (ERR_GET_LIB(err) == ERR_LIB_PEM && ERR_GET_REASON(err) == PEM_R_NO_START_LINE) {
        ERR_clear_error();
        return true;
    }
    return false;
}

static bool use_private_key(SSL_CTX* ctx, const std::string& value) {
    if (!is_pem_content(value)) {
        return SSL_CTX_use_PrivateKey_file(ctx, value.c_str(), SSL_FILETYPE_PEM) == 1;
    }
    BIO* bio = BIO_new_mem_buf(value.data(), static_cast<int>(value.size()));
    if (bio == nullptr) {
        return false;
    }
    EVP_PKEY* key = PEM_read_bio_PrivateKey(bio, nullptr, nullptr, nullptr);
    BIO_free(bio);
    if (key == nullptr) {
        return false;
    }
    int ret = SSL_CTX_use_PrivateKey(ctx, key);
    EVP_PKEY_free(key);
    return ret == 1;
}

Status EvHttpServer::_init_ssl_ctx() {
    const std::string& cert = config::ssl_certificate_path;
    const std::string& key = config::ssl_private_key_path;
    if (cert.empty() || key.empty()) {
        return Status::InvalidArgument(
                "be_http_ssl_enable=true requires ssl_certificate_path and ssl_private_key_path");
    }

    SSL_library_init();
    SSL_load_error_strings();
    OpenSSL_add_all_algorithms();

    _ssl_ctx = SSL_CTX_new(TLS_server_method());
    if (_ssl_ctx == nullptr) {
        return Status::InternalError("Failed to create SSL context: " + openssl_error());
    }
    SSL_CTX_set_options(_ssl_ctx, SSL_OP_SINGLE_DH_USE | SSL_OP_SINGLE_ECDH_USE);
    if (SSL_CTX_set_min_proto_version(_ssl_ctx, TLS1_2_VERSION) != 1) {
        return Status::InternalError("Failed to set the minimum TLS version: " + openssl_error());
    }

    _ecdh = EC_KEY_new_by_curve_name(NID_X9_62_prime256v1);
    if (_ecdh == nullptr) {
        LOG(WARNING) << "EC_KEY_new_by_curve_name failed";
    } else if (SSL_CTX_set_tmp_ecdh(_ssl_ctx, _ecdh) != 1) {
        LOG(WARNING) << "SSL_CTX_set_tmp_ecdh failed";
    }

    if (!use_certificate_chain(_ssl_ctx, cert)) {
        return Status::InternalError("Failed to load SSL certificate from " + describe_pem_source(cert) + ": " +
                                     openssl_error());
    }
    if (!use_private_key(_ssl_ctx, key)) {
        return Status::InternalError("Failed to load SSL private key from " + describe_pem_source(key) + ": " +
                                     openssl_error());
    }
    if (SSL_CTX_check_private_key(_ssl_ctx) != 1) {
        return Status::InternalError("SSL private key does not match certificate: " + openssl_error());
    }

    LOG(INFO) << "be_http_port " << _port << " serves HTTPS (TLS 1.2 or later) with the certificate from "
              << describe_pem_source(cert);
    return Status::OK();
}

static struct bufferevent* new_ssl_bufferevent(struct event_base* base, void* arg) {
    SSL* ssl = SSL_new((SSL_CTX*)arg);
    if (ssl == nullptr) {
        // on_connection refuses the plain connection libevent creates instead
        LOG(WARNING) << "SSL_new failed: " << openssl_error();
        return nullptr;
    }
    return bufferevent_openssl_socket_new(base, -1, ssl, BUFFEREVENT_SSL_ACCEPTING, BEV_OPT_CLOSE_ON_FREE);
}

Status EvHttpServer::start() {
    // Mark the server as started so `set_auth_verifier` will DCHECK if called
    // late. Setting before _bind() means even a failed start can't be "fixed
    // up" by retroactively wiring a verifier between attempts — but that's
    // intentional: re-using a partially-started instance isn't supported.
    _started = true;

    // In the 3.5 deepbi releases enable_https switched this port to HTTPS. Since 4.0 it is
    // the upstream flag that only adds optional TLS to brpc_port, so say so instead of
    // silently serving plain HTTP to a cluster configured for HTTPS.
    if (config::enable_https && !config::be_http_ssl_enable) {
        LOG(WARNING) << "enable_https=true adds optional TLS to brpc_port only; be_http_port " << _port
                     << " serves plain HTTP. Set be_http_ssl_enable=true to serve HTTPS on it.";
    }

    if (config::be_http_ssl_enable) {
        RETURN_IF_ERROR(_init_ssl_ctx());
        // Clone, replication, the calls to the FEs and the load_tracking_logs reads use https and fail
        // without a CA to verify the peer.
        Status peer_tls = be_peer_http::check_tls_config();
        if (!peer_tls.ok()) {
            LOG(WARNING) << peer_tls.message()
                         << ". Clone, replication, CREATE FILE downloads and load_tracking_logs will fail.";
        }
    }

    // bind to
    RETURN_IF_ERROR(_bind());

    // Resolve the bind endpoint once, on the main thread, for per-worker
    // SO_REUSEPORT listeners. _bind() has already populated _real_port (incl.
    // the port==0 auto-assign case) and decided whether SO_REUSEPORT is in
    // effect on _server_fd. Workers only attempt their own listener when
    // _bind() succeeded in joining the reuseport group; otherwise they share
    // _server_fd, matching the pre-PR legacy behaviour.
    butil::EndPoint listen_point;
    bool reuseport_enabled = _reuseport_enabled;
    if (reuseport_enabled && butil::str2endpoint(_host.c_str(), _real_port, &listen_point) != 0) {
        LOG(WARNING) << "Failed to resolve listen endpoint " << _host << ":" << _real_port
                     << " for SO_REUSEPORT mode; falling back to shared-fd accept";
        reuseport_enabled = false;
    }

    for (int i = 0; i < _num_workers; ++i) {
        auto worker = [this, listen_point, reuseport_enabled, i]() {
            struct event_base* base = event_base_new();
            if (base == nullptr) {
                LOG(WARNING) << "Couldn't create an event_base.";
                return;
            }
            pthread_rwlock_wrlock(&_rw_lock);
            _event_bases.push_back(base);
            pthread_rwlock_unlock(&_rw_lock);

            /* Create a new evhttp object to handle requests. */
            struct evhttp* http = evhttp_new(base);
            if (http == nullptr) {
                LOG(WARNING) << "Couldn't create an evhttp.";
                return;
            }

            pthread_rwlock_wrlock(&_rw_lock);
            _https.push_back(http);
            pthread_rwlock_unlock(&_rw_lock);

#if defined(__APPLE__) && !defined(STARROCKS_HAVE_EVHTTP_SET_NEWREQCB)
            // Old libevent can only initialize requests in the generic callback,
            // so cap pre-read bodies before any handler-specific header checks.
            evhttp_set_max_body_size(http, static_cast<ev_ssize_t>(config::streaming_load_max_mb) * 1024 * 1024);
#endif

            if (ssl_enabled()) {
                evhttp_set_bevcb(http, new_ssl_bufferevent, _ssl_ctx);
            }

            // Worker 0 listens on _server_fd from _bind(); workers 1..N-1 create
            // their own SO_REUSEPORT listeners so the kernel load-balances
            // accepts in-kernel rather than waking all workers on every
            // connection (the cause of native_queued_spin_lock_slowpath
            // contention seen in perf when be_http_num_workers is large).
            //
            // evhttp_accept_socket() creates its listener with LEV_OPT_CLOSE_ON_FREE,
            // so libevent owns the fd it is given and closes it in evhttp_free().
            // Every worker must therefore hand libevent an fd of its own: either
            // its SO_REUSEPORT socket or a dup of _server_fd. Handing the same fd
            // to several workers, or closing a handed-over fd again in join(),
            // closes whatever unrelated fd (e.g. a brpc socket) has reused that
            // number in the meantime.
            int worker_fd = -1;
            bool own_listener = false;
            if (reuseport_enabled && i > 0) {
                int new_fd = open_listen_socket(listen_point, /*reuse_port=*/true);
                if (new_fd < 0) {
                    LOG(WARNING) << "Worker " << i << ": SO_REUSEPORT listen failed, "
                                 << "falling back to shared fd: " << errno_to_string(errno);
                } else if (butil::make_non_blocking(new_fd) < 0) {
                    LOG(WARNING) << "Worker " << i << ": failed to set non-blocking on reuseport fd, "
                                 << "falling back to shared fd: " << errno_to_string(errno);
                    ::close(new_fd);
                } else {
                    worker_fd = new_fd;
                    own_listener = true;
                }
            }
            if (worker_fd < 0) {
                worker_fd = ::fcntl(_server_fd, F_DUPFD_CLOEXEC, 0);
                if (worker_fd < 0) {
                    LOG(WARNING) << "Worker " << i << ": failed to dup listen fd: " << errno_to_string(errno);
                    return;
                }
            }

            auto res = evhttp_accept_socket(http, worker_fd);
            if (res < 0) {
                LOG(WARNING) << "evhttp accept socket failed"
                             << ", error:" << errno_to_string(errno);
                // TODO: evhttp_accept_socket() returns -1 in two cases that leave worker_fd with
                // different owners: evconnlistener_new() failed (worker_fd untouched, we must close it),
                // or evhttp_bind_listener() failed (libevent already closed worker_fd when freeing the
                // listener, LEV_OPT_CLOSE_ON_FREE). Both only happen when a tiny allocation fails, so
                // assume the first case here; calling evconnlistener_new() and evhttp_bind_listener()
                // separately would make the ownership explicit.
                ::close(worker_fd);
                return;
            }
            if (own_listener) {
                // Tracked only so that stop() can shutdown() it; libevent closes it.
                pthread_rwlock_wrlock(&_rw_lock);
                _worker_fds.push_back(worker_fd);
                pthread_rwlock_unlock(&_rw_lock);
            }

            evhttp_set_newreqcb(http, on_connection, this);
            evhttp_set_gencb(http, on_request, this);

#ifdef BE_TEST
            // Tell tests when this worker is actually running its event loop. event_base_loop() resets the
            // break flag on entry, so an event_base_loopbreak() from stop() issued before that is lost and
            // join() hangs. The callback runs inside the loop, after that reset.
            struct timeval zero_tv = {0, 0};
            event_base_once(
                    base, -1, EV_TIMEOUT,
                    [](evutil_socket_t, short, void*) {
                        TEST_SYNC_POINT_CALLBACK("EvHttpServer::worker:in_dispatch", nullptr);
                    },
                    nullptr, &zero_tv);
#endif

            event_base_dispatch(base);
        };
        _workers.emplace_back(worker);
        Thread::set_thread_name(_workers.back(), "http_server");
    }
    return Status::OK();
}

void EvHttpServer::stop() {
    // break the base to stop the event
    for (auto base : _event_bases) {
        event_base_loopbreak(base);
    }

    // shutdown the socket to wake up the epoll_wait
    shutdown(_server_fd, SHUT_RDWR);
    // Per-worker SO_REUSEPORT listeners need their own shutdown, otherwise
    // their event_base_dispatch will not unblock from epoll_wait and join()
    // will hang.
    //
    // Snapshot _worker_fds under the lock so we don't race with workers that
    // are still finishing setup in start() and appending their fd. Any fd
    // published after this snapshot belongs to a worker whose event_base has
    // not yet entered dispatch — its own dispatch loop will see the loopbreak
    // set above and exit immediately, so a missed shutdown there is harmless.
    std::vector<int> worker_fds_snapshot;
    pthread_rwlock_rdlock(&_rw_lock);
    worker_fds_snapshot = _worker_fds;
    pthread_rwlock_unlock(&_rw_lock);
    for (int fd : worker_fds_snapshot) {
        ::shutdown(fd, SHUT_RDWR);
    }
}

void EvHttpServer::join() {
    for (auto& thread : _workers) {
        if (thread.joinable()) {
            thread.join();
        }
    }

    // close the socket at last. Only _server_fd itself is owned here: the fds
    // passed to evhttp_accept_socket() (dups of _server_fd and the per-worker
    // SO_REUSEPORT fds in _worker_fds) are closed by evhttp_free() below.
    close(_server_fd);
    _server_fd = -1;
    _worker_fds.clear();
    TEST_SYNC_POINT("EvHttpServer::join:before_evhttp_free");

    // free the evhttp and event_base
    for (auto http : _https) {
        evhttp_free(http);
    }

    for (auto base : _event_bases) {
        event_base_free(base);
    }
}

Status EvHttpServer::_bind() {
    butil::EndPoint point;
    auto res = butil::str2endpoint(_host.c_str(), _port, &point);
    if (res < 0) {
        std::stringstream ss;
        ss << "convert address failed, host=" << _host << ", port=" << _port;
        return Status::InternalError(ss.str());
    }
    // SO_REUSEPORT must be set on the primary listener before bind() so the
    // kernel adds it to the reuseport group; secondary worker listeners then
    // bind to the same {addr, port} successfully and the kernel load-balances
    // accept() across them. Only opt in when there is more than one worker —
    // a single-worker server has nothing to load-balance with.
    bool want_reuse_port = false;
#ifdef SO_REUSEPORT
    want_reuse_port = (_num_workers > 1);
#endif
    _server_fd = open_listen_socket(point, want_reuse_port);
    if (_server_fd < 0) {
        std::stringstream ss;
        ss << "Failed to listen port. port: " << _port << ", error: " << errno_to_string(errno);
        return Status::InternalError(ss.str());
    }
    _reuseport_enabled = want_reuse_port;
    if (_port == 0) {
        struct sockaddr_in addr;
        socklen_t socklen = sizeof(addr);
        const int rc = getsockname(_server_fd, (struct sockaddr*)&addr, &socklen);
        if (rc == 0) {
            _real_port = ntohs(addr.sin_port);
        }
    } else {
        _real_port = _port;
    }
    res = butil::make_non_blocking(_server_fd);
    if (res < 0) {
        std::stringstream ss;
        ss << "Failed to generate a non-blocking socket. error: " << errno_to_string(errno);
        return Status::InternalError(ss.str());
    }
    return Status::OK();
}

bool EvHttpServer::register_handler(const HttpMethod& method, const std::string& path, HttpHandler* handler) {
    if (handler == nullptr) {
        LOG(WARNING) << "dummy handler for http method " << method << " with path " << path;
        return false;
    }

    bool result = true;
    pthread_rwlock_wrlock(&_rw_lock);
    PathTrie<HttpHandler*>* root = nullptr;
    switch (method) {
    case GET:
        root = &_get_handlers;
        break;
    case PUT:
        root = &_put_handlers;
        break;
    case POST:
        root = &_post_handlers;
        break;
    case DELETE:
        root = &_delete_handlers;
        break;
    case HEAD:
        root = &_head_handlers;
        break;
    case OPTIONS:
        root = &_options_handlers;
        break;
    default:
        LOG(WARNING) << "unknown HTTP method, method=" << method;
        result = false;
    }
    if (result) {
        result = root->insert(path, handler);
    }
    pthread_rwlock_unlock(&_rw_lock);

    return result;
}

void EvHttpServer::register_static_file_handler(HttpHandler* handler) {
    DCHECK(handler != nullptr);
    DCHECK(_static_file_handler == nullptr);
    pthread_rwlock_wrlock(&_rw_lock);
    _static_file_handler = handler;
    pthread_rwlock_unlock(&_rw_lock);
}

int EvHttpServer::on_header(struct evhttp_request* ev_req) {
    std::unique_ptr<HttpRequest> request(new HttpRequest(ev_req));
    auto res = request->init_from_evhttp();
    if (res < 0) {
        return -1;
    }
    auto handler = _find_handler(request.get());
    if (handler == nullptr) {
        evhttp_remove_header(evhttp_request_get_input_headers(ev_req), HttpHeaders::EXPECT);
        HttpChannel::send_reply(request.get(), HttpStatus::NOT_FOUND, "Not Found");
        return 0;
    }

    // Basic-Auth check (gated by `config::enable_http_auth` inside the injected verifier).
    // Done before handler->on_header so handlers don't get a chance to read the body.
    // The HTTP primitives stay format-agnostic: the verifier shapes the failure response
    // (status, headers, body) and the server just dispatches it.
    if (handler->need_auth() && _auth_verifier) {
        auto failure = _auth_verifier(request.get(), handler->required_privilege());
        if (failure.has_value()) {
            evhttp_remove_header(evhttp_request_get_input_headers(ev_req), HttpHeaders::EXPECT);
            // One header line per challenge rather than a comma-joined list: RFC 7235 lets a
            // single line carry several challenges, but the comma also separates auth-params
            // and some clients get that wrong; separate lines are unambiguous.
            for (const auto& challenge : failure->www_authenticate) {
                evhttp_add_header(evhttp_request_get_output_headers(ev_req), "WWW-Authenticate", challenge.c_str());
            }
            HttpChannel::send_reply_json(request.get(), failure->http_status, failure->body);
            return 0;
        }
    }

    // set handler before call on_header, because handler_ctx will set in on_header
    request->set_handler(handler);
    res = handler->on_header(request.get());
    if (res < 0) {
        // reply has already sent by handler's on_header
        evhttp_remove_header(evhttp_request_get_input_headers(ev_req), HttpHeaders::EXPECT);
        return 0;
    }

    // If request body would be big(greater than 1GB),
    // it is better that request_will_be_read_progressively is set true,
    // this can make body read in chunk, not in total
    if (handler->request_will_be_read_progressively()) {
        evhttp_request_set_chunked_cb(ev_req, on_chunked);
    }

    // Free request when evhttp_request is done; also stash pointer
    HttpRequest* req_ptr = request.release();
#ifdef __APPLE__
    // macOS: use evhttp_request_set_user_data API for storing pointer
    evhttp_request_set_user_data(ev_req, req_ptr);
#endif
    // Both platforms: set on_free callback with req_ptr as argument
    // On Linux, this also sets on_free_cb_arg which is accessed directly
    evhttp_request_set_on_free_cb(ev_req, on_free, req_ptr);
    return 0;
}

HttpHandler* EvHttpServer::_find_handler(HttpRequest* req) {
    auto& path = req->raw_path();

    HttpHandler* handler = nullptr;

    pthread_rwlock_rdlock(&_rw_lock);
    switch (req->method()) {
    case GET:
        _get_handlers.retrieve(path, &handler, req->params());
        // Static file handler is a fallback handler
        if (handler == nullptr) {
            handler = _static_file_handler;
        }
        break;
    case PUT:
        _put_handlers.retrieve(path, &handler, req->params());
        break;
    case POST:
        _post_handlers.retrieve(path, &handler, req->params());
        break;
    case DELETE:
        _delete_handlers.retrieve(path, &handler, req->params());
        break;
    case HEAD:
        _head_handlers.retrieve(path, &handler, req->params());
        break;
    case OPTIONS:
        _options_handlers.retrieve(path, &handler, req->params());
        break;
    default:
        LOG(WARNING) << "unknown HTTP method, method=" << req->method();
        break;
    }
    pthread_rwlock_unlock(&_rw_lock);
    return handler;
}

} // namespace starrocks
