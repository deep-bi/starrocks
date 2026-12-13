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

package com.starrocks.http;

import com.starrocks.common.Config;

/**
 * The scheme of FE requests and links to the HTTP port of a BE or CN (be_http_port).
 * <p>
 * A BE or CN serves that port either as plain HTTP or as HTTPS (BE config be_http_ssl_enable).
 * {@link Config#be_https_enabled} tells the FE which one. Over https, the FE checks the BE or CN
 * certificate against the trust store of its JVM.
 */
public final class BackendHttpEndpoint {
    private BackendHttpEndpoint() {
    }

    /**
     * "https" when {@link Config#be_https_enabled} is true, otherwise "http".
     */
    public static String getScheme() {
        return Config.be_https_enabled ? "https" : "http";
    }
}
