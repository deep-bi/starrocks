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
import com.google.common.collect.Sets;
import com.starrocks.backup.BackupJobInfo.BackupIndexInfo;
import com.starrocks.backup.BackupJobInfo.BackupPartitionInfo;
import com.starrocks.backup.BackupJobInfo.BackupPhysicalPartitionInfo;
import com.starrocks.backup.BackupJobInfo.BackupTableInfo;
import com.starrocks.backup.BackupJobInfo.BackupTabletInfo;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// The data files a mocked repository holds, as a recursive listing of a holder's content dir returns them:
// paths relative to __ss_<holder>/__ss_content[_inc]. Built from the manifests of the snapshots' __info.
class RepoContent {
    private static final Pattern HOLDER_ROOT = Pattern.compile(".*/__ss_(.+?)/__ss_content(_inc)?/?");

    private final Map<String, Set<String>> filesByRoot = Maps.newHashMap();
    final List<String> listedRoots = Lists.newArrayList();
    // when set, every recursive listing fails with it
    Status listFailure;

    void addManifestFiles(BackupJobInfo info) {
        for (BackupTableInfo table : info.tables.values()) {
            for (BackupPartitionInfo partition : table.partitions.values()) {
                for (BackupPhysicalPartitionInfo physical : partition.subPartitions.values()) {
                    for (BackupIndexInfo index : physical.indexes.values()) {
                        for (BackupTabletInfo tablet : index.tablets) {
                            String tabletPath = "__db_" + info.dbId + "/__tbl_" + table.id + "/__part_" + physical.id
                                    + "/__idx_" + index.id + "/__" + tablet.id;
                            for (ManifestEntry entry : tablet.files) {
                                filesByRoot.computeIfAbsent(root(entry.getHolder(), entry.isHolderIncremental()),
                                        k -> Sets.newHashSet()).add(tabletPath + "/" + entry.getFile());
                            }
                        }
                    }
                }
            }
        }
    }

    void remove(String holder, boolean holderIncremental, long tabletId, String file) {
        boolean removed = filesByRoot.getOrDefault(root(holder, holderIncremental), Set.of())
                .removeIf(path -> path.endsWith("/__" + tabletId + "/" + file));
        if (!removed) {
            throw new IllegalStateException("no " + file + " of tablet " + tabletId + " held by " + holder);
        }
    }

    Status listRecursive(String remotePath, List<RemoteFile> result) {
        listedRoots.add(remotePath);
        if (listFailure != null) {
            return listFailure;
        }
        Matcher matcher = HOLDER_ROOT.matcher(remotePath);
        if (!matcher.matches()) {
            throw new IllegalStateException("not a holder's content dir: " + remotePath);
        }
        for (String path : filesByRoot.getOrDefault(root(matcher.group(1), matcher.group(2) != null), Set.of())) {
            result.add(new RemoteFile(path, true, 1));
        }
        return Status.OK;
    }

    private static String root(String holder, boolean holderIncremental) {
        return holder + (holderIncremental ? "/inc" : "");
    }
}
