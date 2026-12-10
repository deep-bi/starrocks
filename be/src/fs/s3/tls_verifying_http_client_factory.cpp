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

#include <aws/core/http/HttpRequest.h>
#include <aws/core/http/curl/CurlHttpClient.h>
#include <aws/core/http/standard/StandardHttpRequest.h>
#include <curl/curl.h>
#include <fmt/format.h>
#include <fmt/ranges.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cerrno>
#include <cstring>

#include "common/config.h"
#include "fs/s3/poco_http_client_factory.h"

namespace starrocks::s3 {

static constexpr char kAllocationTag[] = "TlsVerifyingHttpClientFactory";
static constexpr char kCaFileHint[] = "Set aws_sdk_tls_ca_file to a readable CA bundle";

namespace {

// the sdk sets CURLOPT_CAPATH only for a non-empty caPath, so curl's compiled-in directory
// (/etc/ssl/certs, which on debian and ubuntu holds every public CA) would stay trusted next to
// aws_sdk_tls_ca_file; a null CAPATH turns it off, leaving the file as the only trust source
class CaFileOnlyCurlHttpClient final : public Aws::Http::CurlHttpClient {
public:
    using Aws::Http::CurlHttpClient::CurlHttpClient;

protected:
    void OverrideOptionsOnConnectionHandle(CURL* handle) const override {
        curl_easy_setopt(handle, CURLOPT_CAPATH, nullptr);
    }
};

} // namespace

Aws::Client::ClientConfiguration apply_tls_policy(const Aws::Client::ClientConfiguration& config,
                                                  const std::string& ca_file) {
    Aws::Client::ClientConfiguration result = config;
    result.verifySSL = true;
    result.caFile = ca_file;
    // a client's own CA directory would add trust anchors; CaFileOnlyCurlHttpClient drops curl's own
    result.caPath.clear();
    return result;
}

const std::vector<std::string>& system_ca_bundles() {
    // debian/ubuntu, rhel/ubi/fedora, rhel 7/centos, opensuse, alpine: the order go's crypto/x509 searches
    static const std::vector<std::string> paths = {
            "/etc/ssl/certs/ca-certificates.crt",
            "/etc/pki/tls/certs/ca-bundle.crt",
            "/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem",
            "/etc/ssl/ca-bundle.pem",
            "/etc/ssl/cert.pem",
    };
    return paths;
}

static bool is_readable_file(const std::string& path) {
    struct stat st;
    return stat(path.c_str(), &st) == 0 && S_ISREG(st.st_mode) && access(path.c_str(), R_OK) == 0;
}

std::optional<std::string> find_ca_bundle(const std::vector<std::string>& candidates) {
    for (const auto& path : candidates) {
        if (is_readable_file(path)) {
            return path;
        }
    }
    return std::nullopt;
}

Status check_tls_ca_file(const std::string& path) {
    struct stat st;
    if (stat(path.c_str(), &st) != 0 || access(path.c_str(), R_OK) != 0) {
        return Status::InvalidArgument(fmt::format("cannot read the CA bundle {} for object storage TLS: {}. {}", path,
                                                   std::strerror(errno), kCaFileHint));
    }
    if (!S_ISREG(st.st_mode)) {
        return Status::InvalidArgument(
                fmt::format("the CA bundle {} for object storage TLS is not a file. {}", path, kCaFileHint));
    }
    return Status::OK();
}

Status resolve_fips_aws_sdk_settings() {
    if (config::enable_poco_client_for_aws_sdk) {
        return Status::InvalidArgument("enable_poco_client_for_aws_sdk must be false");
    }
    if (!config::aws_sdk_tls_ca_file.empty()) {
        return check_tls_ca_file(config::aws_sdk_tls_ca_file);
    }
    // curl's compiled-in bundle path is the build host's, which ubi images don't have, so find this
    // host's instead
    auto found = find_ca_bundle(system_ca_bundles());
    if (!found) {
        return Status::InvalidArgument(
                fmt::format("aws_sdk_tls_ca_file is not set and no system CA bundle was found in {}. {}",
                            fmt::join(system_ca_bundles(), ", "), kCaFileHint));
    }
    config::aws_sdk_tls_ca_file = *found;
    return Status::OK();
}

void configure_aws_sdk_http_client(bool fips_mode, Aws::SDKOptions* options) {
    if (fips_mode) {
        options->httpOptions.httpClientFactory_create_fn = [] {
            return std::make_shared<TlsVerifyingHttpClientFactory>();
        };
    } else if (config::enable_poco_client_for_aws_sdk) {
        options->httpOptions.httpClientFactory_create_fn = [] {
            return std::make_shared<poco::PocoHttpClientFactory>();
        };
    }
}

// the sdk's own default factory, which this replaces, builds the same curl client and request; the
// BE runs curl_global_init itself, so there is no static state to set up here
std::shared_ptr<Aws::Http::HttpClient> TlsVerifyingHttpClientFactory::CreateHttpClient(
        const Aws::Client::ClientConfiguration& clientConfiguration) const {
    return Aws::MakeShared<CaFileOnlyCurlHttpClient>(
            kAllocationTag, apply_tls_policy(clientConfiguration, config::aws_sdk_tls_ca_file));
}

std::shared_ptr<Aws::Http::HttpRequest> TlsVerifyingHttpClientFactory::CreateHttpRequest(
        const Aws::String& uri, Aws::Http::HttpMethod method, const Aws::IOStreamFactory& streamFactory) const {
    return CreateHttpRequest(Aws::Http::URI(uri), method, streamFactory);
}

std::shared_ptr<Aws::Http::HttpRequest> TlsVerifyingHttpClientFactory::CreateHttpRequest(
        const Aws::Http::URI& uri, Aws::Http::HttpMethod method, const Aws::IOStreamFactory& streamFactory) const {
    auto request = Aws::MakeShared<Aws::Http::Standard::StandardHttpRequest>(kAllocationTag, uri, method);
    request->SetResponseStreamFactory(streamFactory);
    return request;
}

} // namespace starrocks::s3
