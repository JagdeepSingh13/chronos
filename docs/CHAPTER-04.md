# Chapter 4 · Save the next step

**Goal** · If the JVM dies after A succeeds, the next process should find B ready. Chapter 3 gave us an immutable snapshot. This chapter makes the snapshot durable.

## 1 · Start PostgreSQL

From the project root with Docker Desktop running, use `./db up`. Compose runs PostgreSQL 17 on 127.0.0.1:55432. The named volume keeps data across container restarts. The helper creates a local password in the ignored file `.chronos-password`. Keep it with this checkout while the volume exists.

Run `./db verify` to apply the schema and run the integration checks against this development database. It inserts test records, including a checkpoint called chapter-4-reserved. Ordinary Maven builds skip the database checks. Use `./db stop` when finished.

## 2 · Open the migration

Inside chronos-storage-jdbc, open `src/main/resources/chronos/migration/V1__workflow_storage.sql`. Flyway applies each numbered SQL file once and records it in chronos.flyway_schema_history. Make future schema changes in V2. The host will call ChronosSchema.migrate(dataSource) before starting workers.

| Table | Question it answers |
|---|---|
| workflow_run | Which definition version and position should we load? |
| workflow_task | Which operation is ready, and what did earlier steps return? |
| run_event | Which changes were accepted, in what order? |
| workflow_wait | Which signal or deadline is a run waiting for? |
| run_signal | Which incoming signals have been received? Delivery comes in Chapter 9. |

A primary key identifies one row. A foreign key ties a task to an existing run. The unique key on (name, business_key) prevents two simultaneous submissions from creating two runs. A partial index lets PostgreSQL search ready work separately from completed work.

## 3 · Follow one start request

Open WorkflowStore in chronos-engine. It describes start, find, history, reserve and finish. The engine can use this contract without knowing SQL.

Open JdbcWorkflowStore in chronos-storage-jdbc. JdbcTemplate binds values into SQL and reads rows. TransactionTemplate commits a group of statements together or rolls them back on error. Each write uses its own transaction.

In start(), the database inserts the snapshot, event 0 and the first task or wait. A duplicate key returns the existing ID only if the pinned version and JSON input match. PostgreSQL compares JSONB directly, so map key order does not matter. Inputs and outputs are limited to 64 KiB of serialized UTF-8 JSON each.

## 4 · Follow one completion

Read reserve(), then finish() and commit(). The reservation commits separately before running the handler.

1. Lock the run with SELECT FOR UPDATE and check its expected revision. A concurrent stale writer must stop.
2. Reuse WorkflowRun.apply to calculate the new position in memory.
3. Save A’s output, update the snapshot and append an event.
4. Insert B, enter a wait, or finish. Commit once.

The caller provides a successful result. This path accepts only due READY tasks. It does not invoke handlers, claim leases, or protect external calls from duplication.

## 5 · Inspect the evidence

```sh
./db sql -c "SELECT r.next_index, r.revision, t.step_id, t.state
FROM chronos.workflow_run r JOIN chronos.workflow_task t ON t.run_id=r.id
WHERE r.business_key='chapter-4-reserved' ORDER BY t.step_index"
```

Expect index 1, revision 2 (one reservation and one completion), A SUCCEEDED and B READY. Run `./db stop`, then `./db up`, and repeat the read before running any tests. The rows should still be there.

For the failure path, open PostgresStoreTest.rollsBackWhenCreatingBFails. A deliberate uniqueness conflict makes the final insert fail. A remains LEASED at revision 1. The committed start and claim survive. No success event survives. This is atomicity. Surviving the restart is durability.

[Roadmap](ROADMAP.md) · [Schema and locking design](LLD.md)
