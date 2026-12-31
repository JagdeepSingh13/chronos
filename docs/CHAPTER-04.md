# Chapter 4 · Save the next step

Chapter 3 could tell us that the quote succeeded and the receipt was next. The answer lived in a Java object. Stop the JVM and that object disappears.

We added PostgreSQL and implemented [WorkflowStore](../chronos-engine/src/main/java/dev/chronos/engine/store/WorkflowStore.java) with [JdbcWorkflowStore](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcWorkflowStore.java). The engine can now load the same run in a new process. The storage tests call the two steps **A** and **B**. Think of A as quote and B as issue.

## What changes in the database?

| After | Run position | Task A | Task B | Last event |
|---|---|---|---|---|
| Start | 0 | READY | None | WORKFLOW_STARTED |
| Reserve A | 0 | LEASED | None | TASK_CLAIMED |
| Save A successfully | 1 | SUCCEEDED | READY | STEP_SUCCEEDED |

The third row is the key design decision. If we recorded A as successful but failed to create B, the workflow would be stuck. We make those writes part of one transaction.

## 1 · Start PostgreSQL

From the project root with Docker Desktop running, use `./db up`. Compose runs PostgreSQL 17 on 127.0.0.1:55432. The named volume keeps data across container restarts. The helper creates a local password in the ignored file `.chronos-password`. Keep it with this checkout while the volume exists.

Run `./db verify` to apply the schema and run the integration checks against this development database. It inserts test records, including a checkpoint called chapter-4-reserved. Ordinary Maven builds skip the database checks. Use `./db stop` when finished.

## 2 · Open the migration

Open the [first SQL migration](../chronos-storage-jdbc/src/main/resources/chronos/migration/V1__workflow_storage.sql). Flyway applies each numbered SQL file once and records it in chronos.flyway_schema_history. [Chapter 8](CHAPTER-08.md) adds the V2 migration. [Chapter 9](CHAPTER-09.md) adds V3 to pin the plan and identify wait outputs. [Chapter 10](CHAPTER-10.md) adds V4 for uncertain effects and cleanup history. The starter applies pending migrations by default. With `chronos.schema.initialize=false`, the host applies them before startup and Chronos checks the schema.

| Table | Question it answers |
|---|---|
| workflow_run | Which definition version and position should we load? |
| workflow_task | Which operation is ready, and what did earlier steps return? |
| run_event | Which changes were accepted, in what order? |
| workflow_wait | Which signal or deadline is a run waiting for? |
| run_signal | Which incoming signals have been received? See [Chapter 9](CHAPTER-09.md) for delivery. |

A primary key identifies one row. A foreign key ties a task to an existing run. The unique key on (name, business_key) prevents two simultaneous submissions from creating two runs. A partial index lets PostgreSQL search ready work separately from completed work.

## 3 · Follow one start request

Imagine the caller times out after submitting O-42. Should submitting it again create a second order? We use the workflow name and business key to recognize that request.

Open JdbcWorkflowStore in chronos-storage-jdbc. JdbcTemplate binds values into SQL and reads rows. TransactionTemplate commits a group of statements together or rolls them back on error. Each write uses its own transaction.

In start(), the database inserts the snapshot, event 0 and the first task or wait. A duplicate key returns the existing ID only if the pinned version and JSON input match. PostgreSQL compares the stored JSONB. The annotation adapter later stores typed values as JSON strings inside that map, so those strings must match too. Inputs and outputs are limited to 64 KiB of serialized UTF-8 JSON each.

## 4 · Follow one completion

Read reserve(), then finish() and commit(). The reservation commits separately before running the handler.

1. Lock the run with SELECT FOR UPDATE and check its expected revision. A concurrent stale writer must stop.
2. Reuse WorkflowRun.apply to calculate the new position in memory.
3. Save A’s output, update the snapshot and append an event.
4. Insert B, enter a wait, or finish. Commit once.

The storage test supplies the outcome by hand. Reservation already claimed a lease in a separate transaction. This matters if the final write fails. PostgreSQL can roll back the completion while retaining the evidence that someone started A.

## 5 · Inspect the evidence

```sh
./db sql -c "SELECT r.next_index, r.revision, t.step_id, t.state
FROM chronos.workflow_run r JOIN chronos.workflow_task t ON t.run_id=r.id
WHERE r.business_key='chapter-4-reserved' ORDER BY t.step_index"
```

Expect index 1, revision 2 (one reservation and one completion), A SUCCEEDED and B READY. Run `./db stop`, then `./db up`, and repeat the read before running any tests. The rows should still be there.

For the failure path, open [PostgresStoreTest](../chronos-storage-jdbc/src/test/java/dev/chronos/jdbc/PostgresStoreTest.java) and find `rollsBackWhenCreatingBFails`. A deliberate uniqueness conflict makes the final insert fail. A remains LEASED at revision 1. The committed start and claim survive. No success event survives. This is atomicity. Surviving the restart is durability.

[Next · Call a real Java method](CHAPTER-05.md) · [Schema and locking design](LLD.md)
