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

#include <memory>
#include <utility>

#include "exprs_ext/table_function/list_rowsets.h"
#include "gtest/gtest.h"
#include "runtime/runtime_state.h"
#include "storage/lake/tablet_manager.h"
#include "storage/storage_env.h"

namespace starrocks {

class ListRowsetsTableFunctionTest : public ::testing::Test {
public:
    void SetUp() override {
        // Set the process-wide tablet manager aside, don't destroy it: LoadChannelMgr keeps a raw
        // pointer to it, and its clean thread would lock freed memory and block the process at exit.
        _lake_tablet_manager = std::move(StorageEnv::GetInstance()->_lake_tablet_manager);
        _state = new ListRowsets::MyState();
        _runtimeState = new RuntimeState(static_cast<const QueryExecutionServices*>(nullptr), nullptr);
    }

    void TearDown() override {
        delete _state;
        delete _runtimeState;
        StorageEnv::GetInstance()->_lake_tablet_manager = std::move(_lake_tablet_manager);
    }

protected:
    ListRowsets::MyState* _state;
    RuntimeState* _runtimeState;
    std::unique_ptr<lake::TabletManager> _lake_tablet_manager;
};

TEST_F(ListRowsetsTableFunctionTest, basic_test) {
    auto tablet_id_column = Int64Column::create();
    tablet_id_column->append(12345);
    auto tablet_version_column = Int64Column::create();
    tablet_version_column->append(1);

    Columns input_columns;
    input_columns.push_back(tablet_id_column);
    input_columns.push_back(tablet_version_column);

    _state->set_params(input_columns);

    ListRowsets list_rowsets_func;
    auto result = list_rowsets_func.process(_runtimeState, _state);
#ifndef __APPLE__
    ASSERT_EQ("Only works for tablets in the cloud-native table", _state->status().message());
#else
    ASSERT_EQ("Lake storage is disabled on macOS", _state->status().message());
#endif
}
} // namespace starrocks
