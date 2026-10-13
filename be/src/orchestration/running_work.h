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

#include <cstddef>

namespace starrocks {

class LoadChannelMgr;

namespace pipeline {
class QueryContextManager;
}

namespace orchestration {

class FragmentMgr;

// Work that a graceful exit waits for: admitted requests, stream loads, load channels, fragments and queries.
// A free function, so that OrchestrationEnv's drain loop and the tests read the same count.
size_t count_running_work(const FragmentMgr* fragment_mgr, pipeline::QueryContextManager* query_context_mgr,
                          const LoadChannelMgr* load_channel_mgr);

} // namespace orchestration
} // namespace starrocks
