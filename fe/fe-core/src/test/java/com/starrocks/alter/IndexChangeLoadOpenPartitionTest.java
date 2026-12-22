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
import com.starrocks.catalog.CatalogUtils;
import com.starrocks.catalog.Column;
import com.starrocks.catalog.Database;
import com.starrocks.catalog.MaterializedIndex;
import com.starrocks.catalog.OlapTable;
import com.starrocks.catalog.OlapTable.OlapTableState;
import com.starrocks.catalog.Partition;
import com.starrocks.catalog.PhysicalPartition;
import com.starrocks.catalog.Tablet;
import com.starrocks.clone.TabletScheduler;
import com.starrocks.common.Config;
import com.starrocks.common.FeConstants;
import com.starrocks.common.jmockit.Deencapsulation;
import com.starrocks.common.util.ThreadUtil;
import com.starrocks.persist.gson.GsonUtils;
import com.starrocks.planner.OlapTableSink;
import com.starrocks.qe.ConnectContext;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.server.LocalMetastore;
import com.starrocks.service.ExecuteEnv;
import com.starrocks.service.FrontendServiceImpl;
import com.starrocks.sql.ast.AddPartitionClause;
import com.starrocks.sql.ast.AlterTableStmt;
import com.starrocks.system.SystemInfoService;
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
import mockit.Invocation;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.reflect.Proxy;
import java.util.Comparator;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Loads into an automatic-partition table while an ALTER runs, with
 * enable_load_open_partition_limit_during_index_change on: once an ALTER that only adds or drops indexes
 * (ADD INDEX, DROP INDEX) has added its shadow indexes, the initial open keeps
 * max_load_initial_open_partition_number, and a partition a load reaches later gets the indexes the load was
 * planned with. Such an ALTER while its job is pending (which includes waiting for the table to be stable), any
 * other ALTER, or one read back from the edit log as on a new leader keeps the default behavior: loads open every
 * partition and an existing partition goes through the default table state check. A load keeps the behavior it
 * was planned with when the switch changes later.
 */
public class IndexChangeLoadOpenPartitionTest {
    private static final String DB_NAME = "index_change_load";
    private static final String TABLE_NAME = "t_open";
    private static final String ADD_INDEX = "ALTER TABLE t_open ADD INDEX idx_v2 (v2) USING BITMAP";
    private static final String DROP_INDEX = "ALTER TABLE t_open DROP INDEX idx_v3";
    private static final String MODIFY_COLUMN = "ALTER TABLE t_open MODIFY COLUMN v1 BIGINT";
    private static final String ADD_COLUMN_AND_INDEX = "ALTER TABLE t_open ADD COLUMN v4 INT, " +
            "ADD INDEX idx_v2 (v2) USING BITMAP";
    private static final String ADD_INDEX_AND_MODIFY_COLUMN = "ALTER TABLE t_open ADD INDEX idx_v2 (v2) USING BITMAP, " +
            "MODIFY COLUMN v1 BIGINT";
    // the column has an index, which the drop removes
    private static final String DROP_INDEXED_COLUMN = "ALTER TABLE t_open DROP COLUMN v3";
    private static final String ADD_ROLLUP = "ALTER TABLE t_open ADD ROLLUP r_open (dt, k1, v1)";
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
                "    v2 VARCHAR(32),\n" +
                "    v3 INT,\n" +
                "    INDEX idx_v3 (v3) USING BITMAP\n" +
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
        for (AlterHandler handler : Lists.newArrayList(GlobalStateMgr.getCurrentState().getSchemaChangeHandler(),
                GlobalStateMgr.getCurrentState().getRollupHandler())) {
            for (AlterJobV2 job : handler.getUnfinishedAlterJobV2ByTableId(table.getId())) {
                job.cancel("test end");
            }
            handler.clearJobs();
        }
        table.setState(OlapTableState.NORMAL);
        starRocksAssert.dropTable(TABLE_NAME);
    }

    @Test
    public void testInitialOpenKeepsLimitDuringAddIndex() throws Exception {
        Assertions.assertTrue(allPartitionIds().size() > CAP);
        Assertions.assertEquals(newestPartitionIds(), openPartitionIds(newTxn()));

        // the job is pending, so its shadow index is not in the table yet
        SchemaChangeJobV2 job = startAlter(ADD_INDEX);
        assertFullOpenWithRecord();

        job.runPendingJob();
        Assertions.assertEquals(AlterJobV2.JobState.WAITING_TXN, job.getJobState());
        Assertions.assertEquals(newestPartitionIds(), openPartitionIds(newTxn()));

        job.runWaitingTxnJob();
        Assertions.assertEquals(AlterJobV2.JobState.RUNNING, job.getJobState());
        Assertions.assertEquals(newestPartitionIds(), openPartitionIds(newTxn()));

        Config.enable_load_open_partition_limit_during_index_change = false;
        Assertions.assertEquals(Sets.newHashSet(allPartitionIds()), openPartitionIds(newTxn()));
    }

    @Test
    public void testInitialOpenWhileTableWaitsToBeStableOpensAllPartitions() throws Exception {
        AtomicBoolean unstable = mockUnstableTable();
        SchemaChangeJobV2 job = startAlter(ADD_INDEX);

        // a tablet is unhealthy: the job stays pending while the tablet scheduler repairs the table
        job.runPendingJob();
        Assertions.assertEquals(AlterJobV2.JobState.PENDING, job.getJobState());
        Assertions.assertEquals(OlapTableState.WAITING_STABLE, table.getState());
        assertFullOpenWithRecord();

        unstable.set(false);
        job.runPendingJob();
        Assertions.assertEquals(AlterJobV2.JobState.WAITING_TXN, job.getJobState());
        Assertions.assertEquals(newestPartitionIds(), openPartitionIds(newTxn()));
    }

    @Test
    public void testInitialOpenUnchangedDuringModifyColumn() throws Exception {
        SchemaChangeJobV2 job = startAlter(MODIFY_COLUMN);
        assertFullOpenWithRecord();

        job.runPendingJob();
        Assertions.assertEquals(AlterJobV2.JobState.WAITING_TXN, job.getJobState());
        assertFullOpenWithRecord();
    }

    @Test
    public void testInitialOpenUnchangedWithoutIndexChangeJob() throws Exception {
        table.setState(OlapTableState.SCHEMA_CHANGE);
        assertFullOpenWithRecord();

        table.setState(OlapTableState.ROLLUP);
        assertFullOpenWithRecord();
    }

    @ParameterizedTest
    @MethodSource("indexOnlyChangeCases")
    public void testIndexOnlyChangeFollowsClauses(String alterSql, boolean indexOnly) throws Exception {
        // off, so that DROP COLUMN builds a job as the other ALTERs do
        table.setUseFastSchemaEvolution(false);
        Assertions.assertEquals(indexOnly, startAlter(alterSql).isIndexOnlyChange());
    }

    private static Stream<Arguments> indexOnlyChangeCases() {
        return Stream.of(
                Arguments.of(ADD_INDEX, true),
                Arguments.of(DROP_INDEX, true),
                Arguments.of("ALTER TABLE t_open ADD INDEX idx_v2 (v2) USING BITMAP, DROP INDEX idx_v3", true),
                Arguments.of(ADD_COLUMN_AND_INDEX, false),
                Arguments.of("ALTER TABLE t_open ORDER BY (dt, k1, v2, v1, v3), ADD INDEX idx_v2 (v2) USING BITMAP", false),
                Arguments.of(DROP_INDEXED_COLUMN, false),
                Arguments.of(ADD_INDEX_AND_MODIFY_COLUMN, false),
                Arguments.of(MODIFY_COLUMN, false));
    }

    @Test
    public void testAddColumnWithAddIndexTakesDefaultPath() throws Exception {
        assertDefaultPathDuring(ADD_COLUMN_AND_INDEX);
    }

    @Test
    public void testDropIndexedColumnTakesDefaultPath() throws Exception {
        // off by hand: with fast schema evolution the column is dropped at once, without a job
        table.setUseFastSchemaEvolution(false);
        assertDefaultPathDuring(DROP_INDEXED_COLUMN);
    }

    @Test
    public void testAddIndexWithModifyColumnTakesDefaultPath() throws Exception {
        assertDefaultPathDuring(ADD_INDEX_AND_MODIFY_COLUMN);
    }

    @Test
    public void testExistingPartitionDuringDropIndexGetsPlannedIndexes() throws Exception {
        runAlterToWaitingTxn(DROP_INDEX);
        TransactionState txn = newTxn();
        Assertions.assertEquals(newestPartitionIds(), openPartitionIds(txn));

        TCreatePartitionResult result = createPartition(txn, "2026-03-01");
        assertOk(result);
        Assertions.assertEquals(Sets.newHashSet(table.getBaseIndexId(), shadowIndexId()), answeredIndexIds(result));
    }

    @Test
    public void testAddIndexAfterLeaderChangeTakesDefaultPath() throws Exception {
        SchemaChangeJobV2 job = runAlterToWaitingTxn(ADD_INDEX);
        Assertions.assertEquals(newestPartitionIds(), openPartitionIds(newTxn()));

        // a new leader holds the job as read back from the edit log
        SchemaChangeHandler handler = GlobalStateMgr.getCurrentState().getSchemaChangeHandler();
        handler.addAlterJobV2(GsonUtils.GSON.fromJson(GsonUtils.GSON.toJson(job, AlterJobV2.class), AlterJobV2.class));
        try {
            assertFullOpenWithRecord();
        } finally {
            handler.addAlterJobV2(job);
        }
    }

    @Test
    public void testIndexOnlyCheckDoesNotReadJobIndexSchemas() throws Exception {
        SchemaChangeJobV2 job = runAlterToWaitingTxn(ADD_INDEX);
        // Transaction Stream Load and merge commit plan without the table lock, so the job may clear this map
        // (pruneMeta) while such a load is planned. Every call on the map below fails, as a read during the clear
        // can, so neither the limit nor the late open may depend on it.
        Map<Long, List<Column>> indexSchemaMap = Deencapsulation.getField(job, "indexSchemaMap");
        Object failingMap = Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Map.class},
                (proxy, method, args) -> {
                    throw new ConcurrentModificationException();
                });
        Deencapsulation.setField(job, "indexSchemaMap", failingMap);
        try {
            TransactionState txn = newTxn();
            Assertions.assertEquals(newestPartitionIds(), openPartitionIds(txn));
            assertOk(createPartition(txn, "2026-03-01"));
        } finally {
            // tearDown cancels the job, which clears the map and logs the job
            Deencapsulation.setField(job, "indexSchemaMap", indexSchemaMap);
        }
    }

    @Test
    public void testLoadPlannedBeforeTxnIsRegisteredOpensAllPartitions() throws Exception {
        runAlterToWaitingTxn(ADD_INDEX);
        // the first statement of an explicit transaction is planned before its txn is registered with the database
        long txnId = nextTxnId++;
        OlapTableSink sink = planLoad(txnId);
        Assertions.assertEquals(Sets.newHashSet(allPartitionIds()), Sets.newHashSet(sink.getOpenPartitions()));

        TransactionState txn = newTxn(txnId);
        Assertions.assertNull(txn.getIncrementalOpenIndexIds(table.getId()));
        assertSchemaChangeInProgress(createPartition(txn, "2026-03-01"));
    }

    @Test
    public void testSwitchOffAfterPlanningKeepsPlannedIndexes() throws Exception {
        runAlterToWaitingTxn(ADD_INDEX);
        TransactionState txn = newTxn();
        Assertions.assertEquals(newestPartitionIds(), openPartitionIds(txn));

        // a change of the switch applies to loads planned after it
        Config.enable_load_open_partition_limit_during_index_change = false;
        TCreatePartitionResult result = createPartition(txn, "2026-03-01");
        assertOk(result);
        Assertions.assertEquals(Sets.newHashSet(table.getBaseIndexId(), shadowIndexId()), answeredIndexIds(result));
    }

    @Test
    public void testSwitchOnAfterPlanningTakesDefaultPath() throws Exception {
        Config.enable_load_open_partition_limit_during_index_change = false;
        TransactionState txn = newTxn();
        Assertions.assertEquals(newestPartitionIds(), openPartitionIds(txn));
        Assertions.assertNull(txn.getIncrementalOpenIndexIds(table.getId()));
        runAlterToWaitingTxn(ADD_INDEX);

        Config.enable_load_open_partition_limit_during_index_change = true;
        assertSchemaChangeInProgress(createPartition(txn, "2026-03-01"));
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

        assertSchemaChangeInProgress(createPartition(txn, "2026-03-01"));
    }

    @Test
    public void testExistingPartitionDuringPendingAddIndexTakesDefaultPath() throws Exception {
        AtomicBoolean unstable = mockUnstableTable();
        AtomicInteger addPartitionsCalls = countAddPartitions();
        TransactionState plannedBeforePending = newTxn();
        planLoad(plannedBeforePending);
        TransactionState plannedBeforeWaitingStable = newTxn();
        planLoad(plannedBeforeWaitingStable);
        TransactionState plannedBeforeWaitingTxn = newTxn();
        planLoad(plannedBeforeWaitingTxn);
        TransactionState plannedBeforeRunning = newTxn();
        planLoad(plannedBeforeRunning);

        // the job is pending and has not checked the table yet
        SchemaChangeJobV2 job = startAlter(ADD_INDEX);
        assertSchemaChangeInProgress(createPartition(plannedBeforePending, "2026-03-01"));
        Assertions.assertEquals(1, addPartitionsCalls.get());

        // a tablet is unhealthy: the job stays pending while the tablet scheduler repairs the table
        job.runPendingJob();
        Assertions.assertEquals(AlterJobV2.JobState.PENDING, job.getJobState());
        Assertions.assertEquals(OlapTableState.WAITING_STABLE, table.getState());
        assertTableWaitsToBeStable(createPartition(plannedBeforeWaitingStable, "2026-03-01"));
        Assertions.assertEquals(2, addPartitionsCalls.get());

        // the shadow index exists: the load gets the base index it was planned with
        unstable.set(false);
        job.runPendingJob();
        Assertions.assertEquals(AlterJobV2.JobState.WAITING_TXN, job.getJobState());
        TCreatePartitionResult result = createPartition(plannedBeforeWaitingTxn, "2026-03-01");
        assertOk(result);
        Assertions.assertEquals(Sets.newHashSet(table.getBaseIndexId()), answeredIndexIds(result));
        Assertions.assertEquals(2, addPartitionsCalls.get());

        // the job builds the shadow index: the same holds
        job.runWaitingTxnJob();
        Assertions.assertEquals(AlterJobV2.JobState.RUNNING, job.getJobState());
        result = createPartition(plannedBeforeRunning, "2026-03-01");
        assertOk(result);
        Assertions.assertEquals(Sets.newHashSet(table.getBaseIndexId()), answeredIndexIds(result));
        Assertions.assertEquals(2, addPartitionsCalls.get());
    }

    @Test
    public void testExistingPartitionDuringModifyColumnTakesDefaultPath() throws Exception {
        TransactionState plannedBeforePending = newTxn();
        planLoad(plannedBeforePending);
        TransactionState plannedBeforeWaiting = newTxn();
        planLoad(plannedBeforeWaiting);

        // the job is pending, so its shadow index is not in the table yet
        SchemaChangeJobV2 job = startAlter(MODIFY_COLUMN);
        assertSchemaChangeInProgress(createPartition(plannedBeforePending, "2026-03-01"));

        // the job waits for txns, with its shadow index in the table
        job.runPendingJob();
        Assertions.assertEquals(AlterJobV2.JobState.WAITING_TXN, job.getJobState());
        assertSchemaChangeInProgress(createPartition(plannedBeforeWaiting, "2026-03-01"));
    }

    @Test
    public void testExistingPartitionDuringRollupTakesDefaultPath() throws Exception {
        TransactionState plannedBefore = newTxn();
        planLoad(plannedBefore);
        startRollup();

        TCreatePartitionResult result = createPartition(plannedBefore, "2026-03-01");
        Assertions.assertEquals(TStatusCode.RUNTIME_ERROR, result.getStatus().getStatus_code());
        Assertions.assertTrue(errorMessage(result).contains("A materialized view or rollup index is being created"),
                errorMessage(result));
    }

    @Test
    public void testExistingPartitionDuringOptimizeRunsAddPartitions() throws Exception {
        TransactionState plannedBefore = newTxn();
        planLoad(plannedBefore);
        // set by hand: the table state check in addPartitions lets OPTIMIZE through
        table.setState(OlapTableState.OPTIMIZE);
        AtomicInteger addPartitionsCalls = countAddPartitions();

        TCreatePartitionResult result = createPartition(plannedBefore, "2026-03-01");
        assertOk(result);
        Assertions.assertEquals(1, addPartitionsCalls.get());
        Assertions.assertEquals(Sets.newHashSet(table.getBaseIndexId()), answeredIndexIds(result));
    }

    @Test
    public void testExistingPartitionInNormalSkipsAddPartitions() throws Exception {
        TransactionState recorded = newTxn();
        planLoad(recorded);
        AtomicInteger addPartitionsCalls = countAddPartitions();

        assertOk(createPartition(recorded, "2026-03-01"));
        Assertions.assertEquals(0, addPartitionsCalls.get());

        // without a record the default path adds the existing partition again
        assertOk(createPartition(newTxn(), "2026-03-01"));
        Assertions.assertEquals(1, addPartitionsCalls.get());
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
        assertPlannedIndexGone(result);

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

        finishAlter(job);
        Assertions.assertNotEquals(originBaseIndexId, table.getBaseIndexId());

        // the shadow index replaced the base index the load was planned with
        assertPlannedIndexGone(createPartition(plannedDuring, "2026-03-01"));

        TransactionState plannedAfter = newTxn();
        planLoad(plannedAfter);
        TCreatePartitionResult after = createPartition(plannedAfter, "2026-03-01");
        assertOk(after);
        Assertions.assertEquals(Sets.newHashSet(table.getBaseIndexId()), answeredIndexIds(after));
    }

    @Test
    public void testCachedPartitionAfterFinishFails() throws Exception {
        SchemaChangeJobV2 job = runAlterToWaitingTxn(ADD_INDEX);
        TransactionState plannedDuring = newTxn();
        planLoad(plannedDuring);

        // two senders of the load reach the partition while the ALTER runs; the second gets the cached answer
        TCreatePartitionResult first = createPartition(plannedDuring, "2026-03-01");
        assertOk(first);
        Assertions.assertEquals(Sets.newHashSet(table.getBaseIndexId(), shadowIndexId()), answeredIndexIds(first));
        TCreatePartitionResult second = createPartition(plannedDuring, "2026-03-01");
        assertOk(second);
        Assertions.assertSame(first.getPartitions().get(0), second.getPartitions().get(0));
        Assertions.assertEquals(answeredTabletIds(first), answeredTabletIds(second));

        // a third sender after the ALTER finished: the cached answer names the base index the ALTER replaced
        finishAlter(job);
        assertAnswered(plannedDuring, "p20260301");
        assertPlannedIndexGone(createPartition(plannedDuring, "2026-03-01"));
    }

    @Test
    public void testCachedPartitionAfterCancelFails() throws Exception {
        TransactionState other = newTxn();
        planLoad(other);
        SchemaChangeJobV2 job = runAlterToWaitingTxn(ADD_INDEX);
        TransactionState plannedDuring = newTxn();
        planLoad(plannedDuring);
        assertOk(createPartition(plannedDuring, "2026-03-01"));

        // another load adds a day, which cancels the ALTER: the cached answer names the dropped shadow index
        assertOk(createPartition(other, "2026-03-10"));
        Assertions.assertEquals(AlterJobV2.JobState.CANCELLED, job.getJobState());
        assertAnswered(plannedDuring, "p20260301");
        assertPlannedIndexGone(createPartition(plannedDuring, "2026-03-01"));
    }

    @Test
    public void testCachedPartitionDroppedAfterCheckKeepsAnswer() throws Exception {
        TransactionState txn = newTxn();
        planLoad(txn);
        TCreatePartitionResult first = createPartition(txn, "2026-03-01");
        assertOk(first);

        // the partition is dropped, for example by the TTL cleaner, after createPartition found that it exists
        // and decided to skip addPartitions
        starRocksAssert.alterTable("ALTER TABLE " + TABLE_NAME + " DROP PARTITION p20260301 FORCE");
        new MockUp<CatalogUtils>() {
            @Mock
            public boolean checkIfNewPartitionExists(OlapTable olapTable, Set<String> creatingPartitionNames) {
                return false;
            }
        };
        TCreatePartitionResult second = createPartition(txn, "2026-03-01");
        assertOk(second);
        Assertions.assertNull(table.getPartition("p20260301"));
        Assertions.assertSame(first.getPartitions().get(0), second.getPartitions().get(0));
        Assertions.assertEquals(answeredTabletIds(first), answeredTabletIds(second));
    }

    @Test
    public void testPartitionDroppedBeforeSkipDecisionIsAddedAgain() throws Exception {
        TransactionState txn = newTxn();
        planLoad(txn);

        // the partition is dropped, for example by the TTL cleaner, after createPartition's first existence check
        // found it and before the table lock that decides whether to skip addPartitions
        starRocksAssert.alterTable("ALTER TABLE " + TABLE_NAME + " DROP PARTITION p20260301 FORCE");
        AtomicInteger existenceChecks = new AtomicInteger();
        new MockUp<CatalogUtils>() {
            @Mock
            public boolean checkIfNewPartitionExists(Invocation invocation, OlapTable olapTable,
                                                     Set<String> creatingPartitionNames) {
                if (existenceChecks.getAndIncrement() == 0) {
                    // the first check ran before the drop
                    return false;
                }
                return invocation.proceed();
            }
        };
        AtomicInteger addPartitionsCalls = countAddPartitions();
        TCreatePartitionResult result = createPartition(txn, "2026-03-01");
        assertOk(result);
        Assertions.assertEquals(1, addPartitionsCalls.get());
        Assertions.assertNotNull(table.getPartition("p20260301"));
        Assertions.assertEquals(tabletIds("p20260301", table.getBaseIndexId()), answeredTabletIds(result));
    }

    @Test
    public void testColocatedSenderLoadDuringAddIndexOpensAllPartitions() throws Exception {
        mockColocateMVEligible();
        // before runPendingJob adds the shadow indexes, the table can still use the colocated sender
        startAlter(ADD_INDEX);
        TransactionState txn = newTxn();
        OlapTableSink sink = planLoad(txn);
        Assertions.assertTrue(usesColocatedSender(sink));
        Assertions.assertNull(txn.getIncrementalOpenIndexIds(table.getId()));
        Assertions.assertEquals(Sets.newHashSet(allPartitionIds()), Sets.newHashSet(sink.getOpenPartitions()));
    }

    @Test
    public void testColocatedSenderLoadPlannedBeforeAddIndexGoesThroughStateCheck() throws Exception {
        AtomicBoolean eligible = mockColocateMVEligible();
        TransactionState txn = newTxn();
        Assertions.assertTrue(usesColocatedSender(planLoad(txn)));

        runAlterToWaitingTxn(ADD_INDEX);
        // the shadow base index ends the eligibility, but the BE keeps the sender the load was planned with
        eligible.set(false);
        assertSchemaChangeInProgress(createPartition(txn, "2026-03-01"));
    }

    @Test
    public void testColocatedSenderLoadInNormalRunsAddPartitions() throws Exception {
        mockColocateMVEligible();
        TransactionState txn = newTxn();
        Assertions.assertTrue(usesColocatedSender(planLoad(txn)));
        AtomicInteger addPartitionsCalls = countAddPartitions();
        assertOk(createPartition(txn, "2026-03-01"));
        Assertions.assertEquals(1, addPartitionsCalls.get());
    }

    @Test
    public void testColocateMVIndexOffKeepsLimitDuringAddIndex() throws Exception {
        mockColocateMVEligible();
        boolean savedColocateMVIndex = Config.enable_colocate_mv_index;
        Config.enable_colocate_mv_index = false;
        try {
            // the job is pending, so its shadow index is not in the table yet
            SchemaChangeJobV2 job = startAlter(ADD_INDEX);
            assertFullOpenWithRecord();

            job.runPendingJob();
            Assertions.assertEquals(AlterJobV2.JobState.WAITING_TXN, job.getJobState());
            TransactionState txn = newTxn();
            OlapTableSink sink = planLoad(txn);
            Assertions.assertFalse(usesColocatedSender(sink));
            Assertions.assertNotNull(txn.getIncrementalOpenIndexIds(table.getId()));
            Assertions.assertEquals(newestPartitionIds(), Sets.newHashSet(sink.getOpenPartitions()));
        } finally {
            Config.enable_colocate_mv_index = savedColocateMVIndex;
        }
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
    public void testExistingPartitionWithoutRecordTakesDefaultPath() throws Exception {
        // a txn without recorded indexes, for example one whose load was planned with the switch off, takes the default path
        TCreatePartitionResult normal = createPartition(newTxn(), "2026-03-01");
        assertOk(normal);
        Assertions.assertEquals(Sets.newHashSet(table.getBaseIndexId()), answeredIndexIds(normal));

        runAlterToWaitingTxn(ADD_INDEX);
        assertSchemaChangeInProgress(createPartition(newTxn(), "2026-03-01"));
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

    private void startRollup() throws Exception {
        AlterTableStmt stmt = (AlterTableStmt) UtFrameUtils.parseStmtWithNewParser(ADD_ROLLUP, connectContext);
        MaterializedViewHandler handler = GlobalStateMgr.getCurrentState().getRollupHandler();
        handler.process(stmt.getAlterClauseList(), db, table);
        Assertions.assertEquals(1, handler.getUnfinishedAlterJobV2ByTableId(table.getId()).size());
        Assertions.assertEquals(OlapTableState.ROLLUP, table.getState());
    }

    // the backends of the test cluster run the alter tasks in the background
    private void finishAlter(SchemaChangeJobV2 job) throws Exception {
        job.runWaitingTxnJob();
        Assertions.assertEquals(AlterJobV2.JobState.RUNNING, job.getJobState());
        for (int i = 0; i < 5 && job.getJobState() != AlterJobV2.JobState.FINISHED; i++) {
            ThreadUtil.sleepAtLeastIgnoreInterrupts(2000L);
            job.runRunningJob();
        }
        Assertions.assertEquals(AlterJobV2.JobState.FINISHED, job.getJobState());
        Assertions.assertEquals(OlapTableState.NORMAL, table.getState());
    }

    private TransactionState newTxn() {
        return newTxn(nextTxnId++);
    }

    private TransactionState newTxn(long txnId) {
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
        return planLoad(txn.getTransactionId());
    }

    private OlapTableSink planLoad(long txnId) throws Exception {
        DescriptorTable descTable = new DescriptorTable();
        TupleDescriptor tuple = descTable.createTupleDescriptor();
        for (Column column : table.getBaseSchema()) {
            SlotDescriptor slot = descTable.addSlotDescriptor(tuple);
            slot.setColumn(column);
            slot.setIsMaterialized(true);
            slot.setIsNullable(column.isAllowNull());
        }
        OlapTableSink sink = newSink(tuple);
        sink.init(new TUniqueId(1, txnId), txnId, db.getId(), 60);
        sink.complete();
        return sink;
    }

    // plans a load in the txn and returns the partitions of its initial open
    private Set<Long> openPartitionIds(TransactionState txn) throws Exception {
        return Sets.newHashSet(planLoad(txn).getOpenPartitions());
    }

    // plans a load that records its indexes, so that the job or the table state is what keeps the full open
    private void assertFullOpenWithRecord() throws Exception {
        TransactionState txn = newTxn();
        Set<Long> openPartitionIds = openPartitionIds(txn);
        Assertions.assertNotNull(txn.getIncrementalOpenIndexIds(table.getId()));
        Assertions.assertEquals(Sets.newHashSet(allPartitionIds()), openPartitionIds);
    }

    // the ALTER changes more than indexes: a load planned during it opens every partition, and a load planned
    // before it goes through the table state check when it reaches an existing partition
    private void assertDefaultPathDuring(String alterSql) throws Exception {
        TransactionState plannedBefore = newTxn();
        planLoad(plannedBefore);
        runAlterToWaitingTxn(alterSql);
        assertFullOpenWithRecord();
        assertSchemaChangeInProgress(createPartition(plannedBefore, "2026-03-01"));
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

    // makes the table able to use the colocated MV sender while the returned flag is true, as
    // LoadPrimarySelectionTest does; the real check also needs a stable colocate group and colocate_mv views
    private static AtomicBoolean mockColocateMVEligible() {
        AtomicBoolean eligible = new AtomicBoolean(true);
        new MockUp<OlapTable>() {
            @Mock
            public boolean isEnableColocateMVIndex() {
                return eligible.get();
            }
        };
        return eligible;
    }

    // makes the stability check of an ALTER find an unhealthy tablet while the returned flag is true
    private AtomicBoolean mockUnstableTable() {
        AtomicBoolean unstable = new AtomicBoolean(true);
        long tabletId = table.getPartition("p20260301").getDefaultPhysicalPartition().getBaseIndex()
                .getTablets().get(0).getId();
        new MockUp<OlapTable>() {
            @Mock
            public long checkAndGetUnhealthyTablet(Invocation invocation, SystemInfoService infoService,
                                                   TabletScheduler tabletScheduler) {
                if (unstable.get()) {
                    return tabletId;
                }
                return invocation.proceed();
            }
        };
        return unstable;
    }

    private static boolean usesColocatedSender(OlapTableSink sink) {
        return sink.toThrift().getOlap_table_sink().isEnable_colocate_mv_index();
    }

    // counts the addPartitions calls of createPartition, which still run
    private static AtomicInteger countAddPartitions() {
        AtomicInteger calls = new AtomicInteger();
        new MockUp<LocalMetastore>() {
            @Mock
            public void addPartitions(Invocation invocation, ConnectContext ctx, Database db, String tableName,
                                      AddPartitionClause addPartitionClause) {
                calls.incrementAndGet();
                invocation.proceed();
            }
        };
        return calls;
    }

    // createPartition answers the partition from the answer cached in the txn
    private void assertAnswered(TransactionState txn, String partitionName) {
        Assertions.assertTrue(txn.getPartitionNameToTPartition(table.getId()).containsKey(partitionName));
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

    // an index the load was planned with is gone, after the ALTER finished or was cancelled
    private static void assertPlannedIndexGone(TCreatePartitionResult result) {
        Assertions.assertEquals(TStatusCode.RUNTIME_ERROR, result.getStatus().getStatus_code());
        Assertions.assertTrue(errorMessage(result).contains("no longer exists"), errorMessage(result));
    }

    // the table state check in addPartitions rejects the request, as without the switch
    private static void assertSchemaChangeInProgress(TCreatePartitionResult result) {
        Assertions.assertEquals(TStatusCode.RUNTIME_ERROR, result.getStatus().getStatus_code());
        Assertions.assertTrue(errorMessage(result).contains("A schema change operation is in progress"),
                errorMessage(result));
    }

    // the table state check in addPartitions rejects the request while the table waits to be stable, as without
    // the switch
    private static void assertTableWaitsToBeStable(TCreatePartitionResult result) {
        Assertions.assertEquals(TStatusCode.RUNTIME_ERROR, result.getStatus().getStatus_code());
        Assertions.assertTrue(errorMessage(result).contains("is being altered or having a materialized view built on it"),
                errorMessage(result));
    }
}
