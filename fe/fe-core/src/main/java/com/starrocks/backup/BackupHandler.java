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
//   https://github.com/apache/incubator-doris/blob/master/fe/fe-core/src/main/java/org/apache/doris/backup/BackupHandler.java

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

import com.google.common.base.Preconditions;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.google.gson.annotations.SerializedName;
import com.starrocks.backup.AbstractJob.JobType;
import com.starrocks.backup.BackupJob.BackupJobState;
import com.starrocks.backup.BackupJobInfo.BackupTableInfo;
import com.starrocks.backup.mv.MvRestoreContext;
import com.starrocks.catalog.Catalog;
import com.starrocks.catalog.Database;
import com.starrocks.catalog.Function;
import com.starrocks.catalog.FunctionName;
import com.starrocks.catalog.InternalCatalog;
import com.starrocks.catalog.MaterializedIndex.IndexExtState;
import com.starrocks.catalog.MaterializedView;
import com.starrocks.catalog.OlapTable;
import com.starrocks.catalog.Partition;
import com.starrocks.catalog.PartitionNames;
import com.starrocks.catalog.Table;
import com.starrocks.catalog.TableName;
import com.starrocks.common.Config;
import com.starrocks.common.DdlException;
import com.starrocks.common.ErrorCode;
import com.starrocks.common.ErrorReport;
import com.starrocks.common.Pair;
import com.starrocks.common.io.Writable;
import com.starrocks.common.util.FrontendDaemon;
import com.starrocks.common.util.concurrent.lock.LockType;
import com.starrocks.common.util.concurrent.lock.Locker;
import com.starrocks.memory.MemoryTrackable;
import com.starrocks.memory.estimate.Estimator;
import com.starrocks.persist.ImageWriter;
import com.starrocks.persist.TableRefPersist;
import com.starrocks.persist.metablock.SRMetaBlockEOFException;
import com.starrocks.persist.metablock.SRMetaBlockException;
import com.starrocks.persist.metablock.SRMetaBlockID;
import com.starrocks.persist.metablock.SRMetaBlockReader;
import com.starrocks.persist.metablock.SRMetaBlockWriter;
import com.starrocks.qe.ConnectContext;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.server.RunMode;
import com.starrocks.server.WarehouseManager;
import com.starrocks.sql.ast.AbstractBackupStmt;
import com.starrocks.sql.ast.BackupStmt;
import com.starrocks.sql.ast.BackupStmt.BackupType;
import com.starrocks.sql.ast.CancelBackupStmt;
import com.starrocks.sql.ast.CatalogRef;
import com.starrocks.sql.ast.CreateRepositoryStmt;
import com.starrocks.sql.ast.DropRepositoryStmt;
import com.starrocks.sql.ast.DropSnapshotStmt;
import com.starrocks.sql.ast.FunctionRef;
import com.starrocks.sql.ast.PartitionRef;
import com.starrocks.sql.ast.RestoreStmt;
import com.starrocks.sql.ast.TableRef;
import com.starrocks.task.DirMoveTask;
import com.starrocks.task.DownloadTask;
import com.starrocks.task.SnapshotTask;
import com.starrocks.task.UploadTask;
import com.starrocks.thrift.TFinishTaskRequest;
import com.starrocks.thrift.TTaskType;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

import static com.starrocks.scheduler.MVActiveChecker.MV_BACKUP_INACTIVE_REASON;

public class BackupHandler extends FrontendDaemon implements Writable, MemoryTrackable {

    private static final Logger LOG = LogManager.getLogger(BackupHandler.class);

    private static final long FAKE_DB_ID = -1;

    public static final int SIGNATURE_VERSION = 1;
    public static final Path BACKUP_ROOT_DIR = Paths.get(Config.tmp_dir, "backup").normalize();
    public static final Path RESTORE_ROOT_DIR = Paths.get(Config.tmp_dir, "restore").normalize();

    public static final Path TEST_BACKUP_ROOT_DIR = Paths.get(Config.tmp_dir, "test_backup").normalize();

    @SerializedName("rm")
    private RepositoryMgr repoMgr = new RepositoryMgr();

    // db id -> last running or finished backup/restore jobs
    // We only save the last backup/restore job of a database.
    // Newly submitted job will replace the current job, only if current job is finished or cancelled.
    // If the last job is finished, user can get the job info from repository. If the last job is cancelled,
    // user can get the error message before submitting the next one.
    // Use ConcurrentMap to get rid of locks.
    // Backup/Restore job for external catalog using -1 to identify the job in dbIdToBackupOrRestoreJob
    // which means that only one external catalog backup/restore job can be run in entire cluster
    protected Map<Long, AbstractJob> dbIdToBackupOrRestoreJob = Maps.newConcurrentMap();

    protected MvRestoreContext mvRestoreContext = new MvRestoreContext();

    // this lock is used for handling one backup or restore request at a time.
    private ReentrantLock seqlock = new ReentrantLock();

    // The snapshot info reads of RESTORE statements, which run without the lock, each from its start until RESTORE has
    // checked it under the lock. DROP SNAPSHOT marks the reads of the snapshots it started deleting, so RESTORE knows
    // under the lock whether its read still holds. Like the lock, they cover the statements that this FE runs
    private final Set<SnapshotInfoRead> snapshotInfoReads = Sets.newConcurrentHashSet();

    // RESTORE reads the snapshot info again, without the lock, when it may have changed before RESTORE got the lock,
    // and fails after this many reads
    private static final int MAX_RESTORE_SNAPSHOT_INFO_READS = 3;

    private boolean isInit = false;

    private GlobalStateMgr globalStateMgr;

    public BackupHandler() {
        // for persist
    }

    public BackupHandler(GlobalStateMgr globalStateMgr) {
        super("backup-handler", 3000L);
        this.globalStateMgr = globalStateMgr;
    }

    public void setGlobalStateMgr(GlobalStateMgr globalStateMgr) {
        this.globalStateMgr = globalStateMgr;
    }

    @Override
    public synchronized void start() {
        Preconditions.checkNotNull(globalStateMgr);
        super.start();
        repoMgr.start();
    }

    public RepositoryMgr getRepoMgr() {
        return repoMgr;
    }

    private boolean init() {
        // Check and create backup dir if necessarily
        File backupDir = new File(BACKUP_ROOT_DIR.toString());
        if (!backupDir.exists()) {
            if (!backupDir.mkdirs()) {
                LOG.warn("failed to create backup dir: " + BACKUP_ROOT_DIR);
                return false;
            }
        } else {
            if (!backupDir.isDirectory()) {
                LOG.warn("backup dir is not a directory: " + BACKUP_ROOT_DIR);
                return false;
            }
        }

        // Check and create restore dir if necessarily
        File restoreDir = new File(RESTORE_ROOT_DIR.toString());
        if (!restoreDir.exists()) {
            if (!restoreDir.mkdirs()) {
                LOG.warn("failed to create restore dir: " + RESTORE_ROOT_DIR);
                return false;
            }
        } else {
            if (!restoreDir.isDirectory()) {
                LOG.warn("restore dir is not a directory: " + RESTORE_ROOT_DIR);
                return false;
            }
        }
        isInit = true;
        return true;
    }

    public AbstractJob getJob(long dbId) {
        return dbIdToBackupOrRestoreJob.get(dbId);
    }

    @Override
    protected void runAfterCatalogReady() {
        if (!isInit) {
            if (!init()) {
                return;
            }
        }

        for (AbstractJob job : dbIdToBackupOrRestoreJob.values()) {
            job.setGlobalStateMgr(globalStateMgr);
            job.run();
        }
    }

    // handle create repository stmt
    public void createRepository(CreateRepositoryStmt stmt) throws DdlException {
        if (stmt.hasBroker()) {
            if (!globalStateMgr.getBrokerMgr().containsBroker(stmt.getBrokerName())) {
                ErrorReport
                        .reportDdlException(ErrorCode.ERR_COMMON_ERROR, "broker does not exist: " + stmt.getBrokerName());
            }
        }

        BlobStorage storage = new BlobStorage(stmt.getBrokerName(), stmt.getProperties(), stmt.hasBroker());
        long repoId = globalStateMgr.getNextId();
        String location = stmt.getLocation();
        while (location.endsWith("/")) {
            location = location.substring(0, location.length() - 1);
        }
        Repository repo = new Repository(repoId, stmt.getName(), stmt.isReadOnly(), location, storage);

        Status st = repoMgr.addAndInitRepoIfNotExist(repo);
        if (!st.ok()) {
            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                    "Failed to create repository: " + st.getErrMsg());
        }
    }

    // handle drop repository stmt
    public void dropRepository(DropRepositoryStmt stmt) throws DdlException {
        tryLock();
        try {
            Repository repo = repoMgr.getRepo(stmt.getRepoName());
            if (repo == null) {
                ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Repository does not exist");
            }

            for (AbstractJob job : dbIdToBackupOrRestoreJob.values()) {
                if (!job.isDone() && job.getRepoId() == repo.getId()) {
                    ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                            "Backup or restore job is running on this repository."
                                    + " Can not drop it");
                }
            }

            Status st = repoMgr.removeRepo(repo.getName());
            if (!st.ok()) {
                ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                        "Failed to drop repository: " + st.getErrMsg());
            }
        } finally {
            seqlock.unlock();
        }
    }

    // the entry method of submitting a backup or restore job
    public void process(ConnectContext context, AbstractBackupStmt stmt) throws DdlException {
        // A snapshot is one directory of the repository
        if (stmt instanceof BackupStmt && Strings.nullToEmpty(stmt.getLabel()).contains("/")) {
            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Invalid snapshot name: " + stmt.getLabel()
                    + ". A snapshot name cannot contain '/'");
        }
        // The backup timestamp completes the name of a job info file in the directory of the snapshot
        if (stmt instanceof RestoreStmt
                && Strings.nullToEmpty(((RestoreStmt) stmt).getBackupTimestamp()).contains("/")) {
            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Invalid backup_timestamp property: "
                    + ((RestoreStmt) stmt).getBackupTimestamp() + ". A backup timestamp cannot contain '/'");
        }

        for (int read = 1; ; read++) {
            // A missing repository or snapshot info fails here, before the lock that the statements of every
            // repository take, so a repository that does not answer this read does not hold the lock. The read is
            // registered before it starts, so a DROP SNAPSHOT that ends after the read started marks it
            Repository checkedRepository = getRepository(stmt.getRepoName());
            SnapshotInfoRead infoRead = null;
            try {
                BackupJobInfo checkedJobInfo = null;
                if (stmt instanceof RestoreStmt) {
                    infoRead = new SnapshotInfoRead(checkedRepository.getId(), stmt.getLabel());
                    snapshotInfoReads.add(infoRead);
                    checkedJobInfo = readJobInfo(checkedRepository, (RestoreStmt) stmt);
                }

                // Try to get sequence lock.
                // We expect at most one operation on a repo at same time.
                // But this operation may take a few seconds with lock held.
                // So we use tryLock() to give up this operation if we can not get lock.
                // The repository is looked up again and the snapshot info checked under the lock, so DROP REPOSITORY
                // and DROP SNAPSHOT can not change them before the job is registered.
                tryLock();
                try {
                    Repository repository = getRepository(stmt.getRepoName());
                    // In this cluster only DROP SNAPSHOT deletes a snapshot, and BACKUP refuses an existing name, so
                    // the snapshot info holds unless the repository was created again or a DROP SNAPSHOT started
                    // deleting the snapshot since the read started
                    if (infoRead == null || (repository.getId() == checkedRepository.getId() && !infoRead.stale)) {
                        submitJob(context, stmt, repository, checkedJobInfo);
                        return;
                    }
                } finally {
                    seqlock.unlock();
                }
            } finally {
                if (infoRead != null) {
                    snapshotInfoReads.remove(infoRead);
                }
            }
            // The snapshot info may have changed, so it is read again, without the lock
            if (read == MAX_RESTORE_SNAPSHOT_INFO_READS) {
                ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Repository " + stmt.getRepoName()
                        + " kept changing while RESTORE was submitted. Please try again");
            }
        }
    }

    private Repository getRepository(String repoName) throws DdlException {
        Repository repository = repoMgr.getRepo(repoName);
        if (repository == null) {
            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Repository " + repoName + " does not exist");
        }
        return repository;
    }

    // Check if snapshot exist in repository, if existed, get jobInfo for restore process
    private BackupJobInfo readJobInfo(Repository repository, RestoreStmt stmt) throws DdlException {
        List<BackupJobInfo> infos = Lists.newArrayList();
        Status status = repository.getSnapshotInfoFile(stmt.getLabel(), stmt.getBackupTimestamp(), infos);
        if (!status.ok()) {
            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                    "Failed to get info of snapshot '" + stmt.getLabel() + "' because: "
                            + status.getErrMsg() + ". Maybe specified wrong backup timestamp");
        }
        Preconditions.checkState(infos.size() == 1);
        return infos.get(0);
    }

    // A read of the snapshot info of label in a repository by RESTORE
    private static final class SnapshotInfoRead {
        private final long repositoryId;
        private final String label;
        // Set under the lock by a DROP SNAPSHOT that started deleting the snapshot of this read
        private boolean stale = false;

        private SnapshotInfoRead(long repositoryId, String label) {
            this.repositoryId = repositoryId;
            this.label = Strings.nullToEmpty(label);
        }
    }

    // Marks the reads of the snapshot info of snapshotNames in repository as stale. A label with '/' is a path that can
    // lead into the directory of any snapshot of the repository, so a drop of any snapshot of the repository marks its
    // reads
    private void markSnapshotInfoReadsStale(Repository repository, List<String> snapshotNames) {
        for (SnapshotInfoRead read : snapshotInfoReads) {
            if (read.repositoryId == repository.getId()
                    && (read.label.contains("/") || snapshotNames.contains(read.label))) {
                read.stale = true;
            }
        }
    }

    private void submitJob(ConnectContext context, AbstractBackupStmt stmt, Repository repository,
                           BackupJobInfo jobInfo) throws DdlException {
        Database db = null;

        if (stmt instanceof RestoreStmt) {
            if (jobInfo.dbName == null || jobInfo.dbName.isEmpty()) {
                // if jobInfo.dbName == null, means that this snapshot only contains external catalog info
                if ((stmt.getOriginDbName() != null && !stmt.getOriginDbName().isEmpty()) ||
                        stmt.getDbName() != null && !stmt.getDbName().isEmpty()) {
                    ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                            "Can not specify database for external catalog snapshot");
                }

                if (!stmt.containsExternalCatalog()) {
                    // set `ALL` flag for external catalog restore if no `CATALOG(s)` set in restore stmt
                    stmt.setAllExternalCatalog();
                }
            } else if (stmt.containsExternalCatalog()) {
                ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                        "This is not a snapshot for external catalog restore, snapshot: " + stmt.getLabel());
            }
        }

        if (!stmt.containsExternalCatalog()) {
            // check if db exist
            String dbName = stmt.getDbName();
            if (dbName == null) {
                // if target dbName if null, use dbName in snapshot
                dbName = jobInfo.dbName;
            }

            db = globalStateMgr.getLocalMetastore().getDb(dbName);
            if (db == null) {
                if (stmt instanceof RestoreStmt) {
                    try {
                        globalStateMgr.getLocalMetastore().createDb(dbName, null);
                        db = globalStateMgr.getLocalMetastore().getDb(dbName);
                        if (db == null) {
                            ErrorReport.reportDdlException(ErrorCode.ERR_BAD_DB_ERROR, dbName);
                        }
                    } catch (Exception e) {
                        ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                                "Can not create database: " + dbName + " in restore process");
                    }
                } else {
                    ErrorReport.reportDdlException(ErrorCode.ERR_BAD_DB_ERROR, dbName);
                }
            }
        }

        // Check if there is backup or restore job running on this database
        AbstractJob currentJob = dbIdToBackupOrRestoreJob.get(stmt.containsExternalCatalog() ? FAKE_DB_ID : db.getId());
        if (currentJob != null && currentJob.getDbId() == FAKE_DB_ID && !currentJob.isDone()) {
            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                    "Can only run one backup or restore job of external catalog");
        } else if (currentJob != null && !currentJob.isDone()) {
            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                    "Can only run one backup or restore job of a database at same time");
        }

        if (stmt instanceof BackupStmt) {
            backup(context, repository, db, (BackupStmt) stmt);
        } else if (stmt instanceof RestoreStmt) {
            restore(repository, db, (RestoreStmt) stmt, jobInfo);
        }
    }

    private void tryLock() throws DdlException {
        try {
            if (!seqlock.tryLock(10, TimeUnit.SECONDS)) {
                ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Another backup or restore job"
                        + " is being submitted. Please wait and try again");
            }
        } catch (InterruptedException e) {
            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Got interrupted exception when "
                    + "try locking. Try again");
        }
    }

    private void backup(ConnectContext context, Repository repository, Database db, BackupStmt stmt) throws DdlException {
        if (repository.isReadOnly()) {
            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Repository " + repository.getName()
                    + " is read only");
        }

        // Check if backup objects are valid
        // This is just a pre-check to avoid most of the invalid backup requests.
        // Also calculate the signature for incremental backup check.
        List<TableRef> tblRefs = stmt.getTableRefs();
        BackupMeta curBackupMeta = null;
        Locker locker = new Locker();
        if (!stmt.containsExternalCatalog()) {
            locker.lockDatabase(db.getId(), LockType.READ);
        }
        try {
            List<Table> backupTbls = Lists.newArrayList();
            for (TableRef tblRef : tblRefs) {
                String tblName = tblRef.getTableName();
                Table tbl = GlobalStateMgr.getCurrentState().getLocalMetastore().getTable(db.getFullName(), tblName);
                if (tbl == null) {
                    ErrorReport.reportDdlException(ErrorCode.ERR_BAD_TABLE_ERROR, tblName);
                    return;
                }
                if (!tbl.isSupportBackupRestore()) {
                    ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                            "Table: " + tblName + " can not support backup restore, type: " +
                                    tbl.getType());
                }

                if (tbl.isOlapView()) {
                    backupTbls.add(tbl);
                    continue;
                }

                OlapTable olapTbl = (OlapTable) tbl;
                if (olapTbl.existTempPartitions()) {
                    ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                            "Do not support backing up table with temp partitions");
                }

                PartitionRef partitionRef = tblRef.getPartitionRef();
                if (partitionRef != null) {
                    if (partitionRef.isTemp()) {
                        ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                                "Do not support backing up temp partitions");
                    }

                    for (String partName : partitionRef.getPartitionNames()) {
                        Partition partition = olapTbl.getPartition(partName);
                        if (partition == null) {
                            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                                    "Unknown partition " + partName + " in table" + tblName);
                        }
                    }
                }

                // copy a table with selected partitions for calculating the signature
                List<String> reservedPartitions = partitionRef == null ? null : partitionRef.getPartitionNames();
                OlapTable copiedTbl = olapTbl.selectiveCopy(reservedPartitions, true, IndexExtState.VISIBLE);
                if (copiedTbl == null) {
                    ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                            "Failed to copy table " + tblName + " with selected partitions");
                }
                if (copiedTbl.isMaterializedView()) {
                    MaterializedView copiedMv = (MaterializedView) copiedTbl;
                    copiedMv.setInactiveAndReason(String.format("Set the materialized view %s inactive because %s",
                            copiedMv.getName(), MV_BACKUP_INACTIVE_REASON));
                }
                backupTbls.add(copiedTbl);
            }
            curBackupMeta = new BackupMeta(backupTbls);
        } finally {
            if (!stmt.containsExternalCatalog()) {
                locker.unLockDatabase(db.getId(), LockType.READ);
            }
        }

        // Check if label already be used
        List<String> existSnapshotNames = Lists.newArrayList();
        Status st = repository.listSnapshots(existSnapshotNames);
        if (!st.ok()) {
            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, st.getErrMsg());
        }
        if (existSnapshotNames.contains(stmt.getLabel())) {
            if (stmt.getType() == BackupType.FULL) {
                ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Snapshot with name '"
                        + stmt.getLabel() + "' already exist in repository");
            } else {
                ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Currently does not support "
                        + "incremental backup");

                // TODO:
                // This is a incremental backup, the existing snapshot in repository will be treated
                // as base snapshot.
                // But first we need to check if the existing snapshot has same meta.
                List<BackupMeta> backupMetas = Lists.newArrayList();
                st = repository.getSnapshotMetaFile(stmt.getLabel(), backupMetas, -1, -1);
                if (!st.ok()) {
                    ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                            "Failed to get existing meta info for repository: "
                                    + st.getErrMsg());
                }
                Preconditions.checkState(backupMetas.size() == 1);

                if (!curBackupMeta.compatibleWith(backupMetas.get(0))) {
                    ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                            "Can not make incremental backup. Meta does not compatible");
                }
            }
        }

        // Create a backup job
        long dbId = stmt.containsExternalCatalog() ? FAKE_DB_ID : db.getId();
        String dbName = stmt.containsExternalCatalog() ? "" : db.getOriginName();

        List<TableRefPersist> tableRefPersists = Lists.newArrayList();
        for (TableRef tableRef : tblRefs) {
            PartitionRef partitionRef = tableRef.getPartitionRef();
            PartitionNames partitionNames = null;
            if (partitionRef != null) {
                partitionNames = new PartitionNames(partitionRef.isTemp(), partitionRef.getPartitionNames());
            }

            tableRefPersists.add(new TableRefPersist(
                    new TableName(
                            tableRef.getCatalogName() == null ? context.getCurrentCatalog() : tableRef.getCatalogName(),
                            tableRef.getDbName() == null ? db.getFullName() : tableRef.getDbName(),
                            tableRef.getTableName()),
                    tableRef.getAlias(),
                    partitionNames));
        }

        BackupJob backupJob = new BackupJob(stmt.getLabel(), dbId, dbName, tableRefPersists,
                stmt.getTimeoutMs(), globalStateMgr, repository.getId());
        List<Function> allFunctions = Lists.newArrayList();

        if (!stmt.containsExternalCatalog() && (!stmt.withOnClause() || stmt.allFunction())) {
            for (Map.Entry<String, List<Function>> entry : db.getNameToFunction().entrySet()) {
                List<Function> fns = entry.getValue();
                allFunctions.addAll(fns);
            }
        } else if (!stmt.containsExternalCatalog()) {
            for (FunctionRef fnRef : stmt.getFnRefs()) {
                String functionName = fnRef.getFunctionName();

                List<Function> functionList = db.getFunctionsByName(functionName);
                if (functionList.isEmpty()) {
                    ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                            "Invalid backup function(s), function name: " + functionName);
                }

                allFunctions.addAll(functionList);
            }
        }
        backupJob.setBackupFunctions(allFunctions);
        List<Catalog> backupCatalogs = Lists.newArrayList();
        for (CatalogRef catalogRef : stmt.getExternalCatalogRefs()) {
            backupCatalogs.add(getCatalog(catalogRef.getCatalogName()));
        }
        backupJob.setBackupCatalogs(backupCatalogs);

        // write log
        globalStateMgr.getEditLog().logBackupJob(backupJob);

        // must put to dbIdToBackupOrRestoreJob after edit log, otherwise the state of job may be changed.
        dbIdToBackupOrRestoreJob.put(dbId, backupJob);

        LOG.info("finished to submit backup job: {}", backupJob);
    }

    private Catalog getCatalog(String catalogName) throws DdlException {
        Preconditions.checkNotNull(globalStateMgr, "globalStateMgr is null");
        Catalog catalog = globalStateMgr.getCatalogMgr().getCatalogByName(catalogName);
        if (catalog == null) {
            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                    "external catalog " + catalogName + " does not existed.");
        }
        return catalog;
    }

    private void restore(Repository repository, Database db, RestoreStmt stmt, BackupJobInfo jobInfo) throws DdlException {
        BackupMeta backupMeta = downloadAndDeserializeMetaInfo(jobInfo, repository, stmt);
        // A restore job can not run without the meta, so the statement fails instead of registering one
        if (backupMeta == null) {
            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Failed to read the backup meta of snapshot '"
                    + stmt.getLabel() + "' in repository " + repository.getName());
        }

        // check the original dbName existed in snapshot or not
        if (!stmt.getOriginDbName().isEmpty() && !stmt.getOriginDbName().equals(jobInfo.dbName)) {
            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                    "target database: " + stmt.getOriginDbName() + " is not existed in snapshot");
        }

        // If restore statement contains `ON` clause, filter the specified backup objects which are needed through infomation
        // provide in stmt and BackupMeta.
        if (stmt.withOnClause()) {
            checkAndFilterRestoreObjsExistInSnapshot(jobInfo, stmt.getTableRefs(), stmt, backupMeta);
        }

        // For UDFs restore, restore all functions in BackupMeta if statement does not contains `ON` clause or contains `ON`
        // and `ALL` clause for functions. Otherwise, restore the functions specified after `ON` clause in restore statement.
        if (stmt.withOnClause() && backupMeta != null) {
            checkAndFilterRestoreFunctionsInBackupMeta(stmt, backupMeta);
        }

        if (stmt.containsExternalCatalog()) {
            checkAndFilterRestoreCatalogsInBackupMeta(stmt, backupMeta);
        }

        // Create a restore job
        RestoreJob restoreJob = null;
        if (backupMeta != null) {
            for (BackupTableInfo tblInfo : jobInfo.tables.values()) {
                Table remoteTbl = backupMeta.getTable(tblInfo.name);
                if (!remoteTbl.isSupportBackupRestore()) {
                    ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                            "Table: " + remoteTbl.getName() +
                                    " can not support backup restore, type: " + remoteTbl.getType());
                }
                mvRestoreContext.addIntoMvBaseTableBackupInfoIfNeeded(db.getOriginName(), remoteTbl, jobInfo, tblInfo);
            }
        }

        long dbId = stmt.containsExternalCatalog() ? FAKE_DB_ID : db.getId();
        String dbName = stmt.containsExternalCatalog() ? "" : db.getOriginName();

        int replicationNum = RunMode.defaultReplicationNum();
        String replicationNumProp = stmt.getProperties().get("replication_num");
        if (!Strings.isNullOrEmpty(replicationNumProp)) {
            replicationNum = Integer.parseInt(replicationNumProp);
        }

        restoreJob = new RestoreJob(stmt.getLabel(), stmt.getBackupTimestamp(),
                dbId, dbName, jobInfo, stmt.allowLoad(), replicationNum,
                stmt.getTimeoutMs(), globalStateMgr, repository.getId(), backupMeta, mvRestoreContext);
        globalStateMgr.getEditLog().logRestoreJob(restoreJob);

        // must put to dbIdToBackupOrRestoreJob after edit log, otherwise the state of job may be changed.
        dbIdToBackupOrRestoreJob.put(dbId, restoreJob);

        LOG.info("finished to submit restore job: {}", restoreJob);
    }

    // Process DROP SNAPSHOT statement
    public void dropSnapshot(DropSnapshotStmt stmt) throws DdlException {
        // Try to get sequence lock to ensure no concurrent backup/restore operations. As in dropRepository, it is
        // taken before the repository lookup, so the job check and the deletes use the same repository
        tryLock();
        Repository repository = null;
        // the snapshots whose deletes this statement started
        List<String> deletingSnapshots = null;
        try {
            // Check if repo exist
            String repoName = stmt.getRepoName();
            repository = repoMgr.getRepo(repoName);
            if (repository == null) {
                ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Repository " + repoName + " does not exist");
            }

            if (repository.isReadOnly()) {
                ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Repository " + repository.getName()
                        + " is read only");
            }

            Status status;
            String minTimestamp = Strings.emptyToNull(stmt.getMinTimestamp());
            String maxTimestamp = Strings.emptyToNull(stmt.getMaxTimestamp());

            if (!Strings.isNullOrEmpty(stmt.getSnapshotName())) {
                // Drop specific snapshot
                checkSnapshotsExist(repository, Lists.newArrayList(stmt.getSnapshotName()));
                if (minTimestamp != null || maxTimestamp != null) {
                    // SNAPSHOT = 'x' AND TIMESTAMP ...: x is dropped only if its timestamp matches
                    List<String> matched = findSnapshotsByTimestamp(repository,
                            Lists.newArrayList(stmt.getSnapshotName()), minTimestamp, maxTimestamp);
                    if (matched.isEmpty()) {
                        ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Snapshot '"
                                + stmt.getSnapshotName() + "' does not match the timestamp filter");
                    }
                }
                checkSnapshotsNotInUse(repository, Lists.newArrayList(stmt.getSnapshotName()));
                deletingSnapshots = Lists.newArrayList(stmt.getSnapshotName());
                status = repository.deleteSnapshot(stmt.getSnapshotName());
                if (!status.ok()) {
                    ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                            "Failed to drop snapshot '" + stmt.getSnapshotName() + "': " + status.getErrMsg());
                }
                LOG.info("Successfully dropped snapshot '{}' from repository '{}'", stmt.getSnapshotName(), repoName);
            } else if (!stmt.getSnapshotNames().isEmpty()) {
                // Drop multiple snapshots specified in IN clause
                checkSnapshotsExist(repository, stmt.getSnapshotNames());
                checkSnapshotsNotInUse(repository, stmt.getSnapshotNames());
                deletingSnapshots = stmt.getSnapshotNames();
                dropSnapshots(repository, stmt.getSnapshotNames());
            } else if (minTimestamp != null || maxTimestamp != null) {
                // Drop snapshots based on timestamp filter
                List<String> matched = findSnapshotsByTimestamp(repository, null, minTimestamp, maxTimestamp);
                if (matched.isEmpty()) {
                    ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                            "Failed to drop snapshots with timestamp filter: "
                                    + "No snapshots found matching the timestamp criteria");
                }
                checkSnapshotsNotInUse(repository, matched);
                deletingSnapshots = matched;
                dropSnapshots(repository, matched);
            } else {
                ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                        "Must specify snapshot name or timestamp filter for DROP SNAPSHOT");
            }
        } finally {
            // Marked after the deletes, so a RESTORE whose read started before they ended reads the snapshot info
            // again. A delete that fails may still have removed files, so it marks too. A drop refused before its first
            // delete changed nothing and marks nothing
            if (deletingSnapshots != null) {
                markSnapshotInfoReadsStale(repository, deletingSnapshots);
            }
            seqlock.unlock();
        }
    }

    // Drop each snapshot; a failure does not stop the others
    private void dropSnapshots(Repository repository, List<String> snapshotNames) throws DdlException {
        int successCount = 0;
        int failCount = 0;
        for (String snapshotName : snapshotNames) {
            Status status = repository.deleteSnapshot(snapshotName);
            if (status.ok()) {
                successCount++;
            } else {
                failCount++;
                LOG.warn("Failed to drop snapshot '{}' from repository '{}': {}",
                        snapshotName, repository.getName(), status.getErrMsg());
            }
        }
        LOG.info("Dropped {} snapshots successfully, {} failed from repository '{}'",
                successCount, failCount, repository.getName());

        if (failCount > 0) {
            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                    "Failed to drop " + failCount + " out of " + (successCount + failCount) + " snapshots");
        }
    }

    // The given snapshots, or all snapshots of the repository when snapshotNames is null, that have a backup
    // timestamp within the bounds; a null bound is open
    private List<String> findSnapshotsByTimestamp(Repository repository, List<String> snapshotNames,
                                                  String minTimestamp, String maxTimestamp) throws DdlException {
        List<String> matched = Lists.newArrayList();
        Status status = repository.findSnapshotsByTimestamp(snapshotNames, minTimestamp, maxTimestamp, matched);
        if (!status.ok()) {
            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                    "Failed to drop snapshots with timestamp filter: " + status.getErrMsg());
        }
        return matched;
    }

    // A snapshot that an unfinished backup or restore job of this repository uses is not dropped. A job whose
    // label contains '/' may keep its files inside another snapshot's directory, so it stops every drop. The
    // repository and the label are compared first: isDone() of a backup job waits while the job runs a step,
    // such as its meta upload
    private void checkSnapshotsNotInUse(Repository repository, List<String> snapshotNames) throws DdlException {
        Set<String> names = Sets.newHashSet(snapshotNames);
        for (AbstractJob job : dbIdToBackupOrRestoreJob.values()) {
            if (job.getRepoId() != repository.getId()) {
                continue;
            }
            String label = Strings.nullToEmpty(job.getLabel());
            boolean named = names.contains(label);
            if ((!named && !label.contains("/")) || job.isDone()) {
                continue;
            }
            if (named) {
                ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Snapshot '" + label
                        + "' is used by a running backup or restore job. Can not drop it");
            } else {
                ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Snapshot '" + label
                        + "' is used by a running backup or restore job. Can not drop snapshots in repository "
                        + repository.getName() + " until it finishes");
            }
        }
    }

    // Every named snapshot must be listed in the repository, otherwise nothing is dropped
    private void checkSnapshotsExist(Repository repository, List<String> snapshotNames) throws DdlException {
        List<String> listed = Lists.newArrayList();
        Status status = repository.listSnapshots(listed);
        if (!status.ok()) {
            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Failed to list snapshots in repository "
                    + repository.getName() + ": " + status.getErrMsg());
        }
        Set<String> listedNames = Sets.newHashSet(listed);
        for (String snapshotName : snapshotNames) {
            if (!listedNames.contains(snapshotName)) {
                ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Snapshot '" + snapshotName
                        + "' does not exist in repository " + repository.getName());
            }
        }
    }

    protected BackupMeta downloadAndDeserializeMetaInfo(BackupJobInfo jobInfo, Repository repo, RestoreStmt stmt) {
        // the meta version is used when reading backup meta from file.
        // we do not persist this field, because this is just a temporary solution.
        // the true meta version should be getting from backup job info, which is saved when doing backup job.
        // But the earlier version of StarRocks do not save the meta version in backup job info, so we allow user to
        // set this 'metaVersion' in restore stmt.
        // NOTICE: because we do not persist it, this info may be lost if Frontend restart,
        // and if you don't want to lose it, backup your data again by using latest StarRocks version.
        List<BackupMeta> backupMetas = Lists.newArrayList();
        Status st = repo.getSnapshotMetaFile(jobInfo.name, backupMetas,
                stmt.getMetaVersion() == -1 ? jobInfo.metaVersion : stmt.getMetaVersion(),
                stmt.getStarRocksMetaVersion() == -1 ? jobInfo.starrocksMetaVersion : stmt.getStarRocksMetaVersion());
        if (!st.ok()) {
            return null;
        }
        Preconditions.checkState(backupMetas.size() == 1);
        return backupMetas.get(0);
    }

    protected void checkAndFilterRestoreCatalogsInBackupMeta(RestoreStmt stmt, BackupMeta backupMeta) throws DdlException {
        List<Catalog> catalogsInBackupMeta = backupMeta.getCatalogs();
        List<Catalog> restoredCatalogs = Lists.newArrayList();
        for (CatalogRef catalogRef : stmt.getExternalCatalogRefs()) {
            Optional<Catalog> hitCatalog = catalogsInBackupMeta.stream().filter(x -> catalogRef.getCatalogName()
                    .equalsIgnoreCase(x.getName())).findFirst();
            if (!hitCatalog.isPresent()) {
                ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                        "Can not find restore catalog: " + catalogRef.getCatalogName());
            }

            if (catalogRef.getAlias() != null && !catalogRef.getAlias().isEmpty()) {
                if (catalogRef.getAlias().equalsIgnoreCase(InternalCatalog.DEFAULT_INTERNAL_CATALOG_NAME)) {
                    ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                            "Do not support set alias as default catalog for external catalog restore");
                }
                hitCatalog.get().setName(catalogRef.getAlias());
            }

            restoredCatalogs.add(hitCatalog.get());
        }

        if (!restoredCatalogs.isEmpty()) {
            backupMeta.setCatalogs(restoredCatalogs);
        }
    }

    protected void checkAndFilterRestoreFunctionsInBackupMeta(RestoreStmt stmt, BackupMeta backupMeta) throws DdlException {
        List<Function> functionsInBackupMeta = backupMeta.getFunctions();
        List<Function> restoredFunctions = Lists.newArrayList();
        Set<String> hitFnNames = Sets.newHashSet();
        for (FunctionRef fnRef : stmt.getFnRefs()) {

            String functionName = fnRef.getFunctionName();
            List<Function> hitFunc = functionsInBackupMeta.stream()
                    .filter(x -> functionName.equalsIgnoreCase(x.functionName()))
                    .collect(Collectors.toList());
            if (hitFunc.isEmpty()) {
                ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                        "Can not find restore function: " + fnRef.getFnName().toString());
            }

            if (fnRef.getAlias() != null && !fnRef.getAlias().isEmpty()) {
                hitFunc.stream().forEach(fn -> fn.setFunctionName(
                        new FunctionName(fn.getFunctionName().getDb(), fnRef.getAlias())));
            }
            hitFnNames.add(hitFunc.get(0).getFunctionName().getFunction());
            restoredFunctions.addAll(hitFunc);
        }

        if (stmt.allFunction()) {
            for (Function fn : functionsInBackupMeta) {
                if (hitFnNames.contains(fn.getFunctionName().getFunction())) {
                    continue;
                }
                restoredFunctions.add(fn);
            }
        }
        backupMeta.setFunctions(restoredFunctions);
    }

    private void checkAndFilterRestoreObjsExistInSnapshot(BackupJobInfo jobInfo, List<TableRef> tblRefs, RestoreStmt stmt,
                                                          BackupMeta backupMeta) throws DdlException {
        Set<String> allTbls = Sets.newHashSet();
        Set<String> originTblName = Sets.newHashSet();
        for (TableRef tblRef : tblRefs) {
            String tblName = tblRef.getTableName();
            originTblName.add(tblName);
            if (!jobInfo.containsTbl(tblName)) {
                ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                        "Table " + tblName + " does not exist in snapshot " + jobInfo.name);
            }
            BackupTableInfo tblInfo = jobInfo.getTableInfo(tblName);
            PartitionRef partitionRef = tblRef.getPartitionRef();
            if (partitionRef != null) {
                if (partitionRef.isTemp()) {
                    ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                            "Do not support restoring temporary partitions");
                }
                // check the selected partitions
                for (String partName : partitionRef.getPartitionNames()) {
                    if (!tblInfo.containsPart(partName)) {
                        ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR,
                                "Partition " + partName + " of table " + tblName
                                        + " does not exist in snapshot " + jobInfo.name);
                    }
                }
            }

            // set alias
            if (tblRef.hasExplicitAlias()) {
                jobInfo.setAlias(tblName, tblRef.getExplicitAlias());
            }

            // only retain restore partitions
            tblInfo.retainPartitions(partitionRef == null ? null : partitionRef.getPartitionNames());
            allTbls.add(tblName);
        }

        if (backupMeta != null) {
            if (stmt.allTable()) {
                allTbls.addAll(backupMeta.getTables().values().stream()
                        .filter(x -> x.isOlapTable() && !originTblName.contains(x.getName()))
                        .map(x -> x.getName()).collect(Collectors.toSet()));
            }

            if (stmt.allMV()) {
                allTbls.addAll(backupMeta.getTables().values().stream()
                        .filter(x -> x.isOlapMaterializedView() && !originTblName.contains(x.getName()))
                        .map(x -> x.getName()).collect(Collectors.toSet()));
            }

            if (stmt.allView()) {
                allTbls.addAll(backupMeta.getTables().values().stream()
                        .filter(x -> x.isOlapView() && !originTblName.contains(x.getName()))
                        .map(x -> x.getName()).collect(Collectors.toSet()));
            }
        }

        // only retain restore tables
        jobInfo.retainTables(allTbls);
    }

    public AbstractJob getAbstractJob(boolean isExternalCatalog, String dbName) throws DdlException {
        return isExternalCatalog ? dbIdToBackupOrRestoreJob.get(FAKE_DB_ID) : getAbstractJobByDbName(dbName);
    }

    public AbstractJob getAbstractJobByDbName(String dbName) throws DdlException {
        Database db = globalStateMgr.getLocalMetastore().getDb(dbName);
        if (db == null) {
            ErrorReport.reportDdlException(ErrorCode.ERR_BAD_DB_ERROR, dbName);
        }
        return dbIdToBackupOrRestoreJob.get(db.getId());
    }

    public void cancel(CancelBackupStmt stmt) throws DdlException {
        AbstractJob job = null;
        job = getAbstractJob(stmt.isExternalCatalog(), stmt.getDbName());
        if (job == null || (job instanceof BackupJob && stmt.isRestore())
                || (job instanceof RestoreJob && !stmt.isRestore())) {
            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "No "
                    + (stmt.isRestore() ? "restore" : "backup" + " job")
                    + " is currently running");
        }

        Status status = job.cancel();
        if (!status.ok()) {
            ErrorReport.reportDdlException(ErrorCode.ERR_COMMON_ERROR, "Failed to cancel job: " + status.getErrMsg());
        }

        LOG.info("finished to cancel {} job: {}", (stmt.isRestore() ? "restore" : "backup"), job);
    }

    public boolean handleFinishedSnapshotTask(SnapshotTask task, TFinishTaskRequest request) {
        AbstractJob job = dbIdToBackupOrRestoreJob.get(task.getDbId());
        if (job == null) {
            LOG.warn("failed to find backup or restore job for task: {}", task);
            // return true to remove this task from AgentTaskQueue
            return true;
        }
        if (job instanceof BackupJob) {
            if (task.isRestoreTask()) {
                LOG.warn("expect finding restore job, but get backup job {} for task: {}", job, task);
                // return true to remove this task from AgentTaskQueue
                return true;
            }

            return ((BackupJob) job).finishTabletSnapshotTask(task, request);
        } else {
            if (!task.isRestoreTask()) {
                LOG.warn("expect finding backup job, but get restore job {} for task: {}", job, task);
                // return true to remove this task from AgentTaskQueue
                return true;
            }
            return ((RestoreJob) job).finishTabletSnapshotTask(task, request);
        }
    }

    public boolean handleFinishedSnapshotUploadTask(UploadTask task, TFinishTaskRequest request) {
        AbstractJob job = dbIdToBackupOrRestoreJob.get(task.getDbId());
        if (job == null || (job instanceof RestoreJob)) {
            LOG.info("invalid upload task: {}, no backup job is found. db id: {}", task, task.getDbId());
            return false;
        }
        BackupJob restoreJob = (BackupJob) job;
        if (restoreJob.getJobId() != task.getJobId() || restoreJob.getState() != BackupJobState.UPLOADING) {
            LOG.info("invalid upload task: {}, job id: {}, job state: {}",
                    task, restoreJob.getJobId(), restoreJob.getState().name());
            return false;
        }
        return restoreJob.finishSnapshotUploadTask(task, request);
    }

    public boolean handleDownloadSnapshotTask(DownloadTask task, TFinishTaskRequest request) {
        AbstractJob job = dbIdToBackupOrRestoreJob.get(task.getDbId());
        if (job == null || !(job instanceof RestoreJob)) {
            LOG.warn("failed to find restore job for task: {}", task);
            // return true to remove this task from AgentTaskQueue
            return true;
        }

        return ((RestoreJob) job).finishTabletDownloadTask(task, request);
    }

    public boolean handleDirMoveTask(DirMoveTask task, TFinishTaskRequest request) {
        AbstractJob job = dbIdToBackupOrRestoreJob.get(task.getDbId());
        if (job == null || !(job instanceof RestoreJob)) {
            LOG.warn("failed to find restore job for task: {}", task);
            // return true to remove this task from AgentTaskQueue
            return true;
        }

        return ((RestoreJob) job).finishDirMoveTask(task, request);
    }

    public void replayAddJob(AbstractJob job) {
        if (job.isCancelled()) {
            AbstractJob existingJob = dbIdToBackupOrRestoreJob.get(job.getDbId());
            if (existingJob == null || existingJob.isDone()) {
                LOG.error("invalid existing job: {}. current replay job is: {}",
                        existingJob, job);
                return;
            }
            existingJob.setGlobalStateMgr(globalStateMgr);
            existingJob.replayCancel();
        } else if (!job.isPending()) {
            AbstractJob existingJob = dbIdToBackupOrRestoreJob.get(job.getDbId());
            if (existingJob == null || existingJob.isDone()) {
                LOG.error("invalid existing job: {}. current replay job is: {}",
                        existingJob, job);
                return;
            }
            // We use replayed job, not the existing job, to do the replayRun().
            // Because if we use the existing job to run again,
            // for example: In restore job, PENDING will transfer to SNAPSHOTING, not DOWNLOAD.
            job.replayRun();
        }
        dbIdToBackupOrRestoreJob.put(job.getDbId(), job);
        mvRestoreContext.addIntoMvBaseTableBackupInfo(job);
    }

    public boolean report(TTaskType type, long jobId, long taskId, int finishedNum, int totalNum) {
        for (AbstractJob job : dbIdToBackupOrRestoreJob.values()) {
            if (job.getType() == JobType.BACKUP) {
                if (!job.isDone() && job.getJobId() == jobId && type == TTaskType.UPLOAD) {
                    job.taskProgress.put(taskId, Pair.create(finishedNum, totalNum));
                    return true;
                }
            } else if (job.getType() == JobType.RESTORE) {
                if (!job.isDone() && job.getJobId() == jobId && type == TTaskType.DOWNLOAD) {
                    job.taskProgress.put(taskId, Pair.create(finishedNum, totalNum));
                    return true;
                }
            }
        }
        return false;
    }

    public void saveBackupHandlerV2(ImageWriter imageWriter) throws IOException, SRMetaBlockException {
        SRMetaBlockWriter writer = imageWriter.getBlockWriter(
                SRMetaBlockID.BACKUP_MGR, 2 + dbIdToBackupOrRestoreJob.size());
        writer.writeJson(this);
        writer.writeInt(dbIdToBackupOrRestoreJob.size());
        for (AbstractJob job : dbIdToBackupOrRestoreJob.values()) {
            writer.writeJson(job);
        }
        writer.close();
    }

    public void loadBackupHandlerV2(SRMetaBlockReader reader) throws IOException, SRMetaBlockException, SRMetaBlockEOFException {
        BackupHandler data = reader.readJson(BackupHandler.class);
        this.repoMgr = data.repoMgr;

        long currentTimeMs = System.currentTimeMillis();
        reader.readCollection(AbstractJob.class, job -> {
            if (isJobExpired(job, currentTimeMs)) {
                LOG.warn("skip expired job {}", job);
                return;
            }
            dbIdToBackupOrRestoreJob.put(job.getDbId(), job);
            mvRestoreContext.addIntoMvBaseTableBackupInfo(job);
        });
    }

    /**
     * will remove finished/cancelled job periodically
     */
    private boolean isJobExpired(AbstractJob job, long currentTimeMs) {
        return (job.isDone() || job.isCancelled())
                && (currentTimeMs - job.getFinishedTime()) / 1000 > Config.history_job_keep_max_second;
    }

    public void removeOldJobs() throws DdlException {
        tryLock();
        try {
            long currentTimeMs = System.currentTimeMillis();
            Iterator<Map.Entry<Long, AbstractJob>> iterator = dbIdToBackupOrRestoreJob.entrySet().iterator();
            while (iterator.hasNext()) {
                AbstractJob job = iterator.next().getValue();
                if (isJobExpired(job, currentTimeMs)) {
                    // discard mv backup table info if needed.
                    mvRestoreContext.discardExpiredBackupTableInfo(job);

                    LOG.warn("discard expired job {}", job);
                    iterator.remove();
                }
            }
        } finally {
            seqlock.unlock();
        }
    }

    @Override
    public Map<String, Long> estimateCount() {
        return ImmutableMap.of("BackupOrRestoreJob", (long) dbIdToBackupOrRestoreJob.size());
    }

    @Override
    public long estimateSize() {
        return Estimator.estimate(repoMgr)
                + Estimator.estimate(dbIdToBackupOrRestoreJob, 5, 20);
    }

    public Map<Long, Long> getRunningBackupRestoreCount() {
        long count = dbIdToBackupOrRestoreJob.values().stream().filter(job -> !job.isDone()).count();
        Map<Long, Long> result = new HashMap<>();
        result.put(WarehouseManager.DEFAULT_WAREHOUSE_ID, count);
        return result;
    }
}
