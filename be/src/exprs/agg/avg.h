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

#include "column/type_traits.h"
#include "exprs/agg/aggregate.h"
#include "exprs/agg/sum.h"
#include "exprs/agg/decimal_sum_overflow.h"
#include "exprs/arithmetic_operation.h"
#include "exprs/function_context.h"
#include "gutil/casts.h"
#include "types/logical_type.h"

namespace starrocks {

// AvgResultLT for final result
template <LogicalType LT, typename = guard::Guard>
struct AvgResultTrait {
    static const LogicalType value = LT;
};
template <LogicalType LT>
struct AvgResultTrait<LT, ArithmeticLTGuard<LT>> {
    static const LogicalType value = TYPE_DOUBLE;
};
template <LogicalType LT>
struct AvgResultTrait<LT, DecimalLTGuard<LT>> {
    static const LogicalType value = TYPE_DECIMAL128;
};

template <>
struct AvgResultTrait<TYPE_DECIMAL256, DecimalLTGuard<TYPE_DECIMAL256>> {
    static const LogicalType value = TYPE_DECIMAL256;
};

template <LogicalType LT>
inline constexpr LogicalType AvgResultLT = AvgResultTrait<LT>::value;

// ImmediateAvgResultLT for immediate accumulated result
template <LogicalType LT, typename = guard::Guard>
inline constexpr LogicalType ImmediateAvgResultLT = LT;

template <LogicalType LT>
inline constexpr LogicalType ImmediateAvgResultLT<LT, AvgDoubleLTGuard<LT>> = TYPE_DOUBLE;

template <LogicalType LT>
inline constexpr LogicalType ImmediateAvgResultLT<LT, AvgDecimal64LTGuard<LT>> = TYPE_DECIMAL64;

// Only for compile
template <LogicalType LT>
inline constexpr LogicalType ImmediateAvgResultLT<LT, StringLTGuard<LT>> = TYPE_DOUBLE;

template <typename T>
struct AvgAggregateState {
    T sum{};
    int64_t count = 0;
};

// CheckOverflow: the decimal AVG of the query engine (decimal_avg). The average must fit the precision of the result
// type, otherwise the result is NULL, or an error with ERROR_IF_OVERFLOW. The accumulated sum may exceed that
// precision, but an overflow of its integer type is remembered in the sum itself (see DecimalSumOverflow) and also
// makes the result overflow. CheckOverflow is off for the other instantiations.

// Null predicate of the nullable wrapper of decimal_sum: the result is NULL when the sum overflowed the integer type
// or does not fit the precision (NULL mode only, with ERROR_IF_OVERFLOW sum reports the error itself).
// decimal_sum keeps its sum in the first member of the state as well (see SumAggregateState), so the state type
// of AVG can be used to read it.
template <typename T>
struct DecimalSumOverflowNullPred {
    bool operator()(FunctionContext* ctx, const AvgAggregateState<T>& state) const {
        return DecimalSumOverflow<T>::result_overflows(state.sum) && (ctx == nullptr || !ctx->error_if_overflow());
    }
};

// The average of the state, scaled to the result scale. Returns true if it does not fit the result type
// (the precision, or the integer type for decimal256, which has no wider type for the scale-up).
template <typename T>
bool decimal_avg_overflows(FunctionContext* ctx, const AvgAggregateState<T>& state, T* result) {
    bool overflow = false;
    *result = decimal_div_integer<T>(state.sum, T(state.count), ctx->get_arg_type(0)->scale, &overflow);
    return overflow || DecimalSumOverflow<T>::out_of_range(*result);
}

// Null predicate of decimal_avg: the result is NULL when the sum overflowed the integer type, or when the average
// scaled to the result scale does not fit the result type (NULL mode only, with ERROR_IF_OVERFLOW avg reports the
// error itself).
template <typename T>
struct DecimalAvgOverflowNullPred {
    bool operator()(FunctionContext* ctx, const AvgAggregateState<T>& state) const {
        if (ctx != nullptr && ctx->error_if_overflow()) {
            return false;
        }
        if (DecimalSumOverflow<T>::is_sentinel(state.sum)) {
            return true;
        }
        if (state.count == 0 || ctx == nullptr) {
            return false;
        }
        T result;
        return decimal_avg_overflows<T>(ctx, state, &result);
    }
};

template <LogicalType LT, typename T = RunTimeCppType<LT>, LogicalType ImmediateLT = ImmediateAvgResultLT<LT>,
          typename ImmediateType = RunTimeCppType<ImmediateLT>, bool CheckOverflow = false>
class AvgAggregateFunction final
        : public AggregateFunctionBatchHelper<
                  AvgAggregateState<ImmediateType>,
                  AvgAggregateFunction<LT, T, ImmediateLT, ImmediateType, CheckOverflow>> {
public:
    using Overflow = DecimalSumOverflow<ImmediateType>;

    // Reports an overflow of the average (ERROR_IF_OVERFLOW mode, see the null predicate of decimal_avg).
    static void report_avg_overflow(FunctionContext* ctx, bool overflow) {
        if (UNLIKELY(overflow) && ctx != nullptr) {
            ctx->set_error("The 'avg' operation involving decimal values overflows", false);
        }
    }

    using InputColumnType = RunTimeColumnType<LT>;
    static constexpr auto ResultLT = AvgResultLT<LT>;
    using ResultType = RunTimeCppType<ResultLT>;
    using ResultColumnType = RunTimeColumnType<ResultLT>;

    template <bool is_inc>
    void do_update(FunctionContext* ctx, const Column** columns, AggDataPtr __restrict state, size_t row_num) const {
        DCHECK(!columns[0]->is_nullable());
        [[maybe_unused]] const auto* column = down_cast<const InputColumnType*>(columns[0]);
        if constexpr (is_inc) {
            if constexpr (lt_is_datetime<LT>) {
                this->data(state).sum += column->get_data()[row_num].to_unix_second();
            } else if constexpr (lt_is_date<LT>) {
                this->data(state).sum += column->get_data()[row_num].julian();
            } else if constexpr (lt_is_decimalv2<LT>) {
                this->data(state).sum += column->get_data()[row_num];
            } else if constexpr (lt_is_arithmetic<LT>) {
                this->data(state).sum += column->get_data()[row_num];
            } else if constexpr (lt_is_decimal<LT>) {
                if constexpr (CheckOverflow) {
                    Overflow::add(ctx, this->data(state).sum, static_cast<ImmediateType>(column->get_data()[row_num]));
                } else {
                    this->data(state).sum += column->get_data()[row_num];
                }
            } else {
                DCHECK(false) << "Invalid LogicalTypes for avg function";
            }
            this->data(state).count++;
        } else {
            if constexpr (lt_is_datetime<LT>) {
                this->data(state).sum -= column->get_data()[row_num].to_unix_second();
            } else if constexpr (lt_is_date<LT>) {
                this->data(state).sum -= column->get_data()[row_num].julian();
            } else if constexpr (lt_is_decimalv2<LT>) {
                this->data(state).sum -= column->get_data()[row_num];
            } else if constexpr (lt_is_arithmetic<LT>) {
                this->data(state).sum -= column->get_data()[row_num];
            } else if constexpr (lt_is_decimal<LT>) {
                if constexpr (CheckOverflow) {
                    Overflow::sub(ctx, this->data(state).sum, static_cast<ImmediateType>(column->get_data()[row_num]));
                } else {
                    this->data(state).sum -= column->get_data()[row_num];
                }
            } else {
                DCHECK(false) << "Invalid LogicalTypes for avg function";
            }
            this->data(state).count--;
        }
    }

    void update(FunctionContext* ctx, const Column** columns, AggDataPtr __restrict state,
                size_t row_num) const override {
        do_update<true>(ctx, columns, state, row_num);
    }

    AggStateTableKind agg_state_table_kind(bool is_append_only) const override {
        return AggStateTableKind::INTERMEDIATE;
    }

    void retract(FunctionContext* ctx, const Column** columns, AggDataPtr __restrict state,
                 size_t row_num) const override {
        do_update<false>(ctx, columns, state, row_num);
    }

    void update_batch_single_state_with_frame(FunctionContext* ctx, AggDataPtr __restrict state, const Column** columns,
                                              int64_t peer_group_start, int64_t peer_group_end, int64_t frame_start,
                                              int64_t frame_end) const override {
        for (size_t i = frame_start; i < frame_end; ++i) {
            update(ctx, columns, state, i);
        }
    }

    void update_state_removable_cumulatively(FunctionContext* ctx, AggDataPtr __restrict state, const Column** columns,
                                             int64_t current_row_position, int64_t partition_start,
                                             int64_t partition_end, int64_t rows_start_offset, int64_t rows_end_offset,
                                             bool ignore_subtraction, bool ignore_addition,
                                             [[maybe_unused]] bool has_null) const override {
        const int64_t previous_frame_first_position = current_row_position - 1 + rows_start_offset;
        const int64_t current_frame_last_position = current_row_position + rows_end_offset;
        if constexpr (CheckOverflow) {
            // Same as the decimal SUM: the incremental update reports no error (ctx is null) because the overflow can
            // be transient. An overflowed sum cannot be corrected by a subtraction, so the sum of the frame is
            // computed from scratch. The count is always maintained incrementally.
            if (!ignore_subtraction && previous_frame_first_position >= partition_start &&
                previous_frame_first_position < partition_end) {
                do_update<false>(nullptr, columns, state, previous_frame_first_position);
            }
            if (!ignore_addition && current_frame_last_position >= partition_start &&
                current_frame_last_position < partition_end) {
                do_update<true>(nullptr, columns, state, current_frame_last_position);
            }
            if (Overflow::is_sentinel(this->data(state).sum)) {
                const auto* column = down_cast<const InputColumnType*>(columns[0]);
                const int64_t frame_first =
                        std::max<int64_t>(partition_start, current_row_position + rows_start_offset);
                const int64_t frame_last = std::min<int64_t>(partition_end - 1, current_frame_last_position);
                this->data(state).sum = {};
                for (int64_t i = frame_first; i <= frame_last; ++i) {
                    Overflow::add(ctx, this->data(state).sum, static_cast<ImmediateType>(column->get_data()[i]));
                }
            }
            return;
        }
        if (!ignore_subtraction && previous_frame_first_position >= partition_start &&
            previous_frame_first_position < partition_end) {
            do_update<false>(ctx, columns, state, previous_frame_first_position);
        }
        if (!ignore_addition && current_frame_last_position >= partition_start &&
            current_frame_last_position < partition_end) {
            do_update<true>(ctx, columns, state, current_frame_last_position);
        }
    }

    void merge(FunctionContext* ctx, const Column* column, AggDataPtr __restrict state, size_t row_num) const override {
        DCHECK(column->is_binary());
        Slice slice = column->get(row_num).get_slice();
        if constexpr (CheckOverflow) {
            Overflow::merge(ctx, this->data(state).sum, *reinterpret_cast<ImmediateType*>(slice.data));
        } else {
            this->data(state).sum += *reinterpret_cast<ImmediateType*>(slice.data);
        }
        this->data(state).count += *reinterpret_cast<int64_t*>(slice.data + sizeof(ImmediateType));
    }

    void serialize_to_column(FunctionContext* ctx, ConstAggDataPtr __restrict state, Column* to) const override {
        DCHECK(to->is_binary());
        auto* column = down_cast<BinaryColumn*>(to);
        Bytes& bytes = column->get_bytes();

        size_t old_size = bytes.size();
        size_t new_size = old_size + sizeof(ImmediateType) + sizeof(int64_t);
        bytes.resize(new_size);

        memcpy(bytes.data() + old_size, &(this->data(state).sum), sizeof(ImmediateType));
        memcpy(bytes.data() + old_size + sizeof(ImmediateType), &(this->data(state).count), sizeof(int64_t));

        column->get_offset().emplace_back(new_size);
    }

    void convert_to_serialize_format(FunctionContext* ctx, const Columns& src, size_t chunk_size,
                                     ColumnPtr* dst) const override {
        DCHECK((*dst)->is_binary());
        auto* dst_column = down_cast<BinaryColumn*>((*dst).get());
        Bytes& bytes = dst_column->get_bytes();
        size_t old_size = bytes.size();

        size_t one_element_size = sizeof(ImmediateType) + sizeof(int64_t);
        bytes.resize(one_element_size * chunk_size);
        dst_column->get_offset().resize(chunk_size + 1);

        [[maybe_unused]] const auto* src_column = down_cast<const InputColumnType*>(src[0].get());
        int64_t count = 1;
        ImmediateType result = {};
        for (size_t i = 0; i < chunk_size; ++i) {
            if constexpr (lt_is_datetime<LT>) {
                result = src_column->get_data()[i].to_unix_second();
            } else if constexpr (lt_is_date<LT>) {
                result = src_column->get_data()[i].julian();
            } else if constexpr (lt_is_decimalv2<LT>) {
                result = src_column->get_data()[i];
            } else if constexpr (lt_is_arithmetic<LT>) {
                result = src_column->get_data()[i];
            } else if constexpr (lt_is_decimal<LT>) {
                result = src_column->get_data()[i];
            } else {
                DCHECK(false) << "Invalid LogicalTypes for avg function";
            }
            memcpy(bytes.data() + old_size, &result, sizeof(ImmediateType));
            memcpy(bytes.data() + old_size + sizeof(ImmediateType), &count, sizeof(int64_t));
            old_size += one_element_size;
            dst_column->get_offset()[i + 1] = old_size;
        }
    }

    void finalize_to_column(FunctionContext* ctx, ConstAggDataPtr __restrict state, Column* to) const override {
        DCHECK(!to->is_nullable());
        auto* column = down_cast<ResultColumnType*>(to);
        // In fact, for StarRocks real query, we don't need this check.
        // But for robust, we add this check.
        if (this->data(state).count == 0) {
            column->append_default();
            return;
        }

        ResultType result;
        if constexpr (lt_is_decimalv2<LT>) {
            result = this->data(state).sum / DecimalV2Value(this->data(state).count, 0);
        } else if constexpr (lt_is_datetime<LT>) {
            result.from_unix_second(this->data(state).sum / this->data(state).count);
        } else if constexpr (lt_is_date<LT>) {
            result._julian = this->data(state).sum / this->data(state).count;
        } else if constexpr (lt_is_arithmetic<LT>) {
            result = this->data(state).sum / this->data(state).count;
        } else if constexpr (lt_is_decimal<LT>) {
            static_assert(lt_is_decimal128<ResultLT> || lt_is_decimal256<ResultLT>,
                          "Result type of avg on decimal32/64/128/256 is decimal 128 or 256");
            if constexpr (CheckOverflow) {
                // In the default mode the nullable wrapper turns an overflow into NULL (see the null predicate of
                // decimal_avg) and never calls this function for it. Here the ERROR_IF_OVERFLOW mode reports it.
                AvgAggregateState<ResultType> avg_state{ResultType(this->data(state).sum), this->data(state).count};
                report_avg_overflow(ctx, Overflow::is_sentinel(avg_state.sum) || decimal_avg_overflows(ctx, avg_state, &result));
            } else {
                auto sum = ResultType(this->data(state).sum);
                auto count = ResultType(this->data(state).count);
                result = decimal_div_integer<ResultType>(sum, count, ctx->get_arg_type(0)->scale);
            }
        } else {
            DCHECK(false) << "Invalid LogicalTypes for avg function";
        }
        column->append(result);
    }

    void get_values(FunctionContext* ctx, ConstAggDataPtr __restrict state, Column* dst, size_t start,
                    size_t end) const override {
        DCHECK_GT(end, start);

        auto* column = down_cast<ResultColumnType*>(dst);
        ResultType result;

        if constexpr (lt_is_decimalv2<LT>) {
            result = this->data(state).sum / DecimalV2Value(this->data(state).count, 0);
        } else if constexpr (lt_is_datetime<LT>) {
            result.from_unix_second(this->data(state).sum / this->data(state).count);
        } else if constexpr (lt_is_date<LT>) {
            result._julian = this->data(state).sum / this->data(state).count;
        } else if constexpr (lt_is_arithmetic<LT>) {
            result = this->data(state).sum / this->data(state).count;
        } else if constexpr (lt_is_decimal<LT>) {
            static_assert(lt_is_decimal128<ResultLT> || lt_is_decimal256<ResultLT>,
                          "Result type of avg on decimal32/64/128/256 is decimal 128 or 256");
            if constexpr (CheckOverflow) {
                AvgAggregateState<ResultType> avg_state{ResultType(this->data(state).sum), this->data(state).count};
                report_avg_overflow(ctx, Overflow::is_sentinel(avg_state.sum) || decimal_avg_overflows(ctx, avg_state, &result));
            } else {
                auto sum = ResultType(this->data(state).sum);
                auto count = ResultType(this->data(state).count);
                result = decimal_div_integer<ResultType>(sum, count, ctx->get_arg_type(0)->scale);
            }
        } else {
            DCHECK(false) << "Invalid LogicalTypes for avg function";
        }
        for (size_t i = start; i < end; ++i) {
            column->get_data()[i] = result;
        }
    }

    std::string get_name() const override { return "avg"; }
};

template <LogicalType LT, typename = DecimalLTGuard<LT>>
using DecimalAvgAggregateFunction =
        AvgAggregateFunction<LT, RunTimeCppType<LT>, (LT == TYPE_DECIMAL256) ? TYPE_DECIMAL256 : TYPE_DECIMAL128,
                             RunTimeCppType<(LT == TYPE_DECIMAL256) ? TYPE_DECIMAL256 : TYPE_DECIMAL128>, true>;

} // namespace starrocks
