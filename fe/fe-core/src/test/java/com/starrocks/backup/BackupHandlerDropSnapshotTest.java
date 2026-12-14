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

package com.starrocks.backup;

import com.starrocks.common.DdlException;
import com.starrocks.sql.ast.DropSnapshotStmt;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Covers BackupHandler.dropSnapshot with a real handler. RepositoryMgr and BackupHandler are Daemon threads,
 * which JMockit cannot mock class-wide, so the repository lookup and the storage calls are faked with MockUps.
 */
public class BackupHandlerDropSnapshotTest {
    private static final String REPO = "test_repo";

    private final Map<String, Repository> repos = new HashMap<>();
    private final Set<String> failingSnapshots = new HashSet<>();
    private final List<String> deletedSnapshots = new ArrayList<>();
    private final List<String> timestampCalls = new ArrayList<>();
    private final List<String> timestampMatches = new ArrayList<>();
    private final List<String> listedSnapshots = new ArrayList<>(List.of("snapshot1", "snapshot2", "snapshot3"));
    private Status listStatus = Status.OK;
    private Status timestampStatus = Status.OK;

    private BackupHandler handler;

    @BeforeEach
    public void setUp() {
        repos.put(REPO, new Repository(1, REPO, false, "s3://bucket/backup", null));
        repos.put("readonly_repo", new Repository(2, "readonly_repo", true, "s3://bucket/readonly", null));

        new MockUp<RepositoryMgr>() {
            @Mock
            public Repository getRepo(String repoName) {
                return repos.get(repoName);
            }
        };
        new MockUp<Repository>() {
            @Mock
            public Status listSnapshots(List<String> snapshotNames) {
                snapshotNames.addAll(listedSnapshots);
                return listStatus;
            }

            @Mock
            public Status deleteSnapshot(String snapshotName) {
                if (failingSnapshots.contains(snapshotName)) {
                    return new Status(Status.ErrCode.COMMON_ERROR, "cannot delete " + snapshotName);
                }
                deletedSnapshots.add(snapshotName);
                return Status.OK;
            }

            @Mock
            public Status findSnapshotsByTimestamp(List<String> snapshotNames, String minTimestamp,
                                                   String maxTimestamp, List<String> matched) {
                timestampCalls.add(snapshotNames + " " + minTimestamp + " " + maxTimestamp);
                for (String snapshotName : timestampMatches) {
                    if (snapshotNames == null || snapshotNames.contains(snapshotName)) {
                        matched.add(snapshotName);
                    }
                }
                return timestampStatus;
            }
        };

        handler = new BackupHandler();
    }

    private static DropSnapshotStmt stmt(String repoName) {
        return new DropSnapshotStmt(repoName, null);
    }

    private ReentrantLock seqlock() throws Exception {
        Field field = BackupHandler.class.getDeclaredField("seqlock");
        field.setAccessible(true);
        return (ReentrantLock) field.get(handler);
    }

    private boolean isSeqLockHeld() throws Exception {
        return seqlock().isLocked();
    }

    @Test
    public void testDropSnapshotRepositoryNotFound() {
        DropSnapshotStmt stmt = stmt("nonexistent_repo");
        stmt.setSnapshotName("snapshot1");

        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        Assertions.assertTrue(e.getMessage().contains("Repository nonexistent_repo does not exist"), e.getMessage());
        Assertions.assertTrue(deletedSnapshots.isEmpty());
    }

    @Test
    public void testDropSnapshotReadOnlyRepository() {
        DropSnapshotStmt stmt = stmt("readonly_repo");
        stmt.setSnapshotName("snapshot1");

        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        Assertions.assertTrue(e.getMessage().contains("is read only"), e.getMessage());
        Assertions.assertTrue(deletedSnapshots.isEmpty());
    }

    @Test
    public void testDropSnapshotSingleSnapshotSuccess() throws Exception {
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setSnapshotName("snapshot1");

        handler.dropSnapshot(stmt);

        Assertions.assertEquals(List.of("snapshot1"), deletedSnapshots);
        Assertions.assertFalse(isSeqLockHeld());
    }

    @Test
    public void testDropSnapshotNotInRepository() throws Exception {
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setSnapshotName("snapshot9");
        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        Assertions.assertTrue(e.getMessage().contains("Snapshot 'snapshot9' does not exist in repository test_repo"),
                e.getMessage());
        Assertions.assertTrue(deletedSnapshots.isEmpty());
        Assertions.assertFalse(isSeqLockHeld());
    }

    @Test
    public void testDropSnapshotListingFails() throws Exception {
        listStatus = new Status(Status.ErrCode.COMMON_ERROR, "listing failed");
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setSnapshotName("snapshot1");
        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        Assertions.assertTrue(e.getMessage().contains("Failed to list snapshots in repository test_repo"),
                e.getMessage());
        Assertions.assertTrue(deletedSnapshots.isEmpty());
        Assertions.assertFalse(isSeqLockHeld());
    }

    @Test
    public void testDropSnapshotSingleSnapshotFailure() throws Exception {
        failingSnapshots.add("snapshot1");
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setSnapshotName("snapshot1");

        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        Assertions.assertTrue(e.getMessage().contains("Failed to drop snapshot 'snapshot1'"), e.getMessage());
        // the sequence lock must be released on the failure path as well
        Assertions.assertFalse(isSeqLockHeld());
    }

    @Test
    public void testDropSnapshotMultipleSnapshotsAllSuccess() throws Exception {
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.addSnapshotName("snapshot1");
        stmt.addSnapshotName("snapshot2");
        stmt.addSnapshotName("snapshot3");

        handler.dropSnapshot(stmt);

        Assertions.assertEquals(List.of("snapshot1", "snapshot2", "snapshot3"), deletedSnapshots);
    }

    @Test
    public void testDropSnapshotMultipleSnapshotsPartialSuccess() {
        failingSnapshots.add("snapshot2");
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.addSnapshotName("snapshot1");
        stmt.addSnapshotName("snapshot2");
        stmt.addSnapshotName("snapshot3");

        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        Assertions.assertTrue(e.getMessage().contains("Failed to drop 1 out of 3 snapshots"), e.getMessage());
        // a failing snapshot does not stop the others from being dropped
        Assertions.assertEquals(List.of("snapshot1", "snapshot3"), deletedSnapshots);
    }

    @Test
    public void testDropSnapshotMultipleSnapshotsOneNotInRepository() {
        // one unknown name stops the statement before any snapshot is dropped
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.addSnapshotName("snapshot1");
        stmt.addSnapshotName("snapshot9");
        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        Assertions.assertTrue(e.getMessage().contains("Snapshot 'snapshot9' does not exist"), e.getMessage());
        Assertions.assertTrue(deletedSnapshots.isEmpty());
    }

    @Test
    public void testDropSnapshotMultipleSnapshotsAllFail() {
        failingSnapshots.add("snapshot1");
        failingSnapshots.add("snapshot2");
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.addSnapshotName("snapshot1");
        stmt.addSnapshotName("snapshot2");

        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        Assertions.assertTrue(e.getMessage().contains("Failed to drop 2 out of 2 snapshots"), e.getMessage());
        Assertions.assertTrue(deletedSnapshots.isEmpty());
    }

    @Test
    public void testDropSnapshotByTimestampSuccess() throws Exception {
        timestampMatches.addAll(List.of("snapshot1", "snapshot2"));
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setTimestampOperator("<=");
        stmt.setTimestamp("2024-01-01-12-00-00");

        handler.dropSnapshot(stmt);

        Assertions.assertEquals(List.of("null null 2024-01-01-12-00-00"), timestampCalls);
        Assertions.assertEquals(List.of("snapshot1", "snapshot2"), deletedSnapshots);
    }

    @Test
    public void testDropSnapshotByTimestampNoMatch() throws Exception {
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setTimestampOperator(">=");
        stmt.setTimestamp("2030-01-01-00-00-00");

        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        Assertions.assertTrue(e.getMessage().contains("No snapshots found matching the timestamp criteria"),
                e.getMessage());
        Assertions.assertTrue(deletedSnapshots.isEmpty());
        Assertions.assertFalse(isSeqLockHeld());
    }

    @Test
    public void testDropSnapshotByTimestampRange() throws Exception {
        // TIMESTAMP >= a AND TIMESTAMP <= b: both bounds reach the repository
        timestampMatches.add("snapshot2");
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setTimestampOperator(">=");
        stmt.setTimestamp("2024-01-01-00-00-00");
        stmt.setTimestampUpperBound("2024-06-30-23-59-59");

        handler.dropSnapshot(stmt);

        Assertions.assertEquals(List.of("null 2024-01-01-00-00-00 2024-06-30-23-59-59"), timestampCalls);
        Assertions.assertEquals(List.of("snapshot2"), deletedSnapshots);
    }

    @Test
    public void testDropSnapshotNameAndTimestampMatch() throws Exception {
        timestampMatches.add("snapshot1");
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setSnapshotName("snapshot1");
        stmt.setTimestampOperator("<=");
        stmt.setTimestamp("2024-01-01-12-00-00");

        handler.dropSnapshot(stmt);

        Assertions.assertEquals(List.of("[snapshot1] null 2024-01-01-12-00-00"), timestampCalls);
        Assertions.assertEquals(List.of("snapshot1"), deletedSnapshots);
    }

    @Test
    public void testDropSnapshotNameAndTimestampNoMatch() throws Exception {
        // SNAPSHOT = 'x' AND TIMESTAMP <= t drops nothing when x is newer than t
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setSnapshotName("snapshot1");
        stmt.setTimestampOperator("<=");
        stmt.setTimestamp("2024-01-01-12-00-00");

        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        Assertions.assertTrue(e.getMessage().contains("Snapshot 'snapshot1' does not match the timestamp filter"),
                e.getMessage());
        Assertions.assertTrue(deletedSnapshots.isEmpty());
        Assertions.assertFalse(isSeqLockHeld());
    }

    @Test
    public void testDropSnapshotByTimestampFailure() throws Exception {
        timestampStatus = new Status(Status.ErrCode.COMMON_ERROR, "listing failed");
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setTimestampOperator(">=");
        stmt.setTimestamp("2024-01-01-12-00-00");

        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        Assertions.assertTrue(e.getMessage().contains("Failed to drop snapshots with timestamp filter"), e.getMessage());
        Assertions.assertFalse(isSeqLockHeld());
    }

    @Test
    public void testDropSnapshotTimestampWithoutOperator() {
        // a timestamp without an operator is not a valid filter
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setTimestamp("2024-01-01-12-00-00");

        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        Assertions.assertTrue(e.getMessage().contains("Must specify snapshot name or timestamp filter"), e.getMessage());
        Assertions.assertTrue(timestampCalls.isEmpty());
    }

    @Test
    public void testDropSnapshotNoValidCriteria() throws Exception {
        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt(REPO)));
        Assertions.assertTrue(e.getMessage().contains("Must specify snapshot name or timestamp filter"), e.getMessage());
        Assertions.assertFalse(isSeqLockHeld());
    }

    @Test
    public void testDropSnapshotUsedByRunningBackup() throws Exception {
        BackupJob job = new BackupJob("snapshot1", 10, "test_db", new ArrayList<>(), 10000, null, 1);
        handler.dbIdToBackupOrRestoreJob.put(job.getDbId(), job);
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setSnapshotName("snapshot1");

        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        Assertions.assertTrue(e.getMessage().contains("'snapshot1' is used by a running backup or restore job"),
                e.getMessage());
        Assertions.assertTrue(deletedSnapshots.isEmpty());
        Assertions.assertFalse(isSeqLockHeld());
    }

    @Test
    public void testDropSnapshotsOneUsedByRunningBackup() {
        // one snapshot in use stops the IN list before any snapshot is dropped
        BackupJob job = new BackupJob("snapshot2", 10, "test_db", new ArrayList<>(), 10000, null, 1);
        handler.dbIdToBackupOrRestoreJob.put(job.getDbId(), job);
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.addSnapshotName("snapshot1");
        stmt.addSnapshotName("snapshot2");

        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        Assertions.assertTrue(e.getMessage().contains("'snapshot2' is used by a running backup or restore job"),
                e.getMessage());
        Assertions.assertTrue(deletedSnapshots.isEmpty());
    }

    @Test
    public void testDropSnapshotByTimestampUsedByRunningRestore() throws Exception {
        // a restore in progress keeps its snapshot even when the timestamp filter matches it
        RestoreJob job = new RestoreJob("snapshot1", "2024-01-01-00-00-00", 10, "test_db", null, false, 3, 10000,
                null, 1, null, null);
        handler.dbIdToBackupOrRestoreJob.put(job.getDbId(), job);
        timestampMatches.addAll(List.of("snapshot1", "snapshot2"));
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setTimestampOperator("<=");
        stmt.setTimestamp("2024-01-01-12-00-00");

        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        Assertions.assertTrue(e.getMessage().contains("'snapshot1' is used by a running backup or restore job"),
                e.getMessage());
        Assertions.assertTrue(deletedSnapshots.isEmpty());
        Assertions.assertFalse(isSeqLockHeld());
    }

    @Test
    public void testDropSnapshotNotUsedByOtherJobs() throws Exception {
        // a finished job, or a running one of another snapshot or repository, does not stop the drop
        BackupJob finished = new BackupJob("snapshot1", 10, "test_db", new ArrayList<>(), 10000, null, 1);
        finished.state = BackupJob.BackupJobState.FINISHED;
        BackupJob otherSnapshot = new BackupJob("snapshot2", 11, "test_db", new ArrayList<>(), 10000, null, 1);
        BackupJob otherRepository = new BackupJob("snapshot1", 12, "test_db", new ArrayList<>(), 10000, null, 2);
        for (BackupJob job : List.of(finished, otherSnapshot, otherRepository)) {
            handler.dbIdToBackupOrRestoreJob.put(job.getDbId(), job);
        }
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setSnapshotName("snapshot1");

        handler.dropSnapshot(stmt);

        Assertions.assertEquals(List.of("snapshot1"), deletedSnapshots);
    }

    @Test
    public void testDropSnapshotStoppedByRunningJobWithSlashInLabel() throws Exception {
        // the files of a job labelled 'snapshot1/a' are inside snapshot1's directory
        BackupJob job = new BackupJob("snapshot1/a", 10, "test_db", new ArrayList<>(), 10000, null, 1);
        handler.dbIdToBackupOrRestoreJob.put(job.getDbId(), job);
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setSnapshotName("snapshot1");

        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        Assertions.assertTrue(e.getMessage().contains("'snapshot1/a' is used by a running backup or restore job. "
                + "Can not drop snapshots in repository test_repo"), e.getMessage());
        Assertions.assertTrue(deletedSnapshots.isEmpty());
        Assertions.assertFalse(isSeqLockHeld());
    }

    @Test
    public void testDropSnapshotByTimestampStoppedByRunningRestoreWithSlashInLabel() throws Exception {
        // a job with '/' in its label stops the drop even when its name matches no listed snapshot
        RestoreJob job = new RestoreJob("other/a", "2024-01-01-00-00-00", 10, "test_db", null, false, 3, 10000,
                null, 1, null, null);
        handler.dbIdToBackupOrRestoreJob.put(job.getDbId(), job);
        timestampMatches.addAll(List.of("snapshot1", "snapshot2"));
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setTimestampOperator("<=");
        stmt.setTimestamp("2024-01-01-12-00-00");

        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        Assertions.assertTrue(e.getMessage().contains("'other/a' is used by a running backup or restore job"),
                e.getMessage());
        Assertions.assertTrue(deletedSnapshots.isEmpty());
    }

    @Test
    public void testDropSnapshotsNotStoppedByOtherJobsWithSlashInLabel() throws Exception {
        // a finished job, or a running one of another repository, does not stop the drop
        BackupJob finished = new BackupJob("snapshot1/a", 10, "test_db", new ArrayList<>(), 10000, null, 1);
        finished.state = BackupJob.BackupJobState.FINISHED;
        BackupJob otherRepository = new BackupJob("snapshot1/a", 11, "test_db", new ArrayList<>(), 10000, null, 2);
        for (BackupJob job : List.of(finished, otherRepository)) {
            handler.dbIdToBackupOrRestoreJob.put(job.getDbId(), job);
        }
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.addSnapshotName("snapshot1");
        stmt.addSnapshotName("snapshot2");

        handler.dropSnapshot(stmt);

        Assertions.assertEquals(List.of("snapshot1", "snapshot2"), deletedSnapshots);
    }

    @Test
    public void testDropSnapshotUsesRepositoryRegisteredWhenLocked() throws Exception {
        // the repository is dropped and created again under the same name while the drop waits for the lock, and
        // a restore from the new repository uses snapshot1
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setSnapshotName("snapshot1");
        ReentrantLock seqlock = seqlock();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            seqlock.lock();
            Future<?> drop = executor.submit(() -> {
                handler.dropSnapshot(stmt);
                return null;
            });
            try {
                long deadline = System.currentTimeMillis() + 10000;
                while (!seqlock.hasQueuedThreads()) {
                    Assertions.assertTrue(System.currentTimeMillis() < deadline, "the drop did not wait for the lock");
                    Thread.sleep(5);
                }
                repos.put(REPO, new Repository(3, REPO, false, "s3://bucket/backup2", null));
                RestoreJob job = new RestoreJob("snapshot1", "2024-01-01-00-00-00", 10, "test_db", null, false, 3,
                        10000, null, 3, null, null);
                handler.dbIdToBackupOrRestoreJob.put(job.getDbId(), job);
            } finally {
                seqlock.unlock();
            }

            ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                    () -> drop.get(10, TimeUnit.SECONDS));
            Assertions.assertInstanceOf(DdlException.class, e.getCause());
            Assertions.assertTrue(e.getCause().getMessage().contains(
                    "'snapshot1' is used by a running backup or restore job"), e.getCause().getMessage());
            Assertions.assertTrue(deletedSnapshots.isEmpty());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void testDropSnapshotDoesNotWaitForUnrelatedBackups() throws Exception {
        // a backup job holds its monitor while it uploads files, and isDone() waits for it. Backups of another
        // snapshot or of another repository do not hold up the drop
        BackupJob otherSnapshot = new BackupJob("snapshot2", 10, "test_db", new ArrayList<>(), 10000, null, 1);
        BackupJob otherRepository = new BackupJob("snapshot1", 11, "test_db", new ArrayList<>(), 10000, null, 2);
        for (BackupJob job : List.of(otherSnapshot, otherRepository)) {
            handler.dbIdToBackupOrRestoreJob.put(job.getDbId(), job);
        }
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setSnapshotName("snapshot1");
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            executor.submit(() -> {
                synchronized (otherSnapshot) {
                    synchronized (otherRepository) {
                        held.countDown();
                        release.await();
                    }
                }
                return null;
            });
            Assertions.assertTrue(held.await(10, TimeUnit.SECONDS));

            Future<?> drop = executor.submit(() -> {
                handler.dropSnapshot(stmt);
                return null;
            });
            Assertions.assertDoesNotThrow(() -> drop.get(10, TimeUnit.SECONDS),
                    "the drop waited for a backup of another snapshot or repository");
            Assertions.assertEquals(List.of("snapshot1"), deletedSnapshots);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }
}
