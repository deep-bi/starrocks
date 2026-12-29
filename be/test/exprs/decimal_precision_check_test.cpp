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

// Tests for the precision check of decimal arithmetic (+, -, *) and decimal CAST.
//
// A result that fits the storage integer type but has more digits than the maximum precision of the
// type (9/18/38/76 digits) must be reported as overflow: NULL in the default mode, an error with
// ERROR_IF_OVERFLOW. Previously only overflow of the storage integer type was detected.

#include <column/column_helper.h>
#include <column/decimalv3_column.h>
#include <column/type_traits.h>
#include <exprs/decimal_binary_function.h>
#include <gtest/gtest.h>

#include <stdexcept>
#include <string>

#include "exprs/decimal_cast_expr_test_helper.h"
#include "exprs/expr_context.h"
#include "exprs/overflow.h"
#include "runtime/runtime_state.h"

namespace starrocks {

class DecimalPrecisionCheckTest : public ::testing::Test {};

namespace {

template <LogicalType Type>
ColumnPtr make_decimal_column(const std::vector<std::string>& values, int precision, int scale) {
    using CppType = RunTimeCppType<Type>;
    using ColumnType = RunTimeColumnType<Type>;
    auto column = ColumnType::create(precision, scale);
    column->resize(values.size());
    auto* data = &ColumnHelper::cast_to_raw<Type>(column.get())->get_data().front();
    for (size_t i = 0; i < values.size(); ++i) {
        bool fail = DecimalV3Cast::from_string<CppType>(&data[i], precision, scale, values[i].c_str(), values[i].size());
        EXPECT_FALSE(fail) << values[i];
    }
    return column;
}

// Evaluates `lhs op rhs` row by row (two non-constant columns). Scale 0 is used everywhere, so the result
// scale is 0 as well and the stored integer equals the decimal value.
template <LogicalType Type, typename Op, OverflowMode mode>
ColumnPtr evaluate_binary(const std::vector<std::string>& lhs, const std::vector<std::string>& rhs, int precision) {
    auto lhs_column = make_decimal_column<Type>(lhs, precision, 0);
    auto rhs_column = make_decimal_column<Type>(rhs, precision, 0);
    return UnpackConstColumnDecimalBinaryFunction<Op, mode>::template evaluate<Type, Type, Type>(lhs_column,
                                                                                                 rhs_column);
}

bool is_null_at(const ColumnPtr& column, size_t i) {
    return column->is_nullable() && column->is_null(i);
}

template <LogicalType Type>
std::string value_at(const ColumnPtr& column, size_t i, int precision) {
    using CppType = RunTimeCppType<Type>;
    auto* data_column = ColumnHelper::cast_to_raw<Type>(ColumnHelper::get_data_column(column.get()));
    return DecimalV3Cast::to_string<CppType>(data_column->get_data()[i], precision, 0);
}

std::string nines(int n) {
    return std::string(n, '9');
}

std::string digit_then_zeros(char digit, int zeros) {
    return std::string(1, digit) + std::string(zeros, '0');
}

// 10^n as a decimal string
std::string pow10_str(int n) {
    return digit_then_zeros('1', n);
}

// One row that overflows the declared precision (but not the storage type), one row that is fine.
// OUTPUT_NULL: the first row becomes NULL, the second one keeps the correct value.
// REPORT_ERROR: evaluation throws.
template <LogicalType Type, typename Op>
void check_overflow_row(const std::string& bad_lhs, const std::string& bad_rhs, const std::string& ok_lhs,
                        const std::string& ok_rhs, const std::string& ok_expected, int precision) {
    auto result = evaluate_binary<Type, Op, OverflowMode::OUTPUT_NULL>({bad_lhs, ok_lhs}, {bad_rhs, ok_rhs}, precision);
    ASSERT_TRUE(is_null_at(result, 0)) << bad_lhs << " op " << bad_rhs;
    ASSERT_FALSE(is_null_at(result, 1));
    ASSERT_EQ(ok_expected, value_at<Type>(result, 1, precision));

    ASSERT_THROW((evaluate_binary<Type, Op, OverflowMode::REPORT_ERROR>({bad_lhs, ok_lhs}, {bad_rhs, ok_rhs},
                                                                        precision)),
                 std::overflow_error);
}

} // namespace

// ---------------------------------------------------------------------------------------------
// +, -, * : the result exceeds the declared precision of its storage type but fits the integer type
// ---------------------------------------------------------------------------------------------

TEST_F(DecimalPrecisionCheckTest, add_decimal32_exceeds_precision9) {
    // 600000000 + 600000000 = 1.2e9 < 2^31 but has 10 digits
    check_overflow_row<TYPE_DECIMAL32, AddOp>("600000000", "600000000", "1", "2", "3", 9);
}

TEST_F(DecimalPrecisionCheckTest, add_decimal64_exceeds_precision18) {
    check_overflow_row<TYPE_DECIMAL64, AddOp>("600000000000000000", "600000000000000000", "1", "2", "3", 18);
}

TEST_F(DecimalPrecisionCheckTest, add_decimal128_exceeds_precision38) {
    check_overflow_row<TYPE_DECIMAL128, AddOp>("60000000000000000000000000000000000000",
                                               "60000000000000000000000000000000000000", "1", "2", "3", 38);
}

TEST_F(DecimalPrecisionCheckTest, add_decimal256_exceeds_precision76) {
    check_overflow_row<TYPE_DECIMAL256, AddOp>(digit_then_zeros('6', 75), digit_then_zeros('6', 75), "1", "2", "3", 76);
}

TEST_F(DecimalPrecisionCheckTest, sub_decimal128_exceeds_precision38) {
    check_overflow_row<TYPE_DECIMAL128, SubOp>("60000000000000000000000000000000000000",
                                               "-60000000000000000000000000000000000000", "5", "2", "3", 38);
}

TEST_F(DecimalPrecisionCheckTest, sub_decimal256_exceeds_precision76) {
    check_overflow_row<TYPE_DECIMAL256, SubOp>(digit_then_zeros('6', 75), "-" + digit_then_zeros('6', 75), "5", "2",
                                               "3", 76);
}

TEST_F(DecimalPrecisionCheckTest, mul_decimal64_exceeds_precision18) {
    // 6e17 * 2 = 1.2e18 < 2^63 but has 19 digits
    check_overflow_row<TYPE_DECIMAL64, MulOp>("600000000000000000", "2", "3", "4", "12", 18);
}

TEST_F(DecimalPrecisionCheckTest, mul_decimal128_exceeds_precision38) {
    // 6e37 * 2 = 1.2e38 < 2^127 but has 39 digits
    check_overflow_row<TYPE_DECIMAL128, MulOp>("60000000000000000000000000000000000000", "2", "3", "4", "12", 38);
}

TEST_F(DecimalPrecisionCheckTest, mul_decimal256_exceeds_precision76) {
    check_overflow_row<TYPE_DECIMAL256, MulOp>(digit_then_zeros('6', 75), "2", "3", "4", "12", 76);
}

// ---------------------------------------------------------------------------------------------
// Boundaries: 10^p - 1 is valid, 10^p is not (in both signs)
// ---------------------------------------------------------------------------------------------

TEST_F(DecimalPrecisionCheckTest, add_boundary_decimal128) {
    // 99..9 (38 digits) + 0 and the negative counterpart are valid; 99..9 + 1 is exactly 10^38
    auto result = evaluate_binary<TYPE_DECIMAL128, AddOp, OverflowMode::OUTPUT_NULL>(
            {nines(38), "-" + nines(38), nines(38), "-" + nines(38)}, {"0", "0", "1", "-1"}, 38);
    ASSERT_FALSE(is_null_at(result, 0));
    ASSERT_FALSE(is_null_at(result, 1));
    ASSERT_EQ(nines(38), value_at<TYPE_DECIMAL128>(result, 0, 38));
    ASSERT_EQ("-" + nines(38), value_at<TYPE_DECIMAL128>(result, 1, 38));
    ASSERT_TRUE(is_null_at(result, 2)) << "10^38 has 39 digits";
    ASSERT_TRUE(is_null_at(result, 3)) << "-10^38 has 39 digits";
}

TEST_F(DecimalPrecisionCheckTest, add_boundary_decimal256) {
    auto result = evaluate_binary<TYPE_DECIMAL256, AddOp, OverflowMode::OUTPUT_NULL>(
            {nines(76), "-" + nines(76), nines(76), "-" + nines(76)}, {"0", "0", "1", "-1"}, 76);
    ASSERT_FALSE(is_null_at(result, 0));
    ASSERT_FALSE(is_null_at(result, 1));
    ASSERT_EQ(nines(76), value_at<TYPE_DECIMAL256>(result, 0, 76));
    ASSERT_TRUE(is_null_at(result, 2));
    ASSERT_TRUE(is_null_at(result, 3));
}

TEST_F(DecimalPrecisionCheckTest, mul_boundary_decimal64) {
    // 10^9 * 10^9 = 10^18 has 19 digits; 10^9 * (10^9 - 1) fits
    auto result = evaluate_binary<TYPE_DECIMAL64, MulOp, OverflowMode::OUTPUT_NULL>(
            {pow10_str(9), pow10_str(9)}, {pow10_str(9), "999999999"}, 18);
    ASSERT_TRUE(is_null_at(result, 0));
    ASSERT_FALSE(is_null_at(result, 1));
    ASSERT_EQ("999999999000000000", value_at<TYPE_DECIMAL64>(result, 1, 18));
}

// IGNORE does not check anything (used when the result is known to fit); it must not start to nullify values.
TEST_F(DecimalPrecisionCheckTest, add_ignore_mode_does_not_check) {
    auto result = evaluate_binary<TYPE_DECIMAL128, AddOp, OverflowMode::IGNORE>(
            {"60000000000000000000000000000000000000"}, {"60000000000000000000000000000000000000"}, 38);
    ASSERT_FALSE(is_null_at(result, 0));
}

// ---------------------------------------------------------------------------------------------
// CAST decimal -> decimal
// ---------------------------------------------------------------------------------------------

// same storage type, same scale, smaller precision: used to return the input column unchanged
TEST_F(DecimalPrecisionCheckTest, cast_decimal128_reduce_precision_same_scale) {
    CastTestCaseArray ok = {{38, 0, "123456789012345678901234567890", 30, 0, "123456789012345678901234567890", "false"},
                            {38, 0, "-123456789012345678901234567890", 30, 0, "-123456789012345678901234567890",
                             "false"},
                            {38, 0, "0", 30, 0, "0", "false"}};
    test_cast_all<TYPE_DECIMAL128, TYPE_DECIMAL128>(ok);

    CastTestCaseArray overflow = {{38, 0, "1234567890123456789012345678901", 30, 0, "", "true"},
                                  {38, 0, "-1234567890123456789012345678901", 30, 0, "", "true"},
                                  {38, 0, "1000000000000000000000000000000", 30, 0, "", "true"}};
    test_cast_all_fail<TYPE_DECIMAL128, TYPE_DECIMAL128>(overflow);
}

TEST_F(DecimalPrecisionCheckTest, cast_decimal64_reduce_precision_same_scale) {
    CastTestCaseArray ok = {{18, 0, "1234567890", 10, 0, "1234567890", "false"},
                            {18, 0, "-9999999999", 10, 0, "-9999999999", "false"}};
    test_cast_all<TYPE_DECIMAL64, TYPE_DECIMAL64>(ok);

    CastTestCaseArray overflow = {{18, 0, "12345678901", 10, 0, "", "true"},
                                  {18, 0, "-10000000000", 10, 0, "", "true"}};
    test_cast_all_fail<TYPE_DECIMAL64, TYPE_DECIMAL64>(overflow);
}

// scale is preserved, the integer part gets too long for the target
TEST_F(DecimalPrecisionCheckTest, cast_decimal128_to_smaller_integer_part) {
    CastTestCaseArray ok = {{38, 10, "1234567890.5000000000", 20, 10, "1234567890.5000000000", "false"}};
    test_cast_all<TYPE_DECIMAL128, TYPE_DECIMAL128>(ok);

    CastTestCaseArray overflow = {{38, 10, "12345678901.5000000000", 20, 10, "", "true"},
                                  {38, 10, "-12345678901.5000000000", 20, 10, "", "true"},
                                  {38, 10, "1234567890123456789012345678.0000000000", 30, 10, "", "true"}};
    test_cast_all_fail<TYPE_DECIMAL128, TYPE_DECIMAL128>(overflow);
}

// the target type is wider in storage but the declared precision is smaller than the value
TEST_F(DecimalPrecisionCheckTest, cast_decimal128_to_decimal64_precision) {
    CastTestCaseArray ok = {{38, 0, "999999999999999999", 18, 0, "999999999999999999", "false"}};
    test_cast_all<TYPE_DECIMAL128, TYPE_DECIMAL64>(ok);

    CastTestCaseArray overflow = {{38, 0, "1000000000000000000", 18, 0, "", "true"}};
    test_cast_all_fail<TYPE_DECIMAL128, TYPE_DECIMAL64>(overflow);
}

TEST_F(DecimalPrecisionCheckTest, cast_decimal256_to_decimal128_precision) {
    CastTestCaseArray ok = {{76, 0, "99999999999999999999999999999999999999", 38, 0,
                             "99999999999999999999999999999999999999", "false"}};
    test_cast_all<TYPE_DECIMAL256, TYPE_DECIMAL128>(ok);

    CastTestCaseArray overflow = {{76, 0, "100000000000000000000000000000000000000", 38, 0, "", "true"}};
    test_cast_all_fail<TYPE_DECIMAL256, TYPE_DECIMAL128>(overflow);
}

TEST_F(DecimalPrecisionCheckTest, cast_decimal_to_larger_precision_is_unchanged) {
    CastTestCaseArray ok = {{18, 0, "999999999999999999", 38, 0, "999999999999999999", "false"},
                            {9, 0, "-999999999", 18, 0, "-999999999", "false"}};
    test_cast_all<TYPE_DECIMAL64, TYPE_DECIMAL128>({ok[0]});
    test_cast_all<TYPE_DECIMAL32, TYPE_DECIMAL64>({ok[1]});
}

// ---------------------------------------------------------------------------------------------
// CAST integer -> decimal
// ---------------------------------------------------------------------------------------------

TEST_F(DecimalPrecisionCheckTest, cast_int_to_decimal_precision) {
    // INT max has 10 digits, DECIMAL(9,0) holds 9
    CastTestCaseArray overflow = {{-1, -1, "2147483647", 9, 0, "", "true"}, {-1, -1, "-2147483648", 9, 0, "", "true"}};
    test_cast_all_fail<TYPE_INT, TYPE_DECIMAL32>(overflow);
    CastTestCaseArray ok = {{-1, -1, "999999999", 9, 0, "999999999", "false"}, {-1, -1, "-999999999", 9, 0, "-999999999",
                                                                              "false"}};
    test_cast_all<TYPE_INT, TYPE_DECIMAL32>(ok);
}

TEST_F(DecimalPrecisionCheckTest, cast_bigint_to_decimal_precision) {
    CastTestCaseArray overflow = {{-1, -1, "12345678901", 10, 0, "", "true"}};
    test_cast_all_fail<TYPE_BIGINT, TYPE_DECIMAL64>(overflow);
    CastTestCaseArray ok = {{-1, -1, "12345678901", 12, 0, "12345678901", "false"}};
    test_cast_all<TYPE_BIGINT, TYPE_DECIMAL64>(ok);
}

TEST_F(DecimalPrecisionCheckTest, cast_largeint_to_decimal_precision) {
    // 39 digits do not fit DECIMAL(38,0)
    CastTestCaseArray overflow = {{-1, -1, "100000000000000000000000000000000000000", 38, 0, "", "true"}};
    test_cast_all_fail<TYPE_LARGEINT, TYPE_DECIMAL128>(overflow);
    CastTestCaseArray ok = {{-1, -1, "99999999999999999999999999999999999999", 38, 0,
                             "99999999999999999999999999999999999999", "false"}};
    test_cast_all<TYPE_LARGEINT, TYPE_DECIMAL128>(ok);
}

// ---------------------------------------------------------------------------------------------
// CAST decimal -> decimal with ERROR_IF_OVERFLOW: the cast must raise an error, not return NULL
// ---------------------------------------------------------------------------------------------

namespace {

// returns true if the cast reports an error (exception or non-OK status)
template <LogicalType FromType, LogicalType ToType>
bool cast_reports_error(const std::string& value, int from_precision, int from_scale, int to_precision, int to_scale) {
    using FromCppType = RunTimeCppType<FromType>;
    TypeDescriptor from_type = TypeDescriptor::from_logical_type(FromType, TypeDescriptor::MAX_VARCHAR_LENGTH,
                                                                 from_precision, from_scale);
    TypeDescriptor to_type =
            TypeDescriptor::from_logical_type(ToType, TypeDescriptor::MAX_VARCHAR_LENGTH, to_precision, to_scale);

    FromCppType cpp_value;
    bool parse_failed = DecimalV3Cast::from_string<FromCppType>(&cpp_value, from_precision, from_scale, value.c_str(),
                                                                value.size());
    EXPECT_FALSE(parse_failed) << value;
    auto from_column = create_column<FromType, ColumnPackedType::SIMPLE>(cpp_value, 0, 0, from_precision, from_scale);

    TExprNode from_node;
    from_node.node_type = TExprNodeType::CAST_EXPR;
    from_type.to_thrift(&from_node.type);
    VerbatimVectorizedExpr<FromType> from_expr(from_node, from_column);

    TExprNode cast_node;
    cast_node.node_type = TExprNodeType::CAST_EXPR;
    to_type.to_thrift(&cast_node.type);
    cast_node.child_type = to_thrift(FromType);
    auto cast_expr = std::unique_ptr<Expr>(VectorizedCastExprFactory::from_thrift(cast_node, true));
    cast_expr->add_child(&from_expr);
    // The overflow mode is taken from the context: without one the cast returns NULL.
    TQueryOptions query_options;
    query_options.__set_overflow_mode(TOverflowMode::REPORT_ERROR);
    RuntimeState state(TUniqueId(), query_options, TQueryGlobals(), nullptr);
    ExprContext context(cast_expr.get());
    EXPECT_TRUE(context.prepare(&state).ok());
    try {
        auto result = cast_expr->evaluate_checked(&context, nullptr);
        return !result.ok();
    } catch (const std::exception&) {
        return true;
    }
}

} // namespace

TEST_F(DecimalPrecisionCheckTest, cast_decimal_to_decimal_reports_error_when_asked) {
    // same storage type and scale, smaller precision
    ASSERT_TRUE((cast_reports_error<TYPE_DECIMAL128, TYPE_DECIMAL128>("1234567890123456789012345678901", 38, 0, 30, 0)));
    ASSERT_FALSE((cast_reports_error<TYPE_DECIMAL128, TYPE_DECIMAL128>("123456789012345678901234567890", 38, 0, 30, 0)));
    // scale is kept, the integer part is too long
    ASSERT_TRUE((cast_reports_error<TYPE_DECIMAL128, TYPE_DECIMAL128>("12345678901.5000000000", 38, 10, 20, 10)));
    ASSERT_FALSE((cast_reports_error<TYPE_DECIMAL128, TYPE_DECIMAL128>("1234567890.5000000000", 38, 10, 20, 10)));
    // different storage types
    ASSERT_TRUE((cast_reports_error<TYPE_DECIMAL128, TYPE_DECIMAL64>("1000000000000000000", 38, 0, 18, 0)));
    ASSERT_FALSE((cast_reports_error<TYPE_DECIMAL128, TYPE_DECIMAL64>("999999999999999999", 38, 0, 18, 0)));
}

} // namespace starrocks
