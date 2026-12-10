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
//   https://github.com/apache/incubator-doris/blob/master/fe/fe-core/src/test/java/org/apache/doris/backup/BackupJobTest.java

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
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.starrocks.backup.BackupJob.BackupJobState;
import com.starrocks.catalog.Column;
import com.starrocks.catalog.Database;
import com.starrocks.catalog.FsBroker;
import com.starrocks.catalog.LocalTablet;
import com.starrocks.catalog.MaterializedIndex;
import com.starrocks.catalog.OlapTable;
import com.starrocks.catalog.Partition;
import com.starrocks.catalog.PhysicalPartition;
import com.starrocks.catalog.RandomDistributionInfo;
import com.starrocks.catalog.Replica;
import com.starrocks.catalog.TableName;
import com.starrocks.catalog.View;
import com.starrocks.common.Config;
import com.starrocks.common.DdlException;
import com.starrocks.common.FeConstants;
import com.starrocks.common.io.Text;
import com.starrocks.common.jmockit.Deencapsulation;
import com.starrocks.common.util.UnitTestUtil;
import com.starrocks.common.util.concurrent.lock.LockManager;
import com.starrocks.metric.MetricRepo;
import com.starrocks.persist.EditLog;
import com.starrocks.persist.TableRefPersist;
import com.starrocks.persist.gson.GsonUtils;
import com.starrocks.qe.ConnectContext;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.server.LocalMetastore;
import com.starrocks.server.NodeMgr;
import com.starrocks.sql.ast.BackupStmt;
import com.starrocks.sql.ast.KeysType;
import com.starrocks.sql.ast.LabelName;
import com.starrocks.sql.ast.QualifiedName;
import com.starrocks.sql.ast.ReplicaStatus;
import com.starrocks.sql.ast.TableRef;
import com.starrocks.sql.parser.NodePosition;
import com.starrocks.system.Backend;
import com.starrocks.system.SystemInfoService;
import com.starrocks.task.AgentBatchTask;
import com.starrocks.task.AgentTask;
import com.starrocks.task.AgentTaskExecutor;
import com.starrocks.task.AgentTaskQueue;
import com.starrocks.task.SnapshotTask;
import com.starrocks.task.UploadTask;
import com.starrocks.thrift.TBackend;
import com.starrocks.thrift.TFinishTaskRequest;
import com.starrocks.thrift.TStatus;
import com.starrocks.thrift.TStatusCode;
import com.starrocks.thrift.TStorageType;
import com.starrocks.thrift.TTaskType;
import com.starrocks.transaction.GtidGenerator;
import mockit.Delegate;
import mockit.Expectations;
import mockit.Invocation;
import mockit.Mock;
import mockit.MockUp;
import mockit.Mocked;
import org.apache.commons.codec.digest.DigestUtils;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class BackupJobTest {

    private final List<String> loggedJobs = new ArrayList<>();

    private BackupJob job;
    private BackupJob jobView;
    private Database db;

    private long dbId = 1;
    private long tblId = 2;
    private long partId = 3;
    private long idxId = 4;
    private long tabletId = 5;
    private long backendId = 10000;
    private long version = 6;
    private long viewId = 10;

    private long repoId = 20000;
    private AtomicLong id = new AtomicLong(50000);

    @Mocked
    private GlobalStateMgr globalStateMgr;

    @Mocked
    private LocalMetastore localMetastore;

    private MockBackupHandler backupHandler;

    private MockRepositoryMgr repoMgr;

    private int schemaHash = 1;

    private static boolean origin_enable_metric_calculator_value;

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

        @Override
        public Repository getRepo(String repoName) {
            return repo;
        }
    }

    @Mocked
    private EditLog editLog;

    private Repository repo = new Repository(repoId, "repo", false, "my_repo",
            new BlobStorage("broker", Maps.newHashMap()));

    @BeforeAll
    public static void start() {
        Config.tmp_dir = "./";
        File backupDir = new File(BackupHandler.BACKUP_ROOT_DIR.toString());
        backupDir.mkdirs();
    }

    @AfterAll
    public static void end() throws IOException {
        Config.tmp_dir = "./";
        File backupDir = new File(BackupHandler.BACKUP_ROOT_DIR.toString());
        if (backupDir.exists()) {
            Files.walk(BackupHandler.BACKUP_ROOT_DIR,
                            FileVisitOption.FOLLOW_LINKS).sorted(Comparator.reverseOrder()).map(Path::toFile)
                    .forEach(File::delete);
        }
    }

    @BeforeEach
    public void setUp() {
        globalStateMgr = GlobalStateMgr.getCurrentState();
        repoMgr = new MockRepositoryMgr();
        backupHandler = new MockBackupHandler(globalStateMgr);

        // Thread is unmockable after Jmockit version 1.48, so use reflection to set field instead.
        Deencapsulation.setField(globalStateMgr, "backupHandler", backupHandler);

        db = UnitTestUtil.createDb(dbId, tblId, partId, idxId, tabletId, backendId, version, KeysType.AGG_KEYS);
        View view = UnitTestUtil.createTestView(viewId);
        db.registerTableUnlocked(view);

        LockManager lockManager = new LockManager();

        // Setup default NodeMgr with SystemInfoService
        SystemInfoService infoService = new SystemInfoService();
        Backend backend = new Backend(backendId, "127.0.0.1", 9050);
        backend.setAlive(true);
        infoService.addBackend(backend);

        NodeMgr nodeMgr = new NodeMgr();
        Deencapsulation.setField(nodeMgr, "systemInfo", infoService);

        new Expectations(globalStateMgr) {
            {
                globalStateMgr.getLockManager();
                minTimes = 0;
                result = lockManager;

                globalStateMgr.getGtidGenerator();
                minTimes = 0;
                result = new GtidGenerator();

                globalStateMgr.getLocalMetastore();
                minTimes = 0;
                result = localMetastore;

                globalStateMgr.getNodeMgr();
                minTimes = 0;
                result = nodeMgr;

                globalStateMgr.getNextId();
                minTimes = 0;
                result = id.getAndIncrement();

                globalStateMgr.getEditLog();
                minTimes = 0;
                result = editLog;
            }
        };

        new Expectations(localMetastore) {
            {
                localMetastore.getDb(anyLong);
                minTimes = 0;
                result = db;

                localMetastore.getTable("testDb", "testTable");
                minTimes = 0;
                result = db.getTable(tblId);

                localMetastore.getTable("testDb", UnitTestUtil.VIEW_NAME);
                minTimes = 0;
                result = db.getTable(viewId);

                localMetastore.getTable("testDb", "unknown_tbl");
                minTimes = 0;
                result = null;
            }
        };

        new Expectations() {
            {
                editLog.logBackupJob((BackupJob) any);
                minTimes = 0;
                result = new Delegate() {
                    public void logBackupJob(BackupJob job) {
                        System.out.println("log backup job: " + job);
                        loggedJobs.add(GsonUtils.GSON.toJson(job, AbstractJob.class));
                    }
                };
            }
        };

        new MockUp<AgentTaskExecutor>() {
            @Mock
            public void submit(AgentBatchTask task) {

            }
        };

        new MockUp<Repository>() {
            @Mock
            Status upload(String localFilePath, String remoteFilePath) {
                return Status.OK;
            }

            @Mock
            Status getBrokerAddress(Long beId, GlobalStateMgr globalStateMgr, List<FsBroker> brokerAddrs) {
                brokerAddrs.add(new FsBroker());
                return Status.OK;
            }
        };

        new MockUp<BlobStorage>() {
            @Mock
            public Status list(String remotePath, List<RemoteFile> result) {
                return Status.OK;
            }

            @Mock
            public Status delete(String remotePath) {
                return Status.OK;
            }
        };

        List<TableRefPersist> tableRefs = Lists.newArrayList();
        tableRefs.add(new TableRefPersist(new TableName(UnitTestUtil.DB_NAME, UnitTestUtil.TABLE_NAME), null));
        job = new BackupJob("label", dbId, UnitTestUtil.DB_NAME, tableRefs, 13600 * 1000, globalStateMgr, repo.getId());

        List<TableRefPersist> viewRefs = Lists.newArrayList();
        viewRefs.add(new TableRefPersist(new TableName(UnitTestUtil.DB_NAME, UnitTestUtil.VIEW_NAME), null));
        jobView = new BackupJob("label-view", dbId, UnitTestUtil.DB_NAME, viewRefs, 13600 * 1000, globalStateMgr, repo.getId());

        origin_enable_metric_calculator_value = Config.enable_metric_calculator;
        Config.enable_metric_calculator = false;
        MetricRepo.init();
    }

    @AfterEach
    public void tearDown() {
        Config.enable_metric_calculator = origin_enable_metric_calculator_value;
    }

    @Test
    public void testRunNormal() {
        // 1.pending
        Assertions.assertEquals(BackupJobState.PENDING, job.getState());
        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(BackupJobState.SNAPSHOTING, job.getState());

        BackupMeta backupMeta = job.getBackupMeta();
        Assertions.assertEquals(1, backupMeta.getTables().size());
        OlapTable backupTbl = (OlapTable) backupMeta.getTable(UnitTestUtil.TABLE_NAME);
        List<String> partNames = Lists.newArrayList(backupTbl.getPartitionNames());
        Assertions.assertNotNull(backupTbl);
        Assertions.assertEquals(RestoreJob.getSignature(backupTbl, BackupHandler.SIGNATURE_VERSION, partNames, true),
                RestoreJob.getSignature(((OlapTable) db.getTable(tblId)), BackupHandler.SIGNATURE_VERSION, partNames, true));
        Assertions.assertEquals(1, AgentTaskQueue.getTaskNum());
        AgentTask task = AgentTaskQueue.getTask(backendId, TTaskType.MAKE_SNAPSHOT, tabletId);
        Assertions.assertTrue(task instanceof SnapshotTask);
        SnapshotTask snapshotTask = (SnapshotTask) task;

        // 2. snapshoting
        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(BackupJobState.SNAPSHOTING, job.getState());

        // 3. snapshot finished
        String snapshotPath = "/path/to/snapshot";
        List<String> snapshotFiles = Lists.newArrayList();
        snapshotFiles.add("1.dat");
        snapshotFiles.add("1.idx");
        snapshotFiles.add("1.hdr");
        TStatus taskStatus = new TStatus(TStatusCode.OK);
        TBackend tBackend = new TBackend("", 0, 1);
        TFinishTaskRequest request = new TFinishTaskRequest(tBackend, TTaskType.MAKE_SNAPSHOT,
                snapshotTask.getSignature(), taskStatus);
        request.setSnapshot_files(snapshotFiles);
        request.setSnapshot_path(snapshotPath);
        Assertions.assertTrue(job.finishTabletSnapshotTask(snapshotTask, request));
        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(BackupJobState.UPLOAD_SNAPSHOT, job.getState());

        // 4. upload snapshots
        AgentTaskQueue.clearAllTasks();
        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(BackupJobState.UPLOADING, job.getState());
        Assertions.assertEquals(1, AgentTaskQueue.getTaskNum());
        task = AgentTaskQueue.getTask(backendId, TTaskType.UPLOAD, id.get() - 1);
        Assertions.assertTrue(task instanceof UploadTask);
        UploadTask upTask = (UploadTask) task;

        Assertions.assertEquals(job.getJobId(), upTask.getJobId());
        Map<String, String> srcToDest = upTask.getSrcToDestPath();
        Assertions.assertEquals(1, srcToDest.size());
        System.out.println(srcToDest);
        String dest = srcToDest.get(snapshotPath + "/" + tabletId + "/" + 0);
        Assertions.assertNotNull(dest);

        // 5. uploading
        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(BackupJobState.UPLOADING, job.getState());
        Map<Long, List<String>> tabletFileMap = Maps.newHashMap();
        request = new TFinishTaskRequest(tBackend, TTaskType.UPLOAD,
                upTask.getSignature(), taskStatus);
        request.setTablet_files(tabletFileMap);

        Assertions.assertFalse(job.finishSnapshotUploadTask(upTask, request));
        List<String> tabletFiles = Lists.newArrayList();
        tabletFileMap.put(tabletId, tabletFiles);
        Assertions.assertFalse(job.finishSnapshotUploadTask(upTask, request));
        tabletFiles.add("1.dat.4f158689243a3d6030352fec3cfd3798");
        tabletFiles.add("wrong_files.idx.4f158689243a3d6030352fec3cfd3798");
        tabletFiles.add("wrong_files.hdr.4f158689243a3d6030352fec3cfd3798");
        Assertions.assertFalse(job.finishSnapshotUploadTask(upTask, request));
        tabletFiles.clear();
        tabletFiles.add("1.dat.4f158689243a3d6030352fec3cfd3798");
        tabletFiles.add("1.idx.4f158689243a3d6030352fec3cfd3798");
        tabletFiles.add("1.hdr.4f158689243a3d6030352fec3cfd3798");
        Assertions.assertTrue(job.finishSnapshotUploadTask(upTask, request));
        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(BackupJobState.SAVE_META, job.getState());

        // 6. save meta
        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(BackupJobState.UPLOAD_INFO, job.getState());
        File metaInfo = new File(job.getLocalMetaInfoFilePath());
        Assertions.assertTrue(metaInfo.exists());
        File jobInfo = new File(job.getLocalJobInfoFilePath());
        Assertions.assertTrue(jobInfo.exists());

        BackupMeta restoreMetaInfo = null;
        BackupJobInfo restoreJobInfo = null;
        try {
            restoreMetaInfo = BackupMeta.fromFile(job.getLocalMetaInfoFilePath(), FeConstants.STARROCKS_META_VERSION);
            Assertions.assertEquals(1, restoreMetaInfo.getTables().size());
            OlapTable olapTable = (OlapTable) restoreMetaInfo.getTable(tblId);
            Assertions.assertNotNull(olapTable);
            Assertions.assertNotNull(restoreMetaInfo.getTable(UnitTestUtil.TABLE_NAME));
            List<String> names = Lists.newArrayList(olapTable.getPartitionNames());
            Assertions.assertEquals(
                    RestoreJob.getSignature(((OlapTable) db.getTable(tblId)), BackupHandler.SIGNATURE_VERSION, names, true),
                    RestoreJob.getSignature(olapTable, BackupHandler.SIGNATURE_VERSION, names, true));

            restoreJobInfo = BackupJobInfo.fromFile(job.getLocalJobInfoFilePath());
            Assertions.assertEquals(UnitTestUtil.DB_NAME, restoreJobInfo.dbName);
            Assertions.assertEquals(job.getLabel(), restoreJobInfo.name);
            Assertions.assertEquals(1, restoreJobInfo.tables.size());
        } catch (IOException e) {
            e.printStackTrace();
            Assertions.fail();
        }

        // 7. upload_info
        job.run();
        Assertions.assertEquals(Status.OK, job.getStatus());
        Assertions.assertEquals(BackupJobState.FINISHED, job.getState());
        Assertions.assertNull(job.getBackupMeta());
        Assertions.assertNull(job.getJobInfo());

        try {
            // test get backup info
            job.getInfo();
        } catch (Exception ignore) {
        }
    }

    @Test
    public void testRunAbnormal() {
        // 1.pending
        AgentTaskQueue.clearAllTasks();

        List<TableRefPersist> tableRefs = Lists.newArrayList();
        tableRefs.add(new TableRefPersist(new TableName(UnitTestUtil.DB_NAME, "unknown_tbl"), null));
        job = new BackupJob("label", dbId, UnitTestUtil.DB_NAME, tableRefs, 13600 * 1000, globalStateMgr, repo.getId());
        job.run();
        Assertions.assertEquals(Status.ErrCode.NOT_FOUND, job.getStatus().getErrCode());
        Assertions.assertEquals(BackupJobState.CANCELLED, job.getState());
    }

    @Test
    public void testRunViewNormal() {
        // 1.pending
        Assertions.assertEquals(BackupJobState.PENDING, jobView.getState());
        jobView.run();
        Assertions.assertEquals(Status.OK, jobView.getStatus());
        Assertions.assertEquals(BackupJobState.SNAPSHOTING, jobView.getState());

        BackupMeta backupMeta = jobView.getBackupMeta();
        Assertions.assertEquals(1, backupMeta.getTables().size());
        View backupView = (View) backupMeta.getTable(UnitTestUtil.VIEW_NAME);
        Assertions.assertTrue(backupView != null);
        Assertions.assertTrue(backupView.getPartitions().isEmpty());

        // 2. snapshoting finished, not snapshot needed
        jobView.run();
        Assertions.assertEquals(Status.OK, jobView.getStatus());
        Assertions.assertEquals(BackupJobState.UPLOAD_SNAPSHOT, jobView.getState());

        // 3. upload snapshots
        jobView.run();
        Assertions.assertEquals(Status.OK, jobView.getStatus());
        Assertions.assertEquals(BackupJobState.UPLOADING, jobView.getState());

        // 4. uploading
        jobView.run();
        Assertions.assertEquals(Status.OK, jobView.getStatus());
        Assertions.assertEquals(BackupJobState.SAVE_META, jobView.getState());

        // 5. save meta
        jobView.run();
        Assertions.assertEquals(Status.OK, jobView.getStatus());
        Assertions.assertEquals(BackupJobState.UPLOAD_INFO, jobView.getState());
        File metaInfo = new File(jobView.getLocalMetaInfoFilePath());
        Assertions.assertTrue(metaInfo.exists());
        File jobInfo = new File(jobView.getLocalJobInfoFilePath());
        Assertions.assertTrue(jobInfo.exists());

        BackupMeta restoreMetaInfo = null;
        BackupJobInfo restoreJobInfo = null;
        try {
            restoreMetaInfo = BackupMeta.fromFile(jobView.getLocalMetaInfoFilePath(), FeConstants.STARROCKS_META_VERSION);
            Assertions.assertEquals(1, restoreMetaInfo.getTables().size());
            View view = (View) restoreMetaInfo.getTable(viewId);
            Assertions.assertNotNull(view);
            Assertions.assertNotNull(restoreMetaInfo.getTable(UnitTestUtil.VIEW_NAME));
        } catch (IOException e) {
            e.printStackTrace();
            Assertions.fail();
        }

        // 6. upload_info
        jobView.run();
        Assertions.assertEquals(Status.OK, jobView.getStatus());
        Assertions.assertEquals(BackupJobState.FINISHED, jobView.getState());
        Assertions.assertNull(jobView.getBackupMeta());
        Assertions.assertNull(jobView.getJobInfo());

        try {
            // test get backup info
            jobView.getInfo();
        } catch (Exception ignore) {
        }
    }

    private BackupJob runToUploadInfo(BackupJob jobToRun) {
        runToSaveMeta(jobToRun);
        jobToRun.run();
        Assertions.assertEquals(BackupJobState.UPLOAD_INFO, jobToRun.getState());
        return jobToRun;
    }

    private void runToSaveMeta(BackupJob jobToRun) {
        AgentTaskQueue.clearAllTasks();
        jobToRun.run();
        AgentTask snapshotTask = AgentTaskQueue.getTask(backendId, TTaskType.MAKE_SNAPSHOT, tabletId);
        TFinishTaskRequest request = new TFinishTaskRequest(new TBackend("", 0, 1), TTaskType.MAKE_SNAPSHOT,
                snapshotTask.getSignature(), new TStatus(TStatusCode.OK));
        request.setSnapshot_files(Lists.newArrayList("1.dat", "1.idx", "1.hdr"));
        request.setSnapshot_path("/path/to/snapshot");
        Assertions.assertTrue(jobToRun.finishTabletSnapshotTask((SnapshotTask) snapshotTask, request));
        jobToRun.run();
        AgentTaskQueue.clearAllTasks();
        jobToRun.run();
        UploadTask upTask = (UploadTask) AgentTaskQueue.getTask(backendId, TTaskType.UPLOAD, id.get() - 1);
        Map<Long, List<String>> tabletFileMap = Maps.newHashMap();
        tabletFileMap.put(tabletId, Lists.newArrayList("1.dat.4f158689243a3d6030352fec3cfd3798",
                "1.idx.4f158689243a3d6030352fec3cfd3798", "1.hdr.4f158689243a3d6030352fec3cfd3798"));
        request = new TFinishTaskRequest(new TBackend("", 0, 1), TTaskType.UPLOAD,
                upTask.getSignature(), new TStatus(TStatusCode.OK));
        request.setTablet_files(tabletFileMap);
        Assertions.assertTrue(jobToRun.finishSnapshotUploadTask(upTask, request));
        jobToRun.run();
        Assertions.assertEquals(BackupJobState.SAVE_META, jobToRun.getState());
    }

    // What a new leader holds: the job as last logged, with no memory of the old leader's local files.
    private BackupJob resumeFromEditLog(BackupJob logged) {
        String json = GsonUtils.GSON.toJson(logged, AbstractJob.class);
        BackupJob resumed = (BackupJob) GsonUtils.GSON.fromJson(json, AbstractJob.class);
        resumed.setGlobalStateMgr(globalStateMgr);
        return resumed;
    }

    private void deleteLocalJobDir(BackupJob logged) throws IOException {
        Path jobDir = new File(logged.getLocalMetaInfoFilePath()).getParentFile().toPath();
        try (var files = Files.walk(jobDir)) {
            files.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
        }
        Assertions.assertFalse(Files.exists(jobDir));
    }

    private void runBounded(BackupJob jobToRun, int times) {
        for (int i = 0; i < times && !jobToRun.isDone(); i++) {
            jobToRun.run();
        }
    }

    private List<String> mockUpload(List<Status> results) {
        List<String> uploaded = new ArrayList<>();
        new MockUp<Repository>() {
            @Mock
            Status upload(String localFilePath, String remoteFilePath) {
                uploaded.add(localFilePath);
                return results.get(Math.min(uploaded.size() - 1, results.size() - 1));
            }
        };
        return uploaded;
    }

    // The content as it is at upload time, by local file name.
    private Map<String, byte[]> mockUploadCapturingFiles() {
        Map<String, byte[]> uploaded = new LinkedHashMap<>();
        new MockUp<Repository>() {
            @Mock
            Status upload(String localFilePath, String remoteFilePath) throws IOException {
                uploaded.put(new File(localFilePath).getName(), Files.readAllBytes(Path.of(localFilePath)));
                return Status.OK;
            }
        };
        return uploaded;
    }

    private List<AgentTask> captureSubmittedTasks() {
        List<AgentTask> submitted = new ArrayList<>();
        new MockUp<AgentTaskExecutor>() {
            @Mock
            public void submit(AgentBatchTask task) {
                submitted.addAll(task.getAllTasks());
            }
        };
        return submitted;
    }

    private long releaseTaskCount(List<AgentTask> tasks) {
        return tasks.stream().filter(task -> task.getTaskType() == TTaskType.RELEASE_SNAPSHOT).count();
    }

    // An FE without the regeneration logs this entry without either field.
    private BackupJob resumeFromEditLogWithout(BackupJob logged, String... fields) {
        BackupJob resumed = resumeFromEditLog(logged);
        for (String field : fields) {
            Deencapsulation.setField(resumed, field, null);
        }
        return resumed;
    }

    private BackupJob lastLoggedJob() {
        return (BackupJob) GsonUtils.GSON.fromJson(loggedJobs.get(loggedJobs.size() - 1), AbstractJob.class);
    }

    private AtomicReference<Long> mockAutoIncrementId(Long initial) {
        AtomicReference<Long> current = new AtomicReference<>(initial);
        new Expectations() {
            {
                GlobalStateMgr.getCurrentState();
                minTimes = 0;
                result = globalStateMgr;

                localMetastore.getCurrentAutoIncrementIdByTableId((Long) any);
                minTimes = 0;
                result = new Delegate() {
                    public Long getCurrentAutoIncrementIdByTableId(Long tableId) {
                        return current.get();
                    }
                };
            }
        };
        return current;
    }

    private JSONObject tableInJobInfo(JSONObject jobInfo) {
        return jobInfo.getJSONObject("backup_objects").getJSONObject(UnitTestUtil.TABLE_NAME);
    }

    private void assertRegeneratedFromTheKeptContent(Runnable catalogChange, Long autoIncrementIdAfterChange)
            throws IOException {
        OlapTable liveTable = (OlapTable) db.getTable(tblId);
        liveTable.getBaseSchema().get(0).setIsAutoIncrement(true);
        AtomicReference<Long> autoIncrementId = mockAutoIncrementId(100L);

        runToUploadInfo(job);
        String metaBefore = Files.readString(Path.of(job.getLocalMetaInfoFilePath()), StandardCharsets.ISO_8859_1);
        String infoBefore = Files.readString(Path.of(job.getLocalJobInfoFilePath()));
        String infoFileName = new File(job.getLocalJobInfoFilePath()).getName();
        OlapTable tableBefore = (OlapTable) BackupMeta.fromFile(job.getLocalMetaInfoFilePath(),
                FeConstants.STARROCKS_META_VERSION).getTable(UnitTestUtil.TABLE_NAME);
        Assertions.assertTrue(tableBefore.getBaseSchema().get(0).isAutoIncrement());
        Assertions.assertEquals(100L, tableInJobInfo(new JSONObject(infoBefore)).getLong("autoIncrementId"));

        BackupJob resumed = resumeFromEditLog(job);
        deleteLocalJobDir(job);
        catalogChange.run();
        autoIncrementId.set(autoIncrementIdAfterChange);
        Map<String, byte[]> uploaded = mockUploadCapturingFiles();

        runBounded(resumed, 5);

        Assertions.assertEquals(BackupJobState.FINISHED, resumed.getState(), resumed.getStatus().getErrMsg());
        Assertions.assertEquals(Set.of(Repository.FILE_META_INFO, infoFileName), uploaded.keySet());

        byte[] metaBytes = uploaded.get(Repository.FILE_META_INFO);
        Assertions.assertEquals(metaBefore, new String(metaBytes, StandardCharsets.ISO_8859_1));
        BackupMeta meta = GsonUtils.GSON.fromJson(
                Text.readString(new DataInputStream(new ByteArrayInputStream(metaBytes))), BackupMeta.class);
        OlapTable metaTable = (OlapTable) meta.getTable(UnitTestUtil.TABLE_NAME);
        Assertions.assertEquals(Set.of(UnitTestUtil.PARTITION_NAME), Set.copyOf(metaTable.getPartitionNames()));
        Assertions.assertEquals(List.of("k1", "k2", "v"),
                metaTable.getBaseSchema().stream().map(Column::getName).collect(Collectors.toList()));

        String infoAfter = new String(uploaded.get(infoFileName), StandardCharsets.UTF_8);
        Assertions.assertEquals(infoBefore, infoAfter);
        Assertions.assertEquals(Set.of(UnitTestUtil.PARTITION_NAME),
                tableInJobInfo(new JSONObject(infoAfter)).getJSONObject("partitions").keySet());
    }

    private void assertCancelledBecauseLocalFilesAreGone(BackupJob resumed) {
        Assertions.assertEquals(BackupJobState.CANCELLED, resumed.getState());
        String msg = resumed.getStatus().getErrMsg();
        Assertions.assertTrue(msg.contains("'label'"), msg);
        Assertions.assertTrue(msg.contains("leader change"), msg);
        Assertions.assertTrue(msg.contains("new label"), msg);
        Assertions.assertTrue(msg.contains("__ss_label/"), msg);
    }

    // TC-120
    @Test
    public void testUploadInfoRegeneratesLocalFilesAfterLeaderChange() throws IOException {
        runToUploadInfo(job);
        String metaPath = job.getLocalMetaInfoFilePath();
        String infoPath = job.getLocalJobInfoFilePath();
        BackupJob resumed = resumeFromEditLog(job);
        deleteLocalJobDir(job);
        AgentTaskQueue.clearAllTasks();
        loggedJobs.clear();
        List<AgentTask> submitted = captureSubmittedTasks();
        List<String> uploaded = mockUpload(List.of(Status.OK));

        runBounded(resumed, 5);

        Assertions.assertEquals(BackupJobState.FINISHED, resumed.getState(), resumed.getStatus().getErrMsg());
        Assertions.assertEquals(List.of(resumed.getLocalMetaInfoFilePath(), resumed.getLocalJobInfoFilePath()), uploaded);
        Assertions.assertNotEquals(metaPath, resumed.getLocalMetaInfoFilePath());
        Assertions.assertNotEquals(infoPath, resumed.getLocalJobInfoFilePath());
        Assertions.assertEquals(new File(infoPath).getName(), new File(resumed.getLocalJobInfoFilePath()).getName());
        Assertions.assertTrue(submitted.isEmpty());
        Assertions.assertEquals(0, AgentTaskQueue.getTaskNum());
        Assertions.assertEquals(1, loggedJobs.size());
        Assertions.assertEquals(BackupJobState.FINISHED, lastLoggedJob().getState());
    }

    // TC-344: the old leader may have uploaded __meta or __info before it died. Regenerated bytes can differ, and
    // a reader refuses a file with two checksummed copies.
    @Test
    public void testRegeneratedLocalFilesReplaceTheOldLeadersUploads() throws IOException {
        runToUploadInfo(job);
        BackupJob resumed = resumeFromEditLog(job);
        deleteLocalJobDir(job);
        AgentTaskQueue.clearAllTasks();
        Map<String, Long> remoteFiles = fakeRemoteStorage();
        String oldMd5 = "0123456789abcdef0123456789abcdef";
        String remoteMeta = repo.assembleMetaInfoFilePath(job.getLabel());
        String remoteInfo = repo.assembleJobInfoFilePath(job.getLabel(), job.getCreateTime());
        remoteFiles.put(remoteMeta + "." + oldMd5, 1L);
        remoteFiles.put(remoteInfo + "." + oldMd5, 1L);

        runBounded(resumed, 5);

        Assertions.assertEquals(BackupJobState.FINISHED, resumed.getState(), resumed.getStatus().getErrMsg());
        for (String remotePath : List.of(remoteMeta, remoteInfo)) {
            List<String> copies = remoteFiles.keySet().stream().filter(path -> path.startsWith(remotePath))
                    .collect(Collectors.toList());
            Assertions.assertEquals(1, copies.size(), copies.toString());
            Assertions.assertFalse(copies.get(0).endsWith(oldMd5), copies.toString());
        }
    }

    // TC-348: leader A wrote the local files, B regenerated and uploaded its own copies, then A leads again. A's
    // files are still on its disk, so nothing is regenerated, but B's copies are there all the same.
    @Test
    public void testJobResumedWithItsLocalFilesStillReplacesOtherLeadersUploads() throws IOException {
        runToUploadInfo(job);
        BackupJob resumed = resumeFromEditLog(job);
        AgentTaskQueue.clearAllTasks();
        Map<String, Long> remoteFiles = fakeRemoteStorage();
        String otherMd5 = "0123456789abcdef0123456789abcdef";
        String remoteMeta = repo.assembleMetaInfoFilePath(job.getLabel());
        String remoteInfo = repo.assembleJobInfoFilePath(job.getLabel(), job.getCreateTime());
        remoteFiles.put(remoteMeta + "." + otherMd5, 1L);
        remoteFiles.put(remoteInfo + "." + otherMd5, 1L);

        runBounded(resumed, 5);

        Assertions.assertEquals(BackupJobState.FINISHED, resumed.getState(), resumed.getStatus().getErrMsg());
        for (String remotePath : List.of(remoteMeta, remoteInfo)) {
            List<String> copies = remoteFiles.keySet().stream().filter(path -> path.startsWith(remotePath))
                    .collect(Collectors.toList());
            Assertions.assertEquals(1, copies.size(), copies.toString());
            Assertions.assertFalse(copies.get(0).endsWith(otherMd5), copies.toString());
        }
    }

    // Remote path -> size. An upload lands under its checksummed name, as Repository.upload names it.
    private static Map<String, Long> fakeRemoteStorage() {
        Map<String, Long> remoteFiles = new LinkedHashMap<>();
        new MockUp<Repository>() {
            @Mock
            Status upload(String localFilePath, String remoteFilePath) throws IOException {
                File file = new File(localFilePath);
                try (FileInputStream in = new FileInputStream(file)) {
                    remoteFiles.put(remoteFilePath + "." + DigestUtils.md5Hex(in), file.length());
                }
                return Status.OK;
            }
        };
        new MockUp<BlobStorage>() {
            @Mock
            public Status delete(String remotePath) {
                remoteFiles.remove(remotePath);
                return Status.OK;
            }

            @Mock
            public Status list(String remotePath, List<RemoteFile> result) {
                String prefix = remotePath.endsWith("*") ? remotePath.substring(0, remotePath.length() - 1)
                        : remotePath;
                remoteFiles.forEach((path, size) -> {
                    if (path.startsWith(prefix)) {
                        result.add(new RemoteFile(path.substring(path.lastIndexOf('/') + 1), true, size));
                    }
                });
                return Status.OK;
            }
        };
        return remoteFiles;
    }

    // TC-120b
    @Test
    public void testUploadInfoCancelsWhenLocalFilesAreGoneAndEntryLacksTheContent() throws IOException {
        runToUploadInfo(job);
        List<BackupJob> resumedJobs = List.of(
                resumeFromEditLogWithout(job, "backupMeta", "jobInfo"),
                resumeFromEditLogWithout(job, "backupMeta"),
                resumeFromEditLogWithout(job, "jobInfo"));
        deleteLocalJobDir(job);
        List<String> uploaded = mockUpload(List.of(Status.OK));

        for (BackupJob resumed : resumedJobs) {
            runBounded(resumed, 5);
            assertCancelledBecauseLocalFilesAreGone(resumed);
        }
        Assertions.assertTrue(uploaded.isEmpty());
    }

    // TC-120e
    @Test
    public void testCancelBeforeUploadInfoLogsTheContentItHeld() {
        List<AgentTask> submitted = captureSubmittedTasks();
        runToSaveMeta(job);
        new MockUp<BackupJobInfo>() {
            @Mock
            void writeToFile(File jobInfoFile) throws IOException {
                throw new IOException("disk full");
            }
        };

        job.run();

        Assertions.assertEquals(BackupJobState.CANCELLED, job.getState());
        Assertions.assertEquals(1, releaseTaskCount(submitted));
        BackupJob cancelledEntry = lastLoggedJob();
        Assertions.assertEquals(BackupJobState.CANCELLED, cancelledEntry.getState());
        Assertions.assertNotNull(cancelledEntry.getBackupMeta());
        Assertions.assertEquals(Set.of(tabletId), cancelledEntry.snapshotInfos.keySet());
        Assertions.assertNull(cancelledEntry.getJobInfo());
    }

    // TC-120c
    @Test
    public void testCancelInUploadInfoDoesNotReleaseSnapshotsAgain() {
        List<AgentTask> submitted = captureSubmittedTasks();
        runToUploadInfo(job);
        Assertions.assertEquals(1, releaseTaskCount(submitted));
        BackupJob resumed = resumeFromEditLog(job);

        Assertions.assertTrue(resumed.cancel().ok());
        Assertions.assertTrue(job.cancel().ok());

        Assertions.assertEquals(BackupJobState.CANCELLED, resumed.getState());
        Assertions.assertEquals(BackupJobState.CANCELLED, job.getState());
        Assertions.assertEquals(1, releaseTaskCount(submitted));
        Assertions.assertNull(resumed.getBackupMeta());
        Assertions.assertNull(resumed.getJobInfo());
        Assertions.assertTrue(resumed.snapshotInfos.isEmpty());
        Assertions.assertNull(lastLoggedJob().getBackupMeta());
        Assertions.assertNull(lastLoggedJob().getJobInfo());
        Assertions.assertTrue(lastLoggedJob().snapshotInfos.isEmpty());
    }

    // TC-120d
    @Test
    public void testUploadInfoKeepsRetryingWhenRegenerationFails() throws IOException {
        runToUploadInfo(job);
        BackupJob resumed = resumeFromEditLog(job);
        deleteLocalJobDir(job);
        List<String> uploaded = mockUpload(List.of(Status.OK));
        AtomicInteger writesToFail = new AtomicInteger(2);
        new MockUp<BackupMeta>() {
            @Mock
            void writeToFile(Invocation invocation, File metaInfoFile) throws IOException {
                if (writesToFail.getAndDecrement() > 0) {
                    throw new IOException("disk full");
                }
                invocation.proceed(metaInfoFile);
            }
        };
        long jobDirsBefore;
        try (var jobDirs = Files.list(BackupHandler.BACKUP_ROOT_DIR)) {
            jobDirsBefore = jobDirs.count();
        }

        resumed.run();
        resumed.run();

        Assertions.assertEquals(BackupJobState.UPLOAD_INFO, resumed.getState());
        Assertions.assertTrue(resumed.getStatus().getErrMsg().contains("disk full"), resumed.getStatus().getErrMsg());
        Assertions.assertTrue(uploaded.isEmpty());
        try (var jobDirs = Files.list(BackupHandler.BACKUP_ROOT_DIR)) {
            Assertions.assertEquals(jobDirsBefore, jobDirs.count());
        }

        runBounded(resumed, 5);

        Assertions.assertEquals(BackupJobState.FINISHED, resumed.getState());
        Assertions.assertEquals(2, uploaded.size());
    }

    // TC-125
    @Test
    public void testRegeneratedFilesIgnoreDroppedColumn() throws IOException {
        assertRegeneratedFromTheKeptContent(() -> {
            OlapTable liveTable = (OlapTable) db.getTable(tblId);
            List<Column> remaining = Lists.newArrayList(liveTable.getBaseSchema().subList(0, 2));
            liveTable.setIndexMeta(idxId, UnitTestUtil.TABLE_NAME, remaining, 1, UnitTestUtil.SCHEMA_HASH + 1,
                    (short) 1, TStorageType.COLUMN, KeysType.AGG_KEYS);
            Assertions.assertEquals(2, liveTable.getBaseSchema().size());
        }, 200L);
    }

    // TC-125
    @Test
    public void testRegeneratedFilesIgnoreAddedPartition() throws IOException {
        assertRegeneratedFromTheKeptContent(() -> {
            OlapTable liveTable = (OlapTable) db.getTable(tblId);
            liveTable.addPartition(new Partition(partId + 1000, partId + 1100, "p_new",
                    new MaterializedIndex(idxId + 1000, MaterializedIndex.IndexState.NORMAL),
                    new RandomDistributionInfo(10)));
            Assertions.assertEquals(2, liveTable.getPartitions().size());
        }, 200L);
    }

    // TC-125
    @Test
    public void testRegeneratedFilesSurviveDroppedTable() throws IOException {
        assertRegeneratedFromTheKeptContent(() -> {
            db.dropTable(UnitTestUtil.TABLE_NAME);
            Assertions.assertNull(db.getTable(tblId));
        }, null);
    }

    // TC-126
    @Test
    public void testUploadInfoEntryCarriesTheContentAndFinishedEntryDoesNot() {
        runToUploadInfo(job);

        BackupJob uploadInfoEntry = lastLoggedJob();
        Assertions.assertEquals(BackupJobState.UPLOAD_INFO, uploadInfoEntry.getState());
        Assertions.assertNotNull(uploadInfoEntry.getBackupMeta());
        Assertions.assertNotNull(uploadInfoEntry.getBackupMeta().getTable(UnitTestUtil.TABLE_NAME));
        Assertions.assertNotNull(uploadInfoEntry.getJobInfo());
        Assertions.assertTrue(uploadInfoEntry.getJobInfo().containsTbl(UnitTestUtil.TABLE_NAME));
        Assertions.assertTrue(uploadInfoEntry.snapshotInfos.isEmpty());

        JsonObject saveMetaFields = JsonParser.parseString(loggedJobs.get(loggedJobs.size() - 2)).getAsJsonObject();
        JsonObject uploadInfoFields = JsonParser.parseString(loggedJobs.get(loggedJobs.size() - 1)).getAsJsonObject();
        Assertions.assertEquals(BackupJobState.SAVE_META.name(), saveMetaFields.get("state").getAsString());
        for (String expectedToDiffer : List.of("state", "snapshotInfos", "tabletManifests", "jobInfo",
                "localMetaInfoFilePath", "localJobInfoFilePath")) {
            saveMetaFields.remove(expectedToDiffer);
            uploadInfoFields.remove(expectedToDiffer);
        }
        Assertions.assertEquals(saveMetaFields, uploadInfoFields);

        job.run();

        Assertions.assertEquals(BackupJobState.FINISHED, job.getState());
        Assertions.assertNull(job.getBackupMeta());
        Assertions.assertNull(job.getJobInfo());
        BackupJob finishedEntry = lastLoggedJob();
        Assertions.assertEquals(BackupJobState.FINISHED, finishedEntry.getState());
        Assertions.assertNull(finishedEntry.getBackupMeta());
        Assertions.assertNull(finishedEntry.getJobInfo());
        Assertions.assertTrue(finishedEntry.snapshotInfos.isEmpty());
    }

    // TC-121
    @Test
    public void testUploadInfoFinishesWhenLocalFilesStillExistAfterRestart() {
        runToUploadInfo(job);
        String metaPath = job.getLocalMetaInfoFilePath();
        String infoPath = job.getLocalJobInfoFilePath();
        BackupJob resumed = resumeFromEditLog(job);
        List<String> uploaded = mockUpload(List.of(Status.OK));

        runBounded(resumed, 5);

        Assertions.assertEquals(BackupJobState.FINISHED, resumed.getState());
        Assertions.assertEquals(List.of(metaPath, infoPath), uploaded);
    }

    // TC-122
    @Test
    public void testUploadInfoKeepsRetryingOnRepositoryError() {
        runToUploadInfo(job);
        Status repoError = new Status(Status.ErrCode.BAD_CONNECTION, "repository unreachable");
        List<String> uploaded = mockUpload(List.of(repoError, repoError, Status.OK));

        job.run();
        job.run();

        Assertions.assertEquals(BackupJobState.UPLOAD_INFO, job.getState());
        Assertions.assertEquals(repoError, job.getStatus());

        runBounded(job, 5);

        Assertions.assertEquals(BackupJobState.FINISHED, job.getState());
        Assertions.assertEquals(4, uploaded.size());
    }

    // TC-123
    @Test
    public void testUploadInfoKeepsRetryingWhenLocalFileIsUnreadable() {
        runToUploadInfo(job);
        File metaFile = new File(job.getLocalMetaInfoFilePath());
        Assertions.assertTrue(metaFile.setReadable(false));
        try {
            Assumptions.assumeFalse(metaFile.canRead(), "running as a user that ignores file permissions");
            List<String> uploaded = mockUpload(List.of(Status.OK));

            job.run();
            job.run();

            Assertions.assertEquals(BackupJobState.UPLOAD_INFO, job.getState());
            Assertions.assertFalse(job.getStatus().ok());
            Assertions.assertTrue(uploaded.isEmpty());

            Assertions.assertTrue(metaFile.setReadable(true));
            runBounded(job, 5);

            Assertions.assertEquals(BackupJobState.FINISHED, job.getState());
        } finally {
            metaFile.setReadable(true);
        }
    }

    // TC-127
    @Test
    public void testCancelledUploadInfoFreesTheDatabaseButNotTheLabel(@Mocked ConnectContext context)
            throws IOException {
        runToUploadInfo(job);
        BackupJob resumed = resumeFromEditLogWithout(job, "backupMeta", "jobInfo");
        deleteLocalJobDir(job);
        runBounded(resumed, 5);
        Assertions.assertEquals(BackupJobState.CANCELLED, resumed.getState());
        backupHandler.replayAddJob(resumed);
        Deencapsulation.setField(backupHandler, "repoMgr", repoMgr);

        new Expectations() {
            {
                GlobalStateMgr.getCurrentState();
                minTimes = 0;
                result = globalStateMgr;
            }
        };
        new Expectations(localMetastore) {
            {
                localMetastore.getDb(UnitTestUtil.DB_NAME);
                minTimes = 0;
                result = db;

                localMetastore.getTable(anyString, UnitTestUtil.TABLE_NAME);
                minTimes = 0;
                result = db.getTable(tblId);
            }
        };
        new MockUp<Repository>() {
            @Mock
            Status listSnapshots(List<String> snapshotNames) {
                snapshotNames.add("label");
                return Status.OK;
            }
        };
        List<TableRef> tblRefs = Lists.newArrayList(new TableRef(
                QualifiedName.of(List.of(UnitTestUtil.DB_NAME, UnitTestUtil.TABLE_NAME)), null, null));

        DdlException sameLabel = Assertions.assertThrows(DdlException.class, () -> backupHandler.process(
                context, new BackupStmt(new LabelName(UnitTestUtil.DB_NAME, "label"), "repo",
                        tblRefs, Lists.newArrayList(), null, null, false, "", null, NodePosition.ZERO)));
        Assertions.assertTrue(sameLabel.getMessage().contains("already exist in repository"), sameLabel.getMessage());

        try {
            backupHandler.process(context, new BackupStmt(new LabelName(UnitTestUtil.DB_NAME, "label2"),
                    "repo", tblRefs, Lists.newArrayList(), null, null, false, "", null, NodePosition.ZERO));
        } catch (DdlException e) {
            Assertions.assertFalse(e.getMessage().contains("Can only run one backup or restore job"), e.getMessage());
            throw new AssertionError(e);
        }
    }

    /**
     * Test Replica.computeReplicaStatus() returns OK status when:
     * - Backend is available
     * - Replica version >= visible version
     * - No failed versions
     * - Schema hash matches
     */
    @Test
    public void testComputeReplicaStatusOk() {
        SystemInfoService infoService = new SystemInfoService();
        Backend backend = new Backend(backendId, "127.0.0.1", 9050);
        backend.setAlive(true);
        infoService.addBackend(backend);

        Replica replica = new Replica(1L, backendId, 10L, schemaHash, 0L, 0L,
                Replica.ReplicaState.NORMAL, -1L, -1L);

        ReplicaStatus status = replica.computeReplicaStatus(infoService, 10L, schemaHash);
        Assertions.assertEquals(ReplicaStatus.OK, status);

        // Test with higher replica version
        status = replica.computeReplicaStatus(infoService, 8L, schemaHash);
        Assertions.assertEquals(ReplicaStatus.OK, status);
    }

    /**
     * Test Replica.computeReplicaStatus() returns DEAD status when:
     * - Backend is null
     * - Backend is not available
     * - Replica is marked as bad
     */
    @Test
    public void testComputeReplicaStatusDead() {
        SystemInfoService infoService = new SystemInfoService();

        // Case 1: Backend is null
        Replica replica = new Replica(1L, backendId, 10L, schemaHash, 0L, 0L,
                Replica.ReplicaState.NORMAL, -1L, -1L);
        ReplicaStatus status = replica.computeReplicaStatus(infoService, 10L, schemaHash);
        Assertions.assertEquals(ReplicaStatus.DEAD, status);

        // Case 2: Backend is not available (not alive)
        Backend backend = new Backend(backendId, "127.0.0.1", 9050);
        backend.setAlive(false);
        infoService.addBackend(backend);
        status = replica.computeReplicaStatus(infoService, 10L, schemaHash);
        Assertions.assertEquals(ReplicaStatus.DEAD, status);

        // Case 3: Backend is available but replica is bad
        backend.setAlive(true);
        replica.setBad(true);
        status = replica.computeReplicaStatus(infoService, 10L, schemaHash);
        Assertions.assertEquals(ReplicaStatus.DEAD, status);
    }

    /**
     * Test Replica.computeReplicaStatus() returns VERSION_ERROR status when:
     * - Replica version < visible version
     * - Replica has failed version (lastFailedVersion > 0)
     */
    @Test
    public void testComputeReplicaStatusVersionError() {
        SystemInfoService infoService = new SystemInfoService();
        Backend backend = new Backend(backendId, "127.0.0.1", 9050);
        backend.setAlive(true);
        infoService.addBackend(backend);

        // Case 1: Replica version < visible version
        Replica replica = new Replica(1L, backendId, 5L, schemaHash, 0L, 0L,
                Replica.ReplicaState.NORMAL, -1L, -1L);
        ReplicaStatus status = replica.computeReplicaStatus(infoService, 10L, schemaHash);
        Assertions.assertEquals(ReplicaStatus.VERSION_ERROR, status);

        // Case 2: Replica has failed version
        Replica replica2 = new Replica(2L, backendId, 10L, schemaHash, 0L, 0L,
                Replica.ReplicaState.NORMAL, 8L, -1L);
        status = replica2.computeReplicaStatus(infoService, 10L, schemaHash);
        Assertions.assertEquals(ReplicaStatus.VERSION_ERROR, status);
    }

    /**
     * Test Replica.computeReplicaStatus() returns SCHEMA_ERROR status when:
     * - Schema hash does not match (and schema hash is not -1)
     */
    @Test
    public void testComputeReplicaStatusSchemaError() {
        SystemInfoService infoService = new SystemInfoService();
        Backend backend = new Backend(backendId, "127.0.0.1", 9050);
        backend.setAlive(true);
        infoService.addBackend(backend);

        Replica replica = new Replica(1L, backendId, 10L, 12345, 0L, 0L,
                Replica.ReplicaState.NORMAL, -1L, -1L);

        ReplicaStatus status = replica.computeReplicaStatus(infoService, 10L, 67890);
        Assertions.assertEquals(ReplicaStatus.SCHEMA_ERROR, status);

        // Test that -1 schema hash is treated as OK (not checked)
        Replica replica2 = new Replica(2L, backendId, 10L, -1, 0L, 0L,
                Replica.ReplicaState.NORMAL, -1L, -1L);
        status = replica2.computeReplicaStatus(infoService, 10L, 67890);
        Assertions.assertEquals(ReplicaStatus.OK, status);
    }

    /**
     * Test that chooseReplica correctly chooses a healthy replica and skips bad replicas.
     * This test creates a tablet with multiple replicas in different states and verifies
     * that BackupJob.prepareSnapshotTask() chooses only the healthy one.
     */
    @Test
    public void testChooseReplicaSkipsBadReplicas() {
        // Get the existing NodeMgr and modify its SystemInfoService
        NodeMgr existingNodeMgr = globalStateMgr.getNodeMgr();
        SystemInfoService infoService = Deencapsulation.getField(existingNodeMgr, "systemInfo");

        // Clear existing backends and add test-specific ones
        Map<Long, Backend> backends = Deencapsulation.getField(infoService, "idToBackendRef");
        backends.clear();

        // Setup multiple backends
        long backendId1 = 10001;
        long backendId2 = 10002;
        long backendId3 = 10003;
        long backendId4 = 10004;

        // Backend 1: not available (DEAD replica)
        Backend backend1 = new Backend(backendId1, "127.0.0.1", 9050);
        backend1.setAlive(false);
        infoService.addBackend(backend1);

        // Backend 2: available but replica has version error
        Backend backend2 = new Backend(backendId2, "127.0.0.2", 9050);
        backend2.setAlive(true);
        infoService.addBackend(backend2);

        // Backend 3: available and healthy (should be chosen)
        Backend backend3 = new Backend(backendId3, "127.0.0.3", 9050);
        backend3.setAlive(true);
        infoService.addBackend(backend3);

        // Backend 4: available but replica is marked as bad
        Backend backend4 = new Backend(backendId4, "127.0.0.4", 9050);
        backend4.setAlive(true);
        infoService.addBackend(backend4);

        // Create a tablet with multiple replicas
        LocalTablet tablet = new LocalTablet(tabletId);

        // Replica 1: DEAD (backend not available)
        Replica replica1 = new Replica(1L, backendId1, 10L, schemaHash, 0L, 0L,
                Replica.ReplicaState.NORMAL, -1L, -1L);

        // Replica 2: VERSION_ERROR (version too old)
        Replica replica2 = new Replica(2L, backendId2, 5L, schemaHash, 0L, 0L,
                Replica.ReplicaState.NORMAL, -1L, -1L);

        // Replica 3: OK (should be chosen)
        Replica replica3 = new Replica(3L, backendId3, 10L, schemaHash, 0L, 0L,
                Replica.ReplicaState.NORMAL, -1L, -1L);

        // Replica 4: DEAD (marked as bad)
        Replica replica4 = new Replica(4L, backendId4, 10L, schemaHash, 0L, 0L,
                Replica.ReplicaState.NORMAL, -1L, -1L);
        replica4.setBad(true);

        // Use reflection to add replicas to avoid TabletInvertedIndex issues
        List<Replica> replicas = Lists.newArrayList(replica1, replica2, replica3, replica4);
        Deencapsulation.setField(tablet, "replicas", replicas);
        Deencapsulation.setField(tablet, "immutableReplicas", Collections.unmodifiableList(replicas));

        // Test chooseReplica through reflection since it's private
        try {
            Method chooseReplicaMethod = BackupJob.class.getDeclaredMethod("chooseReplica",
                    LocalTablet.class, long.class, int.class);
            chooseReplicaMethod.setAccessible(true);

            Replica chosenReplica = (Replica) chooseReplicaMethod.invoke(job, tablet, 10L, schemaHash);

            // Should choose replica3 which is healthy
            Assertions.assertNotNull(chosenReplica);
            Assertions.assertEquals(3L, chosenReplica.getId());
            Assertions.assertEquals(backendId3, chosenReplica.getBackendId());
        } catch (Exception e) {
            e.printStackTrace();
            Assertions.fail("Failed to test chooseReplica: " + e.getMessage());
        }
    }

    /**
     * Test that chooseReplica returns null when no healthy replica exists.
     */
    @Test
    public void testChooseReplicaReturnsNullWhenNoHealthyReplica() {
        // Get the existing NodeMgr and modify its SystemInfoService
        NodeMgr existingNodeMgr = globalStateMgr.getNodeMgr();
        SystemInfoService infoService = Deencapsulation.getField(existingNodeMgr, "systemInfo");

        // Clear existing backends and add test-specific one
        Map<Long, Backend> backends = Deencapsulation.getField(infoService, "idToBackendRef");
        backends.clear();

        // Use a different backend ID to avoid conflicts
        long testBackendId = 20001;

        // Setup backend that is not available
        Backend backend = new Backend(testBackendId, "127.0.0.1", 9050);
        backend.setAlive(false);
        infoService.addBackend(backend);

        // Create a tablet with only bad replicas
        LocalTablet tablet = new LocalTablet(tabletId);

        // All replicas are DEAD
        Replica replica1 = new Replica(1L, testBackendId, 10L, schemaHash, 0L, 0L,
                Replica.ReplicaState.NORMAL, -1L, -1L);

        // Use reflection to add replicas to avoid TabletInvertedIndex issues
        List<Replica> replicas = Lists.newArrayList(replica1);
        Deencapsulation.setField(tablet, "replicas", replicas);
        Deencapsulation.setField(tablet, "immutableReplicas", Collections.unmodifiableList(replicas));

        // Test chooseReplica through reflection
        try {
            Method chooseReplicaMethod = BackupJob.class.getDeclaredMethod("chooseReplica",
                    LocalTablet.class, long.class, int.class);
            chooseReplicaMethod.setAccessible(true);

            Replica chosenReplica = (Replica) chooseReplicaMethod.invoke(job, tablet, 10L, schemaHash);

            // Should return null when no healthy replica exists
            Assertions.assertNull(chosenReplica);
        } catch (Exception e) {
            e.printStackTrace();
            Assertions.fail("Failed to test chooseReplica: " + e.getMessage());
        }
    }

    /**
     * Test that prepareSnapshotTask fails with proper error when no healthy replica exists.
     * This ensures the bug fix properly handles the case where all replicas are bad.
     */
    @Test
    public void testPrepareSnapshotTaskFailsWhenNoHealthyReplica() {
        // Get the existing NodeMgr and modify its SystemInfoService
        NodeMgr existingNodeMgr = globalStateMgr.getNodeMgr();
        SystemInfoService infoService = Deencapsulation.getField(existingNodeMgr, "systemInfo");

        // Clear existing backends and add test-specific one
        Map<Long, Backend> backends = Deencapsulation.getField(infoService, "idToBackendRef");
        backends.clear();

        // Setup backend that is not available
        Backend backend = new Backend(backendId, "127.0.0.1", 9050);
        backend.setAlive(false);
        infoService.addBackend(backend);

        // Get the table and its components
        // Note: UnitTestUtil creates partition with physical partition ID = partId + 100
        OlapTable table = (OlapTable) db.getTable(tblId);
        PhysicalPartition partition = table.getPhysicalPartition(partId + 100);
        MaterializedIndex index = partition.getIndex(idxId);
        LocalTablet tablet = (LocalTablet) index.getTablet(tabletId);

        // Test prepareSnapshotTask through reflection
        try {
            Method prepareSnapshotTaskMethod = BackupJob.class.getDeclaredMethod("prepareSnapshotTask",
                    PhysicalPartition.class, com.starrocks.catalog.Table.class,
                    com.starrocks.catalog.Tablet.class, MaterializedIndex.class,
                    long.class, int.class);
            prepareSnapshotTaskMethod.setAccessible(true);

            // Before calling prepareSnapshotTask, job should be OK
            Assertions.assertEquals(Status.OK, job.getStatus());

            prepareSnapshotTaskMethod.invoke(job, partition, table, tablet, index, version, schemaHash);

            // After calling with no healthy replica, job status should be error
            Assertions.assertNotEquals(Status.OK, job.getStatus());
            Assertions.assertTrue(job.getStatus().getErrMsg().contains("failed to choose replica"));
        } catch (Exception e) {
            e.printStackTrace();
            Assertions.fail("Failed to test prepareSnapshotTask: " + e.getMessage());
        }
    }

    /**
     * Test that chooseReplica chooses replicas in order by replica ID.
     * This ensures deterministic behavior in backup job.
     */
    @Test
    public void testChooseReplicaOrderByReplicaId() {
        // Get the existing NodeMgr and modify its SystemInfoService
        NodeMgr existingNodeMgr = globalStateMgr.getNodeMgr();
        SystemInfoService infoService = Deencapsulation.getField(existingNodeMgr, "systemInfo");

        // Clear existing backends and add test-specific ones
        Map<Long, Backend> backends = Deencapsulation.getField(infoService, "idToBackendRef");
        backends.clear();

        // Setup multiple healthy backends
        long backendId1 = 10001;
        long backendId2 = 10002;
        long backendId3 = 10003;

        Backend backend1 = new Backend(backendId1, "127.0.0.1", 9050);
        backend1.setAlive(true);
        infoService.addBackend(backend1);

        Backend backend2 = new Backend(backendId2, "127.0.0.2", 9050);
        backend2.setAlive(true);
        infoService.addBackend(backend2);

        Backend backend3 = new Backend(backendId3, "127.0.0.3", 9050);
        backend3.setAlive(true);
        infoService.addBackend(backend3);

        // Create a tablet with multiple healthy replicas (add in non-sorted order)
        LocalTablet tablet = new LocalTablet(tabletId);

        // Create replicas in non-sorted order: 3, 1, 2
        Replica replica3 = new Replica(30L, backendId3, 10L, schemaHash, 0L, 0L,
                Replica.ReplicaState.NORMAL, -1L, -1L);

        Replica replica1 = new Replica(10L, backendId1, 10L, schemaHash, 0L, 0L,
                Replica.ReplicaState.NORMAL, -1L, -1L);

        Replica replica2 = new Replica(20L, backendId2, 10L, schemaHash, 0L, 0L,
                Replica.ReplicaState.NORMAL, -1L, -1L);

        // Use reflection to add replicas to avoid TabletInvertedIndex issues
        List<Replica> replicas = Lists.newArrayList(replica3, replica1, replica2);
        Deencapsulation.setField(tablet, "replicas", replicas);
        Deencapsulation.setField(tablet, "immutableReplicas", Collections.unmodifiableList(replicas));

        // Test chooseReplica through reflection
        try {
            Method chooseReplicaMethod = BackupJob.class.getDeclaredMethod("chooseReplica",
                    LocalTablet.class, long.class, int.class);
            chooseReplicaMethod.setAccessible(true);

            Replica chosenReplica = (Replica) chooseReplicaMethod.invoke(job, tablet, 10L, schemaHash);

            // Should choose replica with smallest ID (replica1 with ID 10)
            Assertions.assertNotNull(chosenReplica);
            Assertions.assertEquals(10L, chosenReplica.getId());
            Assertions.assertEquals(backendId1, chosenReplica.getBackendId());
        } catch (Exception e) {
            e.printStackTrace();
            Assertions.fail("Failed to test chooseReplica: " + e.getMessage());
        }
    }

    private BackupJob replayFromEditLog(BackupJob source) {
        String json = GsonUtils.GSON.toJson(source, AbstractJob.class);
        BackupJob replayed = (BackupJob) GsonUtils.GSON.fromJson(json, AbstractJob.class);
        replayed.setGlobalStateMgr(globalStateMgr);
        return replayed;
    }

    private BackupJob replayedPendingJob() {
        AgentTaskQueue.clearAllTasks();
        return replayFromEditLog(job);
    }

    private SnapshotTask onlySnapshotTask() {
        AgentTask task = AgentTaskQueue.getTask(backendId, TTaskType.MAKE_SNAPSHOT, tabletId);
        Assertions.assertTrue(task instanceof SnapshotTask);
        return (SnapshotTask) task;
    }

    // TC-111
    @Test
    public void testReplayedPendingJobLeavesPending() {
        BackupJob replayed = replayedPendingJob();
        Assertions.assertEquals(BackupJobState.PENDING, replayed.getState());

        replayed.run();

        Assertions.assertTrue(replayed.getStatus().ok());
        Assertions.assertEquals(BackupJobState.SNAPSHOTING, replayed.getState());
        Assertions.assertEquals(1, AgentTaskQueue.getTaskNum());
        Assertions.assertEquals(replayed.getJobId(), onlySnapshotTask().getJobId());
    }

    // TC-112
    @Test
    public void testReplayedPendingJobReachesUploadSnapshot() {
        BackupJob replayed = replayedPendingJob();
        replayed.run();
        Assertions.assertEquals(BackupJobState.SNAPSHOTING, replayed.getState());

        SnapshotTask snapshotTask = onlySnapshotTask();
        TFinishTaskRequest request = new TFinishTaskRequest(new TBackend("", 0, 1), TTaskType.MAKE_SNAPSHOT,
                snapshotTask.getSignature(), new TStatus(TStatusCode.OK));
        request.setSnapshot_files(Lists.newArrayList("1.dat", "1.idx", "1.hdr"));
        request.setSnapshot_path("/path/to/snapshot");
        Assertions.assertTrue(replayed.finishTabletSnapshotTask(snapshotTask, request));
        replayed.run();

        Assertions.assertTrue(replayed.getStatus().ok());
        Assertions.assertEquals(BackupJobState.UPLOAD_SNAPSHOT, replayed.getState());
        Map<Long, SnapshotInfo> snapshotInfos = Deencapsulation.getField(replayed, "snapshotInfos");
        Assertions.assertEquals(1, snapshotInfos.size());
        Assertions.assertTrue(snapshotInfos.containsKey(tabletId));
    }

    // TC-114
    @Test
    public void testReplayedPendingJobCancelledWhenTableDropped() {
        BackupJob replayed = replayedPendingJob();
        new Expectations(localMetastore) {
            {
                localMetastore.getTable("testDb", "testTable");
                minTimes = 0;
                result = null;
            }
        };

        replayed.run();

        Assertions.assertEquals(Status.ErrCode.NOT_FOUND, replayed.getStatus().getErrCode());
        Assertions.assertEquals(BackupJobState.CANCELLED, replayed.getState());
        Assertions.assertEquals(0, AgentTaskQueue.getTaskNum());
    }

    // TC-115
    @Test
    public void testReplayedPendingJobSendsSnapshotTasksOnce() {
        BackupJob replayed = replayedPendingJob();
        long counterBefore = MetricRepo.COUNTER_UNFINISHED_BACKUP_JOB.getValue();

        replayed.run();
        long jobId = replayed.getJobId();
        SnapshotTask firstTask = onlySnapshotTask();
        replayed.run();

        Assertions.assertEquals(BackupJobState.SNAPSHOTING, replayed.getState());
        Assertions.assertEquals(jobId, replayed.getJobId());
        Assertions.assertEquals(1, AgentTaskQueue.getTaskNum());
        Assertions.assertSame(firstTask, onlySnapshotTask());
        Assertions.assertEquals(counterBefore + 1, MetricRepo.COUNTER_UNFINISHED_BACKUP_JOB.getValue());
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
        }
    }

    private BackupJob newTableJob(String label) {
        List<TableRefPersist> tableRefs = Lists.newArrayList();
        tableRefs.add(new TableRefPersist(new TableName(UnitTestUtil.DB_NAME, UnitTestUtil.TABLE_NAME), null));
        return new BackupJob(label, dbId, UnitTestUtil.DB_NAME, tableRefs, 13600 * 1000, globalStateMgr, repo.getId());
    }

    private BackupJob roundTrip(BackupJob source) {
        BackupJob copy = GsonUtils.GSON.fromJson(GsonUtils.GSON.toJson(source), BackupJob.class);
        copy.setGlobalStateMgr(globalStateMgr);
        return copy;
    }

    // TC-130
    @Test
    public void testFinishedJobDeletesLocalJobDir() {
        runToUploadInfo(job);
        Path jobDir = job.getLocalJobDirPath();
        Assertions.assertTrue(Files.isDirectory(jobDir));

        job.run();

        Assertions.assertEquals(BackupJobState.FINISHED, job.getState());
        Assertions.assertFalse(Files.exists(jobDir));
        Assertions.assertTrue(Files.isDirectory(BackupHandler.BACKUP_ROOT_DIR));
    }

    // TC-131
    @Test
    public void testFailedInfoUploadKeepsFilesUntilRetrySucceeds() {
        AtomicBoolean failInfoUpload = new AtomicBoolean(true);
        new MockUp<Repository>() {
            @Mock
            Status upload(String localFilePath, String remoteFilePath) {
                boolean isJobInfo = new File(localFilePath).getName().startsWith(Repository.PREFIX_JOB_INFO);
                if (isJobInfo && failInfoUpload.get()) {
                    return new Status(Status.ErrCode.COMMON_ERROR, "injected upload failure");
                }
                return Status.OK;
            }
        };
        runToUploadInfo(job);
        Path jobDir = job.getLocalJobDirPath();

        job.run();

        Assertions.assertEquals(BackupJobState.UPLOAD_INFO, job.getState());
        Assertions.assertFalse(job.getStatus().ok());
        Assertions.assertTrue(new File(job.getLocalMetaInfoFilePath()).exists());
        Assertions.assertTrue(new File(job.getLocalJobInfoFilePath()).exists());

        failInfoUpload.set(false);
        job.run();

        Assertions.assertEquals(BackupJobState.FINISHED, job.getState());
        Assertions.assertFalse(Files.exists(jobDir));
    }

    // TC-132
    @Test
    public void testCancelAndTimeoutInUploadInfoDeleteLocalJobDir() {
        runToUploadInfo(job);
        Path cancelledDir = job.getLocalJobDirPath();
        Assertions.assertTrue(Files.isDirectory(cancelledDir));

        job.cancel();

        Assertions.assertEquals(BackupJobState.CANCELLED, job.getState());
        Assertions.assertFalse(Files.exists(cancelledDir));

        BackupJob timedOut = newTableJob("label-timeout");
        runToUploadInfo(timedOut);
        Path timedOutDir = timedOut.getLocalJobDirPath();
        Assertions.assertTrue(Files.isDirectory(timedOutDir));
        Deencapsulation.setField(timedOut, "timeoutMs", -1L);

        timedOut.run();

        Assertions.assertEquals(BackupJobState.CANCELLED, timedOut.getState());
        Assertions.assertFalse(Files.exists(timedOutDir));
    }

    // TC-133
    @Test
    public void testRoundTrippedJobDeletesDirOfMetaInfoFile() {
        runToUploadInfo(job);
        Path jobDir = job.getLocalJobDirPath();
        BackupJob toCancel = roundTrip(job);
        Assertions.assertNull(toCancel.getLocalJobDirPath());
        Assertions.assertEquals(jobDir.toAbsolutePath(), Paths.get(job.getLocalMetaInfoFilePath()).getParent());

        toCancel.cancel();

        Assertions.assertEquals(BackupJobState.CANCELLED, toCancel.getState());
        Assertions.assertFalse(Files.exists(jobDir));

        BackupJob second = newTableJob("label-second");
        runToUploadInfo(second);
        Path viewDir = second.getLocalJobDirPath();
        BackupJob toFinish = roundTrip(second);
        Assertions.assertNull(toFinish.getLocalJobDirPath());

        toFinish.run();

        Assertions.assertEquals(BackupJobState.FINISHED, toFinish.getState());
        Assertions.assertFalse(Files.exists(viewDir));
    }

    // TC-134
    @Test
    public void testFinishedJobDeletesNothingOutsideBackupRoot() throws IOException {
        Path outside = Files.createTempDirectory("outside_backup_root");
        try {
            Path outsideMeta = Files.createFile(outside.resolve(Repository.FILE_META_INFO));
            Path outsideInfo = Files.createFile(outside.resolve(Repository.PREFIX_JOB_INFO + "1"));

            runToUploadInfo(job);
            Path realDir = job.getLocalJobDirPath();
            Deencapsulation.setField(job, "localJobDirPath", null);
            Deencapsulation.setField(job, "localMetaInfoFilePath", outsideMeta.toString());
            Deencapsulation.setField(job, "localJobInfoFilePath", outsideInfo.toString());
            job.run();
            Assertions.assertEquals(BackupJobState.FINISHED, job.getState());
            Assertions.assertTrue(Files.exists(outsideMeta));
            Assertions.assertTrue(Files.exists(outsideInfo));

            BackupJob second = newTableJob("label-second");
            runToUploadInfo(second);
            Path viewDir = second.getLocalJobDirPath();
            Deencapsulation.setField(second, "localJobDirPath", outside);
            second.run();
            Assertions.assertEquals(BackupJobState.FINISHED, second.getState());
            Assertions.assertTrue(Files.exists(outsideMeta));
            Assertions.assertTrue(Files.exists(outsideInfo));

            deleteTree(realDir);
            deleteTree(viewDir);
        } finally {
            deleteTree(outside);
        }
    }
}
