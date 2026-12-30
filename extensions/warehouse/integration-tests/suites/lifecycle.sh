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

# Suite "lifecycle": a warehouse from CREATE to DROP in real FEs, one FE first, then three. No compute node
# processes.
#   - loading, CREATE / ALTER / DROP WAREHOUSE, node assignment
#   - restart from the journal, checkpoint, restart from the image
#   - a typo in the extension's settings
#   - followers, live replay, leader change, full cluster restart
#   - clean removal: drop everything, checkpoint, remove the jar, start the FEs without it
IT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
. "$IT_DIR/lib/host.sh"

section "namespaces"
start_namespaces || abort "namespaces did not start" "$(cat "$H/ns.log")"

section "1 FE: load, statements"
mkhome 1
cp "$EXTJAR" "$H/fe1/lib/"
setconf 1 enable_warehouse_extension true
start_clean 1
fe_up 1 || abort "fe1 did not start" "$(tail -20 "$H/fe1/log/fe.out" 2>/dev/null)"
expect "extension loads in a real FE" "WarehouseManager -> bi.deep.starrocks.extension.warehouse.MultiWarehouseManager" \
  "$(grep 'warehouse_extension loaded' $H/fe1/log/fe.log | tail -1)"

out=$(sql 1 "CREATE WAREHOUSE research COMMENT 'ad hoc research'")
expect "CREATE WAREHOUSE (real StarMgr worker group)" "OK" "$out"
expect "CREATE with replica_number" "OK" "$(sql 1 "CREATE WAREHOUSE etl PROPERTIES ('replica_number' = '2')")"
out=$(sql 1 "SHOW WAREHOUSES")
same "SHOW WAREHOUSES lists the new warehouses" "default_warehouse() research(replica_number=1) etl(replica_number=2) " "$(names 1)"
expect "SHOW WAREHOUSES shows the property" "replica_number=2" "$out"
expect "SHOW WAREHOUSES shows the comment" "ad hoc research" "$out"

sql 1 "ALTER SYSTEM ADD COMPUTE NODE '10.86.0.51:9050' INTO WAREHOUSE research" "ALTER SYSTEM ADD COMPUTE NODE '10.86.0.52:9050' INTO WAREHOUSE etl" "ALTER SYSTEM ADD COMPUTE NODE '10.86.0.50:9050'" >/dev/null
out=$(sql 1 "SHOW NODES FROM WAREHOUSE research")
expect "SHOW NODES FROM WAREHOUSE lists the node" "10.86.0.51" "$out"
refute "SHOW NODES FROM WAREHOUSE lists only that warehouse" "10.86.0.52" "$out"
expect "ALTER replica_number (real StarMgr update)" "OK" "$(sql 1 "ALTER WAREHOUSE etl SET ('replica_number' = '3')")"
expect "ALTER is visible" "replica_number=3" "$(sql 1 "SHOW WAREHOUSES")"
STATE1=$(names 1)

section "1 FE: restart from the journal, checkpoint, restart from the image"
restart 1
same "state after restart (journal replay, no image)" "$STATE1" "$(names 1)"
expect "node assignment after restart" "research" "$(sql 1 "SHOW COMPUTE NODES" | grep '10.86.0.51')"
checkpoint 1 1 && ok "checkpoint finished" || bad "checkpoint did not finish"
same "image holds both warehouses under the extension's label" "2" "$(labels_in_image 1)"
sql 1 "ALTER WAREHOUSE etl SET ('replica_number' = '1')" "CREATE WAREHOUSE tmp_wh" "DROP WAREHOUSE tmp_wh" "CREATE WAREHOUSE bi_wh COMMENT 'dashboards'" >/dev/null
STATE2=$(names 1)
restart 1
same "state after restart (image + later journal)" "$STATE2" "$(names 1)"
same "restart read the image" "1" "$(count_since_start 1 'start load image' | sed 's/^[1-9][0-9]*$/1/')"
same "no journal entry was skipped" "0" "$(count_since_start 1 'SKIP JOURNAL')"

section "1 FE: a typo in the settings"
fe_stop 1; sleep 2; setconf 1 enable_warehouse_extension ture; start_clean 1
TYPO="Invalid value for enable_warehouse_extension in fe.conf: 'ture'"
for n in $(seq 1 60); do grep -qF "$TYPO" "$H/fe1/log/fe.out" && fe_exited 1 && break; sleep 1; done
fe_exited 1 && ok "typo in the setting stops the FE" || bad "typo in the setting: FE kept running"
expect "typo: the reason is in fe.out" "$TYPO" "$(tail -20 $H/fe1/log/fe.out)"
setconf 1 enable_warehouse_extension true
start_clean 1; fe_wait 1

section "3 FEs: followers, checkpoint, leader change"
for i in 2 3; do mkhome $i; cp "$EXTJAR" "$H/fe$i/lib/"; setconf $i enable_warehouse_extension true; done
sql 1 "ALTER SYSTEM ADD FOLLOWER '10.86.0.2:9010'" "ALTER SYSTEM ADD FOLLOWER '10.86.0.3:9010'" >/dev/null
start_clean 2 --helper 10.86.0.1:9010; start_clean 3 --helper 10.86.0.1:9010
fe_wait 2; fe_wait 3
same_soon 60 "follower fe2 has the leader's warehouses (image download + replay)" "$STATE2" names 2
same_soon 60 "follower fe3 has the leader's warehouses" "$STATE2" names 3
expect "DDL sent to a follower is executed" "OK" "$(sql 2 "CREATE WAREHOUSE from_follower COMMENT 'sent to fe2'")"
sql 1 "ALTER WAREHOUSE research SET ('replica_number' = '2')" >/dev/null
STATE3=$(names 1)
same_soon 60 "live replay on fe2" "$STATE3" names 2
same_soon 60 "live replay on fe3" "$STATE3" names 3
expect "the follower's view includes its own statement" "from_follower" "$STATE3"
checkpoint 1 1 && ok "checkpoint in the 3-FE cluster" || bad "3-FE checkpoint did not finish"
N=$(echo "$STATE3" | tr ' ' '\n' | grep -c '(')
N=$((N-1))
for i in 1 2 3; do same_soon 150 "fe$i image holds all $N user warehouses" "$N" labels_in_image $i; done
same_soon 60 "the three FEs hold the same image" "yes" same_image

L=$(wait_leader 1) || abort "no leader"
info "leader is fe$L, killing it"
kill -9 "$(fe_pid $L)"; sleep 2
O=$([ "$L" = 1 ] && echo 2 || echo 1)
NL=$(wait_leader $O $L) && ok "a new leader was elected (fe$NL)" || abort "no new leader"
same_soon 60 "the new leader has every warehouse" "$STATE3" names $NL
expect "CREATE on the new leader" "OK" "$(sql $NL "CREATE WAREHOUSE after_failover")"
expect "DROP on the new leader" "OK" "$(sql $NL "DROP WAREHOUSE bi_wh")"
STATE4=$(names $NL)
start_clean $L; fe_wait $L
same_soon 60 "the old leader rejoins and catches up" "$STATE4" names $L
for i in 1 2 3; do fe_stop $i; done; sleep 3
start_all 1 2 3
for i in 1 2 3; do same_soon 60 "fe$i after a full cluster restart" "$STATE4" names $i; done
for i in 1 2 3; do same "fe$i skipped no journal entry" "0" "$(count_since_start $i 'SKIP JOURNAL')"; done

section "clean removal: drop everything, checkpoint, remove the jar"
L=$(wait_leader 1) || abort "no leader after the restart"
sql $L "ALTER SYSTEM DROP COMPUTE NODE '10.86.0.51:9050' FROM WAREHOUSE research" "ALTER SYSTEM DROP COMPUTE NODE '10.86.0.52:9050' FROM WAREHOUSE etl" >/dev/null
for w in $(sql $L "SHOW WAREHOUSES" | awk -F'\t' '$1 ~ /^[1-9][0-9]*$/ {print $2}'); do sql $L "DROP WAREHOUSE $w" >/dev/null; done
same "all user warehouses dropped" "default_warehouse() " "$(names $L)"
checkpoint $L $L && ok "checkpoint after the drops" || bad "checkpoint after the drops did not finish"
for i in 1 2 3; do same_soon 150 "fe$i image has no extension data left" "0" labels_in_image $i; done
for i in 1 2 3; do fe_stop $i; done; sleep 3
for i in 1 2 3; do rm -f "$H/fe$i/lib/$EXTJAR_NAME"; setconf $i enable_warehouse_extension --remove; done
start_all 1 2 3
L=$(wait_leader 1) || abort "no leader without the jar"
same "the FEs start from that image without the jar" "default_warehouse() " "$(names $L)"
expect "the FE's own manager is back" "Multi-Warehouse is not implemented" "$(sql $L "CREATE WAREHOUSE x")"
for i in 1 2 3; do
  same "fe$i (no jar) skipped no journal entry" "0" "$(count_since_start $i 'SKIP JOURNAL')"
  same "fe$i (no jar) skipped nothing in the image" "0" "$(count_since_start $i 'will skip the rest')"
  same "fe$i (no jar) met no unknown subtype" "0" "$(count_since_start $i 'unknown subtype')"
done

finish
