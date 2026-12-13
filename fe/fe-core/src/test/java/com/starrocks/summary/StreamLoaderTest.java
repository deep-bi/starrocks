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

package com.starrocks.summary;

import com.starrocks.common.Config;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;

public class StreamLoaderTest {

    @Test
    public void testLoadUriFollowsBeHttpsEnabled() throws Exception {
        StreamLoader loader = new StreamLoader("db1", "tbl1", List.of("c1"));
        boolean original = Config.be_https_enabled;
        try {
            Config.be_https_enabled = false;
            Assertions.assertEquals("http://127.0.0.1:8040/api/db1/tbl1/_stream_load",
                    loader.loadUri("127.0.0.1", 8040).toString());

            Config.be_https_enabled = true;
            Assertions.assertEquals("https://be1.example.com:8040/api/db1/tbl1/_stream_load",
                    loader.loadUri("be1.example.com", 8040).toString());
            Assertions.assertEquals("https://[::1]:8040/api/db1/tbl1/_stream_load",
                    loader.loadUri("::1", 8040).toString());
        } finally {
            Config.be_https_enabled = original;
        }
    }
}
