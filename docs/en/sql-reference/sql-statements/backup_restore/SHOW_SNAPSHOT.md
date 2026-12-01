---
displayed_sidebar: docs
description: "Views data snapshots in a specified repository."
---

# SHOW SNAPSHOT

Views data snapshots in a specified repository. For more information, see [data backup and restoration](../../../administration/management/Backup_and_restore.md).

## Syntax

```SQL
SHOW SNAPSHOT ON <repo_name>
[WHERE SNAPSHOT = <snapshot_name> [AND TIMESTAMP = <backup_timestamp>]]
```

## Parameters

| **Parameter**    | **Description**                                      |
| ---------------- | ---------------------------------------------------- |
| repo_name        | Name of the repository that the snapshot belongs to. |
| snapshot_nam     | Name of the snapshot.                                |
| backup_timestamp | Backup timestamp of the snapshot.                    |

## Return

| **Return** | **Description**                                              |
| ---------- | ------------------------------------------------------------ |
| Snapshot   | Name of the snapshot.                                        |
| Timestamp  | Backup timestamp of the snapshot.                            |
| Status     | Displays `OK` if the snapshot is okay. Displays error message if the snapshot is not okay. |
| Database   | Name of the database that the snapshot belongs to.           |
| Details    | JSON-formatted directory and structure of the snapshot. It also contains `type` (`full` or `incremental`), `base_snapshot` (incremental snapshots only), `dependents`, the sorted names of the snapshots that hold pointers to files in this snapshot, and `dependents_unknown`, the snapshots whose metadata could not be read, each with the reason. |

`Database` and `Details` are returned only when you specify both `SNAPSHOT` and `TIMESTAMP`. To build `dependents`, StarRocks reads the metadata of every snapshot in the repository. A snapshot in `dependents_unknown` may depend on this one: for example a backup that is still running, or whose metadata file is damaged. A backup that was cancelled also appears there, because it never wrote its metadata.

## Example

Example 1: Views snapshots in repository `example_repo`.

```SQL
SHOW SNAPSHOT ON example_repo;
```

Example 2: Views the snapshot named `backup1` in repository `example_repo`.

```SQL
SHOW SNAPSHOT ON example_repo
WHERE SNAPSHOT = "backup1";
```

Example 3: Views the snapshot named `backup1` with backup timestamp `2018-05-05-15-34-26` in repository `example_repo`.

```SQL
SHOW SNAPSHOT ON example_repo 
WHERE SNAPSHOT = "backup1" AND TIMESTAMP = "2018-05-05-15-34-26";
```
