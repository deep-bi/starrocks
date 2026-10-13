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

#include "orchestration/orchestration_env.h"

#include <gtest/gtest.h>

#include <atomic>
#include <chrono>
#include <mutex>
#include <thread>

#include "base/uid_util.h"
#include "base/utility/defer_op.h"
#include "common/config_exec_env_fwd.h"
#include "data_workflows/load/tablet_writer/load_channel_mgr.h"

namespace starrocks::orchestration {

// The BE must not stop while it still has load channels of a load that another BE coordinates.
TEST(OrchestrationEnvTest, wait_for_finish_waits_for_load_channels) {
    const auto saved_loop_count = config::loop_count_wait_fragments_finish;
    config::loop_count_wait_fragments_finish = 1;
    DeferOp restore([&] { config::loop_count_wait_fragments_finish = saved_loop_count; });

    LoadChannelMgr load_channel_mgr(nullptr, nullptr, nullptr, nullptr, nullptr);
    OrchestrationEnv env;
    env._load_channel_mgr = &load_channel_mgr;
    ASSERT_EQ(0, env._get_running_fragments_count());

    const UniqueId load_id(1, 2);
    {
        std::lock_guard l(load_channel_mgr._lock);
        load_channel_mgr._load_channels.emplace(load_id, nullptr);
    }
    EXPECT_EQ(1, env._get_running_fragments_count());

    std::atomic<bool> finished{false};
    std::thread waiter([&] {
        env.wait_for_finish();
        finished.store(true);
    });
    std::this_thread::sleep_for(std::chrono::milliseconds(200));
    EXPECT_FALSE(finished.load());

    {
        std::lock_guard l(load_channel_mgr._lock);
        load_channel_mgr._load_channels.erase(load_id);
    }
    waiter.join();
    EXPECT_TRUE(finished.load());
}

} // namespace starrocks::orchestration
