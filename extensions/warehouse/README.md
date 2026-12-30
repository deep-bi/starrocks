# Warehouse Extension for StarRocks

An FE extension that makes `CREATE WAREHOUSE` work on shared-data StarRocks 4.1+. It changes no FE code. Open-source
StarRocks 4.1 ships one warehouse, `default_warehouse`. The SQL grammar, session variable, load properties and
privileges for warehouses are all there, but the default `WarehouseManager` rejects every warehouse DDL.

This extension replaces that manager. Each warehouse you create owns a StarMgr worker group. Compute nodes added with
`ALTER SYSTEM ADD COMPUTE NODE ... INTO WAREHOUSE` join that group, and a session that runs `SET warehouse = '<name>'`
schedules its queries only on those nodes.

**Status: experimental.** Not ready for production. Its settings and behaviour can change in any release.

## Usage

### Enable

A distribution built from this repository has the jar on every FE.

1. Set `enable_warehouse_extension = true` in `fe.conf` on every FE.
2. Restart the FEs. `fe.log` shows `warehouse_extension loaded`.

The extension loads on every FE, even without the setting. The setting only allows `CREATE WAREHOUSE`.

The jar also runs on an official StarRocks FE of the same version. Copy `starrocks-warehouse-ext.jar` into `fe/lib` on
every FE (`/opt/starrocks/fe/lib` in the official images), then follow the 2 steps above.

### Settings

The extension reads the following five settings from `fe.conf` at startup. They do not appear in
`ADMIN SHOW FRONTEND CONFIG`.

| Key                                       | Default | Meaning                                                                                                                                                |
|-------------------------------------------|---------|--------------------------------------------------------------------------------------------------------------------------------------------------------|
| `enable_warehouse_extension`              | `false` | Allows `CREATE WAREHOUSE`. `false` does not switch existing warehouses off: they keep working and can still be altered and dropped.                    |
| `warehouse_extension_skip_version_check`  | `false` | Starts the FE even if the jar was built for another FE version.                                                                                        |
| `warehouse_extension_check_usage`         | `true`  | Checks `USAGE` on a user warehouse for the queries, loads and `ALTER MATERIALIZED VIEW` of a user session. See Access control.                         |
| `warehouse_extension_compaction_fallback` | `true`  | Runs compaction on `default_warehouse` while the warehouse named by `lake_compaction_warehouse` has no live nodes. See Background work and compaction. |
| `warehouse_extension_background_fallback` | `true`  | The same for background work and `lake_background_warehouse`.                                                                                          |

A value other than `true` or `false` stops the FE at start.

### Background work and compaction

The warehouse manager reads two existing FE settings each time it selects a warehouse. Both default to
`default_warehouse` and can be changed at runtime.

| FE setting                  | Work it routes                                                                                                  |
|-----------------------------|-----------------------------------------------------------------------------------------------------------------|
| `lake_compaction_warehouse` | Lake compaction scheduled by the FE                                                                             |
| `lake_background_warehouse` | Background work such as statistic collection, recycle-bin cleanup, dynamic partitions and tablet split or merge |

An empty setting or an unknown warehouse name selects `default_warehouse`. While the named warehouse has no live compute
nodes, the work also runs on `default_warehouse`. It returns as soon as the named warehouse has a live node. Automatic
statistics collection is an exception, see Limits.

To make the work wait for the named warehouse instead, switch its fallback off in `fe.conf`:

- `warehouse_extension_compaction_fallback = false`: no compaction starts until the named warehouse has a live node.
  Compaction scores grow meanwhile. With `lake_enable_ingest_slowdown = true`, the default, loads into partitions with
  high scores can be delayed, time out or be rejected. `lake_ingest_slowdown_threshold`, `lake_ingest_slowdown_ratio`
  and `lake_compaction_score_upper_bound` determine whether and when.
- `warehouse_extension_background_fallback = false`: background work fails, and the FE retries it on its own schedule.
  Meanwhile:
  - A load whose own warehouse lost its nodes before it was published can stay invisible.
  - Pipes stall, including pipes with a `warehouse` property. They continue once the named warehouse has a live node.
  - Queries on every warehouse can get worse plans, because the FE cannot load column statistics into its cache.
  - A dictionary refresh, tablet split or tablet merge requested by a statement can fail for good. Run the statement
    again.

For each setting, the extension logs a warning when the work falls back or waits, and repeats it at most once every ten
minutes while the problem persists. Changing to another invalid name produces a new warning immediately.

### Create and use a warehouse

```sql
CREATE WAREHOUSE research COMMENT 'ad hoc research';
ALTER SYSTEM ADD COMPUTE NODE "cn-research-0:9050" INTO WAREHOUSE research;
SET warehouse = 'research';
SHOW NODES FROM WAREHOUSE research;
```

Compute nodes need no change. Only the FE loads the jar.

### Warehouse properties

Set with `CREATE WAREHOUSE ... PROPERTIES (...)` and `ALTER WAREHOUSE ... SET (...)`. An unknown property is an error.

| Property         | Default | Meaning                                                             |
|------------------|---------|---------------------------------------------------------------------|
| `replica_number` | `1`     | Number of compute nodes of the warehouse each tablet is assigned to |

With `replica_number` above `1`, queries on a tablet are spread over that many nodes, and the tablet uses cache space on
each of them. Do not set it higher than the number of nodes in the warehouse.

### Access control

A user needs `USAGE` on a warehouse to run on it: `GRANT USAGE ON WAREHOUSE research TO USER analyst`. Every user may
run on `default_warehouse` without a grant, as in a StarRocks cluster without the extension.

`USAGE` is checked for every query, including `CACHE SELECT`, and every `INSERT` on a warehouse other than
`default_warehouse`, and for every Stream Load that does not use Merge Commit (see Limits). The check applies
whichever way the warehouse was chosen.

- `SET warehouse = '<name>'`
- the `SET_VAR` hint, on a query or on `INSERT`
- the `warehouse` header of a Stream Load
- the default warehouse set on the user (`session.warehouse`)

`ALTER MATERIALIZED VIEW <name> SET ('warehouse' = '<warehouse>')` needs `USAGE` on the warehouse it names, as
`CREATE MATERIALIZED VIEW` does.

Without the privilege, a statement fails with the access-denied error 5203. A Stream Load fails with `Access denied` in
its response.

`REVOKE` takes effect at the next statement, also on a connection that is already open. An authorized statement
keeps its result and can retry on the same warehouse after a revoke. The session stays on the warehouse it selected,
so subsequent statements fail until the privilege is back or the session moves to a warehouse it may use.
`SET warehouse = 'default_warehouse'` needs `USAGE` on `default_warehouse` like any other `SET warehouse`. A user
without that grant reconnects instead: a new connection starts on `default_warehouse`, unless another default is set
on the user.

With `warehouse_extension_check_usage = false`, only `SET warehouse` and the hint on a query are checked.

### Split loads and queries

In this setup, loads run on `etl` and queries on `reporting`. Compaction and background work stay on
`default_warehouse`, which needs nodes of its own. Replace the hosts and users with yours. The users must already exist.

```sql
CREATE WAREHOUSE etl COMMENT 'loads';
CREATE WAREHOUSE reporting COMMENT 'queries';

-- Without INTO WAREHOUSE, a node joins default_warehouse.
ALTER SYSTEM ADD COMPUTE NODE "cn-default-0:9050";
ALTER SYSTEM ADD COMPUTE NODE "cn-etl-0:9050" INTO WAREHOUSE etl;
ALTER SYSTEM ADD COMPUTE NODE "cn-reporting-0:9050" INTO WAREHOUSE reporting;

GRANT USAGE ON WAREHOUSE etl TO USER loader;
GRANT USAGE ON WAREHOUSE reporting TO USER analyst;

ALTER USER loader SET PROPERTIES ('session.warehouse' = 'etl');
ALTER USER analyst SET PROPERTIES ('session.warehouse' = 'reporting');
```

Check the nodes with `SHOW COMPUTE NODES`, not with `SHOW WAREHOUSES`, see [Limits](#limits).

Grant `USAGE` before you set the default. Without it, the user can still connect, but queries, `INSERT` statements and
Stream Loads are denied, see [Access control](#access-control).

The default applies to new connections. Connect as each user and check it with `SELECT @@warehouse`. A misspelled or
dropped warehouse gives no error: the user then runs on `default_warehouse`.

Not all work follows the user's default:

| Work                                         | Warehouse it runs on                                                                                                         |
|----------------------------------------------|------------------------------------------------------------------------------------------------------------------------------|
| Queries, `INSERT`, Stream Load               | The user's default, unless the statement or session selects another one                                                      |
| Stream Load sent directly to a compute node  | The warehouse of that node                                                                                                   |
| Stream Load with Merge Commit                | The warehouse of the first load. Later loads in the same Merge Commit job join it, or fail if their user has another default |
| Routine Load, Broker Load, materialized view | The warehouse of the session that created it, or its `warehouse` property                                                    |
| `SUBMIT TASK`                                | The warehouse of the session that created it. It has no `warehouse` property                                                 |
| Pipe                                         | `default_warehouse`, or its `warehouse` property                                                                             |

Changing the user's default later does not move existing jobs and materialized views.

**A materialized view created in a `reporting` session also refreshes there** and competes with the queries. Move it to
`etl`, as a user with `USAGE` on `etl`:

```sql
ALTER MATERIALIZED VIEW <name> SET ('warehouse' = 'etl');
```

**`default_warehouse` needs live nodes even when no user runs there.** It compacts the data of every load, so size it
for the total ingest. It also runs statistics, pipe file lists and vacuum. Without a live node, compaction stops and
pipes stall, including pipes with a `warehouse` property.

The two settings in [Background work and compaction](#background-work-and-compaction) move this work to another
warehouse. Full vacuum (see [Limits](#limits)) and pipes without a `warehouse` property stay on `default_warehouse`.

**A pipe on `etl` stops if `etl` loses its nodes while there are files to load.** It changes to `ERROR` after more than
`pipe_max_consecutive_failed_task_executions` (default 5) failed loads in a row. Once a node is alive, run
`ALTER PIPE <name> RETRY ALL`. `RESUME` alone does not load the failed files. With `lake_background_warehouse = etl` and
`warehouse_extension_background_fallback = false`, the pipe waits instead and continues by itself.

**The split is not enforced.** Any user can run on `default_warehouse` without a grant, and a user without a default
warehouse starts there.

### Drop a warehouse

`DROP WAREHOUSE` refuses to drop a warehouse with registered nodes, a resource group that names it, a materialized
view assigned to it, or a nonterminal Routine Load job that uses it. A paused Routine Load job still blocks the drop.

In case of compute nodes, remove each one first with:

```sql
ALTER SYSTEM DROP COMPUTE NODE '<host>:<heartbeat port>' FROM WAREHOUSE <name>;
```

A resource group can be limited to warehouses with its `warehouses` property. In such a case, take the warehouse out of
the property, or drop the resource group:

```sql
ALTER RESOURCE GROUP rg_reports WITH ('warehouses' = 'etl');
```

An empty value lifts the limit, and the group then applies on every warehouse.

To move a materialized view, use `ALTER MATERIALIZED VIEW <name> SET ('warehouse' = '<other_warehouse>')`.
A Routine Load job stops blocking the drop when it reaches `STOPPED` or `CANCELLED`.

### Remove the extension

To remove the jar, drop every warehouse first, wait for a checkpoint (`ALTER SYSTEM CREATE IMAGE` forces one), then
remove the jar from all FEs.

## Operations

### Monitoring

Every FE publishes two gauges for each warehouse, `default_warehouse` included, with the label `warehouse_name`:

- `starrocks_fe_warehouse_nodes`: the nodes registered in the warehouse.
- `starrocks_fe_warehouse_alive_nodes`: those of them that are alive.

To alert on a warehouse that has nodes but none alive:

```
starrocks_fe_warehouse_nodes > 0 and starrocks_fe_warehouse_alive_nodes == 0
```

A new node is not alive until its first heartbeat, so let the condition hold for a minute before the alert fires.

A new warehouse appears within a minute. After `DROP WAREHOUSE`, both of its series stay and read 0 until that FE
restarts. A new warehouse with the same name continues them.

The extension also watches for lost warehouse metadata. Once an FE has loaded its metadata, and then every minute, it
looks for nodes whose warehouse it does not know. It reports on that FE in 2 places:

- A gauge on the FE's metrics endpoint, `starrocks_fe_warehouse_extension_orphaned_nodes`: the number of nodes whose
  warehouse this FE does not know. It is 0 on a healthy FE. Alert on a value above 0. Each FE reports its own value, so
  watch every FE, not only the leader.
- An ERROR line in `fe.log` that names the nodes, repeated every 10 minutes while the condition lasts. When it ends,
  the log says `Every node belongs to a known warehouse again`.

A lost warehouse that had no nodes is not detected.

### Recover lost warehouse metadata

Once no FE knows a warehouse, refer to the ERROR messages from the logs. The logs list the lost warehouse nodes
(`SHOW COMPUTE NODES` will likely fail with error 5901 on an FE that does not know a node's warehouse).

To recover:

1. Check that every FE has the extension jar in `fe/lib`.
2. Run `SHOW WAREHOUSES` on every FE. An FE that still lists a lost warehouse id holds its definition only in memory,
   so do not restart it.
3. Step 4 must run on a leader that lists the warehouse, because followers forward `ALTER WAREHOUSE` to the leader.
   If only a follower lists it, get that follower elected leader without losing quorum. If only an observer lists it,
   or the follower cannot be elected safely, keep that FE running and get help.
4. On that leader, write each lost warehouse to the edit log again (see Stored metadata):

   ```sql
   ALTER WAREHOUSE WAREHOUSE_NAME SET ('replica_number' = 'REPLICA_NUMBER');
   ```

   Take `WAREHOUSE_NAME` and `REPLICA_NUMBER` from the leader's `SHOW WAREHOUSES` row for that id; the `Property`
   column shows `replica_number=N`.
5. When every FE lists the warehouses again, run `ALTER SYSTEM CREATE IMAGE`.

If no FE lists the warehouse, its definition is gone, or the warehouse was dropped while the node was being added.
Drop each node the ERROR line lists with `ALTER SYSTEM DROP COMPUTE NODE 'HOST:HEARTBEAT_PORT'`; the form with
`FROM WAREHOUSE` fails here. Then create the warehouse again if you still need it, and add the nodes back.

### Limits

- Shared-data mode only.
- Once warehouses exist, every FE  must have the jar. If the extension jar would be missing, FE skips the
  warehouse entries in the image and the journal, and shows only `default_warehouse`. If the jar is put again before the
  next checkpoint, FE will restore them. However, if an FE without the jar writes a checkpoint, the warehouse
  information in the new image will be lost. See Recover lost warehouse metadata.
- `USAGE` on a warehouse is not enforced for a Stream Load with Merge Commit (the `enable_merge_commit` header). Such
  a load needs only `INSERT` on the table.
- Full vacuum (`lake_enable_fullvacuum`, off by default) selects `default_warehouse` directly. Keep compute nodes there
  for full vacuum and for fallback.
- Automatic statistics collection reads `lake_background_warehouse` directly and never falls back. It fails while the
  warehouse named there does not exist or has no live nodes, or while the setting is empty at runtime. To use the
  default, set it to `default_warehouse`.
- `SUSPEND WAREHOUSE`, `RESUME WAREHOUSE` and CN groups are not implemented.
- `RunningSql` and `QueuedSql` in `SHOW WAREHOUSES` always read 0.
- For `default_warehouse`, `SHOW WAREHOUSES` always shows 0 nodes and `SHOW NODES FROM WAREHOUSE` lists none.
- The Kubernetes operator's `StarRocksWarehouse` resource needs the FE to report a `multi-warehouse` feature. The FE
  does not, so register compute nodes by SQL.

## How it works

### How it loads

1. At start the FE scans `fe/lib` for files whose name ends in `ext.jar`.
2. It calls `onLoad` on every class annotated `@SRModule`. Here that is `WarehouseExtension`.
3. `onLoad` reads its settings from `fe.conf`, checks the FE version, registers the Gson subtype for persisted
   warehouses, and registers `MultiWarehouseManager` as the FE's `WarehouseManager`.
4. If any of that fails, the extension stops the FE. Without this, the FE would only log a warning and start with its
   default manager, which ignores persisted warehouses.

On a shared-nothing FE the extension does nothing. It also refuses to load when another warehouse manager is already
active, for example one from a different extension.

### Stored metadata

The FE image and edit log store each `UserDefinedWarehouse` with the permanent Gson label `bi.deep.warehouse`.
The label stays the same if the Java class is renamed. The `formatVersion` field identifies the stored layout.
A jar that encounters a newer format version stops the FE.

On a leader that still knows a warehouse, repeating `ALTER WAREHOUSE` with its stored `replica_number` first writes
the definition to the edit log so followers can recover it. The leader then reads the worker group's replica count
from StarMgr and corrects it if needed. If either operation fails, the statement returns an error confirming that the
definition was written and reporting the StarMgr failure. The leader's periodic check retries reconciliation.

With no warehouses left, the extension writes nothing to the image, so the image is the same as in case of FEs without
the extension.

## Development

### Build

The extension is a Maven module of the FE build. Its version is the FE version, and the jar loads only into that FE
version.

```bash
./build.sh --fe
```

This builds `extensions/warehouse/target/starrocks-warehouse-ext.jar` and copies it into `output/fe/lib`.

Or in Docker, from the repository root (use the tag of the StarRocks release):

```bash
docker run --rm -v "$PWD:$PWD" -v "$HOME/.m2:/root/.m2" -w "$PWD" starrocks/dev-env-ubuntu:4.1.9 \
    bash -c "git config --global --add safe.directory '*' && ./build.sh --fe"
```

### Tests

`build.sh` skips tests. To run the extension's unit tests in the FE build:

```bash
cd fe
mvn verify -pl ../extensions/warehouse -am -DskipTests -Dwarehouse.ext.skipTests=false
```

Or, using docker, in the root directory:

```bash
docker run --rm -v "$PWD:$PWD" -v "$HOME/.m2:/root/.m2" -w "$PWD/fe" starrocks/dev-env-ubuntu:4.1.9 \
    bash -c "git config --global --add safe.directory '*' && mvn verify -pl ../extensions/warehouse -am \
    -DskipTests -Dwarehouse.ext.skipTests=false"
```

`-DskipTests` skips the tests of the FE modules that are built first. The second property turns the extension's tests
back on. The run fails if the tests leave any line or branch of the extension uncovered. The coverage report is in
`extensions/warehouse/target/site/jacoco`.

The FE takes most of that time. With a built FE in `output/fe`, this runs the same tests and checks on the extension
alone, in about a minute:

```bash
extensions/warehouse/quick-verify.sh
```

It compiles against the jars in `output/fe/lib`, so build the FE again after a change to it. Maven runs offline here.
Add `--online` if it misses a plugin.

`run-fe-ut.sh` runs these tests together with the FE's own. It always passes a test filter, and a filtered run cannot
reach full coverage, so the coverage check is off there. In CI, only the job `warehouse-extension` runs them.

The sources are checked with the FE's `checkstyle.xml`, except its file header rule.

### Integration tests

The scripts in `integration-tests` run the extension in real FEs: 3 suites on the local host and one on the official
image with compute nodes. They are not part of the Maven build. In CI, the job `warehouse-extension` of the workflow
`deepbi-fe-ut.yml` runs them all, after the unit tests of this module. To run them by hand, after `./build.sh --fe`, on
the host and not inside the build image:

```bash
extensions/warehouse/integration-tests/run.sh
```

See `integration-tests/README.md` for the suites, the requirements and what a run touches.

### Moving to a new FE version

3 lines outside this directory hook the module in: the `<module>` entry in `fe/pom.xml`, and the `FE_MODULES` entry
and one `cp` line in `build.sh`. On a new version branch, carry over these lines and this directory, and set the parent
version in `pom.xml` to the new FE version. In `integration-tests/run.sh`, set `DEFAULT_IMAGE` to the official image of
the release that the branch is based on. Do this for a patch release as well: the version in `pom.xml` stays the same
then, and the suite cannot tell that the image is old.

The extension calls FE classes that are not a public API. After an upstream change to them, the FE build will stop at
this module or its tests will fail.
