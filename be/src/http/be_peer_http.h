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

#pragma once

#include <string>

#include "common/status.h"

namespace starrocks {

class HttpClient;

// Requests from this BE to other BEs and to the FEs: the snapshot downloads of clone and replication
// from be_http_port, the CREATE FILE downloads and the fe_metrics scan from the FE HTTP port, and the
// load error logs that information_schema.load_tracking_logs reads. Also the links that this BE gives
// out to its own be_http_port: load error logs and load output files.
// With be_http_ssl_enable, every BE serves only TLS on be_http_port and the FEs must serve only
// HTTPS (enable_http = false), so these requests use https and verify the peer against
// be_http_ssl_ca_cert_file.
namespace be_peer_http {

// "https" when be_http_ssl_enable is true, otherwise "http".
const char* scheme();

// "<scheme>://<host>:<port>", with an IPv6 host in brackets.
std::string url_prefix(const std::string& host, int port);

// url_prefix() for a link to this BE's be_http_port. With be_http_ssl_enable the host is the one the BE
// is registered with in the FE, which its certificate must name. Otherwise it is plain_host.
std::string self_url_prefix(const std::string& plain_host);

// With be_http_ssl_enable, checks that be_http_ssl_ca_cert_file is set and readable. Always OK
// when be_http_ssl_enable is false.
Status check_tls_config();

// client->init(url). For an https url, also verifies the peer against be_http_ssl_ca_cert_file
// only, and fails with an error that names the setting if it is empty or unreadable.
Status init_client(HttpClient* client, const std::string& url);

// For a failed request from this BE to an FE. With be_http_ssl_enable, a failed TLS handshake
// usually means that the FE still serves plain HTTP on the port it announced, so the error is
// logged and returned with both settings named. Returns st unchanged otherwise.
Status explain_fe_error(const HttpClient& client, const Status& st);

} // namespace be_peer_http
} // namespace starrocks
