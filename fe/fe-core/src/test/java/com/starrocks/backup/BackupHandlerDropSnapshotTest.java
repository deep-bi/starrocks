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
import com.starrocks.common.jmockit.Deencapsulation;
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
    private Status timestampStatus = Status.OK;
    // what the repository reports: snapshots kept outside the drop that depend on a target, and those it can't read
    private final Map<String, List<String>> dependentsOutside = new HashMap<>();
    private final Map<String, String> unreadable = new HashMap<>();
    private final List<String> timestampMatches = new ArrayList<>();
    // snapshot dirs with no __info at all, as a cancelled or still running backup leaves them
    private final Set<String> withoutInfo = new HashSet<>();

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
            public Status deleteSnapshot(String snapshotName) {
                if (failingSnapshots.contains(snapshotName)) {
                    return new Status(Status.ErrCode.COMMON_ERROR, "cannot delete " + snapshotName);
                }
                deletedSnapshots.add(snapshotName);
                return Status.OK;
            }

            @Mock
            public Status deleteSnapshotsByTimestamp(String operator, String timestamp) {
                timestampCalls.add(operator + " " + timestamp);
                return timestampStatus;
            }

            @Mock
            public Status findSnapshotsByTimestamp(String operator, String timestamp, List<String> matches) {
                matches.addAll(timestampMatches);
                return Status.OK;
            }

            @Mock
            public Status checkSnapshotInfoExists(String label) {
                return withoutInfo.contains(label)
                        ? new Status(Status.ErrCode.NOT_FOUND, "no __info file for snapshot " + label) : Status.OK;
            }

            @Mock
            public Map<String, List<String>> getDependentsOutside(Set<String> targets, Map<String, String> unknown) {
                unknown.putAll(unreadable);
                Map<String, List<String>> result = new HashMap<>();
                dependentsOutside.forEach((target, dependents) -> {
                    if (targets.contains(target)) {
                        result.put(target, dependents);
                    }
                });
                return result;
            }
        };

        handler = new BackupHandler();
    }

    private static DropSnapshotStmt stmt(String repoName) {
        return new DropSnapshotStmt(repoName, null);
    }

    private boolean isSeqLockHeld() throws Exception {
        Field field = BackupHandler.class.getDeclaredField("seqlock");
        field.setAccessible(true);
        return ((ReentrantLock) field.get(handler)).isLocked();
    }

    // TC-328
    @Test
    public void testDropOfASnapshotOthersDependOnIsRefused() throws Exception {
        dependentsOutside.put("full", List.of("inc1", "inc2"));

        DropSnapshotStmt byName = stmt(REPO);
        byName.setSnapshotName("full");
        assertRefused(byName, "full", "inc1, inc2");

        DropSnapshotStmt byList = stmt(REPO);
        byList.addSnapshotName("other");
        byList.addSnapshotName("full");
        assertRefused(byList, "full", "inc1, inc2");

        timestampMatches.add("full");
        DropSnapshotStmt byTimestamp = stmt(REPO);
        byTimestamp.setTimestampOperator("<=");
        byTimestamp.setTimestamp("2026-01-01-00-00-00");
        assertRefused(byTimestamp, "full", "inc1, inc2");
        Assertions.assertTrue(timestampCalls.isEmpty());
    }

    // TC-329
    @Test
    public void testForceDropsASnapshotOthersDependOn() throws Exception {
        dependentsOutside.put("full", List.of("inc1"));
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setSnapshotName("full");
        stmt.setForce(true);

        handler.dropSnapshot(stmt);

        Assertions.assertEquals(List.of("full"), deletedSnapshots);
    }

    // TC-331
    @Test
    public void testDropIsRefusedWhileAnotherSnapshotCantBeRead() throws Exception {
        unreadable.put("broken", "download failed");
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setSnapshotName("full");
        assertRefused(stmt, "broken", "download failed");

        stmt.setForce(true);
        handler.dropSnapshot(stmt);
        Assertions.assertEquals(List.of("full"), deletedSnapshots);
    }

    // TC-336: a cancelled backup leaves its label's dir without __info for good; it can't be a finished dependent,
    // so it must not block every later DROP.
    @Test
    public void testLeftoverOfACancelledBackupDoesNotBlockTheDrop() throws Exception {
        unreadable.put("cancelled", "no __info file for snapshot cancelled");
        withoutInfo.add("cancelled");
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setSnapshotName("full");

        handler.dropSnapshot(stmt);

        Assertions.assertEquals(List.of("full"), deletedSnapshots);
    }

    // TC-336: a backup still running may be an incremental on the snapshot to drop.
    @Test
    public void testBackupStillRunningBlocksTheDrop() throws Exception {
        unreadable.put("running", "no __info file for snapshot running");
        withoutInfo.add("running");
        handler.dbIdToBackupOrRestoreJob.put(20000L,
                new BackupJob("running", 20000, "db", null, 3600000, null, repos.get(REPO).getId()));
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setSnapshotName("full");

        assertRefused(stmt, "running");
    }

    // TC-342 (a): the running backup would finish without the files the drop deleted.
    @Test
    public void testRunningBackupsOwnSnapshotCanNotBeDroppedEvenWithForce() throws Exception {
        handler.dbIdToBackupOrRestoreJob.put(20000L, runningBackup("running", null));
        for (boolean force : new boolean[] {false, true}) {
            DropSnapshotStmt stmt = stmt(REPO);
            stmt.setSnapshotName("running");
            stmt.setForce(force);

            assertRefusedForARunningBackup(stmt, "running");
        }
    }

    // TC-342 (b): an incremental that uploaded nothing yet has no dir, so no __info lists it as a dependent.
    @Test
    public void testBaseOfARunningIncrementalCanNotBeDroppedEvenWithForce() throws Exception {
        handler.dbIdToBackupOrRestoreJob.put(20000L, runningBackup("inc", "full"));
        for (boolean force : new boolean[] {false, true}) {
            DropSnapshotStmt stmt = stmt(REPO);
            stmt.addSnapshotName("other");
            stmt.addSnapshotName("full");
            stmt.setForce(force);

            assertRefusedForARunningBackup(stmt, "inc", "full");
        }
    }

    // TC-342 (c)
    @Test
    public void testFinishedBackupDoesNotBlockTheDropOfItsSnapshotOrBase() throws Exception {
        BackupJob done = runningBackup("inc", "full");
        Deencapsulation.setField(done, "state", BackupJob.BackupJobState.FINISHED);
        handler.dbIdToBackupOrRestoreJob.put(20000L, done);
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.addSnapshotName("inc");
        stmt.addSnapshotName("full");

        handler.dropSnapshot(stmt);

        Assertions.assertEquals(List.of("inc", "full"), deletedSnapshots);
    }

    private BackupJob runningBackup(String label, String baseLabel) {
        BackupJob job = new BackupJob(label, 20000, "db", null, 3600000, null, repos.get(REPO).getId());
        if (baseLabel != null) {
            IncrementalBase base = new IncrementalBase();
            Deencapsulation.setField(base, "label", baseLabel);
            job.setIncrementalBase(base);
        }
        return job;
    }

    private void assertRefusedForARunningBackup(DropSnapshotStmt stmt, String... expectedInMessage) throws Exception {
        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        for (String expected : expectedInMessage) {
            Assertions.assertTrue(e.getMessage().contains(expected), e.getMessage());
        }
        Assertions.assertTrue(e.getMessage().contains("CANCEL BACKUP"), e.getMessage());
        Assertions.assertTrue(deletedSnapshots.isEmpty(), deletedSnapshots.toString());
        Assertions.assertFalse(isSeqLockHeld());
    }

    private void assertRefused(DropSnapshotStmt stmt, String... expectedInMessage) throws Exception {
        DdlException e = Assertions.assertThrows(DdlException.class, () -> handler.dropSnapshot(stmt));
        for (String expected : expectedInMessage) {
            Assertions.assertTrue(e.getMessage().contains(expected), e.getMessage());
        }
        Assertions.assertTrue(e.getMessage().contains("FORCE"), e.getMessage());
        Assertions.assertTrue(deletedSnapshots.isEmpty(), deletedSnapshots.toString());
        Assertions.assertFalse(isSeqLockHeld());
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
        DropSnapshotStmt stmt = stmt(REPO);
        stmt.setTimestampOperator("<=");
        stmt.setTimestamp("2024-01-01-12-00-00");

        handler.dropSnapshot(stmt);

        Assertions.assertEquals(List.of("<= 2024-01-01-12-00-00"), timestampCalls);
        Assertions.assertTrue(deletedSnapshots.isEmpty());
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
}
