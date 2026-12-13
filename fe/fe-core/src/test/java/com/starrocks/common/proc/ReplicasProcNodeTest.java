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

package com.starrocks.common.proc;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Lists;
import com.starrocks.catalog.Replica;
import com.starrocks.common.Config;
import com.starrocks.qe.VariableMgr;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.system.Backend;
import com.starrocks.system.SystemInfoService;
import mockit.Expectations;
import mockit.Mocked;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;

public class ReplicasProcNodeTest {

    @Test
    public void testLinksFollowBeHttpsEnabled(@Mocked GlobalStateMgr globalStateMgr,
                                              @Mocked SystemInfoService systemInfoService) throws Exception {
        long backendId = 20L;
        long tabletId = 5L;
        Backend backend = new Backend(backendId, "127.0.0.1", 9050);
        VariableMgr variableMgr = new VariableMgr();

        new Expectations() {
            {
                GlobalStateMgr.getCurrentState().getNodeMgr().getClusterInfo();
                result = systemInfoService;
                systemInfoService.getIdToBackend();
                result = ImmutableMap.of(backendId, backend);

                GlobalStateMgr.getCurrentState().getVariableMgr();
                minTimes = 0;
                result = variableMgr;
            }
        };

        Replica replica = new Replica(10L, backendId, Replica.ReplicaState.NORMAL, 1, 0);
        ReplicasProcNode node = new ReplicasProcNode(tabletId, Lists.newArrayList(replica));
        int metaUrl = ReplicasProcNode.TITLE_NAMES.indexOf("MetaUrl");
        int compactionStatus = ReplicasProcNode.TITLE_NAMES.indexOf("CompactionStatus");
        String hostPort = "127.0.0.1:" + backend.getHttpPort();

        boolean original = Config.be_https_enabled;
        try {
            Config.be_https_enabled = false;
            List<String> row = node.fetchResult().getRows().get(0);
            Assertions.assertEquals("http://" + hostPort + "/api/meta/header/5", row.get(metaUrl));
            Assertions.assertEquals("http://" + hostPort + "/api/compaction/show?tablet_id=5&schema_hash=0",
                    row.get(compactionStatus));

            Config.be_https_enabled = true;
            row = node.fetchResult().getRows().get(0);
            Assertions.assertEquals("https://" + hostPort + "/api/meta/header/5", row.get(metaUrl));
            Assertions.assertEquals("https://" + hostPort + "/api/compaction/show?tablet_id=5&schema_hash=0",
                    row.get(compactionStatus));
        } finally {
            Config.be_https_enabled = original;
        }
    }
}
