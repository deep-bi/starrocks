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

#include "common/compiler_util.h"
#include "exprs/function_context.h"
#include "runtime/integer_overflow_arithmetics.h"
#include "util/decimal_types.h"

namespace starrocks {

// Overflow handling for decimal SUM / AVG accumulators, consistent with the decimal expressions
// (add, subtract, CAST): the result must fit the declared precision of the result type.
//
//   * The precision is checked on the final result, not on the partial sums. A partial sum may leave the precision
//     (|v| >= 10^38 for int128, |v| >= 10^76 for int256) and come back, e.g. 6e37 + 6e37 - 6e37, and the order of
//     the rows must not change the result.
//   * Only an overflow of the underlying integer type cannot be undone (the sum wraps around), so it is remembered in
//     the accumulator itself as a reserved value ("sentinel"): the minimum value of the integer type, which is
//     narrower than any valid decimal. The flag lives in the value, so it survives serialization, merge of the
//     intermediate results (two-phase aggregation) and spill without any change of the intermediate format. It is
//     sticky: once set, every later addition keeps it.
//   * ERROR_IF_OVERFLOW: FunctionContext::set_error() is called when the integer type overflows, and when the final
//     result does not fit the precision. Aggregator and Analytor turn it into a query error (check_has_error()).
//   * default mode: the result is NULL in both cases (null predicates of the nullable wrapper).
template <typename T>
struct DecimalSumOverflow {
    static_assert(is_underlying_type_of_decimal<T>);

    static constexpr T sentinel() { return get_min<T>(); }

    static inline bool is_sentinel(const T& v) { return v == sentinel(); }

    // Does not fit the declared precision of the result type.
    static inline bool out_of_range(const T& v) { return v < get_min_decimal<T>() || get_max_decimal<T>() < v; }

    // The final result is not a valid decimal: the integer type overflowed on the way, or the precision is exceeded.
    static inline bool result_overflows(const T& v) { return is_sentinel(v) || out_of_range(v); }

    // Reports the overflow of the final result in ERROR_IF_OVERFLOW mode. In the default mode the nullable wrapper
    // turns such a result into NULL before the result is produced, so this is not reached.
    static inline void report_result(FunctionContext* ctx, const T& v) {
        if (UNLIKELY(result_overflows(v)) && ctx != nullptr) {
            ctx->set_error("The 'sum' operation involving decimal values overflows", false);
        }
    }

    // Marks the accumulator as overflowed (the integer type overflowed) and, in ERROR_IF_OVERFLOW mode, reports the error.
    static inline void overflow(FunctionContext* ctx, T& sum) {
        sum = sentinel();
        if (ctx != nullptr && ctx->error_if_overflow()) {
            ctx->set_error("The 'sum' operation involving decimal values overflows", false);
        }
    }

    // sum += v
    static inline void add(FunctionContext* ctx, T& sum, const T& v) {
        if (UNLIKELY(is_sentinel(sum))) {
            return;
        }
        T result;
        if (UNLIKELY(add_overflow(sum, v, &result))) {
            overflow(ctx, sum);
            return;
        }
        sum = result;
    }

    // sum -= v. A sticky overflow cannot be undone by a retraction.
    static inline void sub(FunctionContext* ctx, T& sum, const T& v) {
        if (UNLIKELY(is_sentinel(sum))) {
            return;
        }
        T result;
        if (UNLIKELY(sub_overflow(sum, v, &result))) {
            overflow(ctx, sum);
            return;
        }
        sum = result;
    }

    // Merge of an intermediate result, which may carry the overflow flag from the other phase.
    static inline void merge(FunctionContext* ctx, T& sum, const T& other) {
        if (UNLIKELY(is_sentinel(other))) {
            overflow(ctx, sum);
            return;
        }
        add(ctx, sum, other);
    }
};

} // namespace starrocks
