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
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.text.SimpleDateFormat;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Covers Repository.findSnapshotsByTimestamp, which picks the snapshots that DROP SNAPSHOT drops by backup
 * timestamp, against a fake object store.
 */
public class RepositoryFindSnapshotsByTimestampTest {
    private static final String REPO_PATH = "s3://bucket/backup/__starrocks_repository_repo1";
    private static final String CHECKSUM = "0123456789abcdef0123456789abcdef";
    // 3.5 and 4.0 FEs named job info files in the JVM's default locale. With ar-EG on JDK 17, a backup taken at
    // 2024-06-01-10-25-58-842 got this name, in Arabic-Indic digits
    private static final String AR_EG_TIMESTAMP = "\u0662\u0660\u0662\u0664-\u0660\u0666-\u0660\u0661-" // 2024-06-01-
            + "\u0661\u0660-\u0662\u0665-\u0665\u0668-\u0668\u0664\u0662"; // 10-25-58-842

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
    public void testBoundWithoutMillisecondsIsMillisecondZero() {
        // BACKUP names its job info files with the milliseconds
        infoFiles.put("at_000", List.of(info("2024-06-01-10-25-58-000")));
        infoFiles.put("at_842", List.of(info("2024-06-01-10-25-58-842")));
        List<String> names = List.of("at_000", "at_842");
        Assertions.assertEquals(List.of("at_000"), find(names, null, "2024-06-01-10-25-58"));
        Assertions.assertEquals(names, find(names, "2024-06-01-10-25-58", null));
        Assertions.assertEquals(List.of("at_000"), find(names, null, "2024-06-01-10-25-58-841"));
        Assertions.assertEquals(List.of("at_842"), find(names, "2024-06-01-10-25-58-001", null));
    }

    @Test
    public void testSnapshotTimestampWithoutMilliseconds() {
        infoFiles.put("seconds", List.of(info("2018-05-04-16-45-08")));
        List<String> names = List.of("seconds");
        Assertions.assertEquals(names, find(names, "2018-05-04-16-45-08-000", null));
        Assertions.assertEquals(names, find(names, null, "2018-05-04-16-45-08-000"));
        Assertions.assertEquals(List.of(), find(names, "2018-05-04-16-45-08-001", null));
    }

    @Test
    public void testInvalidBoundFails() {
        String valid = "2024-01-01-00-00-00";
        for (String bound : List.of("yesterday", "2024-1-5", "2024-01-05 12:00:00", "2024-02-30-00-00-00",
                "2024-06-01-00-00-00-5", "-2024-06-01-00-00-00",
                "\u0662\u0660\u0662\u0664-\u0660\u0662-\u0663\u0660-\u0660\u0660-\u0660\u0660-\u0660\u0660")) { // 2024-02-30
            List<String[]> filters = List.of(new String[] {null, bound}, new String[] {bound, null},
                    new String[] {valid, bound}, new String[] {bound, valid});
            for (String[] filter : filters) {
                List<String> matched = new ArrayList<>();
                Status status = repo.findSnapshotsByTimestamp(null, filter[0], filter[1], matched);
                Assertions.assertFalse(status.ok(), bound);
                Assertions.assertTrue(status.getErrMsg().contains("Invalid backup timestamp '" + bound + "'"),
                        status.getErrMsg());
                Assertions.assertEquals(List.of(), matched);
            }
        }
    }

    @Test
    public void testLegacyDigitsAreComparedAsTimes() {
        infoFiles.put("legacy", List.of(info(AR_EG_TIMESTAMP)));
        List<String> names = List.of("legacy");
        Assertions.assertEquals(names, find(names, null, "2024-06-01-10-25-58-842"));
        Assertions.assertEquals(names, find(names, "2024-06-01-10-25-58", null));
        Assertions.assertEquals(List.of(), find(names, null, "2024-06-01-10-25-58-841"));
        Assertions.assertEquals(List.of(), find(names, "2024-06-01-10-25-58-843", null));
    }

    @Test
    public void testLegacyValueAsBound() {
        // copied from SHOW SNAPSHOT, in a repository with backups from before and after the upgrade
        infoFiles.put("legacy", List.of(info(AR_EG_TIMESTAMP)));
        Assertions.assertEquals(List.of("daily_a", "daily_b", "legacy"), find(null, null, AR_EG_TIMESTAMP));
        Assertions.assertEquals(List.of("daily_c", "legacy"), find(null, AR_EG_TIMESTAMP, null));
    }

    @Test
    public void testNamesFromTheLegacyWriter() {
        // one snapshot per default locale, named as new SimpleDateFormat(BackupJob.TIMESTAMP_FORMAT) wrote it
        Date date = Date.from(LocalDateTime.of(2024, 6, 1, 10, 25, 58, 842_000_000).atZone(ZoneId.systemDefault())
                .toInstant());
        List<String> locales = List.of("ar-EG", "fa-IR", "mr-IN", "bn-BD", "my-MM");
        boolean otherDigits = false;
        for (String locale : locales) {
            String name = new SimpleDateFormat(BackupJob.TIMESTAMP_FORMAT, Locale.forLanguageTag(locale)).format(date);
            infoFiles.put(locale, List.of(info(name)));
            otherDigits |= !name.chars().allMatch(c -> c < 128);
        }
        Assertions.assertEquals(locales, find(locales, "2024-06-01-10-25-58-842", "2024-06-01-10-25-58-842"));
        Assumptions.assumeTrue(otherDigits, "this JDK writes ASCII digits in all of these locales");
    }

    @Test
    public void testSnapshotWithoutBackupTimestampIsNotMatched() {
        infoFiles.put("odd", List.of(info("latest")));
        Assertions.assertEquals(List.of("daily_a", "daily_b", "daily_c"), find(null, "2024-01-01-00-00-00", null));
        Assertions.assertEquals(List.of("daily_a", "daily_b", "daily_c"), find(null, null, "2025-01-01-00-00-00"));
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
