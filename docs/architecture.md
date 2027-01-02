# Architecture

[Chronos](../README.md) · [Using Chronos](README.md) · [Configuration and reliability](reliability.md)

Chronos runs inside a Spring Boot process. Java code defines the steps. PostgreSQL stores the position of each run, the work still due, and the results already committed. A deployment can accept submissions with polling disabled, provided a compatible worker is available to execute them.

![Spring Boot registers workflow definitions and handlers. The engine calls the JDBC store to coordinate execution through PostgreSQL.](assets/chronos-architecture.png)

[Editable diagram](assets/chronos-architecture.excalidraw) · [Class map](assets/chronos-class-map.html) · [Source map](#runtime-entry-points) · [Build and verify](#build-and-verify)

## Execution path

```mermaid
sequenceDiagram
    participant App as Application
    participant DB as PostgreSQL
    participant Worker as Embedded worker
    participant Step as Spring method
    App->>DB: Save order, run, start event and first task
    DB-->>App: Commit
    Worker->>DB: Claim due task and commit lease
    Worker->>Step: Invoke with input and saved outputs
    Step-->>Worker: Return result
    Worker->>DB: Check ownership, save result and open approval wait
    App->>DB: Record approval and schedule next task
    Worker->>DB: Claim next task and load saved quote
```

The application calls the Chronos client, which delegates persistence to the JDBC store. A worker invokes one method per claim. A durable wait occupies a database row and releases the execution slot. A signal or deadline makes the next transition eligible.

## Recovery boundaries

A worker holds a time-limited claim while the Java method runs. It renews the claim in short transactions. The claim transaction has already committed, so a slow handler does not hold the run lock.

- **Before claim commit**, the task remains available if the transaction rolls back.
- **After claim commit**, a crash leaves a lease. Once it expires, a poller evaluates replay safety and the attempt limit.
- **After an effect but before completion**, the receiver may have already acted. A local receipt or a cooperating remote receiver can prevent duplication. Uncertain effects can require human review.
- **After completion commit**, the saved result and next task or wait survive together. The worker can use that result after restart.

A new claim increments the task generation. An old worker cannot overwrite newer progress. This protects the database state. Remote systems must enforce their own deduplication contract.

## Replica coordination

Every free [worker slot](../chronos-engine/src/main/java/dev/chronos/engine/TaskWorker.java) polls independently. The [store](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcWorkflowStore.java) filters by supported name, version, and pinned plan before locking a due run. Other workers skip that lock and can advance unrelated runs. PostgreSQL time determines eligibility and expiry.

| Identifier | Lifetime | Purpose |
| --- | --- | --- |
| Operation ID | One logical task, including replays | Let a receiver recognize repeated requests. |
| Owner ID | One JDBC store instance | Distinguish claimants, including a restarted JVM. |
| Generation | One claim | Reject a late write even if the same process reclaims the task. |

A reservation that takes at least one heartbeat interval gets a fresh ownership check before invoking Java. A failed renewal due to a connection error can be retried. A definitive loss cancels further renewals for that attempt and prevents the worker from submitting a known stale result. [TaskLeases.finish](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/TaskLeases.java) still checks ownership in SQL to close the race between the last heartbeat and completion.

## State transitions

The cursor identifies the next forward step until compensation starts. During cleanup it identifies the original step being reversed. Compensation walks successful forward results backwards using separate corrective tasks. It does not erase the original history.

```mermaid
stateDiagram-v2
    [*] --> ACTIVE
    ACTIVE --> ACTIVE: advance or retry
    ACTIVE --> WAITING: enter wait
    WAITING --> ACTIVE: signal or allowed timeout
    WAITING --> FAILED: timeout without cleanup
    WAITING --> COMPENSATING: timeout with cleanup
    ACTIVE --> COMPLETED: final success
    ACTIVE --> FAILED: permanent failure without cleanup
    ACTIVE --> COMPENSATING: failure with cleanup
    ACTIVE --> CANCELLING: cancel
    WAITING --> CANCELLING: cancel
    CANCELLING --> CANCELLED: safe to close
    CANCELLING --> COMPENSATING: cleanup required
    COMPENSATING --> FAILED: failure cleanup finished
    COMPENSATING --> CANCELLED: cancellation cleanup finished
    ACTIVE --> REVIEW: uncertain effect
    CANCELLING --> REVIEW: unresolved call
    COMPENSATING --> REVIEW: cleanup exhausted
```

The diagram shows the main paths. A first wait can start in WAITING. A last wait can complete directly when resolved. Workers skip missing plan versions. Unresolved effects enter REVIEW. REVIEW parks work pending an explicit audited operator decision. Do not automatically resume uncertain calls. COMPLETED, FAILED and CANCELLED are final. Reject stale commands, preserve accepted duplicate receipts and never advance twice.

**Task states** · READY → LEASED → SUCCEEDED. A transient failure returns the same task to READY with a future due time. A permanent failure sets FAILED. Cancellation can mark unclaimed work CANCELLED. Lease recovery replaces the owner and increments the generation if repeat-safe. Uncertain work can be parked as BLOCKED for review. A run has at most one outstanding sequential task or one unresolved wait.

## PostgreSQL model

The [JDBC store](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcWorkflowStore.java) locks the run first, then the task or wait, then any matching signal. Pollers select compatible due work using `FOR UPDATE OF r SKIP LOCKED`. A heartbeat updates the task alone. Completion checks the revision, owner, generation, attempt, and lease deadline before committing the result, history, and next work together.

| Table | Fields and keys |
|---|---|
| workflow_run | id PK, name, definition_version, plan, business_key, input, status, next_index, revision, failure, original_failure, terminal_target, created_at, updated_at. Unique (name, business_key) across versions. |
| operation_receipt | operation_id PK, operation, input, output, created_at. The receiver commits local writes and the cached result together. |
| workflow_task | id PK, run_id FK, step_index, step_id, direction, idempotent, effect_unknown, state, available_at, attempt, owner, generation, lease_until, output, last_error. Unique (run_id, direction, step_index). Task ID is the stable operation ID. |
| run_event | run_id FK, sequence, kind, task_id when relevant, attempt, request_id when relevant, detail, occurred_at. PK (run_id, sequence). Sequence equals the resulting run revision. |
| workflow_wait | run_id FK, step_index, step_id, signal_key, due_at, state, consumed_delivery_id. PK (run_id, step_index). A timed sleep uses a deadline alone. |
| run_signal | run_id FK, delivery_id, signal_key, payload, received_at, disposition. PK (run_id, delivery_id). A matching delivery may be consumed at most once. |

## Runtime entry points

| Area | Source | Responsibility |
| --- | --- | --- |
| Startup | [`ChronosAutoConfiguration`](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/ChronosAutoConfiguration.java) | Create the registry, store, client, and optional worker. |
| Discovery | [`AnnotatedWorkflows`](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/workflow/AnnotatedWorkflows.java) | Convert scanned Spring methods into plans and typed handlers. |
| Validation | [`StepValidator`](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/workflow/StepValidator.java) | Check signatures and transaction requirements. |
| Submission | [`DefaultChronosClient`](../chronos-engine/src/main/java/dev/chronos/engine/DefaultChronosClient.java) | Validate a definition and delegate persistence. |
| Persistence | [`JdbcWorkflowStore`](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcWorkflowStore.java) | Select the transaction, lock runs, and save progress. |
| Polling | [`TaskWorker`](../chronos-engine/src/main/java/dev/chronos/engine/TaskWorker.java) | Claim due work and renew active attempts. |
| Ownership | [`TaskLeases`](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/TaskLeases.java) | Check deadlines, generations, and owners. |
| Invocation | [`MethodActivity`](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/workflow/MethodActivity.java) | Bind arguments and invoke the Spring bean. |
| Receipts | [`JdbcIdempotency`](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcIdempotency.java) | Deduplicate local effects and cache results. |
| Transitions | [`WorkflowRun`](../chronos-core/src/main/java/dev/chronos/core/WorkflowRun.java) | Calculate the next status and cursor. |
| Signals | [`WaitInbox`](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/WaitInbox.java) | Match delivery IDs and deadlines to durable waits. |

## Public interfaces

[`ChronosClient`](../chronos-core/src/main/java/dev/chronos/api/ChronosClient.java) handles application commands and queries. [`ManualDriver`](../chronos-core/src/main/java/dev/chronos/api/ManualDriver.java) executes individual polls. [`WorkflowOperator`](../chronos-core/src/main/java/dev/chronos/api/WorkflowOperator.java) inspects and resolves blocked effects. Spring supplies one default engine bean for all three.

## Module dependencies

Each arrow points from a Maven module to a Chronos dependency declared in its POM. The [architecture diagram](#architecture) shows Spring wiring and runtime calls.

```mermaid
flowchart TD
    starter["chronos-spring-boot-starter"] --> boot["chronos-spring-boot-autoconfigure"]
    starter --> jdbc["chronos-storage-jdbc"]
    boot --> jdbc
    boot --> engine["chronos-engine"]
    boot --> core["chronos-core"]
    jdbc --> engine
    engine --> core
```

The engine owns the `WorkflowStore` and `WorkflowCodec` interfaces. Spring injects `JdbcWorkflowStore` and `AnnotatedWorkflows` as their default implementations. This lets the engine call both adapters without importing JDBC or Spring.

## Requirements

| Guarantee | Verification |
| --- | --- |
| Durable progress | Restart during a wait and load the earlier step result. |
| Atomic writes | Roll back host commands and confirm that neither partial history nor pending work survives. |
| Duplicate handling | Race keyed submissions, replay a receipt, and deliver the same signal twice. |
| Task ownership | Reject completion after another worker has reclaimed the task. |
| Safe recovery | Park uncertain effects for authorized review. Reject stale decisions and invalid results. |
| Resource limits | Bound concurrent handlers and release worker slots during waits. |

The host owns authorization, payload privacy, and compatibility of deployed handlers. See the [roadmap](../README.md#roadmap) for outstanding verification and release work.

## Build and verify

| Command | Scope |
| --- | --- |
| `mvn test` | Run tests that need no PostgreSQL instance. |
| `./db verify` | Start the development database and run the reactor with integration tests enabled. |
| `mvn install` | Install all five modules in the local Maven repository. |
| `./integration-tests/starter-consumer/check.sh` | Test the installed starter in a separate application using disposable PostgreSQL databases. Run after installation. |
| `./db stop` | Stop the development database. Its Compose volume persists. |

The [consumer](../integration-tests/starter-consumer) verifies the packaged dependency, Spring discovery, rollback, approval delivery, review, concurrent starts, and upgrades from V1–V3. The commit-loss tests close real JDBC connections on either side of commit. Spring may log a failed rollback on the closed connection during those tests.

## Replica verification

Run the focused suite from the repository root with Docker available.

```sh
mvn install
./integration-tests/starter-consumer/check.sh -Dtest=ReplicaTest
```

[ReplicaTest](../integration-tests/starter-consumer/src/test/java/replicas/ReplicaTest.java) submits work with its own polling disabled. Separate [Spring Boot JVMs](../integration-tests/starter-consumer/src/test/java/replicas/Replica.java) use two slots and a one-connection pool each. The script provisions an isolated database and a disposable role. No test trigger or role is installed in the application schema by the starter.

- Fill four slots, verify a fifth task stays queued, then verify a single claim and success per original run.
- Kill the owner after a simulated receiver accepts an operation. Check that the replacement reuses the operation ID, the receiver accepts it once, and an unprotected task enters review.
- Disconnect one role, deny reconnects, and restore access after takeover. Check late-result rejection and that a version-two-only worker leaves version-one work untouched.
- Delay a claim past expiry in PostgreSQL. Check that the first handler never starts and the next eligible attempt completes.
- Close a worker with both slots active. Confirm it keeps renewing, drains both attempts, and leaves queued work for its replacement.

## Trace a scenario

The `db` script uses PostgreSQL on `127.0.0.1:55432`. It generates a local password in `.chronos-password`. Keep this file private. The integration tests write records, so use the development database.

| Command | What to observe |
| --- | --- |
| `./db trace annotations` | Restore typed results after restarting Spring. |
| `./db trace approval` | Resume a wait, deduplicate a delivery, and compensate a cancelled run. |
| `./db trace queue` | Skip a locked run and select another due task. |
| `./db trace worker` | Renew leases, drain active work, and resume polling. |
| `./db trace recovery` | Recover an interrupted attempt. |
| `./db trace idempotency` | Reuse a committed JDBC receipt after restart. |

Inspect recent runs without selecting application payloads.

```sh
./db sql -c 'SELECT id, name, status, revision FROM chronos.workflow_run ORDER BY updated_at DESC LIMIT 10'
```
