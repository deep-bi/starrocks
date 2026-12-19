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
import com.google.common.collect.Sets;
import com.starrocks.analysis.DescriptorTable;
import com.starrocks.analysis.SlotDescriptor;
import com.starrocks.analysis.TupleDescriptor;
import com.starrocks.catalog.Column;
import com.starrocks.catalog.Database;
import com.starrocks.catalog.MaterializedIndex;
import com.starrocks.catalog.OlapTable;
import com.starrocks.catalog.OlapTable.OlapTableState;
import com.starrocks.catalog.Partition;
import com.starrocks.catalog.PhysicalPartition;
import com.starrocks.catalog.Tablet;
import com.starrocks.common.Config;
import com.starrocks.common.FeConstants;
import com.starrocks.common.util.ThreadUtil;
import com.starrocks.planner.OlapTableSink;
import com.starrocks.qe.ConnectContext;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.service.ExecuteEnv;
import com.starrocks.service.FrontendServiceImpl;
import com.starrocks.sql.ast.AlterTableStmt;
import com.starrocks.thrift.TCreatePartitionRequest;
import com.starrocks.thrift.TCreatePartitionResult;
import com.starrocks.thrift.TOlapTableIndexTablets;
import com.starrocks.thrift.TStatusCode;
import com.starrocks.thrift.TTabletLocation;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Loads into an automatic-partition table while an ALTER runs, with
 * enable_load_open_partition_limit_during_index_change on: during ADD INDEX the initial open keeps
 * max_load_initial_open_partition_number, and a partition a load reaches later gets the indexes the load
 * was planned with.
 */
public class IndexChangeLoadOpenPartitionTest {
    private static final String DB_NAME = "index_change_load";
    private static final String TABLE_NAME = "t_open";
    private static final String ADD_INDEX = "ALTER TABLE t_open ADD INDEX idx_v2 (v2) USING BITMAP";
    private static final String MODIFY_COLUMN = "ALTER TABLE t_open MODIFY COLUMN v1 BIGINT";
    private static final int CAP = 2;

    private static ConnectContext connectContext;
    private static StarRocksAssert starRocksAssert;

    private final Map<Long, TransactionState> txns = new HashMap<>();
    private long nextTxnId = 1000;
    private long savedCap;
    private Database db;
    private OlapTable table;

    @BeforeAll
    public static void beforeClass() throws Exception {
        FeConstants.runningUnitTest = true;
        UtFrameUtils.createMinStarRocksCluster();
        connectContext = UtFrameUtils.createDefaultCtx();
        starRocksAssert = new StarRocksAssert(connectContext);
        starRocksAssert.withDatabase(DB_NAME).useDatabase(DB_NAME);
    }

    @BeforeEach
    public void setUp() throws Exception {
        // the tests step the alter jobs by hand, so the alter daemon must not run them
        new MockUp<AlterJobV2>() {
            @Mock
            public void run() {
            }
        };
        new MockUp<GlobalTransactionMgr>() {
            @Mock
            public TransactionState getTransactionState(long dbId, long transactionId) {
                return txns.get(transactionId);
            }
        };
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
        db = GlobalStateMgr.getCurrentState().getLocalMetastore().getDb(DB_NAME);
        table = (OlapTable) GlobalStateMgr.getCurrentState().getLocalMetastore().getTable(DB_NAME, TABLE_NAME);
        savedCap = Config.max_load_initial_open_partition_number;
        Config.max_load_initial_open_partition_number = CAP;
        Config.enable_load_open_partition_limit_during_index_change = true;
    }

    @AfterEach
    public void tearDown() throws Exception {
        Config.enable_load_open_partition_limit_during_index_change = false;
        Config.max_load_initial_open_partition_number = savedCap;
        SchemaChangeHandler handler = GlobalStateMgr.getCurrentState().getSchemaChangeHandler();
        for (AlterJobV2 job : handler.getUnfinishedAlterJobV2ByTableId(table.getId())) {
            job.cancel("test end");
        }
        handler.clearJobs();
        table.setState(OlapTableState.NORMAL);
        starRocksAssert.dropTable(TABLE_NAME);
    }

    @Test
    public void testInitialOpenKeepsLimitDuringAddIndex() throws Exception {
        Assertions.assertTrue(allPartitionIds().size() > CAP);
        OlapTableSink sink = newSink(null);
        Assertions.assertEquals(newestPartitionIds(), Sets.newHashSet(sink.getOpenPartitions()));

        SchemaChangeJobV2 job = startAlter(ADD_INDEX);
        Assertions.assertEquals(newestPartitionIds(), Sets.newHashSet(sink.getOpenPartitions()));

        table.setState(OlapTableState.WAITING_STABLE);
        Assertions.assertEquals(newestPartitionIds(), Sets.newHashSet(sink.getOpenPartitions()));
        table.setState(OlapTableState.SCHEMA_CHANGE);

        job.runPendingJob();
        Assertions.assertEquals(AlterJobV2.JobState.WAITING_TXN, job.getJobState());
        Assertions.assertEquals(newestPartitionIds(), Sets.newHashSet(sink.getOpenPartitions()));

        Config.enable_load_open_partition_limit_during_index_change = false;
        Assertions.assertEquals(Sets.newHashSet(allPartitionIds()), Sets.newHashSet(sink.getOpenPartitions()));
    }

    @Test
    public void testInitialOpenUnchangedDuringModifyColumn() throws Exception {
        OlapTableSink sink = newSink(null);
        SchemaChangeJobV2 job = startAlter(MODIFY_COLUMN);
        Assertions.assertEquals(Sets.newHashSet(allPartitionIds()), Sets.newHashSet(sink.getOpenPartitions()));

        job.runPendingJob();
        Assertions.assertEquals(AlterJobV2.JobState.WAITING_TXN, job.getJobState());
        Assertions.assertEquals(Sets.newHashSet(allPartitionIds()), Sets.newHashSet(sink.getOpenPartitions()));
    }

    @Test
    public void testInitialOpenUnchangedWithoutIndexChangeJob() {
        OlapTableSink sink = newSink(null);
        table.setState(OlapTableState.SCHEMA_CHANGE);
        Assertions.assertEquals(Sets.newHashSet(allPartitionIds()), Sets.newHashSet(sink.getOpenPartitions()));

        table.setState(OlapTableState.ROLLUP);
        Assertions.assertEquals(Sets.newHashSet(allPartitionIds()), Sets.newHashSet(sink.getOpenPartitions()));
    }

    @Test
    public void testExistingPartitionDuringAddIndexGetsPlannedIndexes() throws Exception {
        TransactionState plannedBefore = newTxn();
        planLoad(plannedBefore);
        runAlterToWaitingTxn(ADD_INDEX);
        long baseIndexId = table.getBaseIndexId();
        long shadowIndexId = shadowIndexId();

        TransactionState plannedDuring = newTxn();
        OlapTableSink sink = planLoad(plannedDuring);
        Assertions.assertEquals(newestPartitionIds(), Sets.newHashSet(sink.getOpenPartitions()));

        TCreatePartitionResult during = createPartition(plannedDuring, "2026-03-01");
        assertOk(during);
        Assertions.assertEquals(Sets.newHashSet(baseIndexId, shadowIndexId), answeredIndexIds(during));
        Assertions.assertEquals(tabletIds("p20260301", baseIndexId, shadowIndexId), answeredTabletIds(during));

        // planned before the shadow index existed: the load writes the base index only, as an uncapped one does
        TCreatePartitionResult before = createPartition(plannedBefore, "2026-03-02");
        assertOk(before);
        Assertions.assertEquals(Sets.newHashSet(baseIndexId), answeredIndexIds(before));
        Assertions.assertEquals(tabletIds("p20260302", baseIndexId), answeredTabletIds(before));
    }

    @Test
    public void testExistingPartitionDuringAddIndexFailsWithSwitchOff() throws Exception {
        Config.enable_load_open_partition_limit_during_index_change = false;
        runAlterToWaitingTxn(ADD_INDEX);
        TransactionState txn = newTxn();
        planLoad(txn);

        TCreatePartitionResult result = createPartition(txn, "2026-03-01");
        Assertions.assertEquals(TStatusCode.RUNTIME_ERROR, result.getStatus().getStatus_code());
        Assertions.assertTrue(errorMessage(result).contains("A schema change operation is in progress"),
                errorMessage(result));
    }

    @Test
    public void testPlannedIndexGoneAfterCancel() throws Exception {
        SchemaChangeJobV2 job = runAlterToWaitingTxn(ADD_INDEX);
        TransactionState plannedDuring = newTxn();
        planLoad(plannedDuring);

        // a new day cancels the ALTER, so the shadow index the load was planned with is gone
        TCreatePartitionResult result = createPartition(plannedDuring, "2026-03-10");
        Assertions.assertEquals(AlterJobV2.JobState.CANCELLED, job.getJobState());
        Assertions.assertNotNull(table.getPartition("p20260310"));
        Assertions.assertEquals(TStatusCode.RUNTIME_ERROR, result.getStatus().getStatus_code());
        Assertions.assertTrue(errorMessage(result).contains("no longer exists"), errorMessage(result));

        TransactionState plannedAfter = newTxn();
        planLoad(plannedAfter);
        TCreatePartitionResult after = createPartition(plannedAfter, "2026-03-01");
        assertOk(after);
        Assertions.assertEquals(Sets.newHashSet(table.getBaseIndexId()), answeredIndexIds(after));
    }

    @Test
    public void testPlannedIndexGoneAfterFinish() throws Exception {
        SchemaChangeJobV2 job = runAlterToWaitingTxn(ADD_INDEX);
        long originBaseIndexId = table.getBaseIndexId();
        TransactionState plannedDuring = newTxn();
        planLoad(plannedDuring);

        job.runWaitingTxnJob();
        Assertions.assertEquals(AlterJobV2.JobState.RUNNING, job.getJobState());
        for (int i = 0; i < 5 && job.getJobState() != AlterJobV2.JobState.FINISHED; i++) {
            ThreadUtil.sleepAtLeastIgnoreInterrupts(2000L);
            job.runRunningJob();
        }
        Assertions.assertEquals(AlterJobV2.JobState.FINISHED, job.getJobState());
        Assertions.assertEquals(OlapTableState.NORMAL, table.getState());
        Assertions.assertNotEquals(originBaseIndexId, table.getBaseIndexId());

        // the shadow index replaced the base index the load was planned with
        TCreatePartitionResult result = createPartition(plannedDuring, "2026-03-01");
        Assertions.assertEquals(TStatusCode.RUNTIME_ERROR, result.getStatus().getStatus_code());
        Assertions.assertTrue(errorMessage(result).contains("no longer exists"), errorMessage(result));

        TransactionState plannedAfter = newTxn();
        planLoad(plannedAfter);
        TCreatePartitionResult after = createPartition(plannedAfter, "2026-03-01");
        assertOk(after);
        Assertions.assertEquals(Sets.newHashSet(table.getBaseIndexId()), answeredIndexIds(after));
    }

    @Test
    public void testNewPartitionAfterModifyColumnCancelGetsBaseIndex() throws Exception {
        SchemaChangeJobV2 job = runAlterToWaitingTxn(MODIFY_COLUMN);
        TransactionState txn = newTxn();
        planLoad(txn);
        // the BE leaves the MODIFY COLUMN shadow index out of the partitions it adds later
        Assertions.assertEquals(Sets.newHashSet(table.getBaseIndexId()),
                txn.getIncrementalOpenIndexIds(table.getId()));

        TCreatePartitionResult result = createPartition(txn, "2026-03-10");
        Assertions.assertEquals(AlterJobV2.JobState.CANCELLED, job.getJobState());
        assertOk(result);
        Assertions.assertEquals(Sets.newHashSet(table.getBaseIndexId()), answeredIndexIds(result));
    }

    @Test
    public void testExistingPartitionWithoutRecordedIndexesGetsCurrentIndexes() throws Exception {
        runAlterToWaitingTxn(ADD_INDEX);
        // a txn whose load recorded no indexes falls back to the partition's current indexes
        TransactionState txn = newTxn();

        TCreatePartitionResult result = createPartition(txn, "2026-03-01");
        assertOk(result);
        Assertions.assertEquals(Sets.newHashSet(table.getBaseIndexId(), shadowIndexId()), answeredIndexIds(result));
    }

    private SchemaChangeJobV2 startAlter(String sql) throws Exception {
        AlterTableStmt stmt = (AlterTableStmt) UtFrameUtils.parseStmtWithNewParser(sql, connectContext);
        SchemaChangeHandler handler = GlobalStateMgr.getCurrentState().getSchemaChangeHandler();
        handler.process(stmt.getAlterClauseList(), db, table);
        List<AlterJobV2> jobs = handler.getUnfinishedAlterJobV2ByTableId(table.getId());
        Assertions.assertEquals(1, jobs.size());
        Assertions.assertEquals(OlapTableState.SCHEMA_CHANGE, table.getState());
        return (SchemaChangeJobV2) jobs.get(0);
    }

    private SchemaChangeJobV2 runAlterToWaitingTxn(String sql) throws Exception {
        SchemaChangeJobV2 job = startAlter(sql);
        job.runPendingJob();
        Assertions.assertEquals(AlterJobV2.JobState.WAITING_TXN, job.getJobState());
        return job;
    }

    private TransactionState newTxn() {
        long txnId = nextTxnId++;
        TransactionState txn = new TransactionState(db.getId(), Lists.newArrayList(table.getId()), txnId,
                "label_" + txnId, null, TransactionState.LoadJobSourceType.BACKEND_STREAMING,
                new TransactionState.TxnCoordinator(TransactionState.TxnSourceType.BE, "127.0.0.1"), -1, 60000);
        txns.put(txnId, txn);
        return txn;
    }

    private List<Long> allPartitionIds() {
        return table.getPartitions().stream().map(Partition::getId).collect(Collectors.toList());
    }

    private Set<Long> newestPartitionIds() {
        return table.getPartitions().stream().map(Partition::getId).sorted(Comparator.reverseOrder())
                .limit(CAP).collect(Collectors.toSet());
    }

    private OlapTableSink newSink(TupleDescriptor tuple) {
        return new OlapTableSink(table, tuple, allPartitionIds(), TWriteQuorumType.MAJORITY, false, false, true);
    }

    // plans a load into every partition of the table, as an automatic-partition Stream Load does
    private OlapTableSink planLoad(TransactionState txn) throws Exception {
        DescriptorTable descTable = new DescriptorTable();
        TupleDescriptor tuple = descTable.createTupleDescriptor();
        for (Column column : table.getBaseSchema()) {
            SlotDescriptor slot = descTable.addSlotDescriptor(tuple);
            slot.setColumn(column);
            slot.setIsMaterialized(true);
            slot.setIsNullable(column.isAllowNull());
        }
        OlapTableSink sink = newSink(tuple);
        sink.init(new TUniqueId(1, txn.getTransactionId()), txn.getTransactionId(), db.getId(), 60);
        sink.complete();
        return sink;
    }

    private TCreatePartitionResult createPartition(TransactionState txn, String day) throws Exception {
        List<List<String>> partitionValues = Lists.newArrayList();
        partitionValues.add(Lists.newArrayList(day));
        TCreatePartitionRequest request = new TCreatePartitionRequest();
        request.setDb_id(db.getId());
        request.setTable_id(table.getId());
        request.setTxn_id(txn.getTransactionId());
        request.setPartition_values(partitionValues);
        return new FrontendServiceImpl(ExecuteEnv.getInstance()).createPartition(request);
    }

    private long shadowIndexId() {
        List<MaterializedIndex> shadowIndexes = table.getPartition("p20260301").getDefaultPhysicalPartition()
                .getMaterializedIndices(MaterializedIndex.IndexExtState.SHADOW);
        Assertions.assertEquals(1, shadowIndexes.size());
        return shadowIndexes.get(0).getId();
    }

    private Set<Long> tabletIds(String partitionName, long... indexIds) {
        PhysicalPartition partition = table.getPartition(partitionName).getDefaultPhysicalPartition();
        Set<Long> tabletIds = Sets.newHashSet();
        for (long indexId : indexIds) {
            for (Tablet tablet : partition.getIndex(indexId).getTablets()) {
                tabletIds.add(tablet.getId());
            }
        }
        return tabletIds;
    }

    private static Set<Long> answeredIndexIds(TCreatePartitionResult result) {
        Assertions.assertEquals(1, result.getPartitions().size());
        return result.getPartitions().get(0).getIndexes().stream()
                .map(TOlapTableIndexTablets::getIndex_id).collect(Collectors.toSet());
    }

    private static Set<Long> answeredTabletIds(TCreatePartitionResult result) {
        return result.getTablets().stream().map(TTabletLocation::getTablet_id).collect(Collectors.toSet());
    }

    private static String errorMessage(TCreatePartitionResult result) {
        return String.valueOf(result.getStatus().getError_msgs());
    }

    private static void assertOk(TCreatePartitionResult result) {
        Assertions.assertEquals(TStatusCode.OK, result.getStatus().getStatus_code(), errorMessage(result));
    }
}
