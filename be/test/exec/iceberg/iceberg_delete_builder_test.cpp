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

#include "exec/iceberg/iceberg_delete_builder.h"

#include <gtest/gtest.h>
#include <roaring/roaring64.h>
#include <zlib.h>

#include <cstring>
#include <filesystem>
#include <limits>
#include <string>
#include <tuple>
#include <utility>
#include <vector>

#include "connector/deletion_vector/deletion_bitmap.h"
#include "exec/iceberg/iceberg_dv_test_util.h"
#include "fs/fs.h"
#include "fs/fs_memory.h"
#include "gutil/endian.h"
#include "testutil/assert.h"
#include "util/runtime_profile.h"

namespace starrocks {

class IcebergDeleteBuilderTest : public testing::Test {
protected:
    static std::vector<uint64_t> positions_of(const DeletionBitmapPtr& bitmap) {
        std::vector<uint64_t> positions(bitmap->get_cardinality());
        bitmap->to_array(positions);
        return positions;
    }

    MemoryFileSystem _fs;
};

TEST_F(IcebergDeleteBuilderTest, TestDeletionVectorBuilderReadsBlobRange) {
    const std::string path = "/deletes.puffin";
    const auto first_blob = make_dv_blob({1, 2});
    const auto second_blob = make_dv_blob({7, 11});
    ASSIGN_OR_ABORT(auto file, _fs.new_writable_file(path));
    ASSERT_OK(file->append(Slice("PFA1")));
    ASSERT_OK(file->append(Slice(first_blob.data(), first_blob.size())));
    ASSERT_OK(file->append(Slice(second_blob.data(), second_blob.size())));
    ASSERT_OK(file->close());

    TIcebergDeleteFile delete_file;
    delete_file.__set_full_path(path);
    delete_file.__set_length(4 + first_blob.size() + second_blob.size());
    delete_file.__set_content_offset(4 + first_blob.size());
    delete_file.__set_content_size_in_bytes(second_blob.size());

    RuntimeProfile runtime_profile("IcebergDeleteBuilderTest");
    HdfsScannerContext ctx;
    ctx.fs = &_fs;
    ctx.profile.runtime_profile = &runtime_profile;
    auto skip_rows_ctx = std::make_shared<SkipRowsContext>();
    IcebergDeleteBuilder builder(skip_rows_ctx, nullptr, ctx);
    ASSERT_OK(builder.build_deletion_vector(delete_file));

    ASSERT_NE(nullptr, skip_rows_ctx->deletion_bitmap);
    EXPECT_EQ((std::vector<uint64_t>{7, 11}), positions_of(skip_rows_ctx->deletion_bitmap));
    EXPECT_NE(nullptr, runtime_profile.get_counter("MOR_AppIOBytesRead"));
}

TEST_F(IcebergDeleteBuilderTest, TestDeletionVectorBuilderReadsDeltaBin) {
    const std::string path = "/deletion_vector_00000000-0000-0000-0000-000000000001.bin";
    const std::vector<std::vector<uint64_t>> expected_positions{{1, 2}, {7, 11}};
    const std::vector<std::vector<uint8_t>> blobs{make_dv_blob(expected_positions[0]),
                                                  make_dv_blob(expected_positions[1])};
    ASSIGN_OR_ABORT(auto file, _fs.new_writable_file(path));
    const char version = 1;
    ASSERT_OK(file->append(Slice(&version, 1)));
    for (const auto& blob : blobs) {
        ASSERT_OK(file->append(Slice(blob.data(), blob.size())));
    }
    ASSERT_OK(file->close());

    RuntimeProfile runtime_profile("IcebergDeleteBuilderTest");
    HdfsScannerContext ctx;
    ctx.fs = &_fs;
    ctx.profile.runtime_profile = &runtime_profile;
    int64_t offset = 1;
    for (size_t i = 0; i < blobs.size(); ++i) {
        TIcebergDeleteFile delete_file;
        delete_file.__set_full_path(path);
        delete_file.__set_content_offset(offset);
        delete_file.__set_content_size_in_bytes(blobs[i].size());
        // UniForm exports the end of this DV as file_size_in_bytes, even for a shared .bin file.
        delete_file.__set_length(offset + blobs[i].size());
        auto skip_rows_ctx = std::make_shared<SkipRowsContext>();
        IcebergDeleteBuilder builder(skip_rows_ctx, nullptr, ctx);
        ASSERT_OK(builder.build_deletion_vector(delete_file));
        ASSERT_NE(nullptr, skip_rows_ctx->deletion_bitmap);
        EXPECT_EQ(expected_positions[i], positions_of(skip_rows_ctx->deletion_bitmap));
        offset += blobs[i].size();
    }
}

TEST_F(IcebergDeleteBuilderTest, TestDeletionVectorBuilderRejectsInvalidRange) {
    const std::string path = "/deletes.puffin";
    const auto blob = make_dv_blob({1, 2});
    ASSIGN_OR_ABORT(auto file, _fs.new_writable_file(path));
    ASSERT_OK(file->append(Slice("PFA1")));
    ASSERT_OK(file->append(Slice(blob.data(), blob.size())));
    ASSERT_OK(file->close());

    TIcebergDeleteFile delete_file;
    delete_file.__set_full_path(path);
    delete_file.__set_length(4 + blob.size());
    HdfsScannerContext ctx;
    ctx.fs = &_fs;
    IcebergDeleteBuilder builder(std::make_shared<SkipRowsContext>(), nullptr, ctx);
    const int64_t max_offset = std::numeric_limits<int64_t>::max();
    const std::vector<std::pair<int64_t, int64_t>> ranges{{-1, static_cast<int64_t>(blob.size())},
                                                          {4, -1},
                                                          {4, 0},
                                                          {4, 19},
                                                          {5, static_cast<int64_t>(blob.size())},
                                                          {max_offset, 20}};
    for (const auto& [offset, size] : ranges) {
        delete_file.__set_content_offset(offset);
        delete_file.__set_content_size_in_bytes(size);
        auto status = builder.build_deletion_vector(delete_file);
        EXPECT_TRUE(status.is_invalid_argument()) << "offset=" << offset << ", size=" << size << ": " << status;
    }
    delete_file.__set_length(max_offset);
    delete_file.__set_content_offset(4);
    delete_file.__set_content_size_in_bytes(static_cast<int64_t>(std::numeric_limits<uint32_t>::max()) + 9);
    EXPECT_TRUE(builder.build_deletion_vector(delete_file).is_invalid_argument());
}

TEST_F(IcebergDeleteBuilderTest, TestDeletionVectorBuilderRequiresBlobLocator) {
    TIcebergDeleteFile delete_file;
    delete_file.__set_full_path("/deletes.puffin");
    delete_file.__set_length(100);
    HdfsScannerContext ctx;
    ctx.fs = &_fs;
    IcebergDeleteBuilder builder(std::make_shared<SkipRowsContext>(), nullptr, ctx);
    EXPECT_FALSE(builder.build_deletion_vector(delete_file).ok());
}

// The blobs of this file were serialized by the Iceberg library, not by this test.
TEST_F(IcebergDeleteBuilderTest, TestDeletionVectorBuilderReadsPuffinWrittenByIceberg) {
    ASSERT_EQ(kIcebergPuffinFixtureSize, static_cast<int64_t>(std::filesystem::file_size(kIcebergPuffinFixture)));

    const std::vector<std::tuple<int64_t, int64_t, std::vector<uint64_t>>> blobs{
            {kIcebergSmallBlobOffset, kIcebergSmallBlobSize, iceberg_fixture_small_positions()},
            {kIcebergLargeBlobOffset, kIcebergLargeBlobSize, iceberg_fixture_large_positions()}};
    for (const auto& [offset, size, expected] : blobs) {
        TIcebergDeleteFile delete_file;
        delete_file.__set_full_path(kIcebergPuffinFixture);
        delete_file.__set_file_format(THdfsFileFormat::PUFFIN);
        delete_file.__set_length(kIcebergPuffinFixtureSize);
        delete_file.__set_content_offset(offset);
        delete_file.__set_content_size_in_bytes(size);

        RuntimeProfile runtime_profile("IcebergDeleteBuilderTest");
        HdfsScannerContext ctx;
        ctx.fs = FileSystem::Default();
        ctx.profile.runtime_profile = &runtime_profile;
        auto skip_rows_ctx = std::make_shared<SkipRowsContext>();
        IcebergDeleteBuilder builder(skip_rows_ctx, nullptr, ctx);
        const Status status = builder.build_deletion_vector(delete_file);
        ASSERT_TRUE(status.ok()) << "offset=" << offset << ": " << status;

        ASSERT_NE(nullptr, skip_rows_ctx->deletion_bitmap);
        EXPECT_EQ(expected, positions_of(skip_rows_ctx->deletion_bitmap)) << "offset=" << offset;
    }
}

TEST(IcebergDeletionVectorBlobTest, ParseValid) {
    std::vector<uint64_t> positions = {0, 3, 7, 100, 1000000, (1ULL << 32) + 7};
    std::vector<uint8_t> blob = make_dv_blob(positions);
    DeletionBitmap bitmap(roaring64_bitmap_create());
    ASSERT_OK(
            IcebergDeleteBuilder::parse_deletion_vector_blob(blob.data(), static_cast<int64_t>(blob.size()), &bitmap));
    ASSERT_EQ(positions.size(), bitmap.get_cardinality());
    std::vector<uint64_t> arr(bitmap.get_cardinality());
    bitmap.to_array(arr);
    EXPECT_EQ(positions, arr);
}

TEST(IcebergDeletionVectorBlobTest, ParseEmpty) {
    // Empty portable bitmap with an independently computed IEEE CRC-32 (0xbf18480c).
    const std::vector<uint8_t> blob = {0x00, 0x00, 0x00, 0x0c, 0xd1, 0xd3, 0x39, 0x64, 0x00, 0x00,
                                       0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xbf, 0x18, 0x48, 0x0c};
    DeletionBitmap bitmap(roaring64_bitmap_create());
    ASSERT_OK(
            IcebergDeleteBuilder::parse_deletion_vector_blob(blob.data(), static_cast<int64_t>(blob.size()), &bitmap));
    EXPECT_EQ(0u, bitmap.get_cardinality());
}

TEST(IcebergDeletionVectorBlobTest, ParseValidRunContainer) {
    const std::vector<uint64_t> positions{0, 1, 2, 3, 4, 5, 6, 7, (1ULL << 32) + 7};
    const auto blob = make_dv_blob(positions, true);
    DeletionBitmap bitmap(roaring64_bitmap_create());
    ASSERT_OK(IcebergDeleteBuilder::parse_deletion_vector_blob(blob.data(), blob.size(), &bitmap));
    ASSERT_EQ(positions.size(), bitmap.get_cardinality());
    std::vector<uint64_t> actual(bitmap.get_cardinality());
    bitmap.to_array(actual);
    EXPECT_EQ(positions, actual);
}

TEST(IcebergDeletionVectorBlobTest, ParseRejectsTrailingBitmapBytes) {
    auto blob = make_dv_blob({1, 2});
    blob.insert(blob.end() - 4, 0);
    const uint32_t length_be = BigEndian::FromHost32(blob.size() - 8);
    memcpy(blob.data(), &length_be, 4);
    const uint32_t crc_be = BigEndian::FromHost32(crc32(0, blob.data() + 4, blob.size() - 8));
    memcpy(blob.data() + blob.size() - 4, &crc_be, 4);
    DeletionBitmap bitmap(roaring64_bitmap_create());
    auto status = IcebergDeleteBuilder::parse_deletion_vector_blob(blob.data(), blob.size(), &bitmap);
    EXPECT_FALSE(status.ok());
    EXPECT_NE(std::string::npos, status.to_string().find("bitmap length mismatch"));
    EXPECT_EQ(0u, bitmap.get_cardinality());
}

TEST(IcebergDeletionVectorBlobTest, ParseRejectsInvalidContainers) {
    std::vector<std::vector<uint8_t>> blobs{make_dv_blob({1, 2}), make_dv_blob({0, 1, 2, 3, 4, 5, 6, 7}, true)};
    for (auto& blob : blobs) {
        // Make the array unsorted or the run extend past UINT16_MAX, with a matching checksum.
        const uint16_t invalid_start = LittleEndian::FromHost16(std::numeric_limits<uint16_t>::max());
        memcpy(blob.data() + blob.size() - 8, &invalid_start, sizeof(invalid_start));
        const uint32_t crc_be = BigEndian::FromHost32(crc32(0, blob.data() + 4, blob.size() - 8));
        memcpy(blob.data() + blob.size() - 4, &crc_be, 4);
        DeletionBitmap bitmap(roaring64_bitmap_create());
        bitmap.add_value(99);
        auto status = IcebergDeleteBuilder::parse_deletion_vector_blob(blob.data(), blob.size(), &bitmap);
        EXPECT_FALSE(status.ok());
        EXPECT_NE(std::string::npos, status.to_string().find("Invalid Iceberg deletion vector bitmap"));
        ASSERT_EQ(1u, bitmap.get_cardinality());
        std::vector<uint64_t> positions(bitmap.get_cardinality());
        bitmap.to_array(positions);
        EXPECT_EQ((std::vector<uint64_t>{99}), positions);
    }
}

TEST(IcebergDeletionVectorBlobTest, ParseRejectsCorruptBitmap) {
    auto blob = make_dv_blob({1});
    // Change a row position while leaving the bitmap structurally valid and the stored CRC unchanged.
    blob[blob.size() - 5] ^= 1;
    DeletionBitmap bitmap(roaring64_bitmap_create());
    bitmap.add_value(99);
    auto status = IcebergDeleteBuilder::parse_deletion_vector_blob(blob.data(), blob.size(), &bitmap);
    EXPECT_FALSE(status.ok());
    EXPECT_NE(std::string::npos, status.to_string().find("CRC-32 mismatch"));
    EXPECT_EQ(1u, bitmap.get_cardinality());
}

TEST(IcebergDeletionVectorBlobTest, ParseRejectsCorruptChecksum) {
    auto blob = make_dv_blob({1, 2});
    blob.back() ^= 1;
    DeletionBitmap bitmap(roaring64_bitmap_create());
    auto status = IcebergDeleteBuilder::parse_deletion_vector_blob(blob.data(), blob.size(), &bitmap);
    EXPECT_FALSE(status.ok());
    EXPECT_NE(std::string::npos, status.to_string().find("CRC-32 mismatch"));
    EXPECT_EQ(0u, bitmap.get_cardinality());
}

TEST(IcebergDeletionVectorBlobTest, ParseRejectsMalformedBitmap) {
    auto blob = make_dv_blob({});
    // Claim one Roaring bitmap but provide no key or bitmap bytes, with a matching checksum.
    blob[8] = 1;
    const uint32_t crc_be = BigEndian::FromHost32(crc32(0, blob.data() + 4, blob.size() - 8));
    memcpy(blob.data() + blob.size() - 4, &crc_be, 4);
    DeletionBitmap bitmap(roaring64_bitmap_create());
    auto status = IcebergDeleteBuilder::parse_deletion_vector_blob(blob.data(), blob.size(), &bitmap);
    EXPECT_FALSE(status.ok());
    EXPECT_NE(std::string::npos, status.to_string().find("bitmap length mismatch"));
    EXPECT_EQ(0u, bitmap.get_cardinality());
}

TEST(IcebergDeletionVectorBlobTest, ParseBadMagic) {
    std::vector<uint8_t> blob = make_dv_blob({1, 2, 3});
    blob[4] ^= 0xFF;
    DeletionBitmap bitmap(roaring64_bitmap_create());
    EXPECT_FALSE(
            IcebergDeleteBuilder::parse_deletion_vector_blob(blob.data(), static_cast<int64_t>(blob.size()), &bitmap)
                    .ok());
}

TEST(IcebergDeletionVectorBlobTest, ParseBadLength) {
    std::vector<uint8_t> blob = make_dv_blob({1, 2, 3});
    blob[0] ^= 0xFF;
    DeletionBitmap bitmap(roaring64_bitmap_create());
    EXPECT_FALSE(
            IcebergDeleteBuilder::parse_deletion_vector_blob(blob.data(), static_cast<int64_t>(blob.size()), &bitmap)
                    .ok());
}

TEST(IcebergDeletionVectorBlobTest, ParseTooSmall) {
    std::vector<uint8_t> blob(8, 0);
    DeletionBitmap bitmap(roaring64_bitmap_create());
    EXPECT_FALSE(
            IcebergDeleteBuilder::parse_deletion_vector_blob(blob.data(), static_cast<int64_t>(blob.size()), &bitmap)
                    .ok());
}

TEST(IcebergDeletionVectorBlobTest, MergeAccumulatesAcrossBlobs) {
    DeletionBitmap bitmap(roaring64_bitmap_create());
    std::vector<uint8_t> b1 = make_dv_blob({1, 2});
    std::vector<uint8_t> b2 = make_dv_blob({2, 3, 4});
    ASSERT_OK(IcebergDeleteBuilder::parse_deletion_vector_blob(b1.data(), static_cast<int64_t>(b1.size()), &bitmap));
    ASSERT_OK(IcebergDeleteBuilder::parse_deletion_vector_blob(b2.data(), static_cast<int64_t>(b2.size()), &bitmap));
    EXPECT_EQ(4u, bitmap.get_cardinality()); // {1, 2, 3, 4}
}

} // namespace starrocks
