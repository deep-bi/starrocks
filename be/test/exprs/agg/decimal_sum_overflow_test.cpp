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

#include <gtest/gtest.h>

#include <memory>
#include <string>
#include <vector>

#include "column/column_helper.h"
#include "column/decimalv3_column.h"
#include "column/nullable_column.h"
#include "exprs/agg/aggregate_factory.h"
#include "exprs/function_context.h"
#include "gen_cpp/PlanNodes_types.h"
#include "gen_cpp/Types_types.h"
#include "runtime/mem_pool.h"
#include "runtime/runtime_state.h"
#include "util/decimal_types.h"

namespace starrocks {

// Decimal SUM and AVG must treat a result that exceeds the declared precision (DECIMAL(38, s) here) like the decimal
// expressions do: NULL by default, an error with ERROR_IF_OVERFLOW. This must hold for plain aggregation, merge of the
// intermediate results of a two-phase aggregation and window frames.
class DecimalAggOverflowTest : public testing::Test {
public:
    static constexpr int kPrecision = 38;
    static constexpr int kScale = 0;

    // 6e37: valid by itself, but the sum of two of them exceeds 10^38.
    static int128_t big() { return 6 * get_scale_factor<int128_t>(37); }
    // 10^38: the first value that does not fit DECIMAL(38, s).
    static int128_t limit() { return get_scale_factor<int128_t>(38); }

    void SetUp() override {
        _null_mode_ctx.reset(create_ctx());
        TQueryOptions options;
        options.__set_overflow_mode(TOverflowMode::REPORT_ERROR);
        _error_state = std::make_unique<RuntimeState>(TUniqueId(), options, TQueryGlobals(), nullptr);
        _error_mode_ctx.reset(create_ctx());
        _error_mode_ctx->set_runtime_state(_error_state.get());
    }

    FunctionContext* null_ctx() { return _null_mode_ctx.get(); }
    FunctionContext* error_ctx() { return _error_mode_ctx.get(); }

    static const AggregateFunction* sum_function(bool window = false) { return function("decimal_sum", window); }
    static const AggregateFunction* avg_function(bool window = false) { return function("decimal_avg", window); }

    // The result of the aggregate is nullable (see AggregatorParams::init), so the nullable variant is used.
    static const AggregateFunction* function(const std::string& name, bool window) {
        if (window) {
            return get_window_function(name, TYPE_DECIMAL128, TYPE_DECIMAL128, true, TFunctionBinaryType::BUILTIN, 3);
        }
        return get_aggregate_function(name, TYPE_DECIMAL128, TYPE_DECIMAL128, true, TFunctionBinaryType::BUILTIN, 3);
    }

    static ColumnPtr input(const std::vector<int128_t>& values) {
        auto column = Decimal128Column::create(kPrecision, kScale);
        for (auto v : values) {
            column->append(v);
        }
        return column;
    }

    class State {
    public:
        State(FunctionContext* ctx, const AggregateFunction* func) : _ctx(ctx), _func(func) {
            _state = _pool.allocate_aligned(func->size(), func->alignof_size());
            _func->create(_ctx, _state);
        }
        ~State() { _func->destroy(_ctx, _state); }
        AggDataPtr get() { return _state; }

    private:
        FunctionContext* _ctx;
        const AggregateFunction* _func;
        MemPool _pool;
        AggDataPtr _state;
    };

    // update() row by row, the way a hash aggregation without batching does
    static void update_rows(FunctionContext* ctx, const AggregateFunction* func, State& state,
                            const std::vector<int128_t>& values) {
        ColumnPtr column = input(values);
        const Column* raw = column.get();
        for (size_t i = 0; i < values.size(); ++i) {
            func->update(ctx, &raw, state.get(), i);
        }
    }

    // update_batch_single_state(), the way an aggregation without GROUP BY does
    static void update_batch(FunctionContext* ctx, const AggregateFunction* func, State& state,
                             const std::vector<int128_t>& values) {
        ColumnPtr column = input(values);
        const Column* raw = column.get();
        func->update_batch_single_state(ctx, values.size(), &raw, state.get());
    }

    static ColumnPtr result_column() {
        return NullableColumn::create(Decimal128Column::create(kPrecision, kScale), NullColumn::create());
    }

    static bool is_null(const ColumnPtr& column, size_t row) { return column->is_null(row); }

    static int128_t value(const ColumnPtr& column, size_t row) {
        const auto* nullable = down_cast<const NullableColumn*>(column.get());
        return down_cast<const Decimal128Column*>(nullable->data_column().get())->get_data()[row];
    }

    static ColumnPtr finalize(FunctionContext* ctx, const AggregateFunction* func, State& state) {
        ColumnPtr result = result_column();
        func->finalize_to_column(ctx, state.get(), result.get());
        return result;
    }

    // serialize() of a partial aggregation into the intermediate column, merged into `target` by the final phase
    // The intermediate type of AVG is binary (sum and count), the one of SUM is the decimal itself.
    static void merge_partial(FunctionContext* ctx, const AggregateFunction* func, State& partial, State& target,
                              bool binary_intermediate = false) {
        ColumnPtr serialized = binary_intermediate ? ColumnPtr(BinaryColumn::create())
                                                   : ColumnPtr(Decimal128Column::create(kPrecision, kScale));
        func->serialize_to_column(ctx, partial.get(), serialized.get());
        func->merge(ctx, serialized.get(), target.get(), 0);
    }

private:
    static FunctionContext* create_ctx() {
        TypeDescriptor arg_type;
        arg_type.type = TYPE_DECIMAL128;
        arg_type.precision = kPrecision;
        arg_type.scale = kScale;
        return FunctionContext::create_test_context({arg_type}, arg_type);
    }

    std::unique_ptr<FunctionContext> _null_mode_ctx;
    std::unique_ptr<FunctionContext> _error_mode_ctx;
    std::unique_ptr<RuntimeState> _error_state;
};

// ---------------------------------------------------------------------------------------------------------------------
// SUM, plain aggregation
// ---------------------------------------------------------------------------------------------------------------------

TEST_F(DecimalAggOverflowTest, sum_within_precision_is_returned) {
    const auto* func = sum_function();
    State state(null_ctx(), func);
    update_rows(null_ctx(), func, state, {4 * get_scale_factor<int128_t>(37), 4 * get_scale_factor<int128_t>(37)});
    auto result = finalize(null_ctx(), func, state);
    ASSERT_FALSE(is_null(result, 0));
    ASSERT_EQ(8 * get_scale_factor<int128_t>(37), value(result, 0));
    ASSERT_FALSE(null_ctx()->has_error());
}

TEST_F(DecimalAggOverflowTest, sum_largest_value_of_precision_is_returned) {
    const auto* func = sum_function();
    State state(null_ctx(), func);
    update_rows(null_ctx(), func, state, {limit() - 2, 1});
    auto result = finalize(null_ctx(), func, state);
    ASSERT_FALSE(is_null(result, 0));
    ASSERT_EQ(limit() - 1, value(result, 0));
}

TEST_F(DecimalAggOverflowTest, sum_exceeding_precision_is_null) {
    // The sum 1.2e38 fits int128, but not DECIMAL(38, s).
    const auto* func = sum_function();
    State state(null_ctx(), func);
    update_rows(null_ctx(), func, state, {big(), big()});
    auto result = finalize(null_ctx(), func, state);
    ASSERT_TRUE(is_null(result, 0));
    ASSERT_FALSE(null_ctx()->has_error());
}

TEST_F(DecimalAggOverflowTest, sum_exactly_at_precision_limit_is_null) {
    const auto* func = sum_function();
    State state(null_ctx(), func);
    update_rows(null_ctx(), func, state, {limit() - 1, 1});
    ASSERT_TRUE(is_null(finalize(null_ctx(), func, state), 0));
}

TEST_F(DecimalAggOverflowTest, sum_overflowing_int128_is_null) {
    // 9e37 + 9e37 exceeds even the range of int128 (the sum wraps around without a check).
    const auto* func = sum_function();
    State state(null_ctx(), func);
    const int128_t v = 9 * get_scale_factor<int128_t>(37);
    update_rows(null_ctx(), func, state, {v, v});
    ASSERT_TRUE(is_null(finalize(null_ctx(), func, state), 0));
}

TEST_F(DecimalAggOverflowTest, sum_batch_update_exceeding_precision_is_null) {
    const auto* func = sum_function();
    State state(null_ctx(), func);
    update_batch(null_ctx(), func, state, {big(), big(), 1});
    ASSERT_TRUE(is_null(finalize(null_ctx(), func, state), 0));
}

TEST_F(DecimalAggOverflowTest, sum_overflowing_int128_is_sticky) {
    // The sum of the first two values does not fit int128 and wraps around. That cannot be undone by the third value.
    const auto* func = sum_function();
    State state(null_ctx(), func);
    const int128_t v = 9 * get_scale_factor<int128_t>(37);
    update_rows(null_ctx(), func, state, {v, v, -v});
    ASSERT_TRUE(is_null(finalize(null_ctx(), func, state), 0));
}

TEST_F(DecimalAggOverflowTest, sum_partial_sum_exceeding_precision_does_not_change_a_valid_result) {
    // Only the final result has to fit the precision: 1.2e38 is not valid, but the sum comes back to 6e37.
    for (auto* ctx : {null_ctx(), error_ctx()}) {
        const auto* func = sum_function();
        State state(ctx, func);
        update_rows(ctx, func, state, {big(), big(), -big()});
        auto result = finalize(ctx, func, state);
        ASSERT_FALSE(is_null(result, 0));
        ASSERT_EQ(big(), value(result, 0));
        ASSERT_FALSE(ctx->has_error());
    }
}

TEST_F(DecimalAggOverflowTest, sum_exceeding_precision_with_negative_values_is_null) {
    const auto* func = sum_function();
    State state(null_ctx(), func);
    update_rows(null_ctx(), func, state, {-big(), -big()});
    ASSERT_TRUE(is_null(finalize(null_ctx(), func, state), 0));
}

TEST_F(DecimalAggOverflowTest, sum_exceeding_precision_in_error_mode_is_an_error) {
    const auto* func = sum_function();
    State state(error_ctx(), func);
    update_rows(error_ctx(), func, state, {big(), big()});
    // the partial sum is not checked against the precision, the final result is
    ASSERT_FALSE(error_ctx()->has_error());
    finalize(error_ctx(), func, state);
    ASSERT_TRUE(error_ctx()->has_error());
    ASSERT_NE(std::string::npos, std::string(error_ctx()->error_msg()).find("overflow"));
}

TEST_F(DecimalAggOverflowTest, sum_batch_update_exceeding_precision_in_error_mode_is_an_error) {
    const auto* func = sum_function();
    State state(error_ctx(), func);
    update_batch(error_ctx(), func, state, {big(), big()});
    finalize(error_ctx(), func, state);
    ASSERT_TRUE(error_ctx()->has_error());
}

TEST_F(DecimalAggOverflowTest, sum_within_precision_in_error_mode_is_not_an_error) {
    const auto* func = sum_function();
    State state(error_ctx(), func);
    update_rows(error_ctx(), func, state, {4 * get_scale_factor<int128_t>(37), 4 * get_scale_factor<int128_t>(37)});
    ASSERT_FALSE(error_ctx()->has_error());
    auto result = finalize(error_ctx(), func, state);
    ASSERT_EQ(8 * get_scale_factor<int128_t>(37), value(result, 0));
}

// ---------------------------------------------------------------------------------------------------------------------
// SUM, two-phase aggregation (serialize + merge of the intermediate results, also what spill does)
// ---------------------------------------------------------------------------------------------------------------------

TEST_F(DecimalAggOverflowTest, sum_merge_of_partial_results_exceeding_precision_is_null) {
    // Each partial result is valid, the merged one is not.
    const auto* func = sum_function();
    State partial1(null_ctx(), func);
    State partial2(null_ctx(), func);
    State final_state(null_ctx(), func);
    update_rows(null_ctx(), func, partial1, {big()});
    update_rows(null_ctx(), func, partial2, {big()});
    merge_partial(null_ctx(), func, partial1, final_state);
    merge_partial(null_ctx(), func, partial2, final_state);
    ASSERT_TRUE(is_null(finalize(null_ctx(), func, final_state), 0));
}

TEST_F(DecimalAggOverflowTest, sum_merge_of_partial_results_within_precision_is_returned) {
    const auto* func = sum_function();
    State partial1(null_ctx(), func);
    State partial2(null_ctx(), func);
    State final_state(null_ctx(), func);
    update_rows(null_ctx(), func, partial1, {big()});
    update_rows(null_ctx(), func, partial2, {1});
    merge_partial(null_ctx(), func, partial1, final_state);
    merge_partial(null_ctx(), func, partial2, final_state);
    auto result = finalize(null_ctx(), func, final_state);
    ASSERT_FALSE(is_null(result, 0));
    ASSERT_EQ(big() + 1, value(result, 0));
}

TEST_F(DecimalAggOverflowTest, sum_overflowed_partial_result_makes_the_final_result_null) {
    // The overflow of a partial result has to survive the serialization.
    const auto* func = sum_function();
    State overflowed(null_ctx(), func);
    State valid(null_ctx(), func);
    State final_state(null_ctx(), func);
    const int128_t v = 9 * get_scale_factor<int128_t>(37); // 2 * v does not fit int128
    update_rows(null_ctx(), func, overflowed, {v, v});
    update_rows(null_ctx(), func, valid, {-v});
    merge_partial(null_ctx(), func, valid, final_state);
    merge_partial(null_ctx(), func, overflowed, final_state);
    ASSERT_TRUE(is_null(finalize(null_ctx(), func, final_state), 0));

    // and in the other order
    State final_state2(null_ctx(), func);
    merge_partial(null_ctx(), func, overflowed, final_state2);
    merge_partial(null_ctx(), func, valid, final_state2);
    ASSERT_TRUE(is_null(finalize(null_ctx(), func, final_state2), 0));
}

TEST_F(DecimalAggOverflowTest, sum_merge_exceeding_precision_in_error_mode_is_an_error) {
    const auto* func = sum_function();
    State partial1(error_ctx(), func);
    State partial2(error_ctx(), func);
    State final_state(error_ctx(), func);
    update_rows(error_ctx(), func, partial1, {big()});
    update_rows(error_ctx(), func, partial2, {big()});
    ASSERT_FALSE(error_ctx()->has_error());
    merge_partial(error_ctx(), func, partial1, final_state);
    merge_partial(error_ctx(), func, partial2, final_state);
    finalize(error_ctx(), func, final_state);
    ASSERT_TRUE(error_ctx()->has_error());
}

// ---------------------------------------------------------------------------------------------------------------------
// SUM over window frames
// ---------------------------------------------------------------------------------------------------------------------

// ROWS BETWEEN 1 PRECEDING AND CURRENT ROW over {6e37, 6e37, 1, 1, 1}. The sum is not valid for the second row only: after
// the first big value leaves the frame, the sum has to come back.
TEST_F(DecimalAggOverflowTest, sum_sliding_frame_recovers_after_the_overflowing_row_leaves_the_frame) {
    const auto* func = sum_function(true);
    const std::vector<int128_t> values = {big(), big(), 1, 1, 1};
    ColumnPtr column = input(values);
    const Column* raw = column.get();

    State state(null_ctx(), func);
    ColumnPtr result = result_column();
    result->resize(5); // as the Analytor does before get_values(): the window result column is pre-sized
    const int64_t partition_start = 0;
    const int64_t partition_end = values.size();
    for (int64_t row = 0; row < partition_end; ++row) {
        func->update_state_removable_cumulatively(null_ctx(), state.get(), &raw, row, partition_start, partition_end,
                                                  /*rows_start_offset=*/-1, /*rows_end_offset=*/0,
                                                  /*ignore_subtraction=*/false, /*ignore_addition=*/false,
                                                  /*has_null=*/false);
        func->get_values(null_ctx(), state.get(), result.get(), row, row + 1);
    }
    ASSERT_EQ(5, result->size());
    ASSERT_FALSE(is_null(result, 0));
    ASSERT_EQ(big(), value(result, 0));
    ASSERT_TRUE(is_null(result, 1)); // 6e37 + 6e37
    ASSERT_FALSE(is_null(result, 2));
    ASSERT_EQ(big() + 1, value(result, 2)); // 6e37 + 1
    ASSERT_FALSE(is_null(result, 3));
    ASSERT_EQ(2, value(result, 3));
    ASSERT_FALSE(is_null(result, 4));
    ASSERT_EQ(2, value(result, 4));
    ASSERT_FALSE(null_ctx()->has_error());
}

TEST_F(DecimalAggOverflowTest, sum_sliding_frame_stays_null_while_the_overflowing_rows_are_in_the_frame) {
    // ROWS BETWEEN 2 PRECEDING AND CURRENT ROW over {6e37, 6e37, 1}: every frame contains both big rows from row 1 on.
    const auto* func = sum_function(true);
    const std::vector<int128_t> values = {big(), big(), 1};
    ColumnPtr column = input(values);
    const Column* raw = column.get();

    State state(null_ctx(), func);
    ColumnPtr result = result_column();
    result->resize(3); // as the Analytor does before get_values(): the window result column is pre-sized
    for (int64_t row = 0; row < 3; ++row) {
        func->update_state_removable_cumulatively(null_ctx(), state.get(), &raw, row, 0, 3, -2, 0, false, false, false);
        func->get_values(null_ctx(), state.get(), result.get(), row, row + 1);
    }
    ASSERT_FALSE(is_null(result, 0));
    ASSERT_TRUE(is_null(result, 1));
    ASSERT_TRUE(is_null(result, 2));
}

TEST_F(DecimalAggOverflowTest, sum_sliding_frame_with_a_transient_overflow_is_not_an_error_in_error_mode) {
    // ROWS BETWEEN 1 PRECEDING AND CURRENT ROW over {6e37, -6e37, 6e37}: no frame exceeds the precision.
    const auto* func = sum_function(true);
    const std::vector<int128_t> values = {big(), -big(), big()};
    ColumnPtr column = input(values);
    const Column* raw = column.get();

    State state(error_ctx(), func);
    ColumnPtr result = result_column();
    result->resize(3); // as the Analytor does before get_values(): the window result column is pre-sized
    for (int64_t row = 0; row < 3; ++row) {
        func->update_state_removable_cumulatively(error_ctx(), state.get(), &raw, row, 0, 3, -1, 0, false, false,
                                                  false);
        func->get_values(error_ctx(), state.get(), result.get(), row, row + 1);
    }
    ASSERT_FALSE(error_ctx()->has_error());
    ASSERT_EQ(big(), value(result, 0));
    ASSERT_EQ(0, value(result, 1));
    ASSERT_EQ(0, value(result, 2));
}

TEST_F(DecimalAggOverflowTest, sum_window_frame_exceeding_precision_in_error_mode_is_an_error) {
    const auto* func = sum_function(true);
    const std::vector<int128_t> values = {big(), big()};
    ColumnPtr column = input(values);
    const Column* raw = column.get();

    State state(error_ctx(), func);
    func->update_batch_single_state_with_frame(error_ctx(), state.get(), &raw, 0, 2, 0, 2);
    ColumnPtr result = result_column();
    result->resize(1); // as the Analytor does before get_values(): the window result column is pre-sized
    func->get_values(error_ctx(), state.get(), result.get(), 0, 1);
    ASSERT_TRUE(error_ctx()->has_error());
}

TEST_F(DecimalAggOverflowTest, sum_window_frame_exceeding_precision_is_null) {
    const auto* func = sum_function(true);
    const std::vector<int128_t> values = {big(), big()};
    ColumnPtr column = input(values);
    const Column* raw = column.get();

    State state(null_ctx(), func);
    func->update_batch_single_state_with_frame(null_ctx(), state.get(), &raw, 0, 2, 0, 2);
    ColumnPtr result = result_column();
    result->resize(1); // as the Analytor does before get_values(): the window result column is pre-sized
    func->get_values(null_ctx(), state.get(), result.get(), 0, 1);
    ASSERT_TRUE(is_null(result, 0));
}

// ---------------------------------------------------------------------------------------------------------------------
// AVG
// ---------------------------------------------------------------------------------------------------------------------

TEST_F(DecimalAggOverflowTest, avg_within_precision_is_returned) {
    const auto* func = avg_function();
    State state(null_ctx(), func);
    update_rows(null_ctx(), func, state, {10, 20});
    auto result = finalize(null_ctx(), func, state);
    ASSERT_FALSE(is_null(result, 0));
    ASSERT_FALSE(null_ctx()->has_error());
}

// The sum fits, but the average scaled to the result scale (6 more digits for an argument of scale 0) does not.
TEST_F(DecimalAggOverflowTest, avg_scaled_result_exceeding_precision_is_null) {
    const auto* func = avg_function();
    State state(null_ctx(), func);
    update_rows(null_ctx(), func, state, {big()});
    ASSERT_TRUE(is_null(finalize(null_ctx(), func, state), 0));
    ASSERT_FALSE(null_ctx()->has_error());
}

TEST_F(DecimalAggOverflowTest, avg_scaled_result_exceeding_precision_in_error_mode_is_an_error) {
    const auto* func = avg_function();
    State state(error_ctx(), func);
    update_rows(error_ctx(), func, state, {big()});
    ASSERT_FALSE(error_ctx()->has_error());
    finalize(error_ctx(), func, state);
    ASSERT_TRUE(error_ctx()->has_error());
}

TEST_F(DecimalAggOverflowTest, avg_sum_exceeding_precision_is_null) {
    const auto* func = avg_function();
    State state(null_ctx(), func);
    update_rows(null_ctx(), func, state, {big(), big()});
    ASSERT_TRUE(is_null(finalize(null_ctx(), func, state), 0));
    ASSERT_FALSE(null_ctx()->has_error());
}

TEST_F(DecimalAggOverflowTest, avg_sum_exceeding_precision_in_error_mode_is_an_error) {
    const auto* func = avg_function();
    State state(error_ctx(), func);
    update_rows(error_ctx(), func, state, {big(), big()});
    finalize(error_ctx(), func, state);
    ASSERT_TRUE(error_ctx()->has_error());
}

TEST_F(DecimalAggOverflowTest, avg_merge_of_partial_results_exceeding_precision_is_null) {
    const auto* func = avg_function();
    State partial1(null_ctx(), func);
    State partial2(null_ctx(), func);
    State final_state(null_ctx(), func);
    update_rows(null_ctx(), func, partial1, {big()});
    update_rows(null_ctx(), func, partial2, {big()});
    merge_partial(null_ctx(), func, partial1, final_state, true);
    merge_partial(null_ctx(), func, partial2, final_state, true);
    ASSERT_TRUE(is_null(finalize(null_ctx(), func, final_state), 0));
}

TEST_F(DecimalAggOverflowTest, avg_overflowed_partial_result_makes_the_final_result_null) {
    const auto* func = avg_function();
    State overflowed(null_ctx(), func);
    State valid(null_ctx(), func);
    State final_state(null_ctx(), func);
    const int128_t v = 9 * get_scale_factor<int128_t>(37); // 2 * v does not fit int128
    update_rows(null_ctx(), func, overflowed, {v, v});
    update_rows(null_ctx(), func, valid, {-v});
    merge_partial(null_ctx(), func, valid, final_state, true);
    merge_partial(null_ctx(), func, overflowed, final_state, true);
    ASSERT_TRUE(is_null(finalize(null_ctx(), func, final_state), 0));
}

TEST_F(DecimalAggOverflowTest, avg_sliding_frame_recovers_after_the_overflowing_row_leaves_the_frame) {
    const auto* func = avg_function(true);
    const std::vector<int128_t> values = {big(), big(), 1, 1};
    ColumnPtr column = input(values);
    const Column* raw = column.get();

    State state(null_ctx(), func);
    ColumnPtr result = result_column();
    result->resize(4); // as the Analytor does before get_values(): the window result column is pre-sized
    for (int64_t row = 0; row < 4; ++row) {
        func->update_state_removable_cumulatively(null_ctx(), state.get(), &raw, row, 0, 4, -1, 0, false, false, false);
        func->get_values(null_ctx(), state.get(), result.get(), row, row + 1);
    }
    // The averages of the frames with a big value are NULL as well (the average scaled to the result scale does not
    // fit, see avg_scaled_result_exceeding_precision_is_null). The last frame {1, 1} is valid again.
    ASSERT_TRUE(is_null(result, 0));
    ASSERT_TRUE(is_null(result, 1));
    ASSERT_TRUE(is_null(result, 2));
    ASSERT_FALSE(is_null(result, 3));
}

} // namespace starrocks
