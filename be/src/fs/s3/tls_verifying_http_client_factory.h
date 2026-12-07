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

#include <aws/core/Aws.h>
#include <aws/core/client/ClientConfiguration.h>
#include <aws/core/http/HttpClientFactory.h>

#include <memory>
#include <optional>
#include <string>
#include <vector>

#include "common/status.h"

namespace starrocks::s3 {

// ca_file replaces any bundle or directory the client named, so a client can't widen what FIPS
// mode trusts
Aws::Client::ClientConfiguration apply_tls_policy(const Aws::Client::ClientConfiguration& config,
                                                  const std::string& ca_file);

// an error unless path names a readable file, so the caller can refuse to start instead of failing
// every object storage request with curl error 77
Status check_tls_ca_file(const std::string& path);

const std::vector<std::string>& system_ca_bundles();

std::optional<std::string> find_ca_bundle(const std::vector<std::string>& candidates);

// the AWS SDK settings FIPS mode refuses to start without: the curl client, since poco ignores
// verifySSL and caFile, and a readable CA bundle. An empty aws_sdk_tls_ca_file is set to the system
// bundle found, so be_configs shows the file actually trusted
Status resolve_fips_aws_sdk_settings();

// call before Aws::InitAPI, which reads httpClientFactory_create_fn. starrocks_main and the tests
// share it so the tests exercise the factory a FIPS node really installs
void configure_aws_sdk_http_client(bool fips_mode, Aws::SDKOptions* options);

// curl HTTP clients for the AWS SDK, built with apply_tls_policy and aws_sdk_tls_ca_file. Installed
// only in FIPS mode. The prebuilt starlet library sets verifySSL = false on every https S3 client it
// creates for shared-data storage, and has no setting to change that; it builds its clients through
// the SDK's global factory, so installing this one is the only place the BE can turn verification on
class TlsVerifyingHttpClientFactory final : public Aws::Http::HttpClientFactory {
public:
    [[nodiscard]] std::shared_ptr<Aws::Http::HttpClient> CreateHttpClient(
            const Aws::Client::ClientConfiguration& clientConfiguration) const override;
    [[nodiscard]] std::shared_ptr<Aws::Http::HttpRequest> CreateHttpRequest(
            const Aws::String& uri, Aws::Http::HttpMethod method,
            const Aws::IOStreamFactory& streamFactory) const override;
    [[nodiscard]] std::shared_ptr<Aws::Http::HttpRequest> CreateHttpRequest(
            const Aws::Http::URI& uri, Aws::Http::HttpMethod method,
            const Aws::IOStreamFactory& streamFactory) const override;
};

} // namespace starrocks::s3
