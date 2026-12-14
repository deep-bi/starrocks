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
//   https://github.com/apache/incubator-doris/blob/master/fe/fe-core/src/test/java/org/apache/doris/backup/BackupHandlerTest.java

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
import com.google.common.collect.Sets;
import com.google.common.util.concurrent.Uninterruptibles;
import com.starrocks.analysis.FunctionName;
import com.starrocks.analysis.LabelName;
import com.starrocks.analysis.TableName;
import com.starrocks.analysis.TableRef;
import com.starrocks.catalog.BrokerMgr;
import com.starrocks.catalog.Catalog;
import com.starrocks.catalog.Database;
import com.starrocks.catalog.Function;
import com.starrocks.catalog.MaterializedIndex;
import com.starrocks.catalog.MaterializedIndex.IndexExtState;
import com.starrocks.catalog.OlapTable;
import com.starrocks.catalog.Partition;
import com.starrocks.catalog.Table;
import com.starrocks.catalog.Tablet;
import com.starrocks.catalog.TabletInvertedIndex;
import com.starrocks.catalog.Type;
import com.starrocks.common.AnalysisException;
import com.starrocks.common.Config;
import com.starrocks.common.DdlException;
import com.starrocks.common.ExceptionChecker;
import com.starrocks.metric.LongCounterMetric;
import com.starrocks.metric.Metric;
import com.starrocks.metric.MetricRepo;
import com.starrocks.persist.EditLog;
import com.starrocks.persist.ImageWriter;
import com.starrocks.persist.metablock.SRMetaBlockReader;
import com.starrocks.persist.metablock.SRMetaBlockReaderV2;
import com.starrocks.qe.ConnectContext;
import com.starrocks.qe.DDLStmtExecutor;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.server.LocalMetastore;
import com.starrocks.sql.analyzer.BackupRestoreAnalyzer;
import com.starrocks.sql.analyzer.SemanticException;
import com.starrocks.sql.ast.AbstractBackupStmt;
import com.starrocks.sql.ast.BackupStmt;
import com.starrocks.sql.ast.CancelBackupStmt;
import com.starrocks.sql.ast.CreateRepositoryStmt;
import com.starrocks.sql.ast.DropRepositoryStmt;
import com.starrocks.sql.ast.DropSnapshotStmt;
import com.starrocks.sql.ast.FunctionRef;
import com.starrocks.sql.ast.RestoreStmt;
import com.starrocks.sql.common.AuditEncryptionChecker;
import com.starrocks.sql.parser.NodePosition;
import com.starrocks.task.DirMoveTask;
import com.starrocks.task.DownloadTask;
import com.starrocks.task.SnapshotTask;
import com.starrocks.task.UploadTask;
import com.starrocks.thrift.TFinishTaskRequest;
import com.starrocks.thrift.TSnapshotRequest;
import com.starrocks.thrift.TStatus;
import com.starrocks.thrift.TStatusCode;
import com.starrocks.utframe.UtFrameUtils;
import mockit.Delegate;
import mockit.Expectations;
import mockit.Mock;
import mockit.MockUp;
import mockit.Mocked;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

public class BackupHandlerTest {

    private BackupHandler handler;

    private Database db;

    private long idGen = 0;

    private File rootDir;

    private String tmpPath = "./tmp" + System.currentTimeMillis();

    private TabletInvertedIndex invertedIndex = new TabletInvertedIndex();

    private String brokerName = "broker";

    private static final String BACKUP_TIMESTAMP = "2018-08-08-08-08-08";

    // the snapshots in repository 'repo' of setUpRepositoryWithSnapshots, by name: the backup timestamp of the job
    // info and the meta. All are backups of snapshotTable
    private final Map<String, String> snapshotTimestamps = Maps.newHashMap();
    private final Map<String, BackupMeta> snapshotMetas = Maps.newHashMap();
    private OlapTable snapshotTable;

    // runs at the start of each snapshot info read of setUpRepositoryWithSnapshots
    private Runnable beforeSnapshotInfoRead = () -> { };
    // runs at the end of each snapshot info read of setUpRepositoryWithSnapshots that finds the backup
    private Runnable afterSnapshotInfoRead = () -> { };
    // the snapshot info reads of setUpRepositoryWithSnapshots
    private final AtomicInteger snapshotInfoReads = new AtomicInteger();
    // the snapshot info reads of setUpRepositoryWithSnapshots by a thread that holds the submission lock
    private final AtomicInteger snapshotInfoReadsUnderLock = new AtomicInteger();
    // the submission lock of handler, set by setUpRepositoryWithSnapshots
    private ReentrantLock submissionLock;
    // runs at the start of each snapshot delete of setUpRepositoryWithSnapshots
    private Runnable beforeSnapshotDelete = () -> { };
    // deletes of these snapshots remove them and then fail, like a delete that stops part way
    private final Set<String> failingSnapshotDeletes = Sets.newHashSet();

    // runs the statements that wait for the submission lock
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    // set by setUpRepositoryWithSnapshots, which sets up a persist test that done() tears down
    private boolean persistTestSetUp = false;

    private void initMetrics() {
        MetricRepo.COUNTER_UNFINISHED_BACKUP_JOB = new LongCounterMetric("unfinished_backup_job", Metric.MetricUnit.REQUESTS,
                "current unfinished backup job");
        MetricRepo.COUNTER_UNFINISHED_RESTORE_JOB = new LongCounterMetric("unfinished_restore_job", Metric.MetricUnit.REQUESTS,
                "current unfinished restore job");
    }

    private void setUpMocker(GlobalStateMgr globalStateMgr, BrokerMgr brokerMgr, EditLog editLog) {
        Config.tmp_dir = tmpPath;
        rootDir = new File(Config.tmp_dir);
        rootDir.mkdirs();

        initMetrics();

        try {
            db = CatalogMocker.mockDb();
        } catch (AnalysisException e) {
            e.printStackTrace();
            Assertions.fail();
        }

        new Expectations() {
            {
                GlobalStateMgr.getCurrentState();
                minTimes = 0;
                result = globalStateMgr;

                globalStateMgr.getBrokerMgr();
                minTimes = 0;
                result = brokerMgr;

                globalStateMgr.getNextId();
                minTimes = 0;
                result = idGen++;

                globalStateMgr.getEditLog();
                minTimes = 0;
                result = editLog;

                globalStateMgr.getTabletInvertedIndex();
                minTimes = 0;
                result = invertedIndex;
            }
        };
    }

    @AfterEach
    public void done() throws Exception {
        executor.shutdownNow();
        if (rootDir != null) {
            try {
                Files.walk(Paths.get(Config.tmp_dir),
                                FileVisitOption.FOLLOW_LINKS).sorted(Comparator.reverseOrder()).map(Path::toFile)
                        .forEach(File::delete);
            } catch (IOException e) {
                // TODO Auto-generated catch block
                e.printStackTrace();
            }
        }
        if (persistTestSetUp) {
            UtFrameUtils.tearDownForPersisTest();
        }
        // Each RESTORE removes its snapshot info reads, whether it registers its job, fails or reads again
        if (handler != null) {
            Assertions.assertEquals(Set.of(), snapshotInfoReadsOf(handler));
        }
    }

    @Test
    public void testInit(@Mocked GlobalStateMgr globalStateMgr, @Mocked BrokerMgr brokerMgr, @Mocked EditLog editLog) {
        setUpMocker(globalStateMgr, brokerMgr, editLog);
        BackupHandler handler = new BackupHandler(globalStateMgr);
        handler.runAfterCatalogReady();

        File backupDir = new File(BackupHandler.BACKUP_ROOT_DIR.toString());
        Assertions.assertTrue(backupDir.exists());
    }

    @Test
    public void testCreateAndDropRepository(
            @Mocked GlobalStateMgr globalStateMgr, @Mocked BrokerMgr brokerMgr, @Mocked EditLog editLog) throws Exception {
        setUpMocker(globalStateMgr, brokerMgr, editLog);
        new Expectations() {
            {
                editLog.logCreateRepository((Repository) any);
                minTimes = 0;
                result = new Delegate() {
                    public void logCreateRepository(Repository repo) {

                    }
                };

                editLog.logDropRepository(anyString);
                minTimes = 0;
                result = new Delegate() {
                    public void logDropRepository(String repoName) {

                    }
                };

                globalStateMgr.getLocalMetastore().getDb(anyLong);
                minTimes = 0;
                result = db;
            }
        };

        new MockUp<Repository>() {
            @Mock
            public Status initRepository() {
                return Status.OK;
            }

            @Mock
            public Status listSnapshots(List<String> snapshotNames) {
                snapshotNames.add("ss2");
                return Status.OK;
            }

            @Mock
            public Status getSnapshotInfoFile(String label, String backupTimestamp, List<BackupJobInfo> infos) {
                OlapTable tbl = (OlapTable) GlobalStateMgr.getCurrentState().getLocalMetastore()
                        .getTable(db.getFullName(), CatalogMocker.TEST_TBL_NAME);
                List<Table> tbls = Lists.newArrayList();
                tbls.add(tbl);
                Map<Long, SnapshotInfo> snapshotInfos = Maps.newHashMap();
                for (Partition part : tbl.getPartitions()) {
                    for (MaterializedIndex idx : part.getDefaultPhysicalPartition()
                            .getMaterializedIndices(IndexExtState.VISIBLE)) {
                        for (Tablet tablet : idx.getTablets()) {
                            List<String> files = Lists.newArrayList();
                            SnapshotInfo sinfo = new SnapshotInfo(db.getId(), tbl.getId(), part.getId(), idx.getId(),
                                    tablet.getId(), -1, 0, "./path", files);
                            snapshotInfos.put(tablet.getId(), sinfo);
                        }
                    }
                }

                BackupJobInfo info = BackupJobInfo.fromCatalog(System.currentTimeMillis(),
                        "ss2", CatalogMocker.TEST_DB_NAME,
                        CatalogMocker.TEST_DB_ID, tbls, snapshotInfos);
                infos.add(info);
                return Status.OK;
            }

            @Mock
            public Status getSnapshotMetaFile(String label, List<BackupMeta> backupMetas, int metaVersion,
                                              int starrocksMetaVersion) {
                // RESTORE is refused when the backup meta can not be read
                backupMetas.add(new BackupMeta(Lists.newArrayList(GlobalStateMgr.getCurrentState().getLocalMetastore()
                        .getTable(db.getFullName(), CatalogMocker.TEST_TBL_NAME))));
                return Status.OK;
            }
        };

        new Expectations() {
            {
                brokerMgr.containsBroker(anyString);
                minTimes = 0;
                result = true;
            }
        };

        new Expectations() {
            {
                GlobalStateMgr.getCurrentState();
                minTimes = 0;
                result = globalStateMgr;

                globalStateMgr.getBrokerMgr();
                minTimes = 0;
                result = brokerMgr;

                globalStateMgr.getNextId();
                minTimes = 0;
                result = idGen++;

                globalStateMgr.getEditLog();
                minTimes = 0;
                result = editLog;

                globalStateMgr.getTabletInvertedIndex();
                minTimes = 0;
                result = invertedIndex;
            }
        };

        new MockUp<LocalMetastore>() {
            Database database = CatalogMocker.mockDb();

            @Mock
            public Database getDb(String dbName) {
                return database;
            }

            @Mock
            public Table getTable(String dbName, String tblName) {
                return database.getTable(tblName);
            }
        };

        // add repo
        BackupHandler handler = new BackupHandler(globalStateMgr);
        CreateRepositoryStmt stmt = new CreateRepositoryStmt(false, "repo", "broker", "bos://location",
                Maps.newHashMap());
        try {
            handler.createRepository(stmt);
        } catch (DdlException e) {
            e.printStackTrace();
            Assertions.fail();
        }

        // process backup
        List<TableRef> tblRefs = Lists.newArrayList();
        tblRefs.add(new TableRef(new TableName(CatalogMocker.TEST_DB_NAME, CatalogMocker.TEST_TBL_NAME), null));
        BackupStmt backupStmt = new BackupStmt(new LabelName(CatalogMocker.TEST_DB_NAME, "label1"), "repo", tblRefs,
                                               Lists.newArrayList(), null, null, false, "", null);
        try {
            handler.process(backupStmt);
        } catch (DdlException e1) {
            e1.printStackTrace();
            Assertions.fail();
        }

        // handleFinishedSnapshotTask
        BackupJob backupJob = (BackupJob) handler.getJob(CatalogMocker.TEST_DB_ID);
        SnapshotTask snapshotTask = new SnapshotTask(null, 0, 0, backupJob.getJobId(), CatalogMocker.TEST_DB_ID,
                0, 0, 0, 0, 0, 0, 1, false);
        TFinishTaskRequest request = new TFinishTaskRequest();
        List<String> snapshotFiles = Lists.newArrayList();
        request.setSnapshot_files(snapshotFiles);
        request.setSnapshot_path("./snapshot/path");
        request.setTask_status(new TStatus(TStatusCode.OK));
        handler.handleFinishedSnapshotTask(snapshotTask, request);

        // handleFinishedSnapshotUploadTask
        Map<String, String> srcToDestPath = Maps.newHashMap();
        UploadTask uploadTask = new UploadTask(null, 0, 0, backupJob.getJobId(), CatalogMocker.TEST_DB_ID,
                srcToDestPath, null, null);
        request = new TFinishTaskRequest();
        Map<Long, List<String>> tabletFiles = Maps.newHashMap();
        request.setTablet_files(tabletFiles);
        request.setTask_status(new TStatus(TStatusCode.OK));
        handler.handleFinishedSnapshotUploadTask(uploadTask, request);

        // cancel backup
        try {
            handler.cancel(new CancelBackupStmt(CatalogMocker.TEST_DB_NAME, false));
        } catch (DdlException e1) {
            e1.printStackTrace();
            Assertions.fail();
        }

        // process primary key table backup
        List<TableRef> tblRefs1 = Lists.newArrayList();
        tblRefs1.add(new TableRef(new TableName(CatalogMocker.TEST_DB_NAME, CatalogMocker.TEST_TBL3_NAME), null));
        BackupStmt backupStmt1 =
                    new BackupStmt(new LabelName(CatalogMocker.TEST_DB_NAME, "label2"), "repo", tblRefs1, Lists.newArrayList(),
                                null, null, false, "", null);
        try {
            handler.process(backupStmt1);
        } catch (DdlException e1) {
            e1.printStackTrace();
            Assertions.fail();
        }

        // handleFinishedSnapshotTask
        BackupJob backupJob1 = (BackupJob) handler.getJob(CatalogMocker.TEST_DB_ID);
        SnapshotTask snapshotTask1 = new SnapshotTask(null, 0, 0, backupJob1.getJobId(), CatalogMocker.TEST_DB_ID,
                0, 0, 0, 0, 0, 0, 1, false);
        TFinishTaskRequest request1 = new TFinishTaskRequest();
        List<String> snapshotFiles1 = Lists.newArrayList();
        request1.setSnapshot_files(snapshotFiles1);
        request1.setSnapshot_path("./snapshot/path1");
        request1.setTask_status(new TStatus(TStatusCode.OK));
        handler.handleFinishedSnapshotTask(snapshotTask1, request1);

        // handleFinishedSnapshotUploadTask
        Map<String, String> srcToDestPath1 = Maps.newHashMap();
        UploadTask uploadTask1 = new UploadTask(null, 0, 0, backupJob1.getJobId(), CatalogMocker.TEST_DB_ID,
                srcToDestPath1, null, null);
        request1 = new TFinishTaskRequest();
        Map<Long, List<String>> tabletFiles1 = Maps.newHashMap();
        request1.setTablet_files(tabletFiles1);
        request1.setTask_status(new TStatus(TStatusCode.OK));
        handler.handleFinishedSnapshotUploadTask(uploadTask1, request1);

        // cancel backup
        try {
            handler.cancel(new CancelBackupStmt(CatalogMocker.TEST_DB_NAME, false));
        } catch (DdlException e1) {
            e1.printStackTrace();
            Assertions.fail();
        }

        // process BACKUP ALL EXTERNAL CATALOGS - regression: must not NPE when db is null
        Set<AbstractBackupStmt.BackupObjectType> externalAllMarker = Sets.newHashSet();
        externalAllMarker.add(AbstractBackupStmt.BackupObjectType.EXTERNAL_CATALOG);
        BackupStmt backupAllCatalogsStmt = new BackupStmt(
                new LabelName(null, "label_ext_catalog"), "repo",
                Lists.newArrayList(), Lists.newArrayList(), null,
                externalAllMarker, false, "", null, NodePosition.ZERO);
        try {
            handler.process(backupAllCatalogsStmt);
        } catch (DdlException e1) {
            e1.printStackTrace();
            Assertions.fail();
        }
        // cancel the external-catalog backup so it does not block dropRepository at the end of the test
        try {
            handler.cancel(new CancelBackupStmt(null, false, true));
        } catch (DdlException e1) {
            e1.printStackTrace();
            Assertions.fail();
        }

        // process restore
        List<TableRef> tblRefs2 = Lists.newArrayList();
        tblRefs2.add(new TableRef(new TableName(CatalogMocker.TEST_DB_NAME, CatalogMocker.TEST_TBL_NAME), null));
        Map<String, String> properties = Maps.newHashMap();
        properties.put("backup_timestamp", "2018-08-08-08-08-08");
        RestoreStmt restoreStmt = new RestoreStmt(new LabelName(CatalogMocker.TEST_DB_NAME, "ss2"), "repo", tblRefs2,
                    Lists.newArrayList(), null, null, false, "", properties);
        try {
            BackupRestoreAnalyzer.analyze(restoreStmt, new ConnectContext());
        } catch (SemanticException e2) {
            e2.printStackTrace();
            Assertions.fail();
        }

        try {
            handler.process(restoreStmt);
        } catch (DdlException e1) {
            e1.printStackTrace();
            Assertions.fail();
        }

        // handleFinishedSnapshotTask
        RestoreJob restoreJob = (RestoreJob) handler.getJob(CatalogMocker.TEST_DB_ID);
        snapshotTask = new SnapshotTask(null, 0, 0, restoreJob.getJobId(), CatalogMocker.TEST_DB_ID,
                0, 0, 0, 0, 0, 0, 1, true);
        request = new TFinishTaskRequest();
        request.setSnapshot_path("./snapshot/path");
        request.setTask_status(new TStatus(TStatusCode.OK));
        handler.handleFinishedSnapshotTask(snapshotTask, request);

        // handleDownloadSnapshotTask
        DownloadTask downloadTask = new DownloadTask(null, 0, 0, restoreJob.getJobId(), CatalogMocker.TEST_DB_ID,
                srcToDestPath, null, null);
        request = new TFinishTaskRequest();
        List<Long> downloadedTabletIds = Lists.newArrayList();
        request.setDownloaded_tablet_ids(downloadedTabletIds);
        request.setTask_status(new TStatus(TStatusCode.OK));
        handler.handleDownloadSnapshotTask(downloadTask, request);

        // handleDirMoveTask
        DirMoveTask dirMoveTask = new DirMoveTask(null, 0, 0, restoreJob.getJobId(), CatalogMocker.TEST_DB_ID, 0, 0, 0,
                0, "", 0, true);
        request = new TFinishTaskRequest();
        request.setTask_status(new TStatus(TStatusCode.OK));
        handler.handleDirMoveTask(dirMoveTask, request);

        new MockUp<ConnectContext>() {
            @Mock
            GlobalStateMgr getGlobalStateMgr() {
                return globalStateMgr;
            }
        };
        new MockUp<GlobalStateMgr>() {
            @Mock
            BackupHandler getBackupHandler() {
                return handler;
            }
        };
        // cancel restore
        handler.cancel(new CancelBackupStmt(CatalogMocker.TEST_DB_NAME, true));

        // process primary key table restore
        List<TableRef> tblRefs3 = Lists.newArrayList();
        tblRefs3.add(new TableRef(new TableName(CatalogMocker.TEST_DB_NAME, CatalogMocker.TEST_TBL_NAME), null));
        Map<String, String> properties1 = Maps.newHashMap();
        properties1.put("backup_timestamp", "2018-08-08-08-08-08");
        RestoreStmt restoreStmt1 = new RestoreStmt(new LabelName(CatalogMocker.TEST_DB_NAME, "label2"), "repo", tblRefs3,
                    Lists.newArrayList(), null, null, false, "", properties1);
        try {
            BackupRestoreAnalyzer.analyze(restoreStmt1, new ConnectContext());
        } catch (SemanticException e2) {
            e2.printStackTrace();
            Assertions.fail();
        }

        try {
            handler.process(restoreStmt1);
        } catch (DdlException e1) {
            e1.printStackTrace();
            Assertions.fail();
        }

        // handleFinishedSnapshotTask
        RestoreJob restoreJob1 = (RestoreJob) handler.getJob(CatalogMocker.TEST_DB_ID);
        snapshotTask1 = new SnapshotTask(null, 0, 0, restoreJob1.getJobId(), CatalogMocker.TEST_DB_ID,
                0, 0, 0, 0, 0, 0, 1, true);
        request1 = new TFinishTaskRequest();
        request1.setSnapshot_path("./snapshot/path1");
        request1.setTask_status(new TStatus(TStatusCode.OK));
        handler.handleFinishedSnapshotTask(snapshotTask1, request1);

        // handleDownloadSnapshotTask
        DownloadTask downloadTask1 = new DownloadTask(null, 0, 0, restoreJob1.getJobId(), CatalogMocker.TEST_DB_ID,
                srcToDestPath1, null, null);
        request1 = new TFinishTaskRequest();
        List<Long> downloadedTabletIds1 = Lists.newArrayList();
        request1.setDownloaded_tablet_ids(downloadedTabletIds1);
        request1.setTask_status(new TStatus(TStatusCode.OK));
        handler.handleDownloadSnapshotTask(downloadTask1, request1);

        // handleDirMoveTask
        DirMoveTask dirMoveTask1 = new DirMoveTask(null, 0, 0, restoreJob1.getJobId(), CatalogMocker.TEST_DB_ID, 0, 0, 0,
                0, "", 0, true);
        request1 = new TFinishTaskRequest();
        request1.setTask_status(new TStatus(TStatusCode.OK));
        handler.handleDirMoveTask(dirMoveTask1, request1);

        // cancel restore
        try {
            handler.cancel(new CancelBackupStmt(CatalogMocker.TEST_DB_NAME, true));
        } catch (DdlException e1) {
            e1.printStackTrace();
            Assertions.fail();
        }

        TSnapshotRequest requestSnapshot = snapshotTask1.toThrift();

        // process FUNCTION restore
        List<TableRef> emptyTableRef = Lists.newArrayList();
        List<FunctionRef> fnRefs = Lists.newArrayList();
        FunctionRef fnRef = new FunctionRef(new FunctionName(db.getFullName(), "test_function"), "new_name", NodePosition.ZERO);
        fnRefs.add(fnRef);
        Map<String, String> properties2 = Maps.newHashMap();
        properties2.put("backup_timestamp", "2018-08-08-08-08-08");
        RestoreStmt restoreStmt2 = new RestoreStmt(new LabelName(CatalogMocker.TEST_DB_NAME, "label2"), "repo", emptyTableRef,
                                                   fnRefs, null, null, false, "", properties2);
        BackupMeta backupMeta = new BackupMeta(Lists.newArrayList());
        List<Function> fns = Lists.newArrayList();
        Function f1 = new Function(new FunctionName(db.getFullName(), "wrong_name"),
                new Type[] {Type.INT}, new String[] {"argName"}, Type.INT, false);
        fns.add(f1);
        backupMeta.setFunctions(fns);

        ExceptionChecker.expectThrows(DdlException.class, () ->
                handler.checkAndFilterRestoreFunctionsInBackupMeta(restoreStmt2, backupMeta));

        Function f2 = new Function(new FunctionName(db.getFullName(), "test_function"),
                new Type[] {Type.INT}, new String[] {"argName"}, Type.INT, false);
        fns.clear();
        fns.add(f2);
        backupMeta.setFunctions(fns);
        handler.checkAndFilterRestoreFunctionsInBackupMeta(restoreStmt2, backupMeta);

        // process EXTERNAL CATALOG restore
        Map<String, String> properties3 = Maps.newHashMap();
        properties3.put("backup_timestamp", "2018-08-08-08-08-08");
        RestoreStmt restoreStmt3 = new RestoreStmt(new LabelName(null, "label2"), "repo", Lists.newArrayList(),
                                                   Lists.newArrayList(), null, null, false, "", properties3);
        BackupMeta newBackupMeta = new BackupMeta(Lists.newArrayList());
        Catalog catalog = new Catalog(1111111, "test_catalog", Maps.newHashMap(), "");
        newBackupMeta.setCatalogs(Lists.newArrayList(catalog));
        handler.checkAndFilterRestoreCatalogsInBackupMeta(restoreStmt3, newBackupMeta);

        // drop repo
        DDLStmtExecutor ddlStmtExecutor = new DDLStmtExecutor(DDLStmtExecutor.StmtExecutorVisitor.getInstance());
        new Expectations() {
            {
                globalStateMgr.getDdlStmtExecutor();
                result = ddlStmtExecutor;
            }
        };
        DDLStmtExecutor.execute(new DropRepositoryStmt("repo"), new ConnectContext());
    }

    @Test
    public void testExpired() throws Exception {
        UtFrameUtils.setUpForPersistTest();

        GlobalStateMgr globalStateMgr = GlobalStateMgr.getCurrentState();
        handler = new BackupHandler(globalStateMgr);
        Assertions.assertEquals(0, handler.dbIdToBackupOrRestoreJob.size());
        long now = System.currentTimeMillis();

        // 1. create 3 jobs
        // running jobs, won't expire
        BackupJob runningJob = new BackupJob("running_job", 1, "test_db", new ArrayList<>(), 10000, globalStateMgr, 1);
        handler.dbIdToBackupOrRestoreJob.put(runningJob.getDbId(), runningJob);
        // just finished job, won't expire
        BackupJob goodJob = new BackupJob("good_job", 2, "test_db", new ArrayList<>(), 10000, globalStateMgr, 1);
        goodJob.finishedTime = now;
        goodJob.state = BackupJob.BackupJobState.FINISHED;
        handler.dbIdToBackupOrRestoreJob.put(goodJob.getDbId(), goodJob);
        // expired job
        BackupJob badJob = new BackupJob("bad_job", 3, "test_db", new ArrayList<>(), 10000, globalStateMgr, 1);
        badJob.finishedTime = now - (Config.history_job_keep_max_second + 10) * 1000;
        badJob.state = BackupJob.BackupJobState.FINISHED;
        handler.dbIdToBackupOrRestoreJob.put(badJob.getDbId(), badJob);
        Assertions.assertEquals(3, handler.dbIdToBackupOrRestoreJob.size());

        // 2. save image & reload
        UtFrameUtils.PseudoImage pseudoImage = new UtFrameUtils.PseudoImage();
        ImageWriter imageWriter = new ImageWriter("", 0);
        imageWriter.setOutputStream(pseudoImage.getDataOutputStream());
        handler.saveBackupHandlerV2(imageWriter);

        SRMetaBlockReader reader = new SRMetaBlockReaderV2(pseudoImage.getJsonReader());
        BackupHandler reloadHandler = new BackupHandler();
        reloadHandler.loadBackupHandlerV2(reader);

        // discard expired job
        Assertions.assertEquals(2, reloadHandler.dbIdToBackupOrRestoreJob.size());
        Assertions.assertNotNull(reloadHandler.getJob(1));
        Assertions.assertNotNull(reloadHandler.getJob(2));
        Assertions.assertNull(reloadHandler.getJob(3));

        // 3. clean expire
        handler.removeOldJobs();
        Assertions.assertEquals(2, handler.dbIdToBackupOrRestoreJob.size());
        Assertions.assertNotNull(handler.getJob(1));
        Assertions.assertNotNull(handler.getJob(2));
        Assertions.assertNull(handler.getJob(3));

        UtFrameUtils.tearDownForPersisTest();
    }

    @Test
    public void testSaveLoadJsonFormatImage() throws Exception {
        UtFrameUtils.setUpForPersistTest();
        GlobalStateMgr globalStateMgr = GlobalStateMgr.getCurrentState();
        handler = new BackupHandler(globalStateMgr);
        BackupJob runningJob = new BackupJob("running_job", 1, "test_db", new ArrayList<>(), 10000, globalStateMgr, 1);
        handler.dbIdToBackupOrRestoreJob.put(runningJob.getDbId(), runningJob);

        UtFrameUtils.PseudoImage pseudoImage = new UtFrameUtils.PseudoImage();
        handler.saveBackupHandlerV2(pseudoImage.getImageWriter());
        BackupHandler followerHandler = new BackupHandler(globalStateMgr);
        SRMetaBlockReader reader = new SRMetaBlockReaderV2(pseudoImage.getJsonReader());
        followerHandler.loadBackupHandlerV2(reader);
        reader.close();

        Assertions.assertEquals(1, followerHandler.dbIdToBackupOrRestoreJob.size());

        UtFrameUtils.tearDownForPersisTest();
    }

    @Test
    public void testCreateDbInRestore(
                @Mocked GlobalStateMgr globalStateMgr, @Mocked BrokerMgr brokerMgr, @Mocked EditLog editLog) throws Exception {
        setUpMocker(globalStateMgr, brokerMgr, editLog);

        new Expectations() {
            {
                editLog.logCreateRepository((Repository) any);
                minTimes = 0;
                result = new Delegate() {
                    public void logCreateRepository(Repository repo) {

                    }
                };

                editLog.logDropRepository(anyString);
                minTimes = 0;
                result = new Delegate() {
                    public void logDropRepository(String repoName) {

                    }
                };

                globalStateMgr.getLocalMetastore().getDb(anyLong);
                minTimes = 0;
                result = db;
            }
        };

        new MockUp<Repository>() {
            @Mock
            public Status initRepository() {
                return Status.OK;
            }

            @Mock
            public Status listSnapshots(List<String> snapshotNames) {
                snapshotNames.add("ss2");
                return Status.OK;
            }

            @Mock
            public Status getSnapshotInfoFile(String label, String backupTimestamp, List<BackupJobInfo> infos) {
                OlapTable tbl = (OlapTable) GlobalStateMgr.getCurrentState().getLocalMetastore()
                            .getTable(db.getFullName(), CatalogMocker.TEST_TBL_NAME);
                List<Table> tbls = Lists.newArrayList();
                tbls.add(tbl);
                Map<Long, SnapshotInfo> snapshotInfos = Maps.newHashMap();
                for (Partition part : tbl.getPartitions()) {
                    for (MaterializedIndex idx : part.getDefaultPhysicalPartition()
                            .getMaterializedIndices(IndexExtState.VISIBLE)) {
                        for (Tablet tablet : idx.getTablets()) {
                            List<String> files = Lists.newArrayList();
                            SnapshotInfo sinfo = new SnapshotInfo(db.getId(), tbl.getId(), part.getId(), idx.getId(),
                                        tablet.getId(), -1, 0, "./path", files);
                            snapshotInfos.put(tablet.getId(), sinfo);
                        }
                    }
                }

                BackupJobInfo info = BackupJobInfo.fromCatalog(System.currentTimeMillis(),
                            "ss2", "xxxxx",
                            CatalogMocker.TEST_DB_ID, tbls, snapshotInfos);
                infos.add(info);
                return Status.OK;
            }
        };

        new Expectations() {
            {
                brokerMgr.containsBroker(anyString);
                minTimes = 0;
                result = true;
            }
        };

        new Expectations() {
            {
                GlobalStateMgr.getCurrentState();
                minTimes = 0;
                result = globalStateMgr;

                globalStateMgr.getBrokerMgr();
                minTimes = 0;
                result = brokerMgr;

                globalStateMgr.getNextId();
                minTimes = 0;
                result = idGen++;

                globalStateMgr.getEditLog();
                minTimes = 0;
                result = editLog;

                globalStateMgr.getTabletInvertedIndex();
                minTimes = 0;
                result = invertedIndex;
            }
        };

        new MockUp<LocalMetastore>() {
            Database database = CatalogMocker.mockDb();

            @Mock
            public Database getDb(String dbName) {
                return dbName.equals(CatalogMocker.TEST_DB_NAME) ? database : null;
            }

            @Mock
            public Table getTable(String dbName, String tblName) {
                return database.getTable(tblName);
            }
        };

        new MockUp<BackupHandler>() {
            @Mock
            protected BackupMeta downloadAndDeserializeMetaInfo(BackupJobInfo jobInfo, Repository repo, RestoreStmt stmt) {
                return new BackupMeta(Lists.newArrayList());
            }
        };

        BackupHandler handler = new BackupHandler(globalStateMgr);
        CreateRepositoryStmt stmt = new CreateRepositoryStmt(false, "repo", "broker", "bos://location",
                    Maps.newHashMap());
        try {
            handler.createRepository(stmt);
        } catch (DdlException e) {
            e.printStackTrace();
            Assertions.fail();
        }

        // process restore
        List<TableRef> tblRefs2 = Lists.newArrayList();
        tblRefs2.add(new TableRef(new TableName(CatalogMocker.TEST_DB_NAME, CatalogMocker.TEST_TBL_NAME), null));
        Map<String, String> properties = Maps.newHashMap();
        properties.put("backup_timestamp", "2018-08-08-08-08-08");
        RestoreStmt restoreStmt = new RestoreStmt(new LabelName(null, "ss2"), "repo", tblRefs2,
                    Lists.newArrayList(), null, null, false, "", properties);
        try {
            BackupRestoreAnalyzer.analyze(restoreStmt, new ConnectContext());
        } catch (SemanticException e2) {
            e2.printStackTrace();
            Assertions.fail();
        }

        try {
            handler.process(restoreStmt);
        } catch (DdlException e1) {
        }

        Set<AbstractBackupStmt.BackupObjectType> allMarker = Sets.newHashSet();
        allMarker.add(AbstractBackupStmt.BackupObjectType.TABLE);
        allMarker.add(AbstractBackupStmt.BackupObjectType.MV);
        allMarker.add(AbstractBackupStmt.BackupObjectType.VIEW);
        restoreStmt = new RestoreStmt(new LabelName(CatalogMocker.TEST_DB_NAME, "ss2"), "repo", tblRefs2,
                          Lists.newArrayList(), null, allMarker, true, "", properties);
        try {
            BackupRestoreAnalyzer.analyze(restoreStmt, new ConnectContext());
        } catch (SemanticException e2) {
            e2.printStackTrace();
            Assertions.fail();
        }

        try {
            handler.process(restoreStmt);
        } catch (Exception e1) {
        }
    }

    @Test
    public void testGetRunningBackupRestoreCount() {
        handler = new BackupHandler();

        BackupJob backupJob = new BackupJob("l1", 20000, "test1", null, 3600000, null, 1);
        handler.replayAddJob(backupJob);
        RestoreJob restoreJob = new RestoreJob("l2", "", 20001, "test2", null, true, 3, 3600000, null, 1, null, null);
        handler.replayAddJob(restoreJob);

        Map<Long, Long> result = handler.getRunningBackupRestoreCount();
        Assertions.assertEquals(1, result.size());
        Assertions.assertEquals(Long.valueOf(2), result.get(0L));

        backupJob.setState(BackupJob.BackupJobState.CANCELLED);
        result = handler.getRunningBackupRestoreCount();
        Assertions.assertEquals(Long.valueOf(1), result.get(0L));

        backupJob.setState(BackupJob.BackupJobState.FINISHED);
        result = handler.getRunningBackupRestoreCount();
        Assertions.assertEquals(Long.valueOf(1), result.get(0L));

        restoreJob.setState(RestoreJob.RestoreJobState.CANCELLED);
        result = handler.getRunningBackupRestoreCount();
        Assertions.assertEquals(Long.valueOf(0), result.get(0L));

        restoreJob.setState(RestoreJob.RestoreJobState.FINISHED);
        result = handler.getRunningBackupRestoreCount();
        Assertions.assertEquals(Long.valueOf(0), result.get(0L));
    }

    @Test
    public void testCreateRepositoryNeedEncrypt() {
        CreateRepositoryStmt stmt = new CreateRepositoryStmt(false, "repo", "broker", "bos://location",
                Maps.newHashMap());
        Assertions.assertEquals(true, AuditEncryptionChecker.needEncrypt(stmt));
    }

    @Test
    public void testCreateRepositoryStripsTrailingSlash(@Mocked GlobalStateMgr globalStateMgr,
                                                        @Mocked BrokerMgr brokerMgr, @Mocked EditLog editLog)
            throws Exception {
        setUpMocker(globalStateMgr, brokerMgr, editLog);
        new MockUp<Repository>() {
            @Mock
            public Status initRepository() {
                return Status.OK;
            }
        };

        new Expectations() {
            {
                brokerMgr.containsBroker(anyString);
                minTimes = 0;
                result = true;
            }
        };

        BackupHandler handler = new BackupHandler(GlobalStateMgr.getCurrentState());

        CreateRepositoryStmt stmt = new CreateRepositoryStmt(false, "test_repo", "brokerName",
                "bos://location/path/", Maps.newHashMap());
        handler.createRepository(stmt);

        Repository repo = handler.getRepoMgr().getRepo("test_repo");
        Assertions.assertEquals("bos://location/path", repo.getLocation());
    }

    // Creates repository 'repo' on this.handler, with the GlobalStateMgr of a persist test. DROP SNAPSHOT removes a
    // snapshot with its job info and meta, and finds snapshots by the timestamp of their job info
    private void setUpRepositoryWithSnapshots() throws Exception {
        UtFrameUtils.setUpForPersistTest();
        persistTestSetUp = true;
        Config.tmp_dir = tmpPath;
        rootDir = new File(Config.tmp_dir);
        rootDir.mkdirs();
        initMetrics();

        new MockUp<LocalMetastore>() {
            Database database = CatalogMocker.mockDb();

            @Mock
            public Database getDb(String dbName) {
                return database;
            }

            @Mock
            public Table getTable(String dbName, String tblName) {
                return database.getTable(tblName);
            }
        };
        OlapTable tbl = (OlapTable) GlobalStateMgr.getCurrentState().getLocalMetastore()
                .getTable(CatalogMocker.TEST_DB_NAME, CatalogMocker.TEST_TBL_NAME);
        snapshotTable = tbl;
        snapshotTimestamps.put("ss2", BACKUP_TIMESTAMP);
        snapshotMetas.put("ss2", new BackupMeta(Lists.newArrayList(tbl)));

        new MockUp<Repository>() {
            @Mock
            public Status initRepository() {
                return Status.OK;
            }

            @Mock
            public Status listSnapshots(List<String> snapshotNames) {
                snapshotNames.addAll(snapshotTimestamps.keySet());
                return Status.OK;
            }

            @Mock
            public Status getSnapshotInfoFile(String label, String backupTimestamp, List<BackupJobInfo> infos) {
                snapshotInfoReads.incrementAndGet();
                if (submissionLock.isHeldByCurrentThread()) {
                    snapshotInfoReadsUnderLock.incrementAndGet();
                }
                beforeSnapshotInfoRead.run();
                if (!backupTimestamp.equals(snapshotTimestamps.get(label))) {
                    return new Status(Status.ErrCode.NOT_FOUND, "no backup " + label + " at " + backupTimestamp);
                }
                Map<Long, SnapshotInfo> snapshotInfos = Maps.newHashMap();
                for (Partition part : tbl.getPartitions()) {
                    for (MaterializedIndex idx : part.getDefaultPhysicalPartition()
                            .getMaterializedIndices(IndexExtState.VISIBLE)) {
                        for (Tablet tablet : idx.getTablets()) {
                            snapshotInfos.put(tablet.getId(), new SnapshotInfo(CatalogMocker.TEST_DB_ID, tbl.getId(),
                                    part.getId(), idx.getId(), tablet.getId(), -1, 0, "./path", Lists.newArrayList()));
                        }
                    }
                }
                infos.add(BackupJobInfo.fromCatalog(System.currentTimeMillis(), label, CatalogMocker.TEST_DB_NAME,
                        CatalogMocker.TEST_DB_ID, Lists.newArrayList(tbl), snapshotInfos));
                afterSnapshotInfoRead.run();
                return Status.OK;
            }

            @Mock
            public Status getSnapshotMetaFile(String label, List<BackupMeta> backupMetas, int metaVersion,
                                              int starrocksMetaVersion) {
                BackupMeta meta = snapshotMetas.get(label);
                if (meta == null) {
                    return new Status(Status.ErrCode.NOT_FOUND, "no meta of " + label);
                }
                backupMetas.add(meta);
                return Status.OK;
            }

            @Mock
            public Status deleteSnapshot(String snapshotName) {
                beforeSnapshotDelete.run();
                snapshotTimestamps.remove(snapshotName);
                snapshotMetas.remove(snapshotName);
                if (failingSnapshotDeletes.contains(snapshotName)) {
                    return new Status(Status.ErrCode.COMMON_ERROR, "failed to delete all of " + snapshotName);
                }
                return Status.OK;
            }

            @Mock
            public Status findSnapshotsByTimestamp(List<String> snapshotNames, String minTimestamp, String maxTimestamp,
                                                   List<String> matched) {
                for (Map.Entry<String, String> snapshot : snapshotTimestamps.entrySet()) {
                    String timestamp = snapshot.getValue();
                    if ((snapshotNames == null || snapshotNames.contains(snapshot.getKey()))
                            && (minTimestamp == null || timestamp.compareTo(minTimestamp) >= 0)
                            && (maxTimestamp == null || timestamp.compareTo(maxTimestamp) <= 0)) {
                        matched.add(snapshot.getKey());
                    }
                }
                return Status.OK;
            }
        };

        new MockUp<BrokerMgr>() {
            @Mock
            public boolean containsBroker(String brokerName) {
                return true;
            }
        };

        handler = new BackupHandler(GlobalStateMgr.getCurrentState());
        submissionLock = seqlock();
        createRepository();
    }

    private void createRepository() throws DdlException {
        handler.createRepository(new CreateRepositoryStmt(false, "repo", brokerName, "bos://location",
                Maps.newHashMap()));
    }

    private void createRepositoryAgain() throws DdlException {
        handler.dropRepository(new DropRepositoryStmt("repo"));
        createRepository();
    }

    private interface StateChange {
        void run() throws Exception;
    }

    private ReentrantLock seqlock() throws Exception {
        Field field = BackupHandler.class.getDeclaredField("seqlock");
        field.setAccessible(true);
        return (ReentrantLock) field.get(handler);
    }

    // the snapshot info reads of RESTORE statements that handler holds
    private static Set<?> snapshotInfoReadsOf(BackupHandler handler) throws Exception {
        Field field = BackupHandler.class.getDeclaredField("snapshotInfoReads");
        field.setAccessible(true);
        return (Set<?>) field.get(handler);
    }

    private Future<?> submit(AbstractBackupStmt stmt) {
        return executor.submit(() -> {
            handler.process(stmt);
            return null;
        });
    }

    // Holds the submission lock, starts the statement on another thread and makes the change while the statement
    // waits for the lock
    private Future<?> submitWhileLocked(AbstractBackupStmt stmt, StateChange change) throws Exception {
        ReentrantLock seqlock = seqlock();
        seqlock.lock();
        try {
            Future<?> submit = submit(stmt);
            long deadline = System.currentTimeMillis() + 10000;
            while (!seqlock.hasQueuedThreads()) {
                Assertions.assertTrue(System.currentTimeMillis() < deadline, "the statement did not wait for the lock");
                Thread.sleep(5);
            }
            change.run();
            return submit;
        } finally {
            seqlock.unlock();
        }
    }

    private static BackupStmt backupStmt(String label) {
        List<TableRef> tblRefs = Lists.newArrayList(new TableRef(
                new TableName(CatalogMocker.TEST_DB_NAME, CatalogMocker.TEST_TBL_NAME), null));
        return new BackupStmt(new LabelName(CatalogMocker.TEST_DB_NAME, label), "repo", tblRefs,
                Lists.newArrayList(), null, null, false, "", null);
    }

    private static RestoreStmt restoreStmt(String label) {
        return restoreStmt(label, BACKUP_TIMESTAMP);
    }

    private static RestoreStmt restoreStmt(String label, String backupTimestamp) {
        List<TableRef> tblRefs = Lists.newArrayList(new TableRef(
                new TableName(CatalogMocker.TEST_DB_NAME, CatalogMocker.TEST_TBL_NAME), null));
        Map<String, String> properties = Maps.newHashMap();
        properties.put("backup_timestamp", backupTimestamp);
        RestoreStmt stmt = new RestoreStmt(new LabelName(CatalogMocker.TEST_DB_NAME, label), "repo", tblRefs,
                Lists.newArrayList(), null, null, false, "", properties);
        BackupRestoreAnalyzer.analyze(stmt, new ConnectContext());
        return stmt;
    }

    private static DropSnapshotStmt dropSnapshotStmt(String snapshotName) {
        DropSnapshotStmt stmt = new DropSnapshotStmt("repo", null);
        stmt.setSnapshotName(snapshotName);
        return stmt;
    }

    // DROP SNAPSHOT ON repo WHERE SNAPSHOT IN (snapshotNames)
    private static DropSnapshotStmt dropSnapshotsStmt(String... snapshotNames) {
        DropSnapshotStmt stmt = new DropSnapshotStmt("repo", null);
        for (String snapshotName : snapshotNames) {
            stmt.addSnapshotName(snapshotName);
        }
        return stmt;
    }

    // DROP SNAPSHOT ON repo WHERE [SNAPSHOT = snapshotName AND] TIMESTAMP <= maxTimestamp
    private static DropSnapshotStmt dropSnapshotsUpToStmt(String snapshotName, String maxTimestamp) {
        DropSnapshotStmt stmt = new DropSnapshotStmt("repo", null);
        stmt.setSnapshotName(snapshotName);
        stmt.setTimestampOperator("<=");
        stmt.setTimestamp(maxTimestamp);
        return stmt;
    }

    @Test
    public void testRestoreRefusedWhenSnapshotMetaCannotBeRead() throws Exception {
        // the job info of ss2 can be read, its meta can not
        setUpRepositoryWithSnapshots();
        snapshotMetas.remove("ss2");
        RestoreStmt restoreStmt = restoreStmt("ss2");

        DdlException e = Assertions.assertThrows(DdlException.class,
                () -> handler.process(restoreStmt));
        Assertions.assertTrue(e.getMessage().contains(
                "Failed to read the backup meta of snapshot 'ss2' in repository repo"), e.getMessage());
        Assertions.assertNull(handler.getJob(CatalogMocker.TEST_DB_ID));
    }

    @Test
    public void testRestoreRefusedWhenSnapshotReplacedWhileWaiting() throws Exception {
        // ss2 is dropped and backed up again under the same name while RESTORE of the old backup waits for the lock.
        // The meta is stored per snapshot name, so RESTORE must not combine the old job info with the new meta
        setUpRepositoryWithSnapshots();
        Future<?> restore = submitWhileLocked(restoreStmt("ss2"), () -> {
            handler.dropSnapshot(dropSnapshotStmt("ss2"));
            snapshotTimestamps.put("ss2", "2018-09-09-09-09-09");
            snapshotMetas.put("ss2", new BackupMeta(Lists.newArrayList(snapshotTable)));
        });

        ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                () -> restore.get(10, TimeUnit.SECONDS));
        Assertions.assertTrue(e.getCause().getMessage().contains("Failed to get info of snapshot 'ss2'"),
                e.getCause().getMessage());
        Assertions.assertNull(handler.getJob(CatalogMocker.TEST_DB_ID));
    }

    @Test
    public void testDropSnapshotKeepsSnapshotOfSubmittedRestore() throws Exception {
        // RESTORE registers its job with the meta of the backup it asked for, then DROP SNAPSHOT finds the job
        setUpRepositoryWithSnapshots();
        BackupMeta meta = snapshotMetas.get("ss2");
        handler.process(restoreStmt("ss2"));
        RestoreJob job = (RestoreJob) handler.getJob(CatalogMocker.TEST_DB_ID);
        Assertions.assertSame(meta, job.backupMeta);

        DdlException e = Assertions.assertThrows(DdlException.class,
                () -> handler.dropSnapshot(dropSnapshotStmt("ss2")));
        Assertions.assertTrue(e.getMessage().contains("'ss2' is used by a running backup or restore job"),
                e.getMessage());
        Assertions.assertTrue(snapshotTimestamps.containsKey("ss2"));
    }

    @Test
    public void testSubmissionRefusedWhenRepositoryDroppedWhileWaiting() throws Exception {
        setUpRepositoryWithSnapshots();
        for (AbstractBackupStmt stmt : List.<AbstractBackupStmt>of(backupStmt("label1"), restoreStmt("ss2"))) {
            Future<?> submit = submitWhileLocked(stmt, () -> handler.dropRepository(new DropRepositoryStmt("repo")));

            ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                    () -> submit.get(10, TimeUnit.SECONDS));
            Assertions.assertTrue(e.getCause().getMessage().contains("Repository repo does not exist"),
                    e.getCause().getMessage());
            Assertions.assertNull(handler.getJob(CatalogMocker.TEST_DB_ID));
            createRepository();
        }
    }

    @Test
    public void testSubmissionUsesRepositoryCreatedAgainWhileWaiting() throws Exception {
        // the job is registered with the repository that has the name while the statement holds the lock
        setUpRepositoryWithSnapshots();
        for (AbstractBackupStmt stmt : List.<AbstractBackupStmt>of(backupStmt("label1"), restoreStmt("ss2"))) {
            long droppedId = handler.getRepoMgr().getRepo("repo").getId();
            Future<?> submit = submitWhileLocked(stmt, () -> {
                handler.dropRepository(new DropRepositoryStmt("repo"));
                createRepository();
            });

            submit.get(10, TimeUnit.SECONDS);
            long repoId = handler.getRepoMgr().getRepo("repo").getId();
            Assertions.assertNotEquals(droppedId, repoId);
            Assertions.assertEquals(repoId, handler.getJob(CatalogMocker.TEST_DB_ID).getRepoId());
            handler.dbIdToBackupOrRestoreJob.clear();
        }
    }

    @Test
    public void testSubmissionChecksDoNotWaitForTheLock() throws Exception {
        // a wrong backup timestamp and a missing repository are reported while another statement holds the lock
        setUpRepositoryWithSnapshots();
        snapshotTimestamps.put("ss2", "2018-09-09-09-09-09");
        RestoreStmt restoreStmt = restoreStmt("ss2");
        BackupStmt backupStmt = backupStmt("label1");
        ReentrantLock seqlock = seqlock();
        seqlock.lock();
        try {
            Future<?> restore = submit(restoreStmt);
            ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                    () -> restore.get(5, TimeUnit.SECONDS));
            Assertions.assertTrue(e.getCause().getMessage().contains("Failed to get info of snapshot 'ss2'"),
                    e.getCause().getMessage());

            handler.dropRepository(new DropRepositoryStmt("repo"));
            Future<?> backup = submit(backupStmt);
            e = Assertions.assertThrows(ExecutionException.class, () -> backup.get(5, TimeUnit.SECONDS));
            Assertions.assertTrue(e.getCause().getMessage().contains("Repository repo does not exist"),
                    e.getCause().getMessage());
        } finally {
            seqlock.unlock();
        }
        Assertions.assertNull(handler.getJob(CatalogMocker.TEST_DB_ID));
    }

    @Test
    public void testOtherStatementsRunWhileRestoreFirstReadsSnapshotInfo()
            throws Exception {
        // RESTORE reads the snapshot info without the lock: while the first read waits on the repository, DROP
        // SNAPSHOT of another snapshot runs, and RESTORE then registers its job without reading again
        setUpRepositoryWithSnapshots();
        snapshotTimestamps.put("ss3", BACKUP_TIMESTAMP);
        snapshotMetas.put("ss3", new BackupMeta(Lists.newArrayList(snapshotTable)));
        CountDownLatch readStarted = new CountDownLatch(1);
        CountDownLatch readReleased = new CountDownLatch(1);
        beforeSnapshotInfoRead = () -> {
            if (readStarted.getCount() > 0) {
                readStarted.countDown();
                Uninterruptibles.awaitUninterruptibly(readReleased, 10, TimeUnit.SECONDS);
            }
        };
        Future<?> restore = submit(restoreStmt("ss2"));
        try {
            Assertions.assertTrue(readStarted.await(10, TimeUnit.SECONDS));
            Assertions.assertFalse(seqlock().isLocked(), "the first snapshot info read holds the submission lock");
            handler.dropSnapshot(dropSnapshotStmt("ss3"));
            Assertions.assertFalse(snapshotTimestamps.containsKey("ss3"));
        } finally {
            readReleased.countDown();
        }

        restore.get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(1, snapshotInfoReads.get());
        Assertions.assertInstanceOf(RestoreJob.class, handler.getJob(CatalogMocker.TEST_DB_ID));
    }

    @Test
    public void testRestoreUsesSnapshotInfoReadBeforeTheLock() throws Exception {
        // RESTORE of ss2 waits for the lock while DROP SNAPSHOT deletes ss2 of another repository. Nothing that its
        // snapshot info depends on changed, so RESTORE does not read it again. The fake keeps snapshots by name only,
        // so ss2 is put back after the drop
        setUpRepositoryWithSnapshots();
        handler.createRepository(new CreateRepositoryStmt(false, "repo2", brokerName, "bos://location2",
                Maps.newHashMap()));
        DropSnapshotStmt dropOnOtherRepository = new DropSnapshotStmt("repo2", null);
        dropOnOtherRepository.setSnapshotName("ss2");
        AtomicInteger deletes = new AtomicInteger();
        beforeSnapshotDelete = deletes::incrementAndGet;

        Future<?> restore = submitWhileLocked(restoreStmt("ss2"), () -> {
            handler.dropSnapshot(dropOnOtherRepository);
            snapshotTimestamps.put("ss2", BACKUP_TIMESTAMP);
            snapshotMetas.put("ss2", new BackupMeta(Lists.newArrayList(snapshotTable)));
        });

        restore.get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(1, deletes.get());
        Assertions.assertEquals(1, snapshotInfoReads.get());
        Assertions.assertInstanceOf(RestoreJob.class, handler.getJob(CatalogMocker.TEST_DB_ID));
    }

    @Test
    public void testRestoreReadsSnapshotInfoAgainAfterRepositoryCreatedAgain()
            throws Exception {
        // While RESTORE waits for the lock, its repository is created again. RESTORE then reads its snapshot info again,
        // without the lock, and registers its job. No DROP SNAPSHOT runs, so only the repository id shows the change
        setUpRepositoryWithSnapshots();

        Future<?> restore = submitWhileLocked(restoreStmt("ss2"), this::createRepositoryAgain);

        restore.get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(2, snapshotInfoReads.get());
        Assertions.assertEquals(0, snapshotInfoReadsUnderLock.get());
        Assertions.assertInstanceOf(RestoreJob.class, handler.getJob(CatalogMocker.TEST_DB_ID));
    }

    @Test
    public void testOtherRepositoryRunsWhileRestoreReadsSnapshotInfoAgain()
            throws Exception {
        // Creating repo again while RESTORE waits for the lock makes RESTORE read its snapshot info again. While that
        // read waits on repo, DROP SNAPSHOT runs on repo2. The test has one database, so the statement on repo2 is not
        // a BACKUP, whose job would keep RESTORE from registering its own
        setUpRepositoryWithSnapshots();
        snapshotTimestamps.put("ss4", BACKUP_TIMESTAMP);
        snapshotMetas.put("ss4", new BackupMeta(Lists.newArrayList(snapshotTable)));
        handler.createRepository(new CreateRepositoryStmt(false, "repo2", brokerName, "bos://location2",
                Maps.newHashMap()));
        DropSnapshotStmt dropOnOtherRepository = new DropSnapshotStmt("repo2", null);
        dropOnOtherRepository.setSnapshotName("ss4");
        CountDownLatch secondReadStarted = new CountDownLatch(1);
        CountDownLatch secondReadReleased = new CountDownLatch(1);
        beforeSnapshotInfoRead = () -> {
            if (snapshotInfoReads.get() == 2) {
                secondReadStarted.countDown();
                Uninterruptibles.awaitUninterruptibly(secondReadReleased, 10, TimeUnit.SECONDS);
            }
        };

        Future<?> restore = submitWhileLocked(restoreStmt("ss2"), this::createRepositoryAgain);
        try {
            Assertions.assertTrue(secondReadStarted.await(10, TimeUnit.SECONDS));
            Assertions.assertFalse(seqlock().isLocked(), "the second snapshot info read holds the submission lock");
            handler.dropSnapshot(dropOnOtherRepository);
            Assertions.assertFalse(snapshotTimestamps.containsKey("ss4"));
        } finally {
            secondReadReleased.countDown();
        }

        restore.get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(2, snapshotInfoReads.get());
        Assertions.assertInstanceOf(RestoreJob.class, handler.getJob(CatalogMocker.TEST_DB_ID));
    }

    @Test
    public void testRestoreChecksEachReadOfSnapshotInfo() throws Exception {
        // Creating repo again while RESTORE waits for the lock makes RESTORE read its snapshot info again. Right after
        // that read, ss2 is dropped and backed up again, so RESTORE checks the second read under the lock too, reads
        // a third time and finds no backup at its timestamp
        setUpRepositoryWithSnapshots();
        afterSnapshotInfoRead = () -> {
            if (snapshotInfoReads.get() == 2) {
                try {
                    handler.dropSnapshot(dropSnapshotStmt("ss2"));
                } catch (DdlException e) {
                    throw new IllegalStateException(e);
                }
                snapshotTimestamps.put("ss2", "2018-09-09-09-09-09");
                snapshotMetas.put("ss2", new BackupMeta(Lists.newArrayList(snapshotTable)));
            }
        };

        Future<?> restore = submitWhileLocked(restoreStmt("ss2"), this::createRepositoryAgain);

        ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                () -> restore.get(10, TimeUnit.SECONDS));
        Assertions.assertTrue(e.getCause().getMessage().contains("Failed to get info of snapshot 'ss2'"),
                e.getCause().getMessage());
        Assertions.assertEquals(3, snapshotInfoReads.get());
        Assertions.assertNull(handler.getJob(CatalogMocker.TEST_DB_ID));
    }

    @Test
    public void testRestoreReadsOnceWhileOtherSnapshotsAreDropped() throws Exception {
        // During the snapshot info read of RESTORE, DROP SNAPSHOT deletes other snapshots of repo by name, by an IN list
        // and by a timestamp filter. The snapshot of RESTORE did not change, so RESTORE uses that read
        setUpRepositoryWithSnapshots();
        for (String name : List.of("ss3", "ss4", "ss5")) {
            snapshotTimestamps.put(name, BACKUP_TIMESTAMP);
            snapshotMetas.put(name, new BackupMeta(Lists.newArrayList(snapshotTable)));
        }
        snapshotTimestamps.put("ss6", "2017-07-07-07-07-07");
        snapshotMetas.put("ss6", new BackupMeta(Lists.newArrayList(snapshotTable)));
        beforeSnapshotInfoRead = () -> {
            if (snapshotInfoReads.get() == 1) {
                try {
                    handler.dropSnapshot(dropSnapshotStmt("ss3"));
                    handler.dropSnapshot(dropSnapshotsStmt("ss4", "ss5"));
                    handler.dropSnapshot(dropSnapshotsUpToStmt(null, "2017-12-31-00-00-00"));
                } catch (DdlException e) {
                    throw new IllegalStateException(e);
                }
            }
        };

        handler.process(restoreStmt("ss2"));

        Assertions.assertEquals(Set.of("ss2"), snapshotTimestamps.keySet());
        Assertions.assertEquals(1, snapshotInfoReads.get());
        Assertions.assertInstanceOf(RestoreJob.class, handler.getJob(CatalogMocker.TEST_DB_ID));
    }

    @Test
    public void testRestoreRefusedWhenRepositoryKeepsChanging() throws Exception {
        // During each snapshot info read of RESTORE, repo is created again, so no read holds once RESTORE has the lock,
        // and RESTORE fails after three reads. The repository is created again only during the first five reads, so
        // the test ends even if RESTORE does not stop after three
        setUpRepositoryWithSnapshots();
        beforeSnapshotInfoRead = () -> {
            if (snapshotInfoReads.get() <= 5) {
                try {
                    createRepositoryAgain();
                } catch (DdlException e) {
                    throw new IllegalStateException(e);
                }
            }
        };

        Future<?> restore = submit(restoreStmt("ss2"));

        ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                () -> restore.get(30, TimeUnit.SECONDS));
        Assertions.assertTrue(e.getCause().getMessage().contains("Repository repo kept changing"),
                e.getCause().getMessage());
        Assertions.assertEquals(3, snapshotInfoReads.get());
        Assertions.assertFalse(seqlock().isLocked());
        Assertions.assertNull(handler.getJob(CatalogMocker.TEST_DB_ID));
    }

    @Test
    public void testRestoreReadsSnapshotInfoAgainOnlyAfterDropSnapshotDeletes()
            throws Exception {
        // While RESTORE of ss2 waits for the lock, DROP SNAPSHOT of ss2 fails. A drop refused before its first delete,
        // for a missing snapshot in its IN list or a timestamp that does not match, leaves ss2 as it was, and RESTORE
        // uses its first read. A drop whose delete of ss2 fails after removing part of it makes RESTORE read again and
        // find ss2 gone
        setUpRepositoryWithSnapshots();
        for (DropSnapshotStmt refused : List.of(dropSnapshotsStmt("ss2", "ss9"),
                dropSnapshotsUpToStmt("ss2", "2017-12-31-00-00-00"))) {
            snapshotInfoReads.set(0);
            Future<?> restore = submitWhileLocked(restoreStmt("ss2"), () -> Assertions.assertThrows(DdlException.class,
                    () -> handler.dropSnapshot(refused)));
            restore.get(10, TimeUnit.SECONDS);
            Assertions.assertEquals(1, snapshotInfoReads.get());
            Assertions.assertInstanceOf(RestoreJob.class, handler.getJob(CatalogMocker.TEST_DB_ID));
            handler.dbIdToBackupOrRestoreJob.clear();
        }

        snapshotInfoReads.set(0);
        failingSnapshotDeletes.add("ss2");
        Future<?> restore = submitWhileLocked(restoreStmt("ss2"), () -> Assertions.assertThrows(DdlException.class,
                () -> handler.dropSnapshot(dropSnapshotStmt("ss2"))));

        ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                () -> restore.get(10, TimeUnit.SECONDS));
        Assertions.assertTrue(e.getCause().getMessage().contains("Failed to get info of snapshot 'ss2'"),
                e.getCause().getMessage());
        Assertions.assertFalse(snapshotTimestamps.containsKey("ss2"));
        Assertions.assertEquals(2, snapshotInfoReads.get());
        Assertions.assertNull(handler.getJob(CatalogMocker.TEST_DB_ID));
    }

    @Test
    public void testEveryKindOfDropOfItsSnapshotMakesRestoreReadAgain() throws Exception {
        // While RESTORE of ss2 waits for the lock, DROP SNAPSHOT deletes ss2 by name, by name and timestamp, by an IN
        // list and by a timestamp filter. Each time RESTORE reads its snapshot info again and finds ss2 gone
        setUpRepositoryWithSnapshots();
        List<DropSnapshotStmt> drops = List.of(dropSnapshotStmt("ss2"),
                dropSnapshotsUpToStmt("ss2", "2018-12-31-00-00-00"), dropSnapshotsStmt("ss3", "ss2"),
                dropSnapshotsUpToStmt(null, "2018-12-31-00-00-00"));
        for (DropSnapshotStmt drop : drops) {
            for (String name : List.of("ss2", "ss3")) {
                snapshotTimestamps.put(name, BACKUP_TIMESTAMP);
                snapshotMetas.put(name, new BackupMeta(Lists.newArrayList(snapshotTable)));
            }
            snapshotInfoReads.set(0);
            Future<?> restore = submitWhileLocked(restoreStmt("ss2"), () -> handler.dropSnapshot(drop));

            ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                    () -> restore.get(10, TimeUnit.SECONDS));
            Assertions.assertTrue(e.getCause().getMessage().contains("Failed to get info of snapshot 'ss2'"),
                    e.getCause().getMessage());
            Assertions.assertFalse(snapshotTimestamps.containsKey("ss2"));
            Assertions.assertEquals(2, snapshotInfoReads.get());
        }
        Assertions.assertNull(handler.getJob(CatalogMocker.TEST_DB_ID));
    }

    @Test
    public void testRestoreOfNameWithSlashReadsAgainAfterAnyDrop() throws Exception {
        // A name with '/' is a path that can lead into the directory of any snapshot of the repository, such as a/b
        // inside the directory of snapshot a. While RESTORE of a/b waits for the lock, DROP SNAPSHOT deletes a, then
        // ss3, and each time RESTORE reads its snapshot info again and registers its job
        setUpRepositoryWithSnapshots();
        for (String name : List.of("a/b", "a", "ss3")) {
            snapshotTimestamps.put(name, BACKUP_TIMESTAMP);
            snapshotMetas.put(name, new BackupMeta(Lists.newArrayList(snapshotTable)));
        }
        for (String dropped : List.of("a", "ss3")) {
            snapshotInfoReads.set(0);
            Future<?> restore = submitWhileLocked(restoreStmt("a/b"),
                    () -> handler.dropSnapshot(dropSnapshotStmt(dropped)));

            restore.get(10, TimeUnit.SECONDS);
            Assertions.assertFalse(snapshotTimestamps.containsKey(dropped));
            Assertions.assertEquals(2, snapshotInfoReads.get());
            Assertions.assertInstanceOf(RestoreJob.class, handler.getJob(CatalogMocker.TEST_DB_ID));
            handler.dbIdToBackupOrRestoreJob.clear();
        }
    }

    @Test
    public void testRestoreReadsSnapshotInfoAgainWhenItsReadOverlapsTheDelete()
            throws Exception {
        // RESTORE reads the snapshot info of ss2 while DROP SNAPSHOT of ss2 is deleting it. The drop marks the reads
        // of ss2 after its deletes, so RESTORE reads the snapshot info again and finds ss2 gone, instead of using the
        // first read
        setUpRepositoryWithSnapshots();
        ReentrantLock seqlock = seqlock();
        List<Future<?>> restore = Lists.newArrayList();
        beforeSnapshotDelete = () -> {
            restore.add(submit(restoreStmt("ss2")));
            long deadline = System.currentTimeMillis() + 10000;
            while (!seqlock.hasQueuedThreads() && System.currentTimeMillis() < deadline) {
                Uninterruptibles.sleepUninterruptibly(5, TimeUnit.MILLISECONDS);
            }
        };

        handler.dropSnapshot(dropSnapshotStmt("ss2"));

        ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                () -> restore.get(0).get(10, TimeUnit.SECONDS));
        Assertions.assertTrue(e.getCause().getMessage().contains("Failed to get info of snapshot 'ss2'"),
                e.getCause().getMessage());
        Assertions.assertEquals(2, snapshotInfoReads.get());
        Assertions.assertNull(handler.getJob(CatalogMocker.TEST_DB_ID));
    }

    @Test
    public void testOtherRestoresOfTheSnapshotDoNotHideItsDropFromARead() throws Exception {
        // During the snapshot info read of a RESTORE of ss2, a second RESTORE of ss2 fails on a wrong backup
        // timestamp, DROP SNAPSHOT deletes ss2, BACKUP takes ss2 again, and a third RESTORE of ss2 fails on the old
        // backup timestamp. Each RESTORE removes only its own read, so the first one still knows that its read no
        // longer holds, reads again and fails, instead of using the old job info with the new meta
        setUpRepositoryWithSnapshots();
        List<DdlException> otherRestores = Lists.newArrayList();
        afterSnapshotInfoRead = () -> {
            afterSnapshotInfoRead = () -> { };
            otherRestores.add(Assertions.assertThrows(DdlException.class,
                    () -> handler.process(restoreStmt("ss2", "2018-09-09-09-09-09"))));
            try {
                handler.dropSnapshot(dropSnapshotStmt("ss2"));
            } catch (DdlException e) {
                throw new IllegalStateException(e);
            }
            snapshotTimestamps.put("ss2", "2018-09-09-09-09-09");
            snapshotMetas.put("ss2", new BackupMeta(Lists.newArrayList(snapshotTable)));
            otherRestores.add(Assertions.assertThrows(DdlException.class,
                    () -> handler.process(restoreStmt("ss2"))));
        };

        DdlException e = Assertions.assertThrows(DdlException.class,
                () -> handler.process(restoreStmt("ss2")));

        Assertions.assertTrue(e.getMessage().contains("Failed to get info of snapshot 'ss2'"), e.getMessage());
        Assertions.assertEquals(2, otherRestores.size());
        for (DdlException other : otherRestores) {
            Assertions.assertTrue(other.getMessage().contains("Failed to get info of snapshot 'ss2'"),
                    other.getMessage());
        }
        // the first read of the first RESTORE, one read of each other RESTORE, and the second read of the first
        Assertions.assertEquals(4, snapshotInfoReads.get());
        Assertions.assertNull(handler.getJob(CatalogMocker.TEST_DB_ID));
    }

    @Test
    public void testRestoreRefusesBackupTimestampWithSlash() throws Exception {
        // The backup timestamp completes the name of a job info file in the directory of the snapshot, so one with
        // '/' is refused before the snapshot info is read
        setUpRepositoryWithSnapshots();

        DdlException e = Assertions.assertThrows(DdlException.class,
                () -> handler.process(restoreStmt("ss2", "2018-08-08/08-08-08")));

        Assertions.assertTrue(e.getMessage().contains("Invalid backup_timestamp property"), e.getMessage());
        Assertions.assertEquals(0, snapshotInfoReads.get());
        Assertions.assertNull(handler.getJob(CatalogMocker.TEST_DB_ID));
    }

    @Test
    public void testRestoreAcceptsBackupTimestampsWithAndWithoutMilliseconds()
            throws Exception {
        // The RESTORE documentation shows backup timestamps with and without milliseconds
        setUpRepositoryWithSnapshots();
        snapshotTimestamps.put("ss3", "2024-12-09-10-25-58-842");
        snapshotMetas.put("ss3", new BackupMeta(Lists.newArrayList(snapshotTable)));

        for (RestoreStmt restore : List.of(restoreStmt("ss2", BACKUP_TIMESTAMP),
                restoreStmt("ss3", "2024-12-09-10-25-58-842"))) {
            handler.process(restore);
            Assertions.assertInstanceOf(RestoreJob.class, handler.getJob(CatalogMocker.TEST_DB_ID));
            handler.dbIdToBackupOrRestoreJob.clear();
        }
        Assertions.assertEquals(2, snapshotInfoReads.get());
    }
}
