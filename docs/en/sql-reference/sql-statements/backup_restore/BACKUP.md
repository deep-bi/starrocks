---
displayed_sidebar: docs
description: "Backs up databases, tables, materialized views, logical views, and UDFs in StarRocks to a remote storage repository."
---

# BACKUP

StarRocks supports backing up and restoring the following objects:

- Internal databases, tables (of all types and partitioning strategies), and partitions
- Metadata of external catalogs (supported from v3.4.0 onwards)
- Synchronous materialized views and asynchronous materialized views
- Logical views (supported from v3.4.0 onwards)
- User-defined functions (supported from v3.4.0 onwards)

:::tip
For an overview of backup and restore please see the [backup and restore guide](../../../administration/management/Backup_and_restore.md).
:::

BACKUP is an asynchronous operation. You can check the status of a BACKUP job status using [SHOW BACKUP](./SHOW_BACKUP.md), or cancel a BACKUP job using [CANCEL BACKUP](./CANCEL_BACKUP.md). You can view the snapshot information using [SHOW SNAPSHOT](./SHOW_SNAPSHOT.md).

> **CAUTION**
>
> - Shared-data StarRocks clusters do not support data BACKUP and RESTORE.
> - In each database, only one running BACKUP or RESTORE job is allowed each time. Otherwise, StarRocks returns an error.
> - StarRocks does not support specifying data compression algorithm for data backup.

## Privilege requirement

In versions earlier than v3.0, users with the `admin_priv` privilege can perform this operation. In v3.0 and later versions, to back up a specific object, users must have the REPOSITORY privilege at the System level and the EXPORT privilege for the corresponding table or all tables under the corresponding database. For example:

- Grant the role permission to export data from the specified table.

    ```SQL
    GRANT REPOSITORY ON SYSTEM TO ROLE backup_tbl;
    GRANT EXPORT ON TABLE <table_name> TO ROLE backup_tbl;
    ```

- Grant the role permission to export data from all tables under the specified data.

    ```SQL
    GRANT REPOSITORY ON SYSTEM TO ROLE backup_db;
    GRANT EXPORT ON ALL TABLES IN DATABASE <database_name> TO ROLE backup_db;
    ```

- Grant the role permission to export data from all tables in all databases.

    ```SQL
    GRANT REPOSITORY ON SYSTEM TO ROLE backup;
    GRANT EXPORT ON ALL TABLES IN ALL DATABASES TO ROLE backup;
    ```

## Syntax compatible with earlier versions

```SQL
BACKUP SNAPSHOT <db_name>.<snapshot_name>
TO <repository_name>
[ ON ( <table_name> [ PARTITION ( <partition_name> [, ...] ) ]
       [, ...] ) ]
[ PROPERTIES ("key"="value" [, ...] ) ]
```

### Parameters

| **Parameter**   | **Description**                                              |
| --------------- | ------------------------------------------------------------ |
| db_name         | Name of the database that stores the data to be backed up.   |
| snapshot_name   | Specify a name for the data snapshot. Globally unique.       |
| repository_name | Repository name. You can create a repository using [CREATE REPOSITORY](./CREATE_REPOSITORY.md). |
| ON              | Name of the tables to be backed up. The whole database is backed up if this parameter is not specified. |
| PARTITION       | Name of the partitions to be backed up. The whole table is backed up if this parameter is not specified. |
| PROPERTIES      | Properties of the data snapshot. Valid keys:<ul><li>`type`: Backup type. Valid values: `FULL` and `INCREMENTAL` (not case-sensitive). Default: `FULL`. See [Incremental backup](#incremental-backup).</li><li>`base_snapshot`: Name of the snapshot that an incremental backup is compared against. Required when `type` is `INCREMENTAL`, and not allowed otherwise.</li><li>`timeout`: Task timeout. Unit: second. Default: `86400`.</li></ul> |

## Syntax supported from v3.4.0 onwards

```SQL
-- Back up external catalog metadata.
BACKUP { ALL EXTERNAL CATALOGS | EXTERNAL CATALOG[S] (<catalog_name> [, ...]) }
[ DATABASE <db_name> ] SNAPSHOT [<db_name>.]<snapshot_name>
TO <repository_name>
[ PROPERTIES ("key"="value" [, ...] ) ]

-- Back up databases, tables, partitions, materialized views, logical views, or UDFs.

BACKUP [ DATABASE <db_name> ] SNAPSHOT [<db_name>.]<snapshot_name>
TO <repository_name>
[ ON ( backup_object [, ...] )] 
[ PROPERTIES ("key"="value" [, ...] ) ]

backup_object ::= [
    { ALL TABLE[S]             | TABLE[S] <table_name>[, TABLE[S] <table_name> ...] } |
    { ALL MATERIALIZED VIEW[S] | MATERIALIZED VIEW[S] <mv_name>[, MATERIALIZED VIEW[S] <mv_name> ...] } |
    { ALL VIEW[S]              | VIEW[S] <view_name>[, VIEW[S] <view_name> ...] } |
    { ALL FUNCTION[S]          | FUNCTION[S] <udf_name>[, FUNCTION[S] <udf_name> ...] } |
     <table_name> PARTITION (<partition_name>[, ...]) ]
```

### Parameters

| **Parameter**   | **Description**                                              |
| --------------- | ------------------------------------------------------------ |
| ALL EXTERNAL CATALOGS | Backs up the metadata of all external catalogs.        |
| catalog_name    | Name of the external catalog(s) that need to be backed up.   |
| DATABASE db_name | Name of the database to which the object(s) or snapshot belongs. You can only specify either `DATABASE <db_name>` or `<db_name>.`. |
| db_name.        | Name of the database to which the object(s) or snapshot belongs. You can only specify either `DATABASE <db_name>` or `<db_name>.`. |
| snapshot_name   | Name of the data snapshot. Globally unique.                  |
| repository_name | Repository name. You can create a repository using [CREATE REPOSITORY](./CREATE_REPOSITORY.md). |
| ON              | The object to be backed up. The whole database is backed up if this parameter is not specified. |
| table_name      | Name of the table(s) to be backed up.                        |
| mv_name         | Name of the materialized view(s) to be backed up.            |
| view_name       | Name of the logical view(s) to be backed up.                 |
| udf_name        | Name of the UDF(s) to be backed up.                          |
| PARTITION       | Name of the partitions to be backed up. The whole table is backed up if this parameter is not specified. |
| PROPERTIES      | Properties of the data snapshot. Valid keys:<ul><li>`type`: Backup type. Valid values: `FULL` and `INCREMENTAL` (not case-sensitive). Default: `FULL`. See [Incremental backup](#incremental-backup).</li><li>`base_snapshot`: Name of the snapshot that an incremental backup is compared against. Required when `type` is `INCREMENTAL`, and not allowed otherwise.</li><li>`timeout`: Task timeout. Unit: second. Default: `86400`.</li></ul> |

## Incremental backup

An incremental backup uploads only the data files that its base snapshot does not already have, and records where the other files are. The resulting snapshot still describes the complete state of its tables, so you restore it with a plain RESTORE and there is no chain of snapshots to apply.

The base snapshot is named in the `base_snapshot` property, and it can be a full or an incremental snapshot. The statement is rejected if the base snapshot:

- does not exist in the repository that the backup is sent to.
- is not complete, for example because its backup is still running or was interrupted.
- was taken from a database with a different name.
- has a snapshot format version that the FE does not support.

External catalog backups hold only metadata and cannot be incremental.

What is uploaded depends on how each physical partition compares with the base snapshot:

- If the partition has the same ID, visible version, and visible version time, and the schema of its table has not changed, it is unchanged. Nothing is uploaded for it.
- Otherwise, the partition is changed. Its tablets are snapshotted, and only the files that the base snapshot does not have for the same tablet are uploaded.
- Operations that replace a partition, such as TRUNCATE and INSERT OVERWRITE, create new tablets, so all their files are uploaded. The same applies to a new partition, a new table, and a table that was dropped and created again.

The backup is accepted but uploads every file if the base snapshot was taken from a database with a different ID, or by an FE that does not support incremental backup. In the second case, later incremental backups based on the new snapshot reuse files as usual.

A file is reused only if the base snapshot has a file with the same name and content for the same tablet, so some changes upload more than the new data:

- Compaction rewrites data files. After a compaction, in particular a base compaction, the files it wrote are uploaded again, even if the rows are the same.
- Each replica of a tablet has its own files. If the backup snapshots a different replica of a tablet than the base snapshot did, for example because a BE was down or decommissioned, all files of that tablet are uploaded again.

Before an incremental backup writes its snapshot information, it checks that every file it reuses is still in the repository, listing each snapshot that holds files once. If a file is missing, for example because it was deleted by hand or by a storage lifecycle rule, the job is cancelled with an error that names the file and the snapshot that should hold it. Take a full backup to start a new chain. If the repository cannot be reached during the check, the job retries it until the repository answers or the job times out. For a repository accessed through a broker, the check lists every directory of each snapshot separately, so it takes longer for snapshots with many tablets; the same applies to the check when a RESTORE statement is submitted.

:::warning
An incremental snapshot needs the snapshots that hold its files, which may be older than its base snapshot.

- Do not delete a snapshot from the remote storage while other snapshots depend on it. The detailed output of [SHOW SNAPSHOT](./SHOW_SNAPSHOT.md) lists the dependent snapshots of a snapshot. If a snapshot that holds files disappears during an incremental backup, the job is cancelled. Delete snapshots with [DROP SNAPSHOT](./DROP_SNAPSHOT.md), which refuses to delete a snapshot that others depend on.
- Do not apply object expiration or other lifecycle rules of the object storage to the repository's path. They delete files that later incremental snapshots still use, and those snapshots can then no longer be restored.
- Before you roll the FE back to a version without incremental backup, wait for running incremental backups to finish, or cancel them with [CANCEL BACKUP](./CANCEL_BACKUP.md). An earlier FE that takes over a running incremental backup finishes it as a full backup with only the changed partitions, and that snapshot cannot be restored.
:::

## Examples

### Examples with syntax compatible with earlier versions

Example 1: Backs up the database `example_db` to the repository `example_repo`.

```SQL
BACKUP SNAPSHOT example_db.snapshot_label1
TO example_repo
PROPERTIES ("type" = "full");
```

Example 2: Backs up the table `example_tbl` in `example_db` to `example_repo`.

```SQL
BACKUP SNAPSHOT example_db.snapshot_label2
TO example_repo
ON (example_tbl);
```

Example 2: Backs up the partitions `p1` and `p2` of `example_tbl` and the table `example_tbl2` in `example_db` to `example_repo`.

```SQL
BACKUP SNAPSHOT example_db.snapshot_label3
TO example_repo
ON(
    example_tbl PARTITION (p1, p2),
    example_tbl2
);
```

### Examples with syntax supported from v3.4.0 onwards

Example 1: Backs up a database.

```SQL
BACKUP DATABASE sr_hub SNAPSHOT sr_hub_backup TO test_repo;
```

Example 2: Backs up the table(s) in the database.

```SQL
-- Backs up one table.
BACKUP DATABASE sr_hub SNAPSHOT sr_member_backup
TO test_repo
ON (TABLE sr_member);

-- Backs up multiple tables.
BACKUP DATABASE sr_hub SNAPSHOT sr_core_backup
TO test_repo
ON (TABLE sr_member, TABLE sr_pmc);

-- Backs up all tables.
BACKUP DATABASE sr_hub SNAPSHOT sr_all_backup
TO test_repo
ON (ALL TABLES);
```

Example 3: Backs up the partition(s) in a table.

```SQL
-- Backs up one partition.
BACKUP DATABASE sr_hub SNAPSHOT sr_par_backup
TO test_repo
ON (TABLE sr_member PARTITION (p1));

-- Backs up multiple partitions.
BACKUP DATABASE sr_hub SNAPSHOT sr_par_backup
TO test_repo
ON (TABLE sr_member PARTITION (p1,p2,p3));
```

Example 4: Backs up the materialized view(s) in the database.

```SQL
-- Backs up one materialized view.
BACKUP DATABASE sr_hub SNAPSHOT sr_mv1_backup
TO test_repo
ON (MATERIALIZED VIEW sr_mv1);

-- Backs up multiple materialized views.
BACKUP DATABASE sr_hub SNAPSHOT sr_mv2_backup
TO test_repo
ON (MATERIALIZED VIEW sr_mv1, MATERIALIZED VIEW sr_mv2);

-- Backs up all materialized views.
BACKUP DATABASE sr_hub SNAPSHOT sr_mv3_backup
TO test_repo
ON (ALL MATERIALIZED VIEWS);
```

Example 5: Backs up the logical view(s) in the database.

```SQL
-- Backs up one logical view.
BACKUP DATABASE sr_hub SNAPSHOT sr_view1_backup
TO test_repo
ON (VIEW sr_view1);

-- Backs up multiple logical views.
BACKUP DATABASE sr_hub SNAPSHOT sr_view2_backup
TO test_repo
ON (VIEW sr_view1, VIEW sr_view2);

-- Backs up all logical views.
BACKUP DATABASE sr_hub SNAPSHOT sr_view3_backup
TO test_repo
ON (ALL VIEWS);
```

Example 6: Backs up the UDF(s) in the database.

```SQL
-- Backs up one UDF.
BACKUP DATABASE sr_hub SNAPSHOT sr_udf1_backup
TO test_repo
ON (FUNCTION sr_udf1);

-- Backs up multiple UDFs.
BACKUP DATABASE sr_hub SNAPSHOT sr_udf2_backup
TO test_repo
ON (FUNCTION sr_udf1, FUNCTION sr_udf2);

-- Backs up all UDFs.
BACKUP DATABASE sr_hub SNAPSHOT sr_udf3_backup
TO test_repo
ON (ALL FUNCTIONS);
```

Example 7: Backs up a database incrementally, based on the snapshot `sr_hub_backup`.

```SQL
BACKUP DATABASE sr_hub SNAPSHOT sr_hub_inc1
TO test_repo
PROPERTIES ("type" = "incremental", "base_snapshot" = "sr_hub_backup");
```

## Usage notes

- Performing backup and restore operations on global, database, table, and partition levels requires different privileges.
- In each database, only one running BACKUP or RESTORE job is allowed each time. Otherwise, StarRocks returns an error.
- Each tablet is snapshotted and uploaded by the BE of one of its replicas. If that BE goes down and does not come back, the job waits until its timeout (`timeout` property, default one day) and is then cancelled. Set a timeout that fits the size of the backup, or cancel the job with [CANCEL BACKUP](./CANCEL_BACKUP.md) and submit it again once the BE is back or has been dropped from the cluster.
- Because BACKUP and RESTORE jobs occupy many resources of your StarRocks cluster, you can back up and restore your data while your StarRocks cluster is not heavily loaded.
- StarRocks does not support specifying data compression algorithms for data backup.
- Because data is backed up as snapshots, the data loaded upon snapshot generation is not included in the snapshot. Therefore, if you load data into the old cluster after the snapshot is generated and before the RESTORE job is completed, you also need to load the data into the cluster that data is restored into. It is recommended that you load data into both clusters in parallel for a period of time after the data migration is complete, and then migrate your application to the new cluster after verifying the correctness of the data and services.
- Before the RESTORE job is completed, you cannot operate the table to be restored.
- Primary Key tables cannot be restored to a StarRocks cluster earlier than v2.5.
- You do not need to create the table to be restored in the new cluster before restoring it. The RESTORE job automatically creates it.
- If there is an existing table that has a duplicated name with the table to be restored, StarRocks first checks whether or not the schema of the existing table matches that of the table to be restored. If the schemas match, StarRocks overwrites the existing table with the data in the snapshot. If the schema does not match, the RESTORE job fails. You can either rename the table to be restored using the keyword `AS`, or delete the existing table before restoring data.
- If the RESTORE job overwrites an existing database, table, or partition, the overwritten data cannot be restored after the job enters the COMMIT phase. If the RESTORE job fails or is canceled at this point, the data may be corrupted and inaccessible. In this case, you can only perform the RESTORE operation again and wait for the job to complete. Therefore, we recommend that you do not restore data by overwriting unless you are sure that the current data is no longer used. The overwrite operation first checks metadata consistency between the snapshot and the existing database, table, or partition. If an inconsistency is detected, the RESTORE operation cannot be performed.
- Currently, StarRocks does not support backing up and restoring the configuration data related to user accounts, privileges, and resource groups.
- Currently, StarRocks does not support backing up and restoring the Colocate Join relationship among tables.
