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

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import mockit.Mock;
import mockit.MockUp;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Covers Repository.getSnapshotInfoFile, which RESTORE uses to read the job info of a snapshot. The object store is
 * a fake, and the local files are real.
 */
public class RepositorySnapshotInfoFileTest {
    private static final String TIMESTAMP = "2024-01-01-00-00-00";

    // remote path of an info file, without its checksum -> the job info in it
    private final Map<String, String> remoteFiles = new HashMap<>();
    // runs inside the next download, once the local file is written
    private Runnable duringNextDownload;
    private Repository repo;
    private Set<String> localEntriesBefore;

    @BeforeEach
    public void setUp() throws IOException {
        new MockUp<BlobStorage>() {
            @Mock
            public Status list(String remotePath, List<RemoteFile> result) {
                String path = remotePath.substring(0, remotePath.length() - 1);
                String content = remoteFiles.get(path);
                if (content != null) {
                    result.add(new RemoteFile(path.substring(path.lastIndexOf('/') + 1) + "."
                            + DigestUtils.md5Hex(content), true, content.length()));
                }
                return Status.OK;
            }

            @Mock
            public Status downloadWithFileSize(String remoteFilePath, String localFilePath, long fileSize) {
                // Like the real download, replace a file that exists at the local path
                String content = remoteFiles.get(remoteFilePath.substring(0, remoteFilePath.lastIndexOf('.')));
                try {
                    Path localFile = Paths.get(localFilePath);
                    Files.deleteIfExists(localFile);
                    Files.write(localFile, content.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);
                } catch (IOException e) {
                    return new Status(Status.ErrCode.COMMON_ERROR, e.getMessage());
                }
                Runnable hook = duringNextDownload;
                duringNextDownload = null;
                if (hook != null) {
                    hook.run();
                }
                return Status.OK;
            }
        };
        repo = new Repository(1, "repo1", false, "s3://bucket/backup", new BlobStorage("broker", Maps.newHashMap()));
        remoteFiles.put(repo.assembleJobInfoFilePath("a", -1) + TIMESTAMP, jobInfo("a"));
        remoteFiles.put(repo.assembleJobInfoFilePath("b", -1) + TIMESTAMP, jobInfo("b"));

        // The FE creates this directory when it starts
        Files.createDirectories(BackupHandler.BACKUP_ROOT_DIR);
        localEntriesBefore = localInfoEntries();
    }

    private static String jobInfo(String label) {
        BackupJobInfo info = new BackupJobInfo();
        info.name = label;
        info.dbName = "db";
        info.backupTime = 1L;
        return info.toJson(true).toString();
    }

    // Other test classes can use the local backup directory at the same time, so only the entries that info reads
    // create are compared
    private static Set<String> localInfoEntries() throws IOException {
        try (Stream<Path> entries = Files.list(BackupHandler.BACKUP_ROOT_DIR)) {
            return entries.map(entry -> entry.getFileName().toString()).filter(name -> name.startsWith("info_"))
                    .collect(Collectors.toSet());
        }
    }

    @Test
    public void testOverlappingReadsEachGetTheirOwnSnapshot() throws IOException {
        // The read of b runs inside the download of a. It is repeated because a local name taken from the clock
        // would be shared only by reads that start in the same millisecond
        for (int i = 0; i < 20; i++) {
            List<BackupJobInfo> infosA = Lists.newArrayList();
            List<BackupJobInfo> infosB = Lists.newArrayList();
            Status[] statusB = new Status[1];
            duringNextDownload = () -> statusB[0] = repo.getSnapshotInfoFile("b", TIMESTAMP, infosB);

            Status statusA = repo.getSnapshotInfoFile("a", TIMESTAMP, infosA);

            Assertions.assertTrue(statusA.ok(), statusA.getErrMsg());
            Assertions.assertEquals("a", infosA.get(0).name);
            Assertions.assertTrue(statusB[0].ok(), statusB[0].getErrMsg());
            Assertions.assertEquals("b", infosB.get(0).name);
        }
        Assertions.assertEquals(localEntriesBefore, localInfoEntries());
    }

    @Test
    public void testReadsLeaveNoLocalFiles() throws IOException {
        List<BackupJobInfo> infos = Lists.newArrayList();
        Assertions.assertTrue(repo.getSnapshotInfoFile("a", TIMESTAMP, infos).ok());
        Assertions.assertEquals("a", infos.get(0).name);
        // A wrong backup timestamp fails before anything is downloaded
        Assertions.assertFalse(repo.getSnapshotInfoFile("a", "2024-06-01-00-00-00", Lists.newArrayList()).ok());

        Assertions.assertEquals(localEntriesBefore, localInfoEntries());
    }
}
