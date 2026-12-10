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

#include "fs/s3/tls_verifying_http_client_factory.h"

#include <arpa/inet.h>
#include <aws/core/Aws.h>
#include <aws/core/http/HttpClient.h>
#include <aws/core/http/HttpClientFactory.h>
#include <aws/core/http/HttpResponse.h>
#include <aws/core/utils/stream/ResponseStream.h>
#include <gtest/gtest.h>
#include <netinet/in.h>
#include <openssl/err.h>
#include <openssl/pem.h>
#include <openssl/rsa.h>
#include <openssl/ssl.h>
#include <openssl/x509v3.h>
#include <poll.h>
#include <signal.h>
#include <stdlib.h>
#include <sys/socket.h>
#include <unistd.h>

#include <atomic>
#include <cstdio>
#include <filesystem>
#include <optional>
#include <string>
#include <thread>

#include "common/config.h"

namespace starrocks::s3 {

namespace {

// a self-signed certificate for DNS:localhost only, so it is its own CA, and 127.0.0.1 is a
// hostname mismatch
struct TestCert {
    EVP_PKEY* key = nullptr;
    X509* cert = nullptr;

    TestCert() {
        key = EVP_RSA_gen(2048);
        cert = X509_new();
        X509_set_version(cert, 2);
        ASN1_INTEGER_set(X509_get_serialNumber(cert), 1);
        X509_gmtime_adj(X509_getm_notBefore(cert), -60);
        X509_gmtime_adj(X509_getm_notAfter(cert), 3600);
        X509_set_pubkey(cert, key);
        X509_NAME* name = X509_get_subject_name(cert);
        X509_NAME_add_entry_by_txt(name, "CN", MBSTRING_ASC, reinterpret_cast<const unsigned char*>("localhost"), -1,
                                   -1, 0);
        X509_set_issuer_name(cert, name);
        add_ext(NID_basic_constraints, "critical,CA:TRUE");
        add_ext(NID_subject_alt_name, "DNS:localhost");
        X509_sign(cert, key, EVP_sha256());
    }
    ~TestCert() {
        X509_free(cert);
        EVP_PKEY_free(key);
    }

    void add_ext(int nid, const char* value) {
        X509V3_CTX ctx;
        X509V3_set_ctx_nodb(&ctx);
        X509V3_set_ctx(&ctx, cert, cert, nullptr, nullptr, 0);
        X509_EXTENSION* ext = X509V3_EXT_conf_nid(nullptr, &ctx, nid, value);
        X509_add_ext(cert, ext, -1);
        X509_EXTENSION_free(ext);
    }

    bool write_pem(const std::string& path) const {
        FILE* f = fopen(path.c_str(), "wx");
        if (f == nullptr) {
            return false;
        }
        bool ok = PEM_write_X509(f, cert) == 1;
        return fclose(f) == 0 && ok;
    }
};

// answers every https request on 127.0.0.1 with an empty 200 until destroyed
class LoopbackHttpsServer {
public:
    explicit LoopbackHttpsServer(const TestCert& cert) {
        _ctx = SSL_CTX_new(TLS_server_method());
        SSL_CTX_use_certificate(_ctx, cert.cert);
        SSL_CTX_use_PrivateKey(_ctx, cert.key);
        _fd = socket(AF_INET, SOCK_STREAM, 0);
        sockaddr_in addr{};
        addr.sin_family = AF_INET;
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        socklen_t len = sizeof(addr);
        if (bind(_fd, reinterpret_cast<sockaddr*>(&addr), len) == 0 && listen(_fd, 8) == 0 &&
            getsockname(_fd, reinterpret_cast<sockaddr*>(&addr), &len) == 0) {
            _port = ntohs(addr.sin_port);
        }
        _thread = std::thread([this] { serve(); });
    }
    ~LoopbackHttpsServer() {
        _stop = true;
        _thread.join();
        close(_fd);
        SSL_CTX_free(_ctx);
    }

    int port() const { return _port; }

private:
    void serve() {
        while (!_stop) {
            pollfd pfd{_fd, POLLIN, 0};
            if (poll(&pfd, 1, 100) <= 0) {
                continue;
            }
            int conn = accept(_fd, nullptr, nullptr);
            if (conn < 0) {
                continue;
            }
            SSL* ssl = SSL_new(_ctx);
            SSL_set_fd(ssl, conn);
            // a client that rejects the certificate aborts the handshake here
            if (SSL_accept(ssl) == 1) {
                char buf[4096];
                std::string request;
                int n = 0;
                while (request.find("\r\n\r\n") == std::string::npos && (n = SSL_read(ssl, buf, sizeof(buf))) > 0) {
                    request.append(buf, n);
                }
                static constexpr char kResponse[] = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                SSL_write(ssl, kResponse, sizeof(kResponse) - 1);
                SSL_shutdown(ssl);
            }
            ERR_clear_error();
            SSL_free(ssl);
            close(conn);
        }
    }

    SSL_CTX* _ctx = nullptr;
    int _fd = -1;
    int _port = 0;
    std::atomic<bool> _stop{false};
    std::thread _thread;
};

} // namespace

// the sdk is set up through the same call starrocks_main makes in FIPS mode
class TlsVerifyingHttpClientFactoryTest : public testing::Test {
protected:
    static void SetUpTestSuite() {
        // the loopback server writes to clients that drop the handshake; the BE ignores SIGPIPE too
        _s_old_sigpipe = signal(SIGPIPE, SIG_IGN);
        // the default ClientConfiguration asks EC2 instance metadata for a region, a 5 s timeout off EC2
        if (const char* old = getenv(kMetadataDisabled); old != nullptr) {
            _s_old_metadata_disabled = old;
        }
        setenv(kMetadataDisabled, "true", 1);
        configure_aws_sdk_http_client(true, &_s_options);
        Aws::InitAPI(_s_options);
    }
    static void TearDownTestSuite() {
        Aws::ShutdownAPI(_s_options);
        if (_s_old_metadata_disabled) {
            setenv(kMetadataDisabled, _s_old_metadata_disabled->c_str(), 1);
        } else {
            unsetenv(kMetadataDisabled);
        }
        signal(SIGPIPE, _s_old_sigpipe);
    }

    void SetUp() override {
        std::string tmpl = testing::TempDir() + "/tls_factory_test_XXXXXX";
        ASSERT_NE(nullptr, mkdtemp(tmpl.data()));
        _dir = tmpl;
        _saved_ca_file = config::aws_sdk_tls_ca_file;
    }
    void TearDown() override {
        config::aws_sdk_tls_ca_file = _saved_ca_file;
        std::error_code ec;
        std::filesystem::remove_all(_dir, ec);
    }

    // what starlet's shared-data S3 client asks for
    static Aws::Client::ClientConfiguration unverified_config() {
        Aws::Client::ClientConfiguration config;
        config.scheme = Aws::Http::Scheme::HTTPS;
        config.verifySSL = false;
        config.connectTimeoutMs = 5000;
        config.requestTimeoutMs = 5000;
        return config;
    }

    static std::shared_ptr<Aws::Http::HttpResponse> get_with_unverified_client(const std::string& url) {
        auto client = Aws::Http::CreateHttpClient(unverified_config());
        auto request = Aws::Http::CreateHttpRequest(Aws::String(url), Aws::Http::HttpMethod::HTTP_GET,
                                                    Aws::Utils::Stream::DefaultResponseStreamFactoryMethod);
        return client->MakeRequest(request);
    }

    // curl reports a certificate it could not verify, for the CA or the hostname, as
    // CURLE_PEER_FAILED_VERIFICATION; any other failure means the test did not reach the check
    static bool rejected_certificate(const std::string& url) {
        auto response = get_with_unverified_client(url);
        return response->HasClientError() &&
               response->GetClientErrorMessage().find("curlCode: 60") != Aws::String::npos;
    }

    static constexpr char kMetadataDisabled[] = "AWS_EC2_METADATA_DISABLED";
    inline static Aws::SDKOptions _s_options;
    inline static std::optional<std::string> _s_old_metadata_disabled;
    inline static sighandler_t _s_old_sigpipe = SIG_DFL;
    std::string _dir;
    std::string _saved_ca_file;
};

TEST_F(TlsVerifyingHttpClientFactoryTest, fips_mode_installs_verifying_factory) {
    Aws::SDKOptions fips;
    configure_aws_sdk_http_client(true, &fips);
    ASSERT_TRUE(fips.httpOptions.httpClientFactory_create_fn);
    EXPECT_NE(nullptr,
              dynamic_cast<TlsVerifyingHttpClientFactory*>(fips.httpOptions.httpClientFactory_create_fn().get()));
}

TEST_F(TlsVerifyingHttpClientFactoryTest, fips_mode_refuses_poco) {
    const bool saved = config::enable_poco_client_for_aws_sdk;
    config::enable_poco_client_for_aws_sdk = true;
    auto st = resolve_fips_aws_sdk_settings();
    config::enable_poco_client_for_aws_sdk = saved;
    ASSERT_FALSE(st.ok());
    EXPECT_NE(std::string::npos, st.message().find("enable_poco_client_for_aws_sdk"));
}

// what an empty aws_sdk_tls_ca_file resolves to depends on the host, so check both outcomes
TEST_F(TlsVerifyingHttpClientFactoryTest, empty_ca_file_uses_system_bundle) {
    config::aws_sdk_tls_ca_file = "";
    auto st = resolve_fips_aws_sdk_settings();
    if (auto system = find_ca_bundle(system_ca_bundles())) {
        ASSERT_TRUE(st.ok()) << st.message();
        EXPECT_EQ(*system, config::aws_sdk_tls_ca_file);
    } else {
        ASSERT_FALSE(st.ok());
        EXPECT_NE(std::string::npos, st.message().find("no system CA bundle was found"));
    }
}

TEST_F(TlsVerifyingHttpClientFactoryTest, finds_first_readable_ca_bundle) {
    const std::string bundle = _dir + "/ca.pem";
    ASSERT_TRUE(TestCert().write_pem(bundle));
    EXPECT_EQ(bundle, find_ca_bundle({_dir + "/missing.pem", _dir, bundle}));
    EXPECT_EQ(std::nullopt, find_ca_bundle({_dir + "/missing.pem", _dir}));
    EXPECT_EQ(std::nullopt, find_ca_bundle({}));
}

TEST_F(TlsVerifyingHttpClientFactoryTest, always_verifies) {
    EXPECT_TRUE(apply_tls_policy(unverified_config(), "").verifySSL);
    Aws::Client::ClientConfiguration verified;
    EXPECT_TRUE(apply_tls_policy(verified, "").verifySSL);
}

TEST_F(TlsVerifyingHttpClientFactoryTest, ca_file_replaces_client_bundle) {
    EXPECT_EQ("/etc/ca.pem", apply_tls_policy(unverified_config(), "/etc/ca.pem").caFile);
    auto with_ca = unverified_config();
    with_ca.caFile = "/client/ca.pem";
    with_ca.caPath = "/client/certs";
    auto applied = apply_tls_policy(with_ca, "/etc/ca.pem");
    EXPECT_EQ("/etc/ca.pem", applied.caFile);
    EXPECT_TRUE(applied.caPath.empty());
}

TEST_F(TlsVerifyingHttpClientFactoryTest, ca_file_must_be_readable_file) {
    auto st = check_tls_ca_file(_dir + "/missing.pem");
    ASSERT_FALSE(st.ok());
    EXPECT_NE(std::string::npos, st.message().find("missing.pem"));
    EXPECT_FALSE(check_tls_ca_file(_dir).ok());

    const std::string path = _dir + "/ca.pem";
    ASSERT_TRUE(TestCert().write_pem(path));
    EXPECT_TRUE(check_tls_ca_file(path).ok());
}

// the client asks for verifySSL = false, as starlet does; only a certificate the configured CA
// signed, for the hostname in the url, may get through
TEST_F(TlsVerifyingHttpClientFactoryTest, rejects_untrusted_and_wrong_host_certificates) {
    TestCert cert;
    LoopbackHttpsServer server(cert);
    ASSERT_NE(0, server.port());
    const std::string ca = _dir + "/ca.pem";
    ASSERT_TRUE(cert.write_pem(ca));
    const std::string right_host = "https://localhost:" + std::to_string(server.port()) + "/";
    const std::string wrong_host = "https://127.0.0.1:" + std::to_string(server.port()) + "/";

    const std::string other_ca = _dir + "/other_ca.pem";
    ASSERT_TRUE(TestCert().write_pem(other_ca));
    config::aws_sdk_tls_ca_file = other_ca;
    EXPECT_TRUE(rejected_certificate(right_host)) << "certificate not signed by the configured CA was not rejected";

    config::aws_sdk_tls_ca_file = ca;
    EXPECT_TRUE(rejected_certificate(wrong_host)) << "certificate for another hostname was not rejected";
    auto response = get_with_unverified_client(right_host);
    EXPECT_FALSE(response->HasClientError()) << response->GetClientErrorMessage();
    EXPECT_EQ(Aws::Http::HttpResponseCode::OK, response->GetResponseCode())
            << "certificate signed by aws_sdk_tls_ca_file was rejected";
}

} // namespace starrocks::s3
