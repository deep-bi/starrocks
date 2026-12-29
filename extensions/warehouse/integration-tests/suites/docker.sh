#!/bin/bash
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

# Suite "docker": the extension on the official StarRocks image with real compute nodes and object storage.
# MinIO, 1 FE with the jar, 1 compute node in default_warehouse (172.30.86.21) and 1 in the research
# warehouse (172.30.86.22).
#   - routing of queries, INSERT and Stream Load
#   - a node of either warehouse going down and coming back
#   - checkpoint and FE restart with live nodes
#   - privileges and the USAGE gate, a REVOKE on an open connection, a REVOKE while a statement runs, and
#     the switch that turns the gate off
#   - task runs: refreshes of materialized views go on after their creator loses USAGE, as on a stock FE, and
#     runs of a scheduled task are refused
#   - ALTER MATERIALIZED VIEW that moves a view to another warehouse needs USAGE on it, as CREATE does
#   - the node gauges on the FE's metrics endpoint: a node stops, a warehouse is dropped, its name is used again
#   - alter, drop, re-create
#   - build and unit tests inside the image, against the image's own jars
# Evidence for routing is the research node's own counters: nothing but work on research ever reaches it.
IT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
. "$IT_DIR/lib/docker.sh"

metric() { # metric <last ip octet> <scan|load|publish>
  d exec whext-fe bash -c "curl -s -m 5 http://172.30.86.$1:8040/metrics" | awk -v k="$2" '
    k=="scan" && /^starrocks_be_query_scan_rows /{print $2}
    k=="load" && /^starrocks_be_load_rows /{print $2}
    k=="publish" && /^rpc_server_8060_starrocks_lake_service_publish_version_count /{print $2}'; }
grew() { # grew <name> <before> <after> <expected delta or "any">
  local delta=$(( ${3:-0} - ${2:-0} ))
  if [ -z "$2" ] || [ -z "$3" ]; then bad "$1 (counter unreadable)" "before=$2 after=$3"
  elif [ "$4" = "any" ] && [ "$delta" -gt 0 ]; then ok "$1 (+$delta)"
  elif [ "$4" != "any" ] && [ "$delta" -eq "$4" ]; then ok "$1 (+$delta)"
  else bad "$1 (wanted +$4)" "before=$2 after=$3"; fi; }
sl() { d exec whext-fe bash /tmp/streamload.sh "$@" | tr -d '\n' | tr -s ' '; }
state_of() { q -e "SHOW WAREHOUSES" | awk -F'|' -v w="$1" '{gsub(/ /,"",$3); gsub(/ /,"",$4); gsub(/ /,"",$5)} $3==w {print $4" nodes="$5}'; }
# counts <warehouse>: its node gauges on the FE, "alive=<n> nodes=<n> "; empty while the FE does not publish them
counts() { d exec whext-fe curl -s -m 5 http://127.0.0.1:8030/metrics | node_gauges | sed -n "s/^$1 //p" | tr '\n' ' '; }
# counts_are <name> <warehouse> <alive> <nodes> [seconds]: checks both gauges, waiting up to that long for them
counts_are() {
  local n want="alive=$3 nodes=$4 " got
  for n in $(seq 0 "${5:-0}"); do
    got=$(counts "$2")
    [ "$got" = "$want" ] && { ok "$1"; return; }
    [ "$n" = "${5:-0}" ] || sleep 1
  done
  bad "$1 (wanted: $want)" "$got"
}
# val <statement>: the first column of the first row, run as root, as plain text
val() { d exec -i whext-fe mysql -h127.0.0.1 -P9030 -uroot -N -B -e "$1" 2>&1 | head -1; }
# refreshed <view>: waits up to 60 s until the materialized view poc.<view> holds the current sum of poc.t
refreshed() {
  local n view
  for n in $(seq 1 30); do
    view=$(val "SELECT s FROM poc.$1")
    case "$view" in
      ''|*[!0-9]*) ;;
      *) [ "$view" = "$(val 'SELECT sum(id) FROM poc.t')" ] && return 0 ;;
    esac
    sleep 2
  done
  return 1
}
# last_refresh <view>: state and error message of the last refresh of poc.<view>
last_refresh() {
  val "SELECT concat(LAST_REFRESH_STATE, ' ', ifnull(LAST_REFRESH_ERROR_MESSAGE, '')) FROM information_schema.materialized_views WHERE TABLE_SCHEMA = 'poc' AND TABLE_NAME = '$1'"
}
# mv_warehouse <view>: the warehouse poc.<view> refreshes on
mv_warehouse() {
  val "SELECT WAREHOUSE FROM information_schema.materialized_views WHERE TABLE_SCHEMA = 'poc' AND TABLE_NAME = '$1'"
}
# tick_run <FE time>: waits up to 60 s for a run of task tick that was created after that time and has finished.
# Prints its state and error message.
tick_run() {
  local n out
  for n in $(seq 1 30); do
    out=$(val "SELECT concat(STATE, ' ', ifnull(ERROR_MESSAGE, '')) FROM information_schema.task_runs WHERE TASK_NAME = 'tick' AND CREATE_TIME > '$1' AND STATE IN ('SUCCESS', 'FAILED') ORDER BY CREATE_TIME LIMIT 1")
    [ -n "$out" ] && break
    sleep 2
  done
  echo "$out"
}

trap docker_cleanup EXIT

section "images"
# Pulled here, without the two-minute limit the other docker calls run under.
for img in "$IMAGE" cgr.dev/chainguard/minio:latest; do
  if ! docker image inspect "$img" >/dev/null 2>&1; then
    info "pulling $img"
    docker pull -q "$img" >/dev/null || abort "cannot pull $img"
  fi
done

section "setup on $IMAGE"
out=$(bash "$IT_DIR/docker/setup.sh" 2>&1)
expect "extension loads on the official image" "WarehouseManager -> bi.deep.starrocks.extension.warehouse.MultiWarehouseManager" "$out"
waitalive 2 && ok "both compute nodes are alive" || abort "compute nodes not alive" "$(alive)"
expect "the FE in the image is $FE_VERSION" "$FE_VERSION" "$(q -N -e 'SELECT current_version()')"
expect "research is AVAILABLE with one node" "AVAILABLE nodes=1" "$(state_of research)"
expect "the research node is in its warehouse" "172.30.86.22=true(research)" "$(alive)"
counts_are "gauges: research appears within a minute, 1 node, alive" research 1 1 70
counts_are "gauges: default_warehouse has 1 node, alive" default_warehouse 1 1
d cp -q "$IT_DIR/docker/streamload.sh" whext-fe:/tmp/streamload.sh
q -e "CREATE DATABASE poc; CREATE TABLE poc.t (id BIGINT, v STRING) DUPLICATE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 4;" >/dev/null

section "routing"
L=$(metric 22 load); S=$(metric 22 scan)
q -e "INSERT INTO poc.t SELECT generate_series, concat('row', generate_series) FROM TABLE(generate_series(1, 1000));" >/dev/null; sleep 1
expect "query on default_warehouse returns the data" "500500" "$(q -N -e 'SELECT sum(id) FROM poc.t')"; sleep 1
grew "default_warehouse work does not reach the research node (load)" "$L" "$(metric 22 load)" 0
grew "default_warehouse work does not reach the research node (scan)" "$S" "$(metric 22 scan)" 0

S=$(metric 22 scan)
expect "query after SET warehouse = research" "500500" "$(q -N -e "SET warehouse = 'research'; SELECT sum(id) FROM poc.t;")"; sleep 1
grew "that query scanned on the research node" "$S" "$(metric 22 scan)" 1000
S=$(metric 22 scan)
expect "query with the SET_VAR hint" "375250" "$(q -N -e "SELECT /*+ SET_VAR(warehouse='research') */ sum(id) FROM poc.t WHERE id > 500;")"; sleep 1
grew "the hinted query scanned on the research node" "$S" "$(metric 22 scan)" any

L=$(metric 22 load); P=$(metric 22 publish)
q -e "SET warehouse = 'research'; INSERT INTO poc.t SELECT generate_series, 'from research' FROM TABLE(generate_series(1001, 1500));" >/dev/null; sleep 1
grew "INSERT under research loaded on the research node" "$L" "$(metric 22 load)" 500
grew "its publish ran on the research node" "$P" "$(metric 22 publish)" 1
expect "rows written by research are visible from default" "1125750" "$(q -N -e 'SELECT sum(id) FROM poc.t')"

L=$(metric 22 load)
expect "Stream Load with header warehouse:research" '"Status": "Success"' "$(sl sl_research_1 2001 'warehouse:research')"; sleep 1
grew "that Stream Load ran on the research node" "$L" "$(metric 22 load)" 200
L=$(metric 22 load)
expect "Stream Load without the header" '"Status": "Success"' "$(sl sl_default_1 3001)"; sleep 1
grew "the plain Stream Load did not reach the research node" "$L" "$(metric 22 load)" 0
expect "Stream Load to an unknown warehouse fails" "nosuch not exist" "$(sl sl_bad_1 4001 'warehouse:nosuch')"

section "research node down"
d stop -t 5 whext-cn-research >/dev/null; waitalive 1
expect "research is UNAVAILABLE" "UNAVAILABLE nodes=1" "$(state_of research)"
counts_are "gauges: research has 1 node, none alive" research 0 1
counts_are "gauges: default_warehouse still has 1 node, alive" default_warehouse 1 1
expect "query on research fails, no fallback" "Warehouse research is not available" "$(q -e "SET warehouse = 'research'; SELECT sum(id) FROM poc.t;")"
expect "insert on research fails, no fallback" "Warehouse research is not available" "$(q -e "SET warehouse = 'research'; INSERT INTO poc.t VALUES (9001, 'x');")"
expect "default_warehouse is not affected" "2165950" "$(q -N -e 'SELECT sum(id) FROM poc.t')"
d start whext-cn-research >/dev/null; waitalive 2 && ok "research node is back" || bad "research node did not come back" "$(alive)"
counts_are "gauges: the research node counts as alive again" research 1 1
# StarMgr needs a few seconds to register a restarted node again; default_warehouse has the same window.
for n in $(seq 1 60); do out=$(q -N -e "SET warehouse = 'research'; SELECT sum(id) FROM poc.t;"); echo "$out" | grep -q 2165950 && break; sleep 0.5; done
expect "research works again within 30 s of the node coming back" "2165950" "$out"

section "default node down"
d stop -t 5 whext-cn-default >/dev/null; waitalive 1
counts_are "gauges: default_warehouse has 1 node, none alive" default_warehouse 0 1
counts_are "gauges: research still has 1 node, alive" research 1 1
expect "research still answers queries" "2165950" "$(q -N -e "SET warehouse = 'research'; SELECT sum(id) FROM poc.t;")"
q -e "SET warehouse = 'research'; INSERT INTO poc.t VALUES (9002, 'research while default down');" >/dev/null
expect "research still takes inserts" "2174952" "$(q -N -e "SET warehouse = 'research'; SELECT sum(id) FROM poc.t;")"
expect "research can create and fill a table" "3" "$(q -N -e "SET warehouse = 'research'; CREATE TABLE poc.t2 (id BIGINT) DUPLICATE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 2; INSERT INTO poc.t2 VALUES (1), (2); SELECT sum(id) FROM poc.t2;")"
expect "a default_warehouse session fails cleanly" "Warehouse default_warehouse is not available" "$(q -e 'SELECT sum(id) FROM poc.t')"
d start whext-cn-default >/dev/null; waitalive 2 && ok "default node is back" || bad "default node did not come back" "$(alive)"

section "checkpoint and FE restart with live nodes"
q -e "ALTER SYSTEM CREATE IMAGE" >/dev/null
for n in $(seq 1 40); do d exec whext-fe bash -c 'ls /data/deploy/starrocks/fe/meta/image/v2/ 2>/dev/null | grep -q "^image\.[0-9]"' && break; sleep 3; done
expect "the image holds the warehouse under the extension's label" "1" "$(d exec whext-fe bash -c 'cd /data/deploy/starrocks/fe/meta/image/v2 && grep -a -F -o "\"clazz\":\"bi.deep.warehouse\"" $(ls image.[0-9]* | sort -V | tail -1) | wc -l')"
d restart -t 10 whext-fe >/dev/null
fe_sql_up
waitalive 2 && ok "nodes are alive after the FE restart" || bad "nodes not alive after FE restart" "$(alive)"
expect "node assignment survived the restart" "172.30.86.22=true(research)" "$(alive)"
S=$(metric 22 scan)
expect "research answers after the restart" "2174952" "$(q -N -e "SET warehouse = 'research'; SELECT sum(id) FROM poc.t;")"; sleep 1
grew "and still scans on the research node" "$S" "$(metric 22 scan)" any

section "privileges and the gate"
q -e "CREATE USER loader; GRANT INSERT, SELECT ON TABLE poc.t TO USER loader;" >/dev/null
expect "a user without any warehouse grant can use default_warehouse" "default_warehouse" "$(as loader "SELECT @@warehouse, count(*) > 0 FROM poc.t;")"
expect "SET warehouse needs USAGE" "ERROR 5203" "$(as loader "SET warehouse = 'research';")"
expect "the SET_VAR hint on SELECT needs USAGE" "ERROR 5203" "$(as loader "SELECT /*+ SET_VAR(warehouse='research') */ sum(id) FROM poc.t;")"
L=$(metric 22 load)
out=$(sl sl_loader_1 5001 'warehouse:research' loader); sleep 1
expect "gate: Stream Load with the header is refused without USAGE" "Access denied" "$out"
grew "gate: the refused Stream Load loaded nothing on the research node" "$L" "$(metric 22 load)" 0
L=$(metric 22 load)
out=$(as loader "INSERT /*+ SET_VAR(warehouse='research') */ INTO poc.t VALUES (9100, 'hint insert');"); sleep 1
expect "gate: INSERT with the hint is refused without USAGE" "ERROR 5203" "$out"
grew "gate: the refused INSERT loaded nothing on the research node" "$L" "$(metric 22 load)" 0
q -e "ALTER USER loader SET PROPERTIES ('session.warehouse' = 'research');" >/dev/null
expect "gate: a default warehouse set on the user is refused without USAGE" "ERROR 5203" "$(as loader "SELECT sum(id) FROM poc.t;")"
q -e "ALTER USER loader SET PROPERTIES ('session.warehouse' = 'default_warehouse');" >/dev/null
expect "the user is back on default_warehouse" "default_warehouse" "$(as loader "SELECT @@warehouse, count(*) > 0 FROM poc.t;")"

q -e "GRANT USAGE ON WAREHOUSE research TO USER loader;" >/dev/null
expect "with USAGE: SET warehouse works" "research" "$(as loader "SET warehouse = 'research'; SELECT @@warehouse;")"
L=$(metric 22 load)
expect "with USAGE: Stream Load with the header works" '"Status": "Success"' "$(sl sl_loader_2 5201 'warehouse:research' loader)"; sleep 1
grew "with USAGE: that Stream Load ran on the research node" "$L" "$(metric 22 load)" 200
L=$(metric 22 load)
as loader "INSERT /*+ SET_VAR(warehouse='research') */ INTO poc.t VALUES (9101, 'hint insert');" >/dev/null; sleep 1
grew "with USAGE: INSERT with the hint ran on the research node" "$L" "$(metric 22 load)" 1
q -e "REVOKE USAGE ON WAREHOUSE research FROM USER loader;" >/dev/null
expect "after REVOKE the INSERT with the hint is refused again" "ERROR 5203" "$(as loader "INSERT /*+ SET_VAR(warehouse='research') */ INTO poc.t VALUES (9102, 'x');")"
expect "root is never refused" "research" "$(q -N -e "SET warehouse = 'research'; SELECT @@warehouse, count(*) > 0 FROM poc.t;")"

# A REVOKE must also reach a connection that is already open: a session keeps the compute resource it acquired
# for its first statement. docker/open-session.sql is one session of loader, with the REVOKE and the GRANT run
# as root between its statements.
q -e "GRANT USAGE ON WAREHOUSE research TO USER loader;" >/dev/null
d cp -q "$IT_DIR/docker/open-session.sql" whext-fe:/tmp/open-session.sql
L=$(metric 22 load)
out=$(d exec -i whext-fe bash -c 'mysql -h127.0.0.1 -P9030 -uloader --force --table < /tmp/open-session.sql' 2>&1); sleep 1
expect "open session: the first query runs on research" "| warm " "$out"
expect "open session: after REVOKE the query, the prepared statement and the INSERT are refused" "3" "$(echo "$out" | grep -c 'ERROR 5203')"
refute "open session: no query ran between REVOKE and GRANT" "after revoke" "$out"
refute "open session: the refusal is the access-denied error, not a missing node" "not available" "$out"
grew "open session: the refused INSERT loaded nothing on the research node" "$L" "$(metric 22 load)" 0
expect "open session: the refused INSERT wrote no row" "0" "$(q -N -e 'SELECT count(*) FROM poc.t WHERE id = 9105')"
expect "open session: the same session works again after GRANT" "| after grant " "$out"
expect "open session: the prepared statement ran before the REVOKE and after the GRANT" "2" "$(echo "$out" | grep -c '^| prepared ')"

# A REVOKE that arrives while a statement runs must not change the result of that statement. With a profile on,
# the FE asks for the session's compute resource once more after an INSERT has committed.
# docker/profiled-session.sql is one session of loader with profiles on; docker/revoke-later.sh revokes while
# each of its two slow statements runs.
q -e "GRANT USAGE ON WAREHOUSE research TO USER loader;" >/dev/null
d cp -q "$IT_DIR/docker/profiled-session.sql" whext-fe:/tmp/profiled-session.sql
d cp -q "$IT_DIR/docker/revoke-later.sh" whext-fe:/tmp/revoke-later.sh
L=$(metric 22 load)
out=$(d exec -i whext-fe bash -c 'mysql -h127.0.0.1 -P9030 -uloader --force --table < /tmp/profiled-session.sql' 2>&1); sleep 1
expect "revoke while running: only the two statements after a REVOKE are refused" "2" "$(echo "$out" | grep -c 'ERROR 5203')"
expect "revoke while running: the INSERT committed its row" "1" "$(q -N -e 'SELECT count(*) FROM poc.t WHERE id = 9106')"
grew "revoke while running: the INSERT loaded on the research node" "$L" "$(metric 22 load)" 1
expect "revoke while running: the SELECT returned its rows" "| slow select " "$out"
refute "revoke while running: the statement after the INSERT did not run" "| after the insert " "$out"
refute "revoke while running: the statement after the SELECT did not run" "| after the select " "$out"
expect "revoke while running: the profiles of both slow statements were built" "2" "$(q -N -e 'SHOW PROFILELIST' | grep -c 'SELECT 9106\|slow select')"
q -e "REVOKE USAGE ON WAREHOUSE research FROM USER loader;" >/dev/null

section "task runs: view refreshes as on a stock FE, task runs checked"
# A task run carries the identity of the user who created the materialized view or the task. A stock FE checks
# USAGE where a statement names a warehouse, but not for the refresh of a view: a REVOKE from the view's
# creator does not stop its refreshes. The gate leaves refreshes alone too. Runs of a task stay checked
# against the task's creator: a task runs on the warehouse its submitter's session had, and the stock FE checks
# that neither at SUBMIT TASK nor when the task runs. User creator holds USAGE on research while it creates a
# view or a task, and loses it before the runs that count.
q -e "CREATE USER creator; GRANT SELECT ON TABLE poc.t TO USER creator; GRANT CREATE MATERIALIZED VIEW ON DATABASE poc TO USER creator; GRANT USAGE ON WAREHOUSE research TO USER creator;" >/dev/null
q -e "CREATE TABLE poc.ticks (ran_at DATETIME, note STRING) DUPLICATE KEY(ran_at) DISTRIBUTED BY HASH(ran_at) BUCKETS 1; GRANT INSERT ON TABLE poc.ticks TO USER creator;" >/dev/null
out=$(as creator "CREATE MATERIALIZED VIEW poc.mv_auto REFRESH ASYNC PROPERTIES ('warehouse' = 'research') AS SELECT count(id) AS n, sum(id) AS s FROM poc.t; CREATE MATERIALIZED VIEW poc.mv_manual REFRESH MANUAL PROPERTIES ('warehouse' = 'research') AS SELECT count(id) AS n, sum(id) AS s FROM poc.t;")
refute "with USAGE, creator creates two materialized views that refresh on research" "ERROR" "$out"
refreshed mv_auto && refreshed mv_manual && ok "the refresh that CREATE starts filled both views" \
  || bad "the first refresh did not fill both views" "mv_auto: $(last_refresh mv_auto); mv_manual: $(last_refresh mv_manual)"
q -e "REVOKE USAGE ON WAREHOUSE research FROM USER creator;" >/dev/null
# mv_auto refreshes by itself when its base table changes. The INSERT runs on default_warehouse.
L=$(metric 22 load)
q -e "INSERT INTO poc.t VALUES (9400, 'base table change after the REVOKE');" >/dev/null
refreshed mv_auto && ok "after REVOKE, a change of the base table still refreshes mv_auto" \
  || bad "after REVOKE, mv_auto was not refreshed" "$(last_refresh mv_auto)"
grew "that refresh ran on the research node" "$L" "$(metric 22 load)" any
L=$(metric 22 load)
out=$(q -e "REFRESH MATERIALIZED VIEW poc.mv_manual WITH SYNC MODE;")
refute "after REVOKE, REFRESH MATERIALIZED VIEW ... WITH SYNC MODE of mv_manual succeeds" "ERROR" "$out"
refreshed mv_manual && ok "mv_manual is up to date" || bad "mv_manual is out of date" "$(last_refresh mv_manual)"
grew "that refresh ran on the research node" "$L" "$(metric 22 load)" any
# No task has run in the suite yet, so an access-denied line of a task-run thread could only come from a refresh.
expect "no refresh logged an access-denied error" "0" "$(d exec whext-fe bash -c 'grep "Access denied" /data/deploy/starrocks/fe/log/fe.log | grep -c "^[0-9-]* [0-9:.Z]* [A-Z]* (starrocks-taskrun-pool-"')"
# ALTER MATERIALIZED VIEW ... SET ('warehouse' = ...) names a warehouse, as CREATE does. The stock FE checks USAGE
# for CREATE only. The extension checks it for ALTER too, for the user who runs the ALTER. creator now holds ALTER
# on mv_manual and no USAGE on research. default_warehouse needs no USAGE.
q -e "GRANT ALTER ON MATERIALIZED VIEW poc.mv_manual TO USER creator;" >/dev/null
refute "creator, without USAGE on research, moves mv_manual to default_warehouse" "ERROR" \
  "$(as creator "ALTER MATERIALIZED VIEW poc.mv_manual SET ('warehouse' = 'default_warehouse');")"
expect "moving it back to research is refused for USAGE on research" "the USAGE privilege(s) on WAREHOUSE research" \
  "$(as creator "ALTER MATERIALIZED VIEW poc.mv_manual SET ('warehouse' = 'research');")"
expect "the refused ALTER left mv_manual on default_warehouse" "default_warehouse" "$(mv_warehouse mv_manual)"
q -e "GRANT USAGE ON WAREHOUSE research TO USER creator;" >/dev/null
refute "with USAGE, the same ALTER succeeds" "ERROR" \
  "$(as creator "ALTER MATERIALIZED VIEW poc.mv_manual SET ('warehouse' = 'research');")"
expect "mv_manual is on research again" "research" "$(mv_warehouse mv_manual)"
# DROP WAREHOUSE research at the end of the suite is refused while a view refreshes on it.
q -e "DROP MATERIALIZED VIEW poc.mv_auto; DROP MATERIALIZED VIEW poc.mv_manual;" >/dev/null

# A task runs on the warehouse of the session that submitted it. SUBMIT TASK refuses a warehouse property.
q -e "GRANT USAGE ON WAREHOUSE research TO USER creator;" >/dev/null
T=$(val "SELECT now()")
out=$(as creator "SET warehouse = 'research'; SUBMIT TASK poc.tick SCHEDULE EVERY (INTERVAL 10 SECOND) AS INSERT INTO poc.ticks SELECT now(), 'tick';")
refute "with USAGE, creator submits a task that runs on research every 10 seconds" "ERROR" "$out"
expect "a run before the REVOKE succeeds" "SUCCESS" "$(tick_run "$T")"
q -e "REVOKE USAGE ON WAREHOUSE research FROM USER creator;" >/dev/null
T=$(val "SELECT now()")
out=$(tick_run "$T")
expect "after REVOKE, the next run is refused" "FAILED" "$out"
expect "it is refused for USAGE on research" "the USAGE privilege(s) on WAREHOUSE research" "$out"
q -e "DROP TASK poc.tick;" >/dev/null
# Only refreshes are left alone. A statement of creator's own session is still checked.
expect "creator's own INSERT with the hint is still refused" "ERROR 5203" "$(as creator "INSERT /*+ SET_VAR(warehouse='research') */ INTO poc.ticks VALUES (now(), 'session');")"

section "the switch that turns the check off, and what the check costs"
d cp -q "$IT_DIR/docker/timeq.sh" whext-fe:/tmp/timeq.sh
d exec whext-fe bash /tmp/timeq.sh >/dev/null
ON1=$(d exec whext-fe bash /tmp/timeq.sh); ON2=$(d exec whext-fe bash /tmp/timeq.sh)
d exec whext-fe bash -c 'echo "warehouse_extension_check_usage = false" >> /data/deploy/starrocks/fe/conf/fe.conf'
fe_restart
expect "switch off: the FE reports the setting at start" "warehouse_extension_check_usage=false" "$(d exec whext-fe bash -c 'grep "warehouse_extension loaded" /data/deploy/starrocks/fe/log/fe.log | tail -1')"
L=$(metric 22 load)
as loader "INSERT /*+ SET_VAR(warehouse='research') */ INTO poc.t VALUES (9103, 'switch off');" >/dev/null; sleep 1
grew "switch off: INSERT with the hint goes through, as on a stock FE" "$L" "$(metric 22 load)" 1
d exec whext-fe bash /tmp/timeq.sh >/dev/null
OFF1=$(d exec whext-fe bash /tmp/timeq.sh); OFF2=$(d exec whext-fe bash /tmp/timeq.sh)
d exec whext-fe sed -i '/warehouse_extension_check_usage/d' /data/deploy/starrocks/fe/conf/fe.conf
fe_restart
expect "switch back on: INSERT with the hint is refused again" "ERROR 5203" "$(as loader "INSERT /*+ SET_VAR(warehouse='research') */ INTO poc.t VALUES (9104, 'x');")"
info "microseconds per query on research (300 queries as root, 2 runs each): check on $ON1 / $ON2, check off $OFF1 / $OFF2"
# Only log header lines count, and only those from threads that do not serve a user request. Task runs are left
# out: a task runs with the identity of its creator, and the task-runs section has one refused on purpose.
expect "background work raised no access-denied error" "0" "$(d exec whext-fe bash -c 'grep "Access denied" /data/deploy/starrocks/fe/log/fe.log | grep "^[0-9-]* [0-9:.Z]* [A-Z]* (" | grep -vc "(starrocks-mysql-nio-pool-\|(starrocks-http-\|(nioEventLoopGroup\|(starrocks-taskrun-pool-" ')"

section "alter, drop, re-create"
expect "ALTER replica_number on a live warehouse" "replica_number=2" "$(q -e "ALTER WAREHOUSE research SET ('replica_number' = '2'); SHOW WAREHOUSES;")"
expect "queries still work after the ALTER" "research" "$(q -N -e "SET warehouse = 'research'; SELECT @@warehouse, count(*) > 0 FROM poc.t;")"
expect "DROP is refused while the node is there" "1 node(s) are registered in it (172.30.86.22:9050)" "$(q -e 'DROP WAREHOUSE research')"
counts_are "gauges: research is published again after the FE restarts" research 1 1 70
q -e "ALTER SYSTEM DROP COMPUTE NODE '172.30.86.22:9050' FROM WAREHOUSE research; DROP WAREHOUSE research;" >/dev/null
[ -z "$(state_of research)" ] && ok "SHOW WAREHOUSES no longer lists it" || bad "research still listed" "$(state_of research)"
expect "SET warehouse to the dropped name fails" "research not exist" "$(q -e "SET warehouse = 'research'")"
counts_are "gauges: both read 0 after the drop" research 0 0
# A second warehouse gets the old name. Its only node is an address where nothing runs.
q -e "CREATE WAREHOUSE research; ALTER SYSTEM ADD COMPUTE NODE '172.30.86.23:9050' INTO WAREHOUSE research;" >/dev/null
q -e "CREATE WAREHOUSE research2; ALTER SYSTEM ADD COMPUTE NODE '172.30.86.22:9050' INTO WAREHOUSE research2;" >/dev/null
waitalive 2 && ok "the same node joined the re-created warehouse" || bad "node did not join research2" "$(alive)"
# Once research2 is published, the check that adds gauges has also seen the new research.
counts_are "gauges: research2 appears within a minute, 1 node, alive" research2 1 1 70
counts_are "gauges: the new research uses the series of the old one, with no second line" research 0 1
S=$(metric 22 scan)
q -e "SET warehouse = 'research2'; SELECT sum(id) FROM poc.t;" >/dev/null; sleep 1
grew "queries on the re-created warehouse scan on that node" "$S" "$(metric 22 scan)" any
expect "no journal entry was skipped by the FE" "0" "$(d exec whext-fe bash -c 'grep -c "SKIP JOURNAL" /data/deploy/starrocks/fe/log/fe.log')"

section "build and unit tests inside the image, against its own jars"
if [ -z "$PROJECT_DIR" ] || [ ! -d "$PROJECT_DIR/src" ]; then
  skip "build inside the image: no source tree given (--project)"
elif ! collect_testlibs "$SUITE_DIR/testlibs"; then
  skip "build inside the image: JUnit or JMockit jars not found in ~/.m2 or the Gradle cache"
else
  d rm -f whext-build >/dev/null 2>&1
  # The tests get the environment that pom.xml gives them in the Maven build.
  d run -d --name whext-build --memory 3g -e STARROCKS_HOME=/work/test-home -e WAREHOUSE_EXT_TEST_ENABLED=true \
    --entrypoint sleep "$IMAGE" infinity >/dev/null
  d exec whext-build mkdir -p /work/test-home/conf
  d cp -q "$PROJECT_DIR/src" whext-build:/work/src
  d cp -q "$SUITE_DIR/testlibs" whext-build:/work/testlibs
  d cp -q "$IT_DIR/docker/RunTests.java" whext-build:/work/RunTests.java
  d cp -q "$IT_DIR/docker/inbuild.sh" whext-build:/work/inbuild.sh
  out=$(timeout 500 docker exec whext-build bash /work/inbuild.sh 2>&1); rc=$?
  echo "$out" | grep -E '^(RESULT|FAIL|fe-core|javac|main classes|test classes)' | sed 's/^/      /'
  [ $rc -eq 0 ] && ok "sources compile and all unit tests pass against the image's jars" || bad "build inside the image failed (rc=$rc)" "$(echo "$out" | tail -8)"
  T=$(echo "$out" | sed -n -E 's/^RESULT .*tests=([0-9]+).*/\1/p' | awk '{s+=$1} END {print s+0}')
  info "unit tests run inside the image: $T"
fi

finish
