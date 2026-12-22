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

package com.starrocks.alter;

import com.google.common.collect.Lists;
import com.starrocks.catalog.Column;
import com.starrocks.catalog.Database;
import com.starrocks.catalog.OlapTable;
import com.starrocks.catalog.Partition;
import com.starrocks.common.Config;
import com.starrocks.common.FeConstants;
import com.starrocks.planner.DescriptorTable;
import com.starrocks.planner.OlapTableSink;
import com.starrocks.planner.SlotDescriptor;
import com.starrocks.planner.TupleDescriptor;
import com.starrocks.qe.ConnectContext;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.server.RunMode;
import com.starrocks.thrift.TUniqueId;
import com.starrocks.thrift.TWriteQuorumType;
import com.starrocks.transaction.GlobalTransactionMgr;
import com.starrocks.transaction.TransactionState;
import com.starrocks.utframe.StarRocksAssert;
import com.starrocks.utframe.UtFrameUtils;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * A load into a cloud-native table records no indexes with enable_load_open_partition_limit_during_index_change
 * on, so the partitions it reaches after the initial open take the default path.
 */
public class IndexChangeLoadOpenPartitionLakeTest {
    private static final String DB_NAME = "index_change_load_lake";
    private static final String TABLE_NAME = "t_lake";

    private static ConnectContext connectContext;
    private static StarRocksAssert starRocksAssert;

    private final Map<Long, TransactionState> txns = new HashMap<>();

    @BeforeAll
    public static void beforeClass() throws Exception {
        FeConstants.runningUnitTest = true;
        UtFrameUtils.createMinStarRocksCluster(RunMode.SHARED_DATA);
        UtFrameUtils.addMockComputeNode(50001);
        connectContext = UtFrameUtils.createDefaultCtx();
        starRocksAssert = new StarRocksAssert(connectContext);
        starRocksAssert.withDatabase(DB_NAME).useDatabase(DB_NAME);
        starRocksAssert.withTable("CREATE TABLE " + TABLE_NAME + " (\n" +
                "    dt DATE NOT NULL,\n" +
                "    k1 INT NOT NULL,\n" +
                "    v1 INT,\n" +
                "    v2 VARCHAR(32)\n" +
                ")\n" +
                "DUPLICATE KEY(dt, k1)\n" +
                "PARTITION BY date_trunc('day', dt) (\n" +
                "START (\"2026-03-01\") END (\"2026-03-07\") EVERY (INTERVAL 1 day)\n" +
                ")\n" +
                "DISTRIBUTED BY HASH(k1) BUCKETS 2\n" +
                "PROPERTIES (\"replication_num\" = \"1\");");
    }

    @AfterEach
    public void tearDown() {
        Config.enable_load_open_partition_limit_during_index_change = false;
    }

    @Test
    public void testLoadIntoCloudNativeTableRecordsNoIndexes() throws Exception {
        new MockUp<GlobalTransactionMgr>() {
            @Mock
            public TransactionState getTransactionState(long dbId, long transactionId) {
                return txns.get(transactionId);
            }
        };
        Config.enable_load_open_partition_limit_during_index_change = true;
        Database db = GlobalStateMgr.getCurrentState().getLocalMetastore().getDb(DB_NAME);
        OlapTable table = (OlapTable) GlobalStateMgr.getCurrentState().getLocalMetastore().getTable(DB_NAME, TABLE_NAME);
        Assertions.assertTrue(table.isCloudNativeTable());

        long txnId = 1000;
        TransactionState txn = new TransactionState(db.getId(), Lists.newArrayList(table.getId()), txnId,
                "label_" + txnId, null, TransactionState.LoadJobSourceType.BACKEND_STREAMING,
                new TransactionState.TxnCoordinator(TransactionState.TxnSourceType.BE, "127.0.0.1"), -1, 60000);
        txns.put(txnId, txn);
        planLoad(db, table, txnId);

        Assertions.assertNull(txn.getIncrementalOpenIndexMetaIds(table.getId()));
    }

    // plans a load into every partition of the table, as an automatic-partition Stream Load does
    private static void planLoad(Database db, OlapTable table, long txnId) throws Exception {
        DescriptorTable descTable = new DescriptorTable();
        TupleDescriptor tuple = descTable.createTupleDescriptor();
        for (Column column : table.getBaseSchema()) {
            SlotDescriptor slot = descTable.addSlotDescriptor(tuple);
            slot.setColumn(column);
            slot.setIsMaterialized(true);
            slot.setIsNullable(column.isAllowNull());
        }
        List<Long> partitionIds = table.getPartitions().stream().map(Partition::getId).collect(Collectors.toList());
        OlapTableSink sink = new OlapTableSink(table, tuple, partitionIds, TWriteQuorumType.MAJORITY, false, false, true);
        sink.init(new TUniqueId(1, txnId), txnId, db.getId(), 60);
        sink.complete();
    }
}
