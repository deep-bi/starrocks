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

package com.starrocks.common.util;

import com.starrocks.common.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class TlsUtilsTest {
    @AfterEach
    public void reset() {
        Config.ssl_keystore_provider = "";
        Config.ssl_truststore_provider = "";
        Config.ssl_security_provider_class = "";
        Config.ssl_security_provider_name = "";
        Config.ssl_security_provider_path = "";
    }

    @Test
    public void testNoProviderSettings() {
        Assertions.assertDoesNotThrow(TlsUtils::checkProviderConfig);
    }

    @Test
    public void testEachProviderSettingIsRefused() {
        Config.ssl_keystore_provider = "BCFIPS";
        assertRefused("ssl_keystore_provider");
        Config.ssl_truststore_provider = "BCFIPS";
        assertRefused("ssl_truststore_provider");
        Config.ssl_security_provider_class = "com.example.Provider";
        assertRefused("ssl_security_provider_class");
        Config.ssl_security_provider_name = "Example";
        assertRefused("ssl_security_provider_name");
        Config.ssl_security_provider_path = "/tmp/provider.jar";
        assertRefused("ssl_security_provider_path");
    }

    private void assertRefused(String setting) {
        IllegalArgumentException e =
                Assertions.assertThrows(IllegalArgumentException.class, TlsUtils::checkProviderConfig);
        Assertions.assertTrue(e.getMessage().contains("Remove " + setting + " from fe.conf"), e.getMessage());
        reset();
    }
}
