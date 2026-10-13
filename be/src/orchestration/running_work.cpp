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

#include "orchestration/running_work.h"

#include "base/testutil/sync_point.h"
#include "common/process_exit.h"
#include "compute_env/load/stream_load_metrics.h"
#include "data_workflows/load/tablet_writer/load_channel_mgr.h"
#include "exec/runtime/query_context_manager.h"
#include "orchestration/fragment_mgr.h"

namespace starrocks::orchestration {

size_t count_running_work(const FragmentMgr* fragment_mgr, pipeline::QueryContextManager* query_context_mgr,
                          const LoadChannelMgr* load_channel_mgr) {
    if (process_quick_exit_in_progress()) {
        // /api/_stop_be: wait for admitted work and fragments/queries, not idle load gauges/maps.
        const auto shutdown_work = shutdown_work_inflight();
        const auto non_pipeline_fragments = fragment_mgr == nullptr ? 0 : fragment_mgr->running_fragment_count();
        TEST_SYNC_POINT("orchestration::count_running_work:before_query_read");
        const auto pipeline_fragments = query_context_mgr == nullptr ? 0 : query_context_mgr->size();
        return shutdown_work + non_pipeline_fragments + pipeline_fragments;
    }
    // Sample predecessor (shared admission-window counter) then successor registries.
    // Independent statements: C++ `+` operand order is unspecified.
    const auto shutdown_work = shutdown_work_inflight();
    auto* load_metrics = StreamLoadMetrics::instance();
    const auto stream_loads = load_metrics->streaming_load_current_processing.value();
    const auto transaction_stream_loads = load_metrics->transaction_streaming_load_current_processing.value();
    const auto load_channels = load_channel_mgr == nullptr ? 0 : load_channel_mgr->pending_work_count();
    // fragment is registered in FragmentMgr in non-pipeline env
    // while QueryContextManager is used in pipeline engine.
    const auto non_pipeline_fragments = fragment_mgr == nullptr ? 0 : fragment_mgr->running_fragment_count();
    TEST_SYNC_POINT("orchestration::count_running_work:before_query_read");
    const auto pipeline_fragments = query_context_mgr == nullptr ? 0 : query_context_mgr->size();
    return shutdown_work + stream_loads + transaction_stream_loads + load_channels + non_pipeline_fragments +
           pipeline_fragments;
}

} // namespace starrocks::orchestration
