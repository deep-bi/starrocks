---
displayed_sidebar: docs
description: "Deletes snapshots from a repository."
---

# DROP SNAPSHOT

Deletes snapshots from a repository, including their data files in the remote storage system.

:::tip
To run this statement, you need the system-level REPOSITORY privilege. The repository must not be read-only.
:::

## Syntax

```SQL
DROP SNAPSHOT ON <repository_name>
WHERE { SNAPSHOT = '<snapshot_name>'
      | SNAPSHOT IN ('<snapshot_name>' [, ...])
      | TIMESTAMP { <= | >= } '<backup_timestamp>' }
[FORCE]
```

## Parameters

| **Parameter**      | **Description** |
| ------------------ | --------------- |
| repository_name    | Name of the repository that holds the snapshots. |
| snapshot_name      | Name of a snapshot to delete. |
| backup_timestamp   | Backup timestamp in the format `yyyy-MM-dd-HH-mm-ss`, as [SHOW SNAPSHOT](./SHOW_SNAPSHOT.md) shows it. |
| FORCE              | Deletes the snapshots even if other snapshots depend on them. See [Snapshots that other snapshots depend on](#snapshots-that-other-snapshots-depend-on). |

A snapshot is always deleted whole, with every backup timestamp stored under its name:

- With `SNAPSHOT = ... AND TIMESTAMP ...`, the timestamp is ignored and the whole snapshot is deleted.
- With a `TIMESTAMP` filter, a snapshot is deleted if any of its backup timestamps matches. If no snapshot matches, the statement returns an error.
- With `SNAPSHOT IN (...)` or a `TIMESTAMP` filter, every snapshot is deleted even if some of the deletions fail, and the statement then reports how many failed.
- `SNAPSHOT` and `TIMESTAMP` can each appear only once in the `WHERE` clause. To delete a range of timestamps, list the snapshots with `SNAPSHOT IN`.
- A snapshot's `__info` files (the record that the snapshot is complete) are deleted before its data. If the deletion stops midway, [SHOW SNAPSHOT](./SHOW_SNAPSHOT.md) reports an error for the snapshot instead of listing it as restorable; run the statement again to finish it.

## Snapshots that other snapshots depend on

An incremental snapshot reads some of its files from older snapshots. Deleting one of those would leave the incremental snapshot unrestorable, so without `FORCE` the statement is rejected if:

- a snapshot that is not being deleted holds pointers to files in a snapshot that is. The error names both. Delete them together in one statement, for example with `SNAPSHOT IN`, or keep the older snapshot.
- the metadata of a snapshot that is not being deleted cannot be read, so StarRocks cannot tell whether it depends on the snapshots to delete. The error names it with the reason. A snapshot without metadata yet, left by a cancelled backup or written by a backup that is still running, does not block the statement; running jobs are checked as described below.

Even with `FORCE`, the statement is rejected if a job still running in the repository needs a snapshot to delete:

- a backup: the snapshot it is writing, its base snapshot, or an older snapshot that holds files it reuses. The backup would otherwise finish with a snapshot that cannot be restored. Wait for it to end, or cancel it with [CANCEL BACKUP](./CANCEL_BACKUP.md).
- a restore: the snapshot it restores, or, for an incremental snapshot, an older snapshot that holds its files. Wait for it to end, or cancel it with [CANCEL RESTORE](./CANCEL_RESTORE.md).

A snapshot name cannot contain `/`.

The check reads the metadata of every snapshot in the repository. To see the dependents of a snapshot in advance, use the detailed form of [SHOW SNAPSHOT](./SHOW_SNAPSHOT.md).

## Examples

Example 1: Deletes the snapshot `sr_hub_backup` from the repository `test_repo`.

```SQL
DROP SNAPSHOT ON test_repo WHERE SNAPSHOT = 'sr_hub_backup';
```

Example 2: Deletes a full snapshot together with the incremental snapshots based on it.

```SQL
DROP SNAPSHOT ON test_repo WHERE SNAPSHOT IN ('sr_hub_backup', 'sr_hub_inc1', 'sr_hub_inc2');
```

Example 3: Deletes every snapshot with a backup timestamp on or before 2026-01-01 00:00:00.

```SQL
DROP SNAPSHOT ON test_repo WHERE TIMESTAMP <= '2026-01-01-00-00-00';
```
