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

package com.starrocks.http.rest;

import com.google.common.base.Strings;
import com.starrocks.common.Config;
import com.starrocks.common.util.CryptoUtils;
import com.starrocks.common.util.TlsUtils;
import com.starrocks.http.SslUtil;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;

import java.util.Arrays;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

public class HttpSSLContextLoader {
    private static SslContext sslContext;
    private static boolean initialized = false;

    public static synchronized SslContext getSslContext() throws Exception {
        if (!initialized) {
            if (Config.enable_https) {
                if (Strings.isNullOrEmpty(Config.ssl_keystore_location)) {
                    throw new IllegalArgumentException("ssl_keystore_location must be set when enable_https is true");
                }
                sslContext = createSSLContext();
            }
            initialized = true;
        }
        return sslContext;
    }

    private static SslContext createSSLContext() throws Exception {
        if (Strings.isNullOrEmpty(Config.ssl_keystore_password)) {
            throw new IllegalArgumentException("The SSL keystore password cannot be null or empty");
        }
        KeyManagerFactory kmf = TlsUtils.keyManagers(Config.ssl_keystore_location, Config.ssl_keystore_type,
                Config.ssl_keystore_password, Config.ssl_key_password);
        SSLContext context = CryptoUtils.sslContext("TLS");
        context.init(kmf.getKeyManagers(), TlsUtils.trustManagers(null).getTrustManagers(), CryptoUtils.secureRandom());
        String[] supportedCiphers = context.getDefaultSSLParameters().getCipherSuites();
        String[] filteredCiphers = SslUtil.filterCipherSuites(supportedCiphers);
        SslContextBuilder builder = SslContextBuilder.forServer(kmf).sslProvider(SslProvider.JDK)
                .sslContextProvider(context.getProvider()).ciphers(Arrays.asList(filteredCiphers));
        builder.protocols("TLSv1.2", "TLSv1.3");
        builder.trustManager(TlsUtils.trustManagers(null));
        builder.secureRandom(CryptoUtils.secureRandom());
        return builder.build();
    }
}
