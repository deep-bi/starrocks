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

// This file is based on code available under the Apache license here:
//   https://github.com/apache/incubator-doris/blob/master/fe/fe-core/src/test/java/org/apache/doris/backup/RestoreJobTest.java

// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

package com.starrocks.backup;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Multimap;
import com.starrocks.backup.BackupJobInfo.BackupIndexInfo;
import com.starrocks.backup.BackupJobInfo.BackupPartitionInfo;
import com.starrocks.backup.BackupJobInfo.BackupPhysicalPartitionInfo;
import com.starrocks.backup.BackupJobInfo.BackupTableInfo;
import com.starrocks.backup.BackupJobInfo.BackupTabletInfo;
import com.starrocks.backup.RestoreFileMapping.IdChain;
import com.starrocks.backup.RestoreJob.RestoreJobState;
import com.starrocks.backup.mv.MvRestoreContext;
import com.starrocks.catalog.Catalog;
import com.starrocks.catalog.Database;
import com.starrocks.catalog.FakeEditLog;
import com.starrocks.catalog.Function;
import com.starrocks.catalog.FunctionName;
import com.starrocks.catalog.LocalTablet;
import com.starrocks.catalog.MaterializedIndex;
import com.starrocks.catalog.MaterializedIndex.IndexExtState;
import com.starrocks.catalog.MaterializedView;
import com.starrocks.catalog.MvId;
import com.starrocks.catalog.OlapTable;
import com.starrocks.catalog.OlapTable.OlapTableState;
import com.starrocks.catalog.Partition;
import com.starrocks.catalog.PhysicalPartition;
import com.starrocks.catalog.Replica;
import com.starrocks.catalog.Table;
import com.starrocks.catalog.Tablet;
import com.starrocks.catalog.View;
import com.starrocks.common.Config;
import com.starrocks.common.StarRocksException;
import com.starrocks.common.jmockit.Deencapsulation;
import com.starrocks.common.util.concurrent.MarkedCountDownLatch;
import com.starrocks.common.util.concurrent.lock.Locker;
import com.starrocks.metric.MetricRepo;
import com.starrocks.persist.EditLog;
import com.starrocks.persist.WALApplier;
import com.starrocks.persist.gson.GsonUtils;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.server.LocalMetastore;
import com.starrocks.server.NodeMgr;
import com.starrocks.sql.ast.KeysType;
import com.starrocks.sql.ast.QueryStatement;
import com.starrocks.system.Backend;
import com.starrocks.system.SystemInfoService;
import com.starrocks.task.AgentBatchTask;
import com.starrocks.task.AgentTask;
import com.starrocks.task.AgentTaskExecutor;
import com.starrocks.task.AgentTaskQueue;
import com.starrocks.task.DirMoveTask;
import com.starrocks.task.DropReplicaTask;
import com.starrocks.task.SnapshotTask;
import com.starrocks.thrift.TBackend;
import com.starrocks.thrift.TFinishTaskRequest;
import com.starrocks.thrift.TStatus;
import com.starrocks.thrift.TStatusCode;
import com.starrocks.thrift.TTaskType;
import com.starrocks.type.IntegerType;
import com.starrocks.type.Type;
import mockit.Delegate;
import mockit.Expectations;
import mockit.Injectable;
import mockit.Invocation;
import mockit.Mock;
import mockit.MockUp;
import mockit.Mocked;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.zip.Adler32;

public class RestoreJobTest {

    private Database db;
    private BackupJobInfo jobInfo;
    private RestoreJob job;
    private String label = "test_label";

    private AtomicLong id = new AtomicLong(50000);

    private OlapTable expectedRestoreTbl;

    private long repoId = 20000;

    private GlobalStateMgr globalStateMgr;

    private MockBackupHandler backupHandler;

    private MockRepositoryMgr repoMgr;

    @Mocked
    private EditLog editLog;

    // Thread is not mockable in Jmockit, use subclass instead
    private final class MockBackupHandler extends BackupHandler {
        public MockBackupHandler(GlobalStateMgr globalStateMgr) {
            super(globalStateMgr);
        }

        @Override
        public RepositoryMgr getRepoMgr() {
            return repoMgr;
        }
    }

    // Thread is not mockable in Jmockit, use subclass instead
    private final class MockRepositoryMgr extends RepositoryMgr {
        public MockRepositoryMgr() {
            super();
        }

        @Override
        public Repository getRepo(long repoId) {
            return repo;
        }
    }

    @Injectable
    private Repository repo = new Repository(repoId, "repo", false, "bos://my_repo",
            new BlobStorage("broker", Maps.newHashMap()));

    private BackupMeta backupMeta;

    private boolean oldEnableMetricCalculator;

    @BeforeEach
    public void setUp() throws Exception {
        oldEnableMetricCalculator = Config.enable_metric_calculator;
        Config.enable_metric_calculator = false;
        globalStateMgr = Deencapsulation.newInstance(GlobalStateMgr.class);
        new FakeEditLog();

        db = CatalogMocker.mockDb();
        backupHandler = new MockBackupHandler(globalStateMgr);
        repoMgr = new MockRepositoryMgr();
        Deencapsulation.setField(globalStateMgr, "backupHandler", backupHandler);
        MetricRepo.init();

        new Expectations(globalStateMgr) {
            {
                globalStateMgr.getEditLog();
                minTimes = 0;
                result = editLog;

                globalStateMgr.isSafeMode();
                minTimes = 0;

                globalStateMgr.isReady();
                minTimes = 0;
            }
        };

        new Expectations() {
            {
                GlobalStateMgr.getCurrentState();
                minTimes = 0;
                result = globalStateMgr;

                GlobalStateMgr.getServingState();
                minTimes = 0;
                result = globalStateMgr;
            }
        };

        AgentTaskQueue.clearAllTasks();
    }

    @AfterEach
    public void tearDown() {
        Config.enable_metric_calculator = oldEnableMetricCalculator;
    }

    @Test
    public void testResetPartitionForRestore() {
        expectedRestoreTbl = (OlapTable) db.getTable(CatalogMocker.TEST_TBL4_ID);

        OlapTable localTbl = new OlapTable(expectedRestoreTbl.getId(), expectedRestoreTbl.getName(),
                expectedRestoreTbl.getBaseSchema(), KeysType.DUP_KEYS, expectedRestoreTbl.getPartitionInfo(),
                expectedRestoreTbl.getDefaultDistributionInfo());

        job = new RestoreJob(label, "2018-01-01 01:01:01", db.getId(), db.getFullName(),
                jobInfo, false, 3, 100000,
                globalStateMgr, repo.getId(), backupMeta, new MvRestoreContext());

        new MockUp<OlapTable>() {
            @Mock
            public Status createTabletsForRestore(int tabletNum, MaterializedIndex index, GlobalStateMgr globalStateMgr,
                                                  int replicationNum, long version, int schemaHash,
                                                  long partitionId, Database db) {
                return Status.OK;
            }
        };

        Partition part = expectedRestoreTbl.getPartition(CatalogMocker.TEST_PARTITION1_NAME);
        long oldPartId = part.getId();
        long oldDefaultPartId = part.getDefaultPhysicalPartition().getId();
        List<Long> oldPhysicalPartitionIds = part.getSubPartitions().stream().map(p -> p.getId())
                .collect(Collectors.toList());
        job.resetPartitionForRestore(localTbl, expectedRestoreTbl, CatalogMocker.TEST_PARTITION1_NAME, 3);
        long newPartId = part.getId();
        long newDefaultPartId = part.getDefaultPhysicalPartition().getId();
        Assertions.assertTrue(newPartId != oldPartId);
        Assertions.assertTrue(oldDefaultPartId != newDefaultPartId);

        for (PhysicalPartition physicalPartition : part.getSubPartitions()) {
            Assertions.assertTrue(physicalPartition.getParentId() == newPartId);
            Assertions.assertTrue(
                    !oldPhysicalPartitionIds.stream().anyMatch(id -> id.longValue() == physicalPartition.getId()));
        }
    }

    @Test
    public void testModifyInvertedIndex() {
        expectedRestoreTbl = (OlapTable) db.getTable(CatalogMocker.TEST_TBL4_ID);

        job = new RestoreJob(label, "2018-01-01 01:01:01", db.getId(), db.getFullName(),
                new BackupJobInfo(), false, 3, 100000,
                globalStateMgr, repo.getId(), backupMeta, new MvRestoreContext());
        job.addRestoredTable(expectedRestoreTbl);

        new MockUp<LocalMetastore>() {
            @Mock
            public Database getDb(long dbId) {
                return db;
            }
        };
        job.setState(RestoreJob.RestoreJobState.DOWNLOAD);
        job.replayRun();
        job.cancelInternal(true);
    }

    @Test
    public void testRunBackupMultiSubPartitionTable() {
        SystemInfoService systemInfoService = new SystemInfoService();
        new Expectations(globalStateMgr) {
            {
                globalStateMgr.getLocalMetastore().getDb(anyLong);
                minTimes = 0;
                result = db;

                globalStateMgr.getNodeMgr().getClusterInfo();
                minTimes = 0;
                result = systemInfoService;
            }
        };

        List<Long> beIds = Lists.newArrayList();
        beIds.add(CatalogMocker.BACKEND1_ID);
        beIds.add(CatalogMocker.BACKEND2_ID);
        beIds.add(CatalogMocker.BACKEND3_ID);
        new Expectations(systemInfoService) {
            {
                systemInfoService.getNodeSelector().seqChooseBackendIds(anyInt, anyBoolean, anyBoolean, null);
                minTimes = 0;
                result = beIds;

                systemInfoService.getBackend(anyLong);
                minTimes = 0;
                result = null;

                systemInfoService.getComputeNode(anyLong);
                minTimes = 0;
                result = null;

                systemInfoService.checkExceedDiskCapacityLimit((Multimap<Long, Long>) any, anyBoolean);
                minTimes = 0;
                result = com.starrocks.common.Status.OK;
            }
        };

        new Expectations(repo) {
            {
                repo.upload(anyString, anyString);
                result = Status.OK;
                minTimes = 0;

                List<BackupMeta> backupMetas = Lists.newArrayList();
                repo.getSnapshotMetaFile(label, backupMetas, -1, -1);
                minTimes = 0;
                result = new Delegate() {
                    public Status getSnapshotMetaFile(String label, List<BackupMeta> backupMetas) {
                        backupMetas.add(backupMeta);
                        return Status.OK;
                    }
                };
            }
        };

        new MockUp<MarkedCountDownLatch>() {
            @Mock
            boolean await(long timeout, TimeUnit unit) {
                return true;
            }
        };

        Locker locker = new Locker();

        // gen BackupJobInfo
        jobInfo = new BackupJobInfo();
        jobInfo.backupTime = System.currentTimeMillis();
        jobInfo.dbId = CatalogMocker.TEST_DB_ID;
        jobInfo.dbName = CatalogMocker.TEST_DB_NAME;
        jobInfo.name = label;
        jobInfo.success = true;

        expectedRestoreTbl = (OlapTable) db.getTable(CatalogMocker.TEST_TBL4_ID);
        BackupTableInfo tblInfo = new BackupTableInfo();
        tblInfo.id = CatalogMocker.TEST_TBL4_ID;
        tblInfo.name = CatalogMocker.TEST_TBL4_NAME;
        jobInfo.tables.put(tblInfo.name, tblInfo);

        for (Partition partition : expectedRestoreTbl.getPartitions()) {
            BackupPartitionInfo partInfo = new BackupPartitionInfo();
            partInfo.id = partition.getId();
            partInfo.name = partition.getName();
            tblInfo.partitions.put(partInfo.name, partInfo);

            for (PhysicalPartition physicalPartition : partition.getSubPartitions()) {
                BackupPhysicalPartitionInfo physicalPartInfo = new BackupPhysicalPartitionInfo();
                physicalPartInfo.id = physicalPartition.getId();
                partInfo.subPartitions.put(physicalPartInfo.id, physicalPartInfo);

                for (MaterializedIndex index : physicalPartition.getLatestMaterializedIndices(IndexExtState.VISIBLE)) {
                    BackupIndexInfo idxInfo = new BackupIndexInfo();
                    idxInfo.id = index.getId();
                    idxInfo.name = expectedRestoreTbl.getIndexNameByMetaId(index.getMetaId());
                    idxInfo.schemaHash = expectedRestoreTbl.getSchemaHashByIndexMetaId(index.getMetaId());
                    physicalPartInfo.indexes.put(idxInfo.name, idxInfo);

                    for (Tablet tablet : index.getTablets()) {
                        BackupTabletInfo tabletInfo = new BackupTabletInfo();
                        tabletInfo.id = tablet.getId();
                        idxInfo.tablets.add(tabletInfo);
                    }
                }
            }

        }

        // drop this table, cause we want to try restoring this table
        db.dropTable(expectedRestoreTbl.getName());

        new MockUp<LocalMetastore>() {
            @Mock
            public Database getDb(String dbName) {
                return db;
            }

            @Mock
            public Table getTable(String dbName, String tblName) {
                return db.getTable(tblName);
            }

            @Mock
            public Table getTable(Long dbId, Long tableId) {
                return db.getTable(tableId);
            }
        };

        List<Table> tbls = Lists.newArrayList();
        tbls.add(expectedRestoreTbl);
        backupMeta = new BackupMeta(tbls);
        job = new RestoreJob(label, "2018-01-01 01:01:01", db.getId(), db.getFullName(),
                jobInfo, false, 3, 100000,
                globalStateMgr, repo.getId(), backupMeta, new MvRestoreContext());
        job.setRepo(repo);
        // pending
        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.SNAPSHOTING, job.getState());
        Assertions.assertEquals(6, job.getFileMapping().getMapping().size());

        // 2. snapshoting
        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.SNAPSHOTING, job.getState());
        Assertions.assertEquals(12, AgentTaskQueue.getTaskNum());

        // 3. snapshot finished
        List<AgentTask> agentTasks = Lists.newArrayList();
        Map<TTaskType, Set<Long>> runningTasks = Maps.newHashMap();
        agentTasks.addAll(AgentTaskQueue.getDiffTasks(CatalogMocker.BACKEND1_ID, runningTasks));
        agentTasks.addAll(AgentTaskQueue.getDiffTasks(CatalogMocker.BACKEND2_ID, runningTasks));
        agentTasks.addAll(AgentTaskQueue.getDiffTasks(CatalogMocker.BACKEND3_ID, runningTasks));
        Assertions.assertEquals(12, agentTasks.size());

        for (AgentTask agentTask : agentTasks) {
            if (agentTask.getTaskType() != TTaskType.MAKE_SNAPSHOT) {
                continue;
            }

            SnapshotTask task = (SnapshotTask) agentTask;
            String snapshotPath = "/path/to/snapshot/" + System.currentTimeMillis();
            TStatus taskStatus = new TStatus(TStatusCode.OK);
            TBackend tBackend = new TBackend("", 0, 1);
            TFinishTaskRequest request = new TFinishTaskRequest(tBackend, TTaskType.MAKE_SNAPSHOT,
                    task.getSignature(), taskStatus);
            request.setSnapshot_path(snapshotPath);
            Assertions.assertTrue(job.finishTabletSnapshotTask(task, request));
        }

        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.DOWNLOAD, job.getState());

        // test get restore info
        try {
            job.getInfo();
        } catch (Exception ignore) {
        }
    }

    @Test
    public void testRunBackupRangeTable() {
        SystemInfoService systemInfoService = new SystemInfoService();
        new Expectations(globalStateMgr) {
            {
                globalStateMgr.getLocalMetastore().getDb(anyLong);
                minTimes = 0;
                result = db;

                globalStateMgr.getNextId();
                minTimes = 0;
                result = new Delegate<Long>() {
                    public Long getNextId() {
                        return id.incrementAndGet();
                    }
                };

                globalStateMgr.getNodeMgr().getClusterInfo();
                minTimes = 0;
                result = systemInfoService;
            }
        };

        List<Long> beIds = Lists.newArrayList();
        beIds.add(CatalogMocker.BACKEND1_ID);
        beIds.add(CatalogMocker.BACKEND2_ID);
        beIds.add(CatalogMocker.BACKEND3_ID);
        new Expectations(systemInfoService) {
            {
                systemInfoService.getNodeSelector().seqChooseBackendIds(anyInt, anyBoolean, anyBoolean, null);
                minTimes = 0;
                result = beIds;

                systemInfoService.getBackend(anyLong);
                minTimes = 0;
                result = null;

                systemInfoService.getComputeNode(anyLong);
                minTimes = 0;
                result = null;

                systemInfoService.checkExceedDiskCapacityLimit((Multimap<Long, Long>) any, anyBoolean);
                minTimes = 0;
                result = com.starrocks.common.Status.OK;
            }
        };

        new Expectations(repo) {
            {
                repo.upload(anyString, anyString);
                result = Status.OK;
                minTimes = 0;

                List<BackupMeta> backupMetas = Lists.newArrayList();
                repo.getSnapshotMetaFile(label, backupMetas, -1, -1);
                minTimes = 0;
                result = new Delegate() {
                    public Status getSnapshotMetaFile(String label, List<BackupMeta> backupMetas) {
                        backupMetas.add(backupMeta);
                        return Status.OK;
                    }
                };
            }
        };

        new MockUp<MarkedCountDownLatch>() {
            @Mock
            boolean await(long timeout, TimeUnit unit) {
                return true;
            }
        };
        Locker locker = new Locker();

        // gen BackupJobInfo
        jobInfo = new BackupJobInfo();
        jobInfo.backupTime = System.currentTimeMillis();
        jobInfo.dbId = CatalogMocker.TEST_DB_ID;
        jobInfo.dbName = CatalogMocker.TEST_DB_NAME;
        jobInfo.name = label;
        jobInfo.success = true;

        expectedRestoreTbl = (OlapTable) db.getTable(CatalogMocker.TEST_TBL2_ID);
        BackupTableInfo tblInfo = new BackupTableInfo();
        tblInfo.id = CatalogMocker.TEST_TBL2_ID;
        tblInfo.name = CatalogMocker.TEST_TBL2_NAME;
        jobInfo.tables.put(tblInfo.name, tblInfo);

        for (Partition partition : expectedRestoreTbl.getPartitions()) {
            BackupPartitionInfo partInfo = new BackupPartitionInfo();
            partInfo.id = partition.getId();
            partInfo.name = partition.getName();
            tblInfo.partitions.put(partInfo.name, partInfo);

            for (MaterializedIndex index : partition.getDefaultPhysicalPartition()
                    .getLatestMaterializedIndices(IndexExtState.VISIBLE)) {
                BackupIndexInfo idxInfo = new BackupIndexInfo();
                idxInfo.id = index.getId();
                idxInfo.name = expectedRestoreTbl.getIndexNameByMetaId(index.getMetaId());
                idxInfo.schemaHash = expectedRestoreTbl.getSchemaHashByIndexMetaId(index.getMetaId());
                partInfo.indexes.put(idxInfo.name, idxInfo);

                for (Tablet tablet : index.getTablets()) {
                    BackupTabletInfo tabletInfo = new BackupTabletInfo();
                    tabletInfo.id = tablet.getId();
                    idxInfo.tablets.add(tabletInfo);
                }
            }
        }

        // drop this table, cause we want to try restoring this table
        db.dropTable(expectedRestoreTbl.getName());

        new MockUp<LocalMetastore>() {
            @Mock
            public Database getDb(String dbName) {
                return db;
            }

            @Mock
            public Table getTable(String dbName, String tblName) {
                return db.getTable(tblName);
            }

            @Mock
            public Table getTable(Long dbId, Long tableId) {
                return db.getTable(tableId);
            }
        };

        List<Table> tbls = Lists.newArrayList();
        tbls.add(expectedRestoreTbl);
        backupMeta = new BackupMeta(tbls);
        job = new RestoreJob(label, "2018-01-01 01:01:01", db.getId(), db.getFullName(),
                jobInfo, false, 3, 100000,
                globalStateMgr, repo.getId(), backupMeta, new MvRestoreContext());
        job.setRepo(repo);
        // pending
        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.SNAPSHOTING, job.getState());
        Assertions.assertEquals(12, job.getFileMapping().getMapping().size());

        // 2. snapshoting
        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.SNAPSHOTING, job.getState());
        Assertions.assertEquals(24, AgentTaskQueue.getTaskNum());

        // 3. snapshot finished
        List<AgentTask> agentTasks = Lists.newArrayList();
        Map<TTaskType, Set<Long>> runningTasks = Maps.newHashMap();
        agentTasks.addAll(AgentTaskQueue.getDiffTasks(CatalogMocker.BACKEND1_ID, runningTasks));
        agentTasks.addAll(AgentTaskQueue.getDiffTasks(CatalogMocker.BACKEND2_ID, runningTasks));
        agentTasks.addAll(AgentTaskQueue.getDiffTasks(CatalogMocker.BACKEND3_ID, runningTasks));
        Assertions.assertEquals(24, agentTasks.size());

        for (AgentTask agentTask : agentTasks) {
            if (agentTask.getTaskType() != TTaskType.MAKE_SNAPSHOT) {
                continue;
            }

            SnapshotTask task = (SnapshotTask) agentTask;
            String snapshotPath = "/path/to/snapshot/" + System.currentTimeMillis();
            TStatus taskStatus = new TStatus(TStatusCode.OK);
            TBackend tBackend = new TBackend("", 0, 1);
            TFinishTaskRequest request = new TFinishTaskRequest(tBackend, TTaskType.MAKE_SNAPSHOT,
                    task.getSignature(), taskStatus);
            request.setSnapshot_path(snapshotPath);
            Assertions.assertTrue(job.finishTabletSnapshotTask(task, request));
        }

        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.DOWNLOAD, job.getState());
    }

    @Test
    public void testRunBackupListTable() {
        SystemInfoService systemInfoService = new SystemInfoService();
        new Expectations(globalStateMgr) {
            {
                globalStateMgr.getLocalMetastore().getDb(anyLong);
                minTimes = 0;
                result = db;

                globalStateMgr.getNextId();
                minTimes = 0;
                result = new Delegate<Long>() {
                    public Long getNextId() {
                        return id.incrementAndGet();
                    }
                };

                globalStateMgr.getNodeMgr().getClusterInfo();
                minTimes = 0;
                result = systemInfoService;
            }
        };

        List<Long> beIds = Lists.newArrayList();
        beIds.add(CatalogMocker.BACKEND1_ID);
        beIds.add(CatalogMocker.BACKEND2_ID);
        beIds.add(CatalogMocker.BACKEND3_ID);
        new Expectations(systemInfoService) {
            {
                systemInfoService.getNodeSelector().seqChooseBackendIds(anyInt, anyBoolean, anyBoolean, null);
                minTimes = 0;
                result = beIds;

                systemInfoService.getBackend(anyLong);
                minTimes = 0;
                result = null;

                systemInfoService.getComputeNode(anyLong);
                minTimes = 0;
                result = null;

                systemInfoService.checkExceedDiskCapacityLimit((Multimap<Long, Long>) any, anyBoolean);
                minTimes = 0;
                result = com.starrocks.common.Status.OK;
            }
        };

        new Expectations(repo) {
            {
                repo.upload(anyString, anyString);
                result = Status.OK;
                minTimes = 0;

                List<BackupMeta> backupMetas = Lists.newArrayList();
                repo.getSnapshotMetaFile(label, backupMetas, -1, -1);
                minTimes = 0;
                result = new Delegate() {
                    public Status getSnapshotMetaFile(String label, List<BackupMeta> backupMetas) {
                        backupMetas.add(backupMeta);
                        return Status.OK;
                    }
                };
            }
        };

        new MockUp<MarkedCountDownLatch>() {
            @Mock
            boolean await(long timeout, TimeUnit unit) {
                return true;
            }
        };
        Locker locker = new Locker();

        // gen BackupJobInfo
        jobInfo = new BackupJobInfo();
        jobInfo.backupTime = System.currentTimeMillis();
        jobInfo.dbId = CatalogMocker.TEST_DB_ID;
        jobInfo.dbName = CatalogMocker.TEST_DB_NAME;
        jobInfo.name = label;
        jobInfo.success = true;

        expectedRestoreTbl = (OlapTable) db.getTable(CatalogMocker.TEST_TBL5_ID);
        BackupTableInfo tblInfo = new BackupTableInfo();
        tblInfo.id = CatalogMocker.TEST_TBL5_ID;
        tblInfo.name = CatalogMocker.TEST_TBL5_NAME;
        jobInfo.tables.put(tblInfo.name, tblInfo);

        for (Partition partition : expectedRestoreTbl.getPartitions()) {
            BackupPartitionInfo partInfo = new BackupPartitionInfo();
            partInfo.id = partition.getId();
            partInfo.name = partition.getName();
            tblInfo.partitions.put(partInfo.name, partInfo);

            for (MaterializedIndex index : partition.getDefaultPhysicalPartition()
                    .getLatestMaterializedIndices(IndexExtState.VISIBLE)) {
                BackupIndexInfo idxInfo = new BackupIndexInfo();
                idxInfo.id = index.getId();
                idxInfo.name = expectedRestoreTbl.getIndexNameByMetaId(index.getMetaId());
                idxInfo.schemaHash = expectedRestoreTbl.getSchemaHashByIndexMetaId(index.getMetaId());
                partInfo.indexes.put(idxInfo.name, idxInfo);

                for (Tablet tablet : index.getTablets()) {
                    BackupTabletInfo tabletInfo = new BackupTabletInfo();
                    tabletInfo.id = tablet.getId();
                    idxInfo.tablets.add(tabletInfo);
                }
            }
        }

        // drop this table, cause we want to try restoring this table
        db.dropTable(expectedRestoreTbl.getName());

        new MockUp<LocalMetastore>() {
            @Mock
            public Database getDb(String dbName) {
                return db;
            }

            @Mock
            public Table getTable(String dbName, String tblName) {
                return db.getTable(tblName);
            }

            @Mock
            public Table getTable(Long dbId, Long tableId) {
                return db.getTable(tableId);
            }
        };

        List<Table> tbls = Lists.newArrayList();
        tbls.add(expectedRestoreTbl);
        backupMeta = new BackupMeta(tbls);
        job = new RestoreJob(label, "2018-01-01 01:01:01", db.getId(), db.getFullName(),
                jobInfo, false, 3, 100000,
                globalStateMgr, repo.getId(), backupMeta, new MvRestoreContext());
        job.setRepo(repo);
        // pending
        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.SNAPSHOTING, job.getState());
        Assertions.assertEquals(3, job.getFileMapping().getMapping().size());

        // 2. snapshoting
        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.SNAPSHOTING, job.getState());
        Assertions.assertEquals(6, AgentTaskQueue.getTaskNum());

        // 3. snapshot finished
        List<AgentTask> agentTasks = Lists.newArrayList();
        Map<TTaskType, Set<Long>> runningTasks = Maps.newHashMap();
        agentTasks.addAll(AgentTaskQueue.getDiffTasks(CatalogMocker.BACKEND1_ID, runningTasks));
        agentTasks.addAll(AgentTaskQueue.getDiffTasks(CatalogMocker.BACKEND2_ID, runningTasks));
        agentTasks.addAll(AgentTaskQueue.getDiffTasks(CatalogMocker.BACKEND3_ID, runningTasks));
        Assertions.assertEquals(6, agentTasks.size());

        for (AgentTask agentTask : agentTasks) {
            if (agentTask.getTaskType() != TTaskType.MAKE_SNAPSHOT) {
                continue;
            }

            SnapshotTask task = (SnapshotTask) agentTask;
            String snapshotPath = "/path/to/snapshot/" + System.currentTimeMillis();
            TStatus taskStatus = new TStatus(TStatusCode.OK);
            TBackend tBackend = new TBackend("", 0, 1);
            TFinishTaskRequest request = new TFinishTaskRequest(tBackend, TTaskType.MAKE_SNAPSHOT,
                    task.getSignature(), taskStatus);
            request.setSnapshot_path(snapshotPath);
            Assertions.assertTrue(job.finishTabletSnapshotTask(task, request));
        }

        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.DOWNLOAD, job.getState());
    }

    public void testSignature() {
        Adler32 sig1 = new Adler32();
        sig1.update("name1".getBytes());
        sig1.update("name2".getBytes());
        System.out.println("sig1: " + Math.abs((int) sig1.getValue()));

        Adler32 sig2 = new Adler32();
        sig2.update("name2".getBytes());
        sig2.update("name1".getBytes());
        System.out.println("sig2: " + Math.abs((int) sig2.getValue()));

        Locker locker = new Locker();

        OlapTable tbl = (OlapTable) db.getTable(CatalogMocker.TEST_TBL_NAME);
        List<String> partNames = Lists.newArrayList(tbl.getPartitionNames());
        System.out.println(partNames);
        System.out.println("tbl signature: " + RestoreJob.getSignature(tbl, BackupHandler.SIGNATURE_VERSION, partNames, true));
        tbl.setName("newName");
        partNames = Lists.newArrayList(tbl.getPartitionNames());
        System.out.println("tbl signature: " + RestoreJob.getSignature(tbl, BackupHandler.SIGNATURE_VERSION, partNames, true));
    }

    @Test
    public void testColocateRestore() {
        Config.enable_colocate_restore = true;

        RestoreJob restoreJob = new RestoreJob(label, "2018-01-01 01:01:01", db.getId(), db.getFullName(),
                new BackupJobInfo(), false, 3, 100000,
                globalStateMgr, repo.getId(), backupMeta, new MvRestoreContext());
        expectedRestoreTbl = (OlapTable) db.getTable(CatalogMocker.TEST_TBL4_ID);

        restoreJob.resetIdsForRestore(globalStateMgr, expectedRestoreTbl, db, 3, null);

        new Expectations(globalStateMgr) {
            {
                try {
                    globalStateMgr.getColocateTableIndex()
                            .addTableToGroup((Database) any, (OlapTable) any, (String) any, false);
                } catch (Exception e) {
                }
                result = true;
            }
        };
        expectedRestoreTbl.setColocateGroup("test_group");
        restoreJob.resetIdsForRestore(globalStateMgr, expectedRestoreTbl, db, 3, null);
        restoreJob.resetIdsForRestore(globalStateMgr, expectedRestoreTbl, db, 3, null);

        Config.enable_colocate_restore = false;
    }

    @Test
    public void testRestoreView() {
        SystemInfoService systemInfoService = new SystemInfoService();
        new Expectations(globalStateMgr) {
            {
                globalStateMgr.getLocalMetastore().getDb(anyLong);
                minTimes = 0;
                result = db;

                globalStateMgr.getNextId();
                minTimes = 0;
                result = new Delegate<Long>() {
                    public Long getNextId() {
                        return id.incrementAndGet();
                    }
                };

                globalStateMgr.getNodeMgr().getClusterInfo();
                minTimes = 0;
                result = systemInfoService;
            }
        };

        new Expectations(repo) {
            {
                repo.upload(anyString, anyString);
                result = Status.OK;
                minTimes = 0;

                List<BackupMeta> backupMetas = Lists.newArrayList();
                repo.getSnapshotMetaFile(label, backupMetas, -1, -1);
                minTimes = 0;
                result = new Delegate() {
                    public Status getSnapshotMetaFile(String label, List<BackupMeta> backupMetas) {
                        backupMetas.add(backupMeta);
                        return Status.OK;
                    }
                };
            }
        };

        new MockUp<MarkedCountDownLatch>() {
            @Mock
            boolean await(long timeout, TimeUnit unit) {
                return true;
            }
        };
        Locker locker = new Locker();

        // gen BackupJobInfo
        jobInfo = new BackupJobInfo();
        jobInfo.backupTime = System.currentTimeMillis();
        jobInfo.dbId = CatalogMocker.TEST_DB_ID;
        jobInfo.dbName = CatalogMocker.TEST_DB_NAME;
        jobInfo.name = label;
        jobInfo.success = true;

        View restoredView = (View) db.getTable(CatalogMocker.TEST_TBL6_ID);

        BackupTableInfo tblInfo = new BackupTableInfo();
        tblInfo.id = CatalogMocker.TEST_TBL6_ID;
        tblInfo.name = CatalogMocker.TEST_TBL6_NAME;
        jobInfo.tables.put(tblInfo.name, tblInfo);

        new MockUp<LocalMetastore>() {
            @Mock
            public Database getDb(String dbName) {
                return db;
            }

            @Mock
            public Table getTable(String dbName, String tblName) {
                return db.getTable(tblName);
            }

            @Mock
            public Table getTable(Long dbId, Long tableId) {
                return db.getTable(tableId);
            }
        };

        new MockUp<View>() {
            @Mock
            public synchronized QueryStatement getQueryStatement() throws StarRocksException {
                return null;
            }
        };

        new Expectations(systemInfoService) {
            {
                systemInfoService.checkExceedDiskCapacityLimit((Multimap<Long, Long>) any, anyBoolean);
                minTimes = 0;
                result = com.starrocks.common.Status.OK;
            }
        };

        List<Table> tbls = Lists.newArrayList();
        tbls.add(restoredView);
        backupMeta = new BackupMeta(tbls);

        db.dropTable(restoredView.getName());
        job = new RestoreJob(label, "2018-01-01 01:01:01", db.getId(), db.getFullName(),
                jobInfo, false, 3, 100000,
                globalStateMgr, repo.getId(), backupMeta, new MvRestoreContext());
        job.setRepo(repo);
        Assertions.assertEquals(RestoreJobState.PENDING, job.getState());
        {
            new MockUp<View>() {
                @Mock
                public synchronized QueryStatement init() throws StarRocksException {
                    return null;
                }
            };
            job.run();
        }
        Assertions.assertEquals(RestoreJobState.SNAPSHOTING, job.getState());
        Assertions.assertEquals(0, job.getFileMapping().getMapping().size());

        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.DOWNLOAD, job.getState());

        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.DOWNLOADING, job.getState());

        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.COMMIT, job.getState());

        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.COMMITTING, job.getState());

        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.FINISHED, job.getState());

        // restore when the view already existed
        job = new RestoreJob(label, "2018-01-01 01:01:01", db.getId(), db.getFullName(),
                jobInfo, false, 3, 100000,
                globalStateMgr, repo.getId(), backupMeta, new MvRestoreContext());
        job.setRepo(repo);
        Assertions.assertEquals(RestoreJobState.PENDING, job.getState());

        {
            new MockUp<View>() {
                @Mock
                public synchronized QueryStatement init() throws StarRocksException {
                    return null;
                }
            };
            job.run();
        }
        Assertions.assertEquals(RestoreJobState.SNAPSHOTING, job.getState());
        Assertions.assertEquals(0, job.getFileMapping().getMapping().size());

        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.DOWNLOAD, job.getState());

        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.DOWNLOADING, job.getState());

        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.COMMIT, job.getState());

        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.COMMITTING, job.getState());

        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.FINISHED, job.getState());
    }

    @Test
    public void testRestoreAddFunction() {
        backupMeta = new BackupMeta(Lists.newArrayList());
        Function f1 = new Function(new FunctionName(db.getFullName(), "test_function"),
                new Type[] {IntegerType.INT}, new String[] {"argName"}, IntegerType.INT, false);

        backupMeta.setFunctions(Lists.newArrayList(f1));
        job = new RestoreJob(label, "2018-01-01 01:01:01", db.getId(), db.getFullName(),
                new BackupJobInfo(), false, 3, 100000,
                globalStateMgr, repo.getId(), backupMeta, new MvRestoreContext());

        job.addRestoredFunctions(db);
    }

    @Test
    public void testRestoreAddFunctionWritesTargetDbNameToEditLogForRenamedRestore() {
        // Simulate "RESTORE ... AS <new_db>": the backed-up db-level function still carries
        // its ORIGINAL source db name, but it is being restored into db `test_db`.
        backupMeta = new BackupMeta(Lists.newArrayList());
        Function backedUpFunction = new Function(new FunctionName("original_source_db", "test_function"),
                new Type[] {IntegerType.INT}, new String[] {"argName"}, IntegerType.INT, false);
        backupMeta.setFunctions(Lists.newArrayList(backedUpFunction));
        job = new RestoreJob(label, "2018-01-01 01:01:01", db.getId(), db.getFullName(),
                new BackupJobInfo(), false, 3, 100000,
                globalStateMgr, repo.getId(), backupMeta, new MvRestoreContext());

        // Capture the db name carried by the function at the exact moment it is written to the
        // OP_ADD_FUNCTION_V2 journal. This is what FE followers deserialize and route by via
        // Database.replayCreateFunctionLog -> getDb(functionName.getDb()), so the assertion fails
        // if the db rewrite happens after (or instead of) the journal write, which is precisely
        // the case that leaves followers without the UDF.
        List<String> dbNamesWrittenToEditLog = Lists.newArrayList();
        new MockUp<EditLog>() {
            @Mock
            public void logAddFunction(Function function, WALApplier walApplier) {
                dbNamesWrittenToEditLog.add(function.getFunctionName().getDb());
                walApplier.apply(function);
            }
        };

        job.addRestoredFunctions(db);

        Assertions.assertEquals(Lists.newArrayList(db.getFullName()), dbNamesWrittenToEditLog);
    }

    @Test
    public void testRestoreAddFunctionSetsErrorStatusWhenAddFunctionFails() {
        backupMeta = new BackupMeta(Lists.newArrayList());
        Function backedUpFunction = new Function(new FunctionName("original_source_db", "test_function"),
                new Type[] {IntegerType.INT}, new String[] {"argName"}, IntegerType.INT, false);
        backupMeta.setFunctions(Lists.newArrayList(backedUpFunction));
        job = new RestoreJob(label, "2018-01-01 01:01:01", db.getId(), db.getFullName(),
                new BackupJobInfo(), false, 3, 100000,
                globalStateMgr, repo.getId(), backupMeta, new MvRestoreContext());

        // Force the function add to fail; the restore must surface it as an error status
        // (and still release the db lock via the finally block).
        new MockUp<Database>() {
            @Mock
            public void addFunction(Function function, boolean allowExists, boolean createIfNotExists)
                    throws StarRocksException {
                throw new StarRocksException("mocked add function failure");
            }
        };

        job.addRestoredFunctions(db);

        Assertions.assertFalse(job.getStatus().ok());
    }

    @Test
    public void testRestoreAddCatalog() {
        backupMeta = new BackupMeta(Lists.newArrayList());
        Catalog catalog = new Catalog(1111111, "test_catalog", Maps.newHashMap(), "");

        backupMeta.setCatalogs(Lists.newArrayList(catalog));
        job = new RestoreJob(label, "2018-01-01 01:01:01", db.getId(), db.getFullName(),
                new BackupJobInfo(), false, 3, 100000,
                globalStateMgr, repo.getId(), backupMeta, new MvRestoreContext());
        job.setRepo(repo);
        job.addRestoredFunctions(db);
        job.run();
        job.run();
    }

    // {table id, physical partition id, index id, tablet id} of existing tablets in CatalogMocker's db
    private static final long[] TBL_TARGET = {CatalogMocker.TEST_TBL_ID,
            CatalogMocker.TEST_SINGLE_PHYSICAL_PARTITION_ID, CatalogMocker.TEST_TBL_ID, CatalogMocker.TEST_TABLET0_ID};
    private static final long[] TBL2_TARGET = {CatalogMocker.TEST_TBL2_ID, CatalogMocker.TEST_PH_PARTITION1_ID,
            CatalogMocker.TEST_TBL2_ID, CatalogMocker.TEST_BASE_TABLET_P1_ID};

    // A restore job in COMMIT or COMMITTING whose i-th target tablet is moved by backend BACKEND1_ID + i. In
    // COMMITTING its MOVE tasks are queued and returned; in COMMIT only the snapshots are known, as after a
    // failover. Tables in newTableIds count as created by the restore, the others as restored in place.
    private List<DirMoveTask> restoreJobMovingInto(RestoreJobState state, long timeoutMs, Set<Long> newTableIds,
                                                   Set<Long> droppedBackendIds, long[]... targets) {
        SystemInfoService systemInfoService = new SystemInfoService();
        NodeMgr nodeMgr = Deencapsulation.newInstance(NodeMgr.class);
        Deencapsulation.setField(nodeMgr, "systemInfo", systemInfoService);
        Deencapsulation.setField(globalStateMgr, "nodeMgr", nodeMgr);
        new Expectations(systemInfoService) {
            {
                systemInfoService.getBackend(anyLong);
                minTimes = 0;
                result = new Delegate<Backend>() {
                    public Backend getBackend(long backendId) {
                        return droppedBackendIds.contains(backendId) ? null
                                : new Backend(backendId, "host" + backendId, 9050);
                    }
                };
            }
        };
        new MockUp<LocalMetastore>() {
            @Mock
            public Database getDb(long dbId) {
                return db;
            }

            @Mock
            public Database getDb(String dbName) {
                return db;
            }

            @Mock
            public Table getTable(String dbName, String tblName) {
                return db.getTable(tblName);
            }

            @Mock
            public Table getTable(Long dbId, Long tableId) {
                return db.getTable(tableId);
            }
        };
        Assertions.assertNotNull(globalStateMgr.getLocalMetastore());

        BackupJobInfo restoreJobInfo = new BackupJobInfo();
        for (long[] target : targets) {
            OlapTable table = (OlapTable) db.getTable(target[0]);
            table.setState(OlapTableState.RESTORE);
            BackupTableInfo tblInfo = new BackupTableInfo();
            tblInfo.id = table.getId();
            tblInfo.name = table.getName();
            restoreJobInfo.tables.put(tblInfo.name, tblInfo);
        }
        job = new RestoreJob(label, "2018-01-01 01:01:01", db.getId(), db.getFullName(),
                restoreJobInfo, false, 3, timeoutMs,
                globalStateMgr, repo.getId(), new BackupMeta(Lists.newArrayList()), new MvRestoreContext());
        job.setRepo(repo);
        job.setState(state);
        List<Table> restoredTbls = Deencapsulation.getField(job, "restoredTbls");
        newTableIds.forEach(tableId -> restoredTbls.add(db.getTable(tableId)));
        Map<Long, Long> unfinishedSignatureToId = Deencapsulation.getField(job, "unfinishedSignatureToId");
        com.google.common.collect.Table<Long, Long, SnapshotInfo> snapshotInfos =
                Deencapsulation.getField(job, "snapshotInfos");
        List<DirMoveTask> tasks = Lists.newArrayList();
        for (int i = 0; i < targets.length; i++) {
            long[] target = targets[i];
            long backendId = CatalogMocker.BACKEND1_ID + i;
            job.getFileMapping().putMapping(new IdChain(target[0], target[1], target[2], target[3], (long) i),
                    new IdChain(target[0], target[1], target[2], target[3], -1L), true);
            snapshotInfos.put(target[3], backendId, new SnapshotInfo(db.getId(), target[0], target[1],
                    target[2], target[3], backendId, 0, "/path/to/snapshot", Lists.newArrayList()));
            if (state == RestoreJobState.COMMIT) {
                continue;
            }
            long signature = id.incrementAndGet();
            DirMoveTask task = new DirMoveTask(null, backendId, signature, job.getJobId(), db.getId(),
                    target[0], target[1], target[3], target[3], "/path/to/snapshot", 0, true);
            AgentTaskQueue.addTask(task);
            unfinishedSignatureToId.put(signature, target[3]);
            tasks.add(task);
        }
        return tasks;
    }

    private List<DirMoveTask> committingJob(long timeoutMs, long[]... targets) {
        return restoreJobMovingInto(RestoreJobState.COMMITTING, timeoutMs, Set.of(), Set.of(), targets);
    }

    private void finishMoveTask(DirMoveTask task) {
        TFinishTaskRequest request = new TFinishTaskRequest(new TBackend("", 0, 1), TTaskType.MOVE,
                task.getSignature(), new TStatus(TStatusCode.OK));
        Assertions.assertTrue(job.finishDirMoveTask(task, request));
        AgentTaskQueue.removeTask(task.getBackendId(), TTaskType.MOVE, task.getSignature());
    }

    private static long queued(List<DirMoveTask> tasks) {
        return tasks.stream()
                .filter(task -> AgentTaskQueue.getTask(task.getBackendId(), TTaskType.MOVE, task.getSignature()) != null)
                .count();
    }

    private List<DirMoveTask> lastSentMoveTasks() {
        AgentBatchTask batchTask = Deencapsulation.getField(job, "batchTask");
        return batchTask.getAllTasks().stream().map(task -> (DirMoveTask) task).collect(Collectors.toList());
    }

    // TC-300
    @Test
    public void testCancelIsRefusedWhileCommitting() {
        List<DirMoveTask> tasks = committingJob(100000, TBL_TARGET, TBL2_TARGET);
        finishMoveTask(tasks.get(0));

        Status cancelStatus = job.cancel();

        Assertions.assertFalse(cancelStatus.ok());
        Assertions.assertTrue(cancelStatus.getErrMsg().contains("COMMITTING"), cancelStatus.getErrMsg());
        Assertions.assertEquals(RestoreJobState.COMMITTING, job.getState());
        Assertions.assertEquals(Status.OK, job.getStatus());
        DirMoveTask unfinished = tasks.get(1);
        Assertions.assertNotNull(
                AgentTaskQueue.getTask(unfinished.getBackendId(), TTaskType.MOVE, unfinished.getSignature()));

        job.run();
        Assertions.assertEquals(RestoreJobState.COMMITTING, job.getState());
        finishMoveTask(unfinished);
        job.run();
        Assertions.assertEquals(RestoreJobState.FINISHED, job.getState());
    }

    // TC-301
    @Test
    public void testTimeoutDoesNotCancelWhileCommitting() {
        List<DirMoveTask> tasks = committingJob(1000, TBL_TARGET);
        Deencapsulation.setField(job, "createTime", System.currentTimeMillis() - 60_000);

        job.run();

        Assertions.assertEquals(RestoreJobState.COMMITTING, job.getState());
        Assertions.assertEquals(Status.OK, job.getStatus());
        DirMoveTask unfinished = tasks.get(0);
        Assertions.assertNotNull(
                AgentTaskQueue.getTask(unfinished.getBackendId(), TTaskType.MOVE, unfinished.getSignature()));

        finishMoveTask(unfinished);
        job.run();
        Assertions.assertEquals(RestoreJobState.FINISHED, job.getState());
    }

    // TC-308
    @Test
    public void testJobResumedInCommitAfterFailoverIsNeitherCancelledNorTimedOut() {
        restoreJobMovingInto(RestoreJobState.COMMIT, 1000, Set.of(), Set.of(), TBL_TARGET, TBL2_TARGET);
        Deencapsulation.setField(job, "createTime", System.currentTimeMillis() - 60_000);

        Status cancelStatus = job.cancel();
        Assertions.assertFalse(cancelStatus.ok());
        Assertions.assertEquals(RestoreJobState.COMMIT, job.getState());

        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.COMMITTING, job.getState());
        List<DirMoveTask> resent = lastSentMoveTasks();
        Assertions.assertEquals(2, resent.size());
        Assertions.assertEquals(2, queued(resent));

        resent.forEach(this::finishMoveTask);
        job.run();
        Assertions.assertEquals(RestoreJobState.FINISHED, job.getState());
    }

    // TC-309
    @Test
    public void testDroppedTargetTableSkipsItsMovesInsteadOfCancelling() {
        List<DirMoveTask> tasks = committingJob(100000, TBL_TARGET, TBL2_TARGET);
        finishMoveTask(tasks.get(0));
        db.dropTable(CatalogMocker.TEST_TBL2_NAME);

        job.run();

        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.FINISHED, job.getState());
        Assertions.assertEquals(0, queued(tasks));
        Assertions.assertEquals(OlapTableState.NORMAL, ((OlapTable) db.getTable(CatalogMocker.TEST_TBL_ID)).getState());
    }

    // TC-310
    @Test
    public void testCancelInCommittingIsAcceptedWhenTheRestoreOnlyCreatesTables() {
        restoreJobMovingInto(RestoreJobState.COMMITTING, 100000, Set.of(CatalogMocker.TEST_TBL2_ID), Set.of(),
                TBL2_TARGET);

        Status cancelStatus = job.cancel();

        Assertions.assertTrue(cancelStatus.ok(), cancelStatus.getErrMsg());
        Assertions.assertEquals(RestoreJobState.CANCELLED, job.getState());
        Assertions.assertNull(db.getTable(CatalogMocker.TEST_TBL2_ID));
    }

    // TC-311
    @Test
    public void testCancelInCommittingIsRefusedWhenTheRestoreAlsoOverwrites() {
        restoreJobMovingInto(RestoreJobState.COMMITTING, 100000, Set.of(CatalogMocker.TEST_TBL2_ID), Set.of(),
                TBL_TARGET, TBL2_TARGET);

        Status cancelStatus = job.cancel();

        Assertions.assertFalse(cancelStatus.ok());
        Assertions.assertEquals(RestoreJobState.COMMITTING, job.getState());
        Assertions.assertNotNull(db.getTable(CatalogMocker.TEST_TBL2_ID));
    }

    // TC-312
    @Test
    public void testMovesOfADroppedBackendAreSkipped() {
        List<DirMoveTask> tasks = restoreJobMovingInto(RestoreJobState.COMMITTING, 100000, Set.of(),
                Set.of(CatalogMocker.BACKEND2_ID), TBL_TARGET, TBL2_TARGET);
        finishMoveTask(tasks.get(0));

        job.run();

        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.FINISHED, job.getState());
        Assertions.assertEquals(0, queued(tasks));
    }

    // TC-326, amended by TC-341: test_tbl's tablet 0 is moved by BACKEND1 and BACKEND2; BACKEND2's snapshot dir was
    // swept. The restore lowers the version, so BACKEND2's pre-restore replica would look current if it stayed.
    @Test
    public void testReplicaWhoseSnapshotIsGoneIsDroppedAndTheJobFinishes() throws Exception {
        List<DirMoveTask> tasks = committingJob(100000, TBL_TARGET, TBL_TARGET);
        long restoredVersion = 10;
        com.google.common.collect.Table<Long, Long, Long> restoredVersionInfo =
                Deencapsulation.getField(job, "restoredVersionInfo");
        restoredVersionInfo.put(TBL_TARGET[0], TBL_TARGET[1], restoredVersion);
        Replica lostReplica = replicaOf(CatalogMocker.BACKEND2_ID);
        lostReplica.updateForRestore(20, 0, 0);
        List<AgentTask> submitted = captureSubmittedTasks();

        finishMoveTask(tasks.get(0));
        failMoveTask(tasks.get(1), TStatusCode.NOT_FOUND);
        job.run();

        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.FINISHED, job.getState());
        Assertions.assertEquals(restoredVersion, replicaOf(CatalogMocker.BACKEND1_ID).getVersion());
        Assertions.assertNull(replicaOf(CatalogMocker.BACKEND2_ID));
        List<DropReplicaTask> drops = submitted.stream().filter(task -> task instanceof DropReplicaTask)
                .map(task -> (DropReplicaTask) task).collect(Collectors.toList());
        Assertions.assertEquals(1, drops.size(), submitted.toString());
        Assertions.assertEquals(CatalogMocker.BACKEND2_ID, drops.get(0).getBackendId());
        Assertions.assertEquals(TBL_TARGET[3], drops.get(0).getTabletId());
        Assertions.assertTrue(drops.get(0).toThrift().isForce());

        RestoreJob replayed = GsonUtils.GSON.fromJson(GsonUtils.GSON.toJson(job), RestoreJob.class);
        replayed.setGlobalStateMgr(globalStateMgr);
        tabletOf().addReplica(lostReplica);
        replicaOf(CatalogMocker.BACKEND1_ID).updateForRestore(20, 0, 0);
        submitted.clear();
        replayed.replayRun();
        Assertions.assertEquals(restoredVersion, replicaOf(CatalogMocker.BACKEND1_ID).getVersion());
        Assertions.assertNull(replicaOf(CatalogMocker.BACKEND2_ID));
        Assertions.assertTrue(submitted.stream().noneMatch(task -> task instanceof DropReplicaTask),
                submitted.toString());
    }

    // TC-354: once a COMMITTING job is old enough for its snapshot dirs to be swept soon, the replicas that moved are
    // logged, as a COMMIT entry: a leader that takes the job over runs commit() again from it.
    @Test
    public void testMovedReplicasAreLoggedOnceTheJobNearsItsTimeout() {
        List<DirMoveTask> tasks = committingJob(100000, TBL_TARGET, TBL_TARGET);
        Deencapsulation.setField(job, "createTime", System.currentTimeMillis() - 60000);
        List<String> logged = captureLoggedRestoreJobs();

        finishMoveTask(tasks.get(0));
        job.run();

        Assertions.assertEquals(RestoreJobState.COMMITTING, job.getState());
        Assertions.assertEquals(1, logged.size());
        JSONObject entry = new JSONObject(logged.get(0));
        Assertions.assertEquals("COMMIT", entry.getString("state"));
        Assertions.assertEquals(List.of(CatalogMocker.BACKEND1_ID),
                entry.getJSONObject("movedReplicas").getJSONArray(String.valueOf(TBL_TARGET[3])).toList().stream()
                        .map(id -> ((Number) id).longValue()).collect(Collectors.toList()));

        job.run();
        Assertions.assertEquals(1, logged.size(), "nothing new moved, nothing new to log");
    }

    // TC-354
    @Test
    public void testMovedReplicasAreNotLoggedWhileTheJobIsYoung() {
        List<DirMoveTask> tasks = committingJob(100000, TBL_TARGET, TBL_TARGET);
        List<String> logged = captureLoggedRestoreJobs();

        finishMoveTask(tasks.get(0));
        job.run();

        Assertions.assertTrue(logged.isEmpty());
    }

    // TC-354: the snapshot dirs are gone by now, so resending BACKEND1's finished move would fail and give up a
    // replica that holds the restored data.
    @Test
    public void testJobTakenOverFromTheProgressEntryResendsOnlyTheMovesNotDone() {
        List<DirMoveTask> tasks = committingJob(100000, TBL_TARGET, TBL_TARGET);
        Deencapsulation.setField(job, "createTime", System.currentTimeMillis() - 60000);
        com.google.common.collect.Table<Long, Long, Long> restoredVersionInfo =
                Deencapsulation.getField(job, "restoredVersionInfo");
        restoredVersionInfo.put(TBL_TARGET[0], TBL_TARGET[1], 10L);
        List<String> logged = captureLoggedRestoreJobs();
        finishMoveTask(tasks.get(0));
        job.run();
        AgentTaskQueue.clearAllTasks();

        RestoreJob resumed = GsonUtils.GSON.fromJson(logged.get(0), RestoreJob.class);
        resumed.setGlobalStateMgr(globalStateMgr);
        resumed.setRepo(repo);
        resumed.run();

        Assertions.assertEquals(RestoreJobState.COMMITTING, resumed.getState());
        AgentBatchTask batchTask = Deencapsulation.getField(resumed, "batchTask");
        List<Long> resentTo = batchTask.getAllTasks().stream().map(AgentTask::getBackendId)
                .collect(Collectors.toList());
        Assertions.assertEquals(List.of(CatalogMocker.BACKEND2_ID), resentTo);

        DirMoveTask resent = (DirMoveTask) batchTask.getAllTasks().get(0);
        TStatus notFound = new TStatus(TStatusCode.NOT_FOUND);
        notFound.setError_msgs(Lists.newArrayList("snapshot path does not exist: /path/to/snapshot"));
        Assertions.assertTrue(resumed.finishDirMoveTask(resent, new TFinishTaskRequest(new TBackend("", 0, 1),
                TTaskType.MOVE, resent.getSignature(), notFound)));
        resumed.run();

        Assertions.assertEquals(RestoreJobState.FINISHED, resumed.getState(), resumed.getStatus().toString());
        Assertions.assertEquals(10L, replicaOf(CatalogMocker.BACKEND1_ID).getVersion());
        Assertions.assertNull(replicaOf(CatalogMocker.BACKEND2_ID));
    }

    // TC-355: test_tbl2 is created by the restore, so its partitions take no part in restoredVersionInfo; its lost
    // replica must still leave the tablet, or the FE keeps a replica its BE was told to drop.
    @Test
    public void testLostReplicaOfATableTheRestoreCreatesIsDroppedFromTheTabletToo() {
        List<DirMoveTask> tasks = restoreJobMovingInto(RestoreJobState.COMMITTING, 100000,
                Set.of(CatalogMocker.TEST_TBL2_ID), Set.of(), TBL2_TARGET, TBL2_TARGET);
        List<AgentTask> submitted = captureSubmittedTasks();

        finishMoveTask(tasks.get(0));
        failMoveTask(tasks.get(1), TStatusCode.NOT_FOUND);
        job.run();

        Assertions.assertEquals(RestoreJobState.FINISHED, job.getState(), job.getStatus().toString());
        Assertions.assertTrue(submitted.stream().anyMatch(task -> task instanceof DropReplicaTask
                && task.getBackendId() == CatalogMocker.BACKEND2_ID), submitted.toString());
        Assertions.assertNull(replicaOf(TBL2_TARGET, CatalogMocker.BACKEND2_ID));
        Assertions.assertNotNull(replicaOf(TBL2_TARGET, CatalogMocker.BACKEND1_ID));
    }

    private Replica replicaOf(long[] target, long backendId) {
        OlapTable table = (OlapTable) db.getTable(target[0]);
        LocalTablet tablet = (LocalTablet) table.getPhysicalPartition(target[1]).getIndex(target[2])
                .getTablet(target[3]);
        return tablet.getReplicaByBackendId(backendId);
    }

    private static List<String> captureLoggedRestoreJobs() {
        List<String> logged = Lists.newArrayList();
        new MockUp<EditLog>() {
            @Mock
            public void logRestoreJob(RestoreJob restoreJob) {
                logged.add(GsonUtils.GSON.toJson(restoreJob));
            }
        };
        return logged;
    }

    // TC-359: the replies to the moves change movedReplicas, lostReplicas and taskErrMsg under the job's monitor, so
    // the COMMITTING cycle, which reads and logs them, has to take it too.
    @Test
    public void testCommittingCycleWaitsForTheJobMonitor() throws Exception {
        committingJob(100000, TBL_TARGET, TBL_TARGET);
        Thread cycle = new Thread(job::run);
        synchronized (job) {
            cycle.start();
            long deadline = System.currentTimeMillis() + 60_000;
            while (cycle.getState() != Thread.State.BLOCKED && cycle.getState() != Thread.State.TERMINATED
                    && System.currentTimeMillis() < deadline) {
                Thread.onSpinWait();
            }
            Assertions.assertEquals(Thread.State.BLOCKED, cycle.getState());
        }
        cycle.join(60_000);
        Assertions.assertFalse(cycle.isAlive());
        Assertions.assertEquals(RestoreJobState.COMMITTING, job.getState());
    }

    // TC-360: each progress entry is a copy of the whole job, so they are at most one per interval.
    @Test
    public void testMovedReplicasAreLoggedAtMostOncePerInterval() {
        List<DirMoveTask> tasks = committingJob(100000, TBL_TARGET, TBL_TARGET, TBL_TARGET);
        Deencapsulation.setField(job, "createTime", System.currentTimeMillis() - 60000);
        List<String> logged = captureLoggedRestoreJobs();

        finishMoveTask(tasks.get(0));
        job.run();
        Assertions.assertEquals(1, logged.size());

        finishMoveTask(tasks.get(1));
        job.run();
        Assertions.assertEquals(1, logged.size(), "a second move within the interval waits for the next entry");

        long loggedAt = Deencapsulation.getField(job, "movedReplicasLoggedTime");
        Deencapsulation.setField(job, "movedReplicasLoggedTime", loggedAt - 60_000);
        job.run();
        Assertions.assertEquals(2, logged.size());
        Assertions.assertEquals(2, new JSONObject(logged.get(1)).getJSONObject("movedReplicas")
                .getJSONArray(String.valueOf(TBL_TARGET[3])).length());
    }

    // TC-361: a BE that comes back after its snapshot dirs were swept answers NOT_FOUND for every replica it holds;
    // walking the whole restore for each answer would be quadratic, under the job's monitor and the db lock.
    @Test
    public void testNotFoundRepliesDoNotWalkTheFileMapping() {
        List<DirMoveTask> tasks = committingJob(100000, TBL_TARGET, TBL_TARGET);
        int[] walks = {0};
        new MockUp<RestoreFileMapping>() {
            @Mock
            public Map<IdChain, IdChain> getMapping(Invocation invocation) {
                walks[0]++;
                return invocation.proceed();
            }
        };

        tasks.forEach(task -> failMoveTask(task, TStatusCode.NOT_FOUND));
        Assertions.assertEquals(0, walks[0]);

        job.run();
        Map<Long, String> taskErrMsg = Deencapsulation.getField(job, "taskErrMsg");
        Assertions.assertTrue(taskErrMsg.values().stream()
                .anyMatch(msg -> msg.contains(String.valueOf(CatalogMocker.TEST_TABLET0_ID))), taskErrMsg.toString());
    }

    // TC-362: sent once, a drop lost to a BE restart or a failed RPC would leave the BE's copy, which its next tablet
    // report adds back to the tablet as a healthy replica.
    @Test
    public void testLostReplicaDropIsQueuedUntilTheBackendReportsIt() {
        List<DirMoveTask> tasks = committingJob(100000, TBL_TARGET, TBL_TARGET);
        captureSubmittedTasks();

        finishMoveTask(tasks.get(0));
        failMoveTask(tasks.get(1), TStatusCode.NOT_FOUND);
        job.run();

        Assertions.assertEquals(RestoreJobState.FINISHED, job.getState(), job.getStatus().toString());
        Assertions.assertNotNull(AgentTaskQueue.getTask(CatalogMocker.BACKEND2_ID, TTaskType.DROP, TBL_TARGET[3]));
        Assertions.assertNull(AgentTaskQueue.getTask(CatalogMocker.BACKEND1_ID, TTaskType.DROP, TBL_TARGET[3]));
    }

    // TC-363: a BE that lost the tablet answers the move with a plain error, never NOT_FOUND, and the job can't time
    // out in COMMITTING. Its tablet report removes the replica from the tablet, so that is what the job goes by.
    @Test
    public void testMoveOfAReplicaGoneFromTheTabletIsGivenUp() {
        List<DirMoveTask> tasks = committingJob(100000, TBL_TARGET, TBL_TARGET);
        captureSubmittedTasks();
        finishMoveTask(tasks.get(0));
        TStatus failed = new TStatus(TStatusCode.RUNTIME_ERROR);
        failed.setError_msgs(Lists.newArrayList("failed to get tablet"));
        Assertions.assertFalse(job.finishDirMoveTask(tasks.get(1), new TFinishTaskRequest(new TBackend("", 0, 1),
                TTaskType.MOVE, tasks.get(1).getSignature(), failed)));
        job.run();
        Assertions.assertEquals(RestoreJobState.COMMITTING, job.getState());

        tabletOf().deleteReplicaByBackendId(CatalogMocker.BACKEND2_ID);
        job.run();

        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.FINISHED, job.getState());
        Assertions.assertEquals(0, queued(tasks));
        Assertions.assertNull(replicaOf(CatalogMocker.BACKEND2_ID));
        Assertions.assertNotNull(replicaOf(CatalogMocker.BACKEND1_ID));
    }

    // TC-327
    @Test
    public void testTabletWithEverySnapshotGoneKeepsTheJobCommitting() {
        List<DirMoveTask> tasks = committingJob(100000, TBL_TARGET, TBL_TARGET);
        tasks.forEach(task -> failMoveTask(task, TStatusCode.NOT_FOUND));

        job.run();

        Assertions.assertEquals(RestoreJobState.COMMITTING, job.getState());
        Assertions.assertEquals(Status.OK, job.getStatus());
        Map<Long, String> taskErrMsg = Deencapsulation.getField(job, "taskErrMsg");
        Assertions.assertTrue(taskErrMsg.values().stream()
                .anyMatch(msg -> msg.contains(String.valueOf(CatalogMocker.TEST_TABLET0_ID))), taskErrMsg.toString());
        Assertions.assertFalse(job.cancel().ok());
        Assertions.assertEquals(RestoreJobState.COMMITTING, job.getState());
    }

    // TC-340: the way out of TC-327 is to drop what the stuck tablet belongs to, then restore it again.
    @Test
    public void testDroppingTheTableOfATabletWithEverySnapshotGoneLetsTheJobFinish() {
        List<DirMoveTask> tasks = committingJob(100000, TBL_TARGET, TBL_TARGET, TBL2_TARGET);
        failMoveTask(tasks.get(0), TStatusCode.NOT_FOUND);
        failMoveTask(tasks.get(1), TStatusCode.NOT_FOUND);
        finishMoveTask(tasks.get(2));
        job.run();
        Assertions.assertEquals(RestoreJobState.COMMITTING, job.getState());

        db.dropTable(CatalogMocker.TEST_TBL_NAME);
        job.run();

        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(RestoreJobState.FINISHED, job.getState());
        Assertions.assertEquals(OlapTableState.NORMAL,
                ((OlapTable) db.getTable(CatalogMocker.TEST_TBL2_ID)).getState());
    }

    private Replica replicaOf(long backendId) {
        return tabletOf().getReplicaByBackendId(backendId);
    }

    private LocalTablet tabletOf() {
        OlapTable table = (OlapTable) db.getTable(TBL_TARGET[0]);
        return (LocalTablet) table.getPhysicalPartition(TBL_TARGET[1]).getIndex(TBL_TARGET[2])
                .getTablet(TBL_TARGET[3]);
    }

    private static List<AgentTask> captureSubmittedTasks() {
        List<AgentTask> submitted = Lists.newArrayList();
        new MockUp<AgentTaskExecutor>() {
            @Mock
            public void submit(AgentBatchTask task) {
                submitted.addAll(task.getAllTasks());
            }
        };
        return submitted;
    }

    private void failMoveTask(DirMoveTask task, TStatusCode code) {
        TStatus status = new TStatus(code);
        status.setError_msgs(Lists.newArrayList("snapshot path does not exist: /path/to/snapshot"));
        TFinishTaskRequest request = new TFinishTaskRequest(new TBackend("", 0, 1), TTaskType.MOVE,
                task.getSignature(), status);
        job.finishDirMoveTask(task, request);
        AgentTaskQueue.removeTask(task.getBackendId(), TTaskType.MOVE, task.getSignature());
    }

    @Test
    public void testReplayAddExpiredJob() {
        RestoreJob job1 = new RestoreJob(label, "2018-01-01 01:01:01", db.getId() + 999, db.getFullName() + "xxx",
                new BackupJobInfo(), false, 3, 100000,
                globalStateMgr, repo.getId(), backupMeta, new MvRestoreContext());

        BackupJobInfo jobInfo = new BackupJobInfo();
        BackupTableInfo tblInfo = new BackupTableInfo();
        tblInfo.id = CatalogMocker.TEST_TBL2_ID;
        tblInfo.name = CatalogMocker.TEST_TBL2_NAME;
        jobInfo.tables.put(tblInfo.name, tblInfo);
        RestoreJob job3 = new RestoreJob(label, "2018-01-01 01:01:01", db.getId() + 999, db.getFullName() + "xxx",
                jobInfo, false, 3, 100000,
                globalStateMgr, repo.getId(), backupMeta, new MvRestoreContext());

        BackupHandler localBackupHandler = new BackupHandler();
        job1.setState(RestoreJob.RestoreJobState.PENDING);
        localBackupHandler.replayAddJob(job1);
        Assertions.assertTrue(localBackupHandler.getJob(db.getId() + 999).isPending());
        int oldVal = Config.history_job_keep_max_second;
        Config.history_job_keep_max_second = 0;
        job3.setState(RestoreJob.RestoreJobState.FINISHED);
        localBackupHandler.replayAddJob(job3);
        Config.history_job_keep_max_second = oldVal;
        Assertions.assertTrue(localBackupHandler.getJob(db.getId() + 999).isDone());
    }

    @Test
    public void testResetMVIdsForRestore() {
        // Test case: Verify that resetMVIdsForRestore correctly handles database ID mapping
        // for materialized views during restore operations
        
        // This test validates the fix for the bug where resetMVIdsForRestore was incorrectly
        // using the RestoreJob's dbId field instead of remoteOlapTbl.getDbId() and db.getId()
        
        // Setup: Define test IDs
        long oldDbId = 10000L;
        long oldTableId = 20000L;
        long newDbId = db.getId();
        
        // Track the dbId values that are accessed
        final long[] capturedOldDbId = {0};
        final long[] capturedNewDbId = {0};
        final boolean[] setDbIdCalled = {false};
        
        // Create a MaterializedView with mocked behavior to track dbId operations
        new MockUp<MaterializedView>() {
            private long mvDbId = oldDbId;
            private long mvTableId = oldTableId;
            
            @Mock
            public long getDbId() {
                capturedOldDbId[0] = mvDbId;
                return mvDbId;
            }
            
            @Mock
            public void setDbId(long newDbId) {
                setDbIdCalled[0] = true;
                capturedNewDbId[0] = newDbId;
                this.mvDbId = newDbId;
            }
            
            @Mock
            public long getId() {
                return mvTableId;
            }
            
            @Mock
            public void setId(long newId) {
                this.mvTableId = newId;
            }
            
            @Mock
            public String getName() {
                return "test_mv";
            }
            
            @Mock
            public Map<String, Long> getIndexNameToId() {
                return Maps.newHashMap();
            }
            
            @Mock
            public com.starrocks.catalog.PartitionInfo getPartitionInfo() {
                // Return a minimal mock to avoid NullPointerException
                return new com.starrocks.catalog.SinglePartitionInfo();
            }
            
            @Mock
            public Map<Long, Partition> getIdToPartition() {
                return Maps.newHashMap();
            }
            
            @Mock
            public Map<Long, Long> getPhysicalPartitionIdToPartitionId() {
                return Maps.newHashMap();
            }
            
        };
        
        // Create the MaterializedView instance after MockUp is set up
        MaterializedView testMv = new MaterializedView();
        
        // Setup MvRestoreContext to track ID mappings
        MvRestoreContext mvRestoreContext = new MvRestoreContext();
        
        // Create RestoreJob instance
        RestoreJob restoreJob = new RestoreJob(label, "2018-01-01 01:01:01", newDbId, db.getFullName(),
                new BackupJobInfo(), false, 3, 100000,
                globalStateMgr, repo.getId(), backupMeta, mvRestoreContext);
        
        // Create the old MvId based on the initial state
        // This is the key test: oldMvId should use remoteOlapTbl.getDbId(), not this.dbId
        MvId oldMvIdObj = new MvId(oldDbId, testMv.getId());
        
        // Execute: Call resetMVIdsForRestore
        Status result = restoreJob.resetMVIdsForRestore(globalStateMgr, testMv, db, 3, mvRestoreContext);
        
        // Verify: Check the result is OK
        Assertions.assertTrue(result.ok(), "resetMVIdsForRestore should return OK status");
        
        // Verify: setDbId was called with the new database ID
        Assertions.assertTrue(setDbIdCalled[0], "setDbId should be called on the MaterializedView");
        Assertions.assertEquals(newDbId, capturedNewDbId[0], 
                "setDbId should be called with the new database ID");
        
        // Verify: getDbId was called and captured the old database ID
        Assertions.assertEquals(oldDbId, capturedOldDbId[0], 
                "getDbId should return the old database ID from the table");
        
        // Verify: Check that MvRestoreContext contains the correct ID mapping
        // The key verification: oldMvIdObj (created with oldDbId) should be in the map
        com.starrocks.backup.mv.MvBackupInfo mvBackupInfo = 
                mvRestoreContext.getMvIdToTableNameMap().get(oldMvIdObj);
        Assertions.assertNotNull(mvBackupInfo, 
                "MvBackupInfo should be stored in MvRestoreContext with old MvId as key");
        
        // Verify: Check that the local MvId in MvBackupInfo has the new database ID
        MvId newMvIdObj = mvBackupInfo.getLocalMvId();
        Assertions.assertNotNull(newMvIdObj, "Local MvId should be set in MvBackupInfo");
        Assertions.assertEquals(newDbId, newMvIdObj.getDbId(), 
                "Local MvId should have the new database ID from target database");
        
        // Additional verification: The new MvId should have a different table ID
        Assertions.assertNotEquals(oldTableId, newMvIdObj.getId(), 
                "MaterializedView table ID should be updated to a new ID");
    }
}
