# Integration tests

These scripts run the Warehouse Extension for StarRocks in real FEs and check what the FEs do. One command starts the clusters, runs the checks and stops everything again.

They are not part of the Maven build. They need a built FE distribution and Linux namespaces, and one suite needs Docker. The job `warehouse-extension` of the workflow `deepbi-fe-ut.yml` builds the FE and runs all of them.

## Run it

Build the FE first, as described under Build in the module's README. Then, from this directory:

```bash
./run.sh
```

That runs the three host suites. It takes the FE distribution from `output/fe` of this source tree, and the newest extension jar from the module's `target` directory or `output/fe/lib`. Other choices:

```bash
./run.sh replica-drift  # one suite
./run.sh docker         # the suite on the official image
./run.sh all            # all four suites
./run.sh --fe-dist /path/to/starrocks/fe --jar /path/to/starrocks-warehouse-ext.jar
```

`./run.sh --help` lists every option.

Each check prints one `PASS` or `FAIL` line. The run ends with a summary per suite. The exit status is 0 when every check passed, 1 when one failed, and 2 when the run could not start.

## Suites

| Suite | Cluster | Checks | Time |
|---|---|---|---|
| `lifecycle` | 3 FEs on this host | 57 | 6 minutes |
| `lost-metadata` | 3 FEs on this host | 36 | 6 minutes |
| `replica-drift` | 3 FEs on this host | 19 | 3 minutes |
| `docker` | Official image: 1 FE, 2 compute nodes, S3 ninja | 104 | 6 minutes |

The times are from one machine, with both Docker images already pulled.

These suites cover only what needs a real FE: the edit log, the image, StarMgr, a leader change, sessions and compute nodes. The unit tests of the module cover the rest, such as the error messages, the settings and what stops `DROP WAREHOUSE`.

`lifecycle` follows warehouses from `CREATE` to `DROP`. It covers the statements, restart from the journal and from the image, a typo in the settings, followers, a leader change, and removing the jar cleanly.

`lost-metadata` makes an FE without the jar write the checkpoint. It then checks the alarm and the repair. It also checks that every FE, followers included, publishes the node gauges.

`replica-drift` leaves StarMgr with a replica number the FE never stored, as an FE that dies in the middle of `ALTER WAREHOUSE` does. It then checks that the leader corrects StarMgr, also after a leader change, and that followers change nothing. `lib/StarMgr.java` makes that state by talking to StarMgr directly.

`docker` is the only suite with running compute nodes. It checks where queries, `INSERT` and Stream Load run, what happens when a node goes down, and the `USAGE` gate. It reads the node gauges when a node stops, after a drop, and after the name is used again. The gate checks include a `REVOKE` that arrives on an open connection, and one that arrives while a statement runs. They also check task runs after their creator loses `USAGE`: materialized views go on refreshing, as without the extension, and the runs of a scheduled task are refused. Moving a view to another warehouse with `ALTER MATERIALIZED VIEW` needs `USAGE` on it, as `CREATE` does.

## Requirements

Host suites:

- Linux with unprivileged user namespaces (`unshare -rn` must work). No root and no `sudo`. Ubuntu 24.04 turns them off with the sysctl `kernel.apparmor_restrict_unprivileged_userns`.
- `unshare`, `nsenter`, `setsid`, `ip`, `curl`, `md5sum`, `ps`, `python3`.
- A JDK 17 in `JAVA_HOME`. On Debian and Ubuntu the script finds it by itself.
- An FE distribution of the version the jar was built for. The scripts only read it. A copy of the extension jar inside it is ignored: the suites decide which FE gets the jar.

Docker suite:

- Docker. The memory limits of the containers add up to about 7 GB.
- Two images, pulled if they are missing: `starrocks/allin1-ubuntu` and `scireum/s3-ninja`. `run.sh` pins both by digest.
- The extension jar. It does not need the FE distribution.

## What a run touches

- Host suites: every FE runs in its own network namespace on a private bridge, `10.86.0.0/24`. Nothing listens on the host, and nothing is reachable from the network. Files go to the work directory only.
- Docker suite: containers and a network named `whext-*`, on `172.30.86.0/24`. They are removed at the end. Containers left over under these names from an earlier run are removed at the start.
- The Docker suite creates throwaway S3 keys for each run. They stay in a file with mode 600 in the work directory, are never printed, and are deleted at the end.
- Processes are stopped by the pids the suite recorded, never by name. This also happens after a failure or Ctrl-C.

## Results and logs

The work directory is printed at the start. It is a new directory under `/tmp` unless `--work` names one. Nothing is written into the source tree.

- `<suite>/suite.log` holds the output of the suite.
- When a host suite fails, its FE homes stay in `<suite>/fe1` to `fe3`, with `log/fe.log` and `log/fe.out`.
- When the Docker suite fails, the FE's `fe.log` is copied to `<suite>/fe.log` before the containers are removed.
- `--keep` keeps these files for suites that passed too.

## Limits

- The host suites start no compute nodes. Nodes are registered by address only, so nothing in them runs a query or a load.
- The suites wait for a state for a limited time, a minute in most places. A very slow machine can still fail a check that would pass later.
- When all FEs of a cluster start at the same time, one can win the leader election and lose it again a moment later. The FE exits in that case. `lifecycle` starts such an FE once more, as a process supervisor would, and prints an `INFO` line.
- The Docker suite uses fixed names and addresses, so run only one at a time.
- The cleanup after Ctrl-C has not been tried.
