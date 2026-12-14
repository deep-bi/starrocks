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

import com.google.common.collect.Maps;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Covers Repository.findSnapshotsByTimestamp, which picks the snapshots that DROP SNAPSHOT drops by backup
 * timestamp, against a fake object store.
 */
public class RepositoryFindSnapshotsByTimestampTest {
    private static final String REPO_PATH = "s3://bucket/backup/__starrocks_repository_repo1";
    private static final String CHECKSUM = "0123456789abcdef0123456789abcdef";

    // snapshot name -> the __info_ files in its directory
    private final Map<String, List<String>> infoFiles = new LinkedHashMap<>();
    private Status listStatus = Status.OK;
    private Repository repo;

    @BeforeEach
    public void setUp() {
        new MockUp<BlobStorage>() {
            @Mock
            public Status list(String remotePath, List<RemoteFile> result) {
                if (remotePath.equals(REPO_PATH + "/__ss_*")) {
                    for (String snapshotName : infoFiles.keySet()) {
                        result.add(new RemoteFile("__ss_" + snapshotName, false, 0));
                    }
                    return listStatus;
                }
                for (Map.Entry<String, List<String>> entry : infoFiles.entrySet()) {
                    if (remotePath.equals(REPO_PATH + "/__ss_" + entry.getKey() + "/__info_*")) {
                        for (String fileName : entry.getValue()) {
                            result.add(new RemoteFile(fileName, true, 10));
                        }
                    }
                }
                return Status.OK;
            }
        };
        repo = new Repository(1, "repo1", false, "s3://bucket/backup", new BlobStorage("broker", Maps.newHashMap()));
        infoFiles.put("daily_a", List.of(info("2024-01-01-00-00-00")));
        infoFiles.put("daily_b", List.of(info("2024-06-01-00-00-00")));
        infoFiles.put("daily_c", List.of(info("2025-01-01-00-00-00")));
    }

    private static String info(String timestamp) {
        return Repository.PREFIX_JOB_INFO + timestamp + "." + CHECKSUM;
    }

    private List<String> find(List<String> snapshotNames, String minTimestamp, String maxTimestamp) {
        List<String> matched = new ArrayList<>();
        Status status = repo.findSnapshotsByTimestamp(snapshotNames, minTimestamp, maxTimestamp, matched);
        Assertions.assertTrue(status.ok(), status.getErrMsg());
        return matched;
    }

    @Test
    public void testUpperBoundIsInclusive() {
        Assertions.assertEquals(List.of("daily_a", "daily_b"), find(null, null, "2024-06-01-00-00-00"));
    }

    @Test
    public void testLowerBoundIsInclusive() {
        Assertions.assertEquals(List.of("daily_b", "daily_c"), find(null, "2024-06-01-00-00-00", null));
    }

    @Test
    public void testRange() {
        Assertions.assertEquals(List.of("daily_b"), find(null, "2024-01-02-00-00-00", "2024-12-31-00-00-00"));
    }

    @Test
    public void testOnlyGivenSnapshotsAreChecked() {
        Assertions.assertEquals(List.of("daily_a"),
                find(List.of("daily_a", "daily_c"), null, "2024-12-31-00-00-00"));
    }

    @Test
    public void testSnapshotWithoutValidInfoIsNotMatched() {
        // a failed backup leaves a directory without an info file, or with an unfinished one
        infoFiles.put("failed", List.of());
        infoFiles.put("partial", List.of(Repository.PREFIX_JOB_INFO + "2024-01-01-00-00-00.part"));
        Assertions.assertEquals(List.of("daily_a"), find(null, null, "2024-01-01-00-00-00"));
    }

    @Test
    public void testSnapshotWithoutInfoIsListed() {
        // DROP SNAPSHOT checks names against this listing, so a failed backup can still be dropped by name
        infoFiles.put("failed", List.of());
        List<String> listed = new ArrayList<>();
        Assertions.assertTrue(repo.listSnapshots(listed).ok());
        Assertions.assertEquals(List.of("daily_a", "daily_b", "daily_c", "failed"), listed);
    }

    @Test
    public void testListingFails() {
        listStatus = new Status(Status.ErrCode.COMMON_ERROR, "listing failed");
        Status status = repo.findSnapshotsByTimestamp(null, null, "2024-06-01-00-00-00", new ArrayList<>());
        Assertions.assertFalse(status.ok());
        Assertions.assertTrue(status.getErrMsg().contains("Failed to list snapshots"), status.getErrMsg());
    }

    @Test
    public void testNoBound() {
        Status status = repo.findSnapshotsByTimestamp(null, null, null, new ArrayList<>());
        Assertions.assertFalse(status.ok());
    }
}
