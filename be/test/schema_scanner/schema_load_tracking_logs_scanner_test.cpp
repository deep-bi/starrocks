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

#include "schema_scanner/schema_load_tracking_logs_scanner.h"

#include <gtest/gtest.h>

#include <string>

#include "base/testutil/assert.h"
#include "base/utility/defer_op.h"
#include "common/config_network_fwd.h"
#include "platform/http/http_client.h"

namespace starrocks {

// With no be_http_ssl_ca_cert_file, an https link to a BE fails before it connects, while the https tracking link
// of a Spark Load still initializes with the default CA store. HttpClient::init does not connect.
TEST(SchemaLoadTrackingLogsScannerTest, only_be_links_need_be_http_ssl_ca_cert_file) {
    const std::string saved_ca_file = config::be_http_ssl_ca_cert_file;
    DeferOp restore([&]() { config::be_http_ssl_ca_cert_file = saved_ca_file; });
    config::be_http_ssl_ca_cert_file = "";

    HttpClient spark_client;
    EXPECT_OK(SchemaLoadTrackingLogsScanner::_init_tracking_client(
            &spark_client, "https://yarn.example.com:8090/proxy/application_1_0001/", "SPARK"));

    HttpClient be_client;
    Status st = SchemaLoadTrackingLogsScanner::_init_tracking_client(
            &be_client, "https://be1.example.com:8040/api/_load_error_log?file=error_log_1", "BROKER");
    EXPECT_FALSE(st.ok());
    EXPECT_NE(std::string::npos, st.message().find("be_http_ssl_ca_cert_file")) << st;

    HttpClient http_client;
    EXPECT_OK(SchemaLoadTrackingLogsScanner::_init_tracking_client(
            &http_client, "http://10.0.0.1:8040/api/_load_error_log?file=error_log_1", "BROKER"));
}

} // namespace starrocks
