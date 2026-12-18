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

#pragma once

#include <roaring/roaring64.h>
#include <zlib.h>

#include <cstdint>
#include <cstring>
#include <vector>

#include "gutil/endian.h"

namespace starrocks {

// Builds an Iceberg deletion-vector-v1 blob for the given row positions:
//   [4-byte big-endian length][4-byte magic][roaring64 portable bitmap][4-byte big-endian CRC].
inline std::vector<uint8_t> make_dv_blob(const std::vector<uint64_t>& positions, bool run_optimize = false) {
    roaring64_bitmap_t* bm = roaring64_bitmap_create();
    for (uint64_t p : positions) {
        roaring64_bitmap_add(bm, p);
    }
    if (run_optimize) {
        roaring64_bitmap_run_optimize(bm);
    }
    size_t bitmap_size = roaring64_bitmap_portable_size_in_bytes(bm);
    std::vector<char> serialized(bitmap_size);
    roaring64_bitmap_portable_serialize(bm, serialized.data());
    roaring64_bitmap_free(bm);

    const uint32_t length = static_cast<uint32_t>(4 + bitmap_size); // magic + bitmap
    const uint32_t magic = 1681511377;                              // bytes {0xD1,0xD3,0x39,0x64}

    std::vector<uint8_t> blob(4 + 4 + bitmap_size + 4);
    const uint32_t length_be = LittleEndian::IsLittleEndian() ? BigEndian::FromHost32(length) : length;
    memcpy(blob.data(), &length_be, 4);
    const uint32_t magic_le = LittleEndian::IsLittleEndian() ? magic : LittleEndian::FromHost32(magic);
    memcpy(blob.data() + 4, &magic_le, 4);
    memcpy(blob.data() + 8, serialized.data(), bitmap_size);
    const uint32_t crc_be = BigEndian::FromHost32(crc32(0, blob.data() + 4, length));
    memcpy(blob.data() + 8 + bitmap_size, &crc_be, 4);
    return blob;
}

// be/test/exec/test_data/iceberg_dv/deletion_vectors.puffin was written by Iceberg 1.10.0 (GenerateDeletionVectors.java
// next to it). It holds two deletion-vector-v1 blobs; the offsets and sizes are the ones Iceberg reported.
inline constexpr const char* kIcebergPuffinFixture = "./be/test/exec/test_data/iceberg_dv/deletion_vectors.puffin";
inline constexpr int64_t kIcebergPuffinFixtureSize = 8798;
inline constexpr int64_t kIcebergSmallBlobOffset = 4;
inline constexpr int64_t kIcebergSmallBlobSize = 72;
inline constexpr int64_t kIcebergLargeBlobOffset = 76;
inline constexpr int64_t kIcebergLargeBlobSize = 8281;

// Positions of the first fixture blob.
inline std::vector<uint64_t> iceberg_fixture_small_positions() {
    return {0, 1, 2, 7, 100, 65535, 65536, 1000000};
}

// Positions of the second fixture blob: an array container, a bitmap container, a run and positions behind the first
// 32 bits. The list is sorted.
inline std::vector<uint64_t> iceberg_fixture_large_positions() {
    constexpr uint64_t key1 = 1ULL << 32;
    std::vector<uint64_t> positions;
    for (uint64_t i = 0; i < 6000; i++) positions.push_back(i * 3);
    for (uint64_t p = 200000; p < 201000; p++) positions.push_back(p);
    positions.insert(positions.end(), {key1 + 5, key1 + 6, 2 * key1 + 1});
    return positions;
}

} // namespace starrocks
