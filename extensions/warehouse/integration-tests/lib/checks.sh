# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     https://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# Check helpers shared by all suites. Source this file.
PASS=0; FAIL=0; SKIP=0

ok()      { PASS=$((PASS+1)); echo "PASS  $1"; }
bad()     { FAIL=$((FAIL+1)); echo "FAIL  $1"; [ -n "$2" ] && echo "      got: $(echo "$2" | head -6 | cut -c1-300)"; }
skip()    { SKIP=$((SKIP+1)); echo "SKIP  $1"; }
info()    { echo "INFO  $1"; }
section() { echo "=== $1"; }

# same <name> <wanted> <got>: passes when both are equal. An empty wanted value fails: it means that the suite
# could not read what to compare with.
same()    { if [ -n "$2" ] && [ "$3" = "$2" ]; then ok "$1"; else bad "$1 (wanted exactly: ${2:-a value, but it is empty})" "$3"; fi; }
# same_soon <seconds> <name> <wanted> <command> [argument]...: like "same", for a state that an FE or a node reaches
# on its own a moment later. Runs the command until it prints the wanted value, for up to that many seconds.
same_soon() {
  local end=$((SECONDS + $1)) name=$2 want=$3 got
  shift 3
  got=$("$@")
  while [ "$got" != "$want" ] && [ $SECONDS -lt $end ]; do sleep 1; got=$("$@"); done
  same "$name" "$want" "$got"
}
# expect <name> <needle> <haystack>: passes when the haystack contains the needle. For messages only: compare a
# number, a name or a list with "same", because "0" is also in "10" and one warehouse is also in a list of two.
expect()  { if echo "$3" | grep -qF -- "$2"; then ok "$1"; else bad "$1 (wanted: $2)" "$3"; fi; }
# refute <name> <needle> <haystack>: passes when it does not
refute()  { if echo "$3" | grep -qF -- "$2"; then bad "$1 (did not want: $2)" "$3"; else ok "$1"; fi; }

# node_gauges: reads the metrics page of an FE and prints the node gauges of every warehouse, one per line and
# sorted: "<warehouse> alive=<n>" and "<warehouse> nodes=<n>". A series the FE prints twice shows up twice.
node_gauges() {
  awk -F'["} ]+' '
    $1=="starrocks_fe_warehouse_nodes{warehouse_name=" {print $2 " nodes=" $3}
    $1=="starrocks_fe_warehouse_alive_nodes{warehouse_name=" {print $2 " alive=" $3}' | sort; }

# Prints the line run.sh reads. Returns non-zero when a check failed.
finish()  { echo "RESULT: $PASS passed, $FAIL failed, $SKIP skipped"; [ "$FAIL" -eq 0 ]; }
# abort <name> [detail]: records a failed check and ends the suite. The suite's EXIT trap cleans up.
abort()   { bad "$1" "$2"; finish; exit 1; }
