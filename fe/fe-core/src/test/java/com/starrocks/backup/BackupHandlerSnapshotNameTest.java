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
import com.starrocks.qe.SessionVariable;
import com.starrocks.sql.ast.AbstractBackupStmt;
import com.starrocks.sql.parser.SqlParser;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * Covers the snapshot name check at the start of BackupHandler.process. The handler has no repositories, so a
 * statement that passes the check fails at the repository lookup.
 */
public class BackupHandlerSnapshotNameTest {
    private static AbstractBackupStmt parse(String sql) {
        return (AbstractBackupStmt) SqlParser.parse(sql, new SessionVariable()).get(0);
    }

    @Test
    public void testBackupRefusesSnapshotNameWithSlash() {
        // the check is in the handler, so it covers both forms: the analyzer only checks that a label is not
        // empty, and the external catalog form skips even that
        List<String> statements = List.of(
                "BACKUP SNAPSHOT db1.`snap/1` TO repo ON (t1)",
                "BACKUP ALL EXTERNAL CATALOGS SNAPSHOT `snap/1` TO repo");
        for (String sql : statements) {
            AbstractBackupStmt stmt = parse(sql);
            Assertions.assertEquals("snap/1", stmt.getLabel());

            DdlException e = Assertions.assertThrows(DdlException.class, () -> new BackupHandler().process(stmt));
            Assertions.assertTrue(e.getMessage().contains("Invalid snapshot name: snap/1"), e.getMessage());
        }
    }

    @Test
    public void testBackupAndRestoreNamesThatPassTheCheck() {
        // RESTORE still accepts '/' so that a snapshot taken under such a name can be restored
        List<String> statements = List.of(
                "BACKUP SNAPSHOT db1.snap1 TO repo ON (t1)",
                "RESTORE SNAPSHOT db1.`snap/1` FROM repo ON (t1) "
                        + "PROPERTIES (\"backup_timestamp\" = \"2024-01-01-00-00-00\")");
        for (String sql : statements) {
            AbstractBackupStmt stmt = parse(sql);
            DdlException e = Assertions.assertThrows(DdlException.class, () -> new BackupHandler().process(stmt));
            Assertions.assertTrue(e.getMessage().contains("Repository repo does not exist"), e.getMessage());
        }
    }
}
