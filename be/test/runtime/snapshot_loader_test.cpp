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

#include <gtest/gtest.h>

#include <algorithm>
#include <filesystem>
#include <fstream>
#include <future>

#include "fs/fs_util.h"
#include "runtime/exec_env.h"
#include "storage/snapshot_manager.h"
#include "storage/tablet_updates_test.h"
#include "util/cpu_info.h"
#include "util/defer_op.h"

#define private public // hack complier
#define protected public

#include "runtime/snapshot_loader.h"

namespace starrocks {

class SnapshotLoaderTest : public testing::Test {
public:
    SnapshotLoaderTest() = default;

private:
    ExecEnv* _exec_env;
};

TEST_F(SnapshotLoaderTest, NormalCase) {
    SnapshotLoader loader(_exec_env, 1L, 2L);

    ASSERT_TRUE(loader._end_with("abt.dat", ".dat"));
    ASSERT_FALSE(loader._end_with("abt.dat", ".da"));

    int64_t tablet_id = 0;
    int32_t schema_hash = 0;
    Status st = loader._get_tablet_id_and_schema_hash_from_file_path("/path/to/1234/5678", &tablet_id, &schema_hash);
    ASSERT_TRUE(st.ok());
    ASSERT_EQ(1234, tablet_id);
    ASSERT_EQ(5678, schema_hash);

    st = loader._get_tablet_id_and_schema_hash_from_file_path("/path/to/1234/5678/", &tablet_id, &schema_hash);
    ASSERT_FALSE(st.ok());

    std::filesystem::remove_all("./ss_test/");
    std::map<std::string, std::string> src_to_dest;
    src_to_dest["./ss_test/"] = "./ss_test";
    st = loader._check_local_snapshot_paths(src_to_dest, true);
    ASSERT_FALSE(st.ok());
    st = loader._check_local_snapshot_paths(src_to_dest, false);
    ASSERT_FALSE(st.ok());

    std::filesystem::create_directory("./ss_test/");
    st = loader._check_local_snapshot_paths(src_to_dest, true);
    ASSERT_TRUE(st.ok());
    st = loader._check_local_snapshot_paths(src_to_dest, false);
    ASSERT_TRUE(st.ok());
    std::filesystem::remove_all("./ss_test/");

    std::filesystem::create_directory("./ss_test/");
    std::vector<std::string> files;
    st = loader._get_existing_files_from_local("./ss_test/", &files);
    ASSERT_EQ(0, files.size());
    std::filesystem::remove_all("./ss_test/");

    std::string snapshot_file;
    std::string tablet_file;
    loader._assemble_file_name("/snapshot/path", "/tablet/path", 1234, 2, 5, 12345, 1, ".dat", &snapshot_file,
                               &tablet_file);
    ASSERT_EQ("/snapshot/path/1234_2_5_12345_1.dat", snapshot_file);
    ASSERT_EQ("/tablet/path/1234_2_5_12345_1.dat", tablet_file);

    std::string new_name;
    st = loader._replace_tablet_id("12345.hdr", 5678, &new_name);
    ASSERT_TRUE(st.ok());
    ASSERT_EQ("5678.hdr", new_name);

    st = loader._replace_tablet_id("1234_2_5_12345_1.dat", 5678, &new_name);
    ASSERT_TRUE(st.ok());
    ASSERT_EQ("1234_2_5_12345_1.dat", new_name);

    st = loader._replace_tablet_id("1234_2_5_12345_1.upt", 5678, &new_name);
    ASSERT_TRUE(st.ok());
    ASSERT_EQ("1234_2_5_12345_1.upt", new_name);

    st = loader._replace_tablet_id("1234_2_5_12345_1.cols", 5678, &new_name);
    ASSERT_TRUE(st.ok());
    ASSERT_EQ("1234_2_5_12345_1.cols", new_name);

    st = loader._replace_tablet_id("1234_2_5_12345_1.idx", 5678, &new_name);
    ASSERT_TRUE(st.ok());
    ASSERT_EQ("1234_2_5_12345_1.idx", new_name);

    st = loader._replace_tablet_id("1234_2_5_12345_1.xxx", 5678, &new_name);
    ASSERT_FALSE(st.ok());

    st = loader._get_tablet_id_from_remote_path("/__tbl_10004/__part_10003/__idx_10004/__10005", &tablet_id);
    ASSERT_TRUE(st.ok());
    ASSERT_EQ(10005, tablet_id);
}

class SnapshotLoaderPrimaryKeyTest : public TabletUpdatesTest {};

// The first column of every row the tablet serves at the version, sorted; empty on a read error.
static std::vector<int64_t> read_keys(const TabletSharedPtr& tablet, int64_t version) {
    Schema schema = ChunkHelper::convert_schema(tablet->thread_safe_get_tablet_schema());
    TabletReader reader(tablet, Version(0, version), schema);
    std::vector<ChunkIteratorPtr> seg_iters;
    if (!reader.prepare().ok() || !reader.get_segment_iterators(TabletReaderParams(), &seg_iters).ok()) {
        return {};
    }
    std::vector<int64_t> keys;
    if (seg_iters.empty()) {
        return keys;
    }
    auto iter = new_union_iterator(seg_iters);
    auto chunk = ChunkHelper::new_chunk(iter->schema(), 100);
    while (true) {
        auto st = iter->get_next(chunk.get());
        if (st.is_end_of_file()) {
            break;
        }
        if (!st.ok()) {
            return {};
        }
        for (size_t i = 0; i < chunk->num_rows(); i++) {
            keys.push_back(chunk->get_column_by_index(0)->get(i).get_int64());
        }
        chunk->reset();
    }
    std::sort(keys.begin(), keys.end());
    return keys;
}

// TC-314: a new FE leader resends every move of a restore in COMMITTING, also to replicas that already moved,
// so moving the same snapshot into a primary key tablet a second time must succeed and give the same data.
TEST_F(SnapshotLoaderPrimaryKeyTest, move_of_a_restore_can_be_resent) {
    srand(GetCurrentTimeMicros());
    auto tablet = create_tablet(rand(), rand());
    DeferOp defer([&]() {
        (void)StorageEngine::instance()->tablet_manager()->drop_tablet(tablet->tablet_id());
        (void)fs::remove_all(tablet->schema_hash_path());
    });

    std::vector<int64_t> snapshot_keys{0, 1, 2, 3, 4, 5, 6, 7, 8, 9};
    ASSERT_TRUE(tablet->rowset_commit(2, create_rowset(tablet, snapshot_keys)).ok());
    auto snapshot_dir = SnapshotManager::instance()->snapshot_full(tablet, 2, 3600);
    ASSERT_TRUE(snapshot_dir.ok()) << snapshot_dir.status();
    DeferOp defer_snapshot([&]() { (void)fs::remove_all(*snapshot_dir); });
    auto snapshot_path = SnapshotManager::instance()->get_schema_hash_full_path(tablet, *snapshot_dir);

    std::vector<int64_t> later_keys{10, 11, 12, 13, 14};
    ASSERT_TRUE(tablet->rowset_commit(3, create_rowset(tablet, later_keys)).ok());
    std::vector<RowsetSharedPtr> applied;
    ASSERT_TRUE(tablet->updates()->get_applied_rowsets(3, &applied).ok());
    ASSERT_EQ(15, tablet->updates()->num_rows());

    SnapshotLoader loader(ExecEnv::GetInstance(), 1, tablet->tablet_id());
    ASSERT_TRUE(loader.primary_key_move(snapshot_path, tablet, true).ok());
    EXPECT_EQ(10, tablet->updates()->num_rows());
    // TC-315
    EXPECT_EQ(snapshot_keys, read_keys(tablet, 2));
    EXPECT_TRUE(fs::path_exist(snapshot_path));

    Status resent = loader.primary_key_move(snapshot_path, tablet, true);
    ASSERT_TRUE(resent.ok()) << resent;
    EXPECT_EQ(10, tablet->updates()->num_rows());
    EXPECT_EQ(snapshot_keys, read_keys(tablet, 2));
}

// TC-317: an old leader's move and a new leader's resend can reach the BE together.
TEST_F(SnapshotLoaderPrimaryKeyTest, moves_of_one_tablet_run_one_at_a_time) {
    srand(GetCurrentTimeMicros());
    auto tablet = create_tablet(rand(), rand());
    DeferOp defer([&]() {
        (void)StorageEngine::instance()->tablet_manager()->drop_tablet(tablet->tablet_id());
        (void)fs::remove_all(tablet->schema_hash_path());
    });
    std::vector<int64_t> keys{0, 1, 2};
    ASSERT_TRUE(tablet->rowset_commit(2, create_rowset(tablet, keys)).ok());
    auto snapshot_dir = SnapshotManager::instance()->snapshot_full(tablet, 2, 3600);
    ASSERT_TRUE(snapshot_dir.ok()) << snapshot_dir.status();
    DeferOp defer_snapshot([&]() { (void)fs::remove_all(*snapshot_dir); });
    auto snapshot_path = SnapshotManager::instance()->get_schema_hash_full_path(tablet, *snapshot_dir);

    SnapshotLoader loader(ExecEnv::GetInstance(), 1, tablet->tablet_id());
    std::unique_lock held(SnapshotLoader::tablet_move_lock(tablet->tablet_id()));
    auto moved = std::async(std::launch::async, [&]() { return loader.primary_key_move(snapshot_path, tablet, true); });
    // A blocked move signals nothing, so a bounded wait is the only way to see it doesn't go ahead.
    EXPECT_EQ(std::future_status::timeout, moved.wait_for(std::chrono::milliseconds(500)));
    held.unlock();
    Status st = moved.get();
    ASSERT_TRUE(st.ok()) << st;
}

// TC-318: snapshot GC removed the restore's snapshot dir before the move ran.
TEST_F(SnapshotLoaderPrimaryKeyTest, move_of_a_swept_snapshot_is_not_found) {
    srand(GetCurrentTimeMicros());
    auto tablet = create_tablet(rand(), rand());
    DeferOp defer([&]() {
        (void)StorageEngine::instance()->tablet_manager()->drop_tablet(tablet->tablet_id());
        (void)fs::remove_all(tablet->schema_hash_path());
    });
    std::vector<int64_t> keys{0, 1, 2};
    ASSERT_TRUE(tablet->rowset_commit(2, create_rowset(tablet, keys)).ok());
    std::string swept = "/nonexistent_snapshot/" + std::to_string(tablet->tablet_id()) + "/" +
                        std::to_string(tablet->schema_hash());

    SnapshotLoader loader(ExecEnv::GetInstance(), 1, tablet->tablet_id());
    Status pk_move = loader.primary_key_move(swept, tablet, true);
    EXPECT_TRUE(pk_move.is_not_found()) << pk_move;
    Status move = loader.move(swept, tablet, true);
    EXPECT_TRUE(move.is_not_found()) << move;
    EXPECT_EQ(keys, read_keys(tablet, 2));
}

// TC-316: a GIN index is a directory (<rowset>_<segment>_<index>.ivt). Renaming it out of the snapshot made a
// resent move lose the index.
TEST_F(SnapshotLoaderTest, linking_a_directory_entry_keeps_the_snapshot_intact) {
    std::filesystem::path root = "./ss_link_test";
    std::filesystem::remove_all(root);
    DeferOp defer([&]() { std::filesystem::remove_all(root); });
    std::filesystem::path src = root / "snapshot" / "1_0_1.ivt";
    std::filesystem::create_directories(src / "nested");
    for (const auto& file : {src / "segments_1", src / "nested" / "_0.cfs"}) {
        std::ofstream(file) << "data";
    }

    SnapshotLoader loader(_exec_env, 1L, 2L);
    for (const auto& dest : {root / "tablet1", root / "tablet2"}) {
        std::filesystem::create_directories(dest);
        Status st = loader._link_file_or_dir(src.string(), (dest / "1_0_1.ivt").string());
        ASSERT_TRUE(st.ok()) << st;
        EXPECT_TRUE(std::filesystem::equivalent(src / "segments_1", dest / "1_0_1.ivt" / "segments_1"));
        EXPECT_TRUE(std::filesystem::equivalent(src / "nested" / "_0.cfs", dest / "1_0_1.ivt" / "nested" / "_0.cfs"));
    }
    EXPECT_TRUE(std::filesystem::exists(src / "segments_1"));
    EXPECT_TRUE(std::filesystem::exists(src / "nested" / "_0.cfs"));
}

} // namespace starrocks
