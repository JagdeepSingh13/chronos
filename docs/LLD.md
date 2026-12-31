# Chronos · Low-level design

[System overview](HLD.md) · [Roadmap](ROADMAP.md) · [Decisions](DECISIONS.md)

This describes the current implementation. The [Chapter 10 walkthrough](CHAPTER-10.md) shows the verified integration contracts. Chapter 3 implements the [domain types and API contracts](CHAPTER-03.md). Storage uses immutable string maps. The [Spring annotation adapter](CHAPTER-06-5.md) stores each typed value as JSON under the json key and deserializes it using the method signature. The public API uses UUIDs, while the pure snapshot accepts string IDs. The store passes the UUID string when constructing a snapshot.

## 1. Start from the code we have

WorkflowDefinition holds typed steps and a WorkflowKey. WorkflowRegistry.find requires an exact version. Its validate method checks available handlers. WorkflowRun applies outcomes and derives wait entry. Transient failures with budget remaining stay active. Uncertain effects enter REVIEW. DefaultChronosClient.tick reserves one due task by run ID, invokes the host handler, and commits via JdbcWorkflowStore.finish. DefaultChronosClient.tickNext selects across supported versions. Both paths share reserveLocked, execute and finish. Retry dates are persisted. [Chapter 7](CHAPTER-07.md) adds a Spring SmartLifecycle bean called ChronosWorker. Each TaskWorker slot reserves and executes one invocation before polling again. A separate scheduler renews active leases with a guarded update. [Chapter 8](CHAPTER-08.md) adds expired lease recovery. [Chapter 9](CHAPTER-09.md) uses the same poller for due timers and compensation.

## 2. Maven dependencies and class ownership

Arrows mean “depends on”. The engine defines the storage interfaces it needs. JDBC supplies their implementation.

```mermaid
flowchart TD
    Starter[chronos-spring-boot-starter] --> Boot[chronos-spring-boot-autoconfigure]
    Starter --> JDBC[chronos-storage-jdbc]
    Boot --> Core
    Boot --> Engine[chronos-engine]
    Boot --> JDBC
    JDBC --> Engine
    Engine --> Core[chronos-core]
```

| Module | Packages under dev.chronos | Main responsibilities |
|---|---|---|
| core | core, api | WorkflowDefinition, StepSpec, WorkflowRun, StepOutcome, WorkflowRegistry, ChronosClient, Activity, RetryPolicy, pure transition rules |
| engine | engine, engine.store | DefaultChronosClient, WorkflowCodec, TaskWorker and WorkflowStore |
| storage-jdbc | jdbc | JdbcWorkflowStore owns transactions and scheduling. TaskLeases checks ownership. WaitInbox, JdbcIdempotency and ChronosSchema handle signals, receipts and migrations. |
| spring-boot-autoconfigure | boot, boot.annotation, boot.workflow, boot.worker | ChronosAutoConfiguration, AnnotatedWorkflows, MethodActivity, typed settings, conditional default beans and SmartLifecycle worker control |
| spring-boot-starter | dependency descriptor only | Pull in Boot integration, JDBC support and the PostgreSQL driver. Host supplies its database configuration. |

The parent aggregates five modules. The [audit consumer](../integration-tests/starter-consumer/pom.xml) builds outside the reactor against installed artifacts. The core and engine have no Spring dependency.

## 3. Public API and internal contracts

Host code sees the client and activity types. SQL, locks and claim generations stay internal.

```java
interface ChronosClient {
    UUID start(StartRequest request);
    UUID start(Class<?> workflow, String businessKey, Object input);
    UUID startFresh(Class<?> workflow, Object input);
    SignalDisposition deliver(UUID runId, String signal, String deliveryId, Map<String,String> payload);
    void cancel(UUID runId, String requestId);
    <T> Optional<T> output(UUID runId, String stepId, Class<T> type);
    Optional<RunView> inspect(UUID runId);
    List<RunEvent> history(UUID runId, long afterSequence, int limit);
}

interface Activity {
    String name();
    StepOutcome execute(ActivityContext context);
}
```

- StartRequest contains a definition name, explicit version, business key and versioned input payload. A standalone submission commits before returning. An enlisted submission returns a provisional ID until the host transaction commits.
- StepSpec is either an activity step with a stable step ID, handler name, retry policy, binding description and optional corrective handler, or a wait step with a signal key, deadline and timeout policy. Validate names, references and bounded durations before accepting work.
- ActivityContext provides run ID, step ID, attempt number, logical operation ID, input and read-only earlier outputs. Store small JSON values with schema versions. Keep handler behavior compatible with pinned plans.
- An Invocation carries a handler name, ActivityContext, revision and generation. The JDBC store checks its owner token when accepting the StepOutcome. A success carries an output. A failure carries a sanitized reason and a category such as transient, permanent or uncertain. Unknown remote outcome requires reconciliation unless repeat safety is established.
- RunView exposes status, next index, current step if present, failure summary and revision. Missing run IDs yield an empty lookup. Unknown plan versions and conflicting idempotency keys are explicit errors.
- The store checks database deadlines under lock, invokes WorkflowRun for the next immutable snapshot and persists the event and follow-up work. The pure decision never calls a handler.

### Chapter 10 contracts

| Boundary | Implementation |
|---|---|
| Submission | Check for an active Spring transaction. Use MANDATORY and validate participation on the selected DataSource. Otherwise use an independent READ COMMITTED transaction. The store still commits other commands and worker writes independently. |
| Effect certainty | EXTERNAL retry requests default to RETRYABLE_UNKNOWN. Explicit refusals are TRANSIENT. A task remembers uncertainty across attempts via V4. Success or authorized resolution settles it. |
| Review | Read the blocked task and match the pinned call or compensation. Validate typed output outside the write lock. Recheck revision, task UUID, direction, step and state inside the transaction. Store original failure separately during cleanup. |
| Signals | ChronosClient.deliver returns BUFFERED, CONSUMED, LATE or DUPLICATE. Allow future signals during forward review. Never resume the run until review succeeds. |
| Interfaces | DefaultChronosClient implements ChronosClient, ManualDriver and WorkflowOperator. TaskWorker calls the engine directly. TypedActivity validates operator-supplied Java results. |
| Boot | SchemaProperties.initialize defaults to true. False checks readiness without DDL. WorkerProperties controls polling, slots and lease duration. The heartbeat is one third of the lease. |

## 4. State transitions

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

## 5. PostgreSQL model

[Chapter 4](CHAPTER-04.md) implements the schema, idempotent starts, snapshot and history reads, and the reserve/finish transaction pair. WorkflowStore groups atomic writes by operation. JdbcWorkflowStore uses TransactionTemplate internally. Event sequence starts at zero. Pass -1 to history to include the start event. A direct lookup with a missing or changed plan raises an error. The shared poller skips incompatible versions without modifying them. See the [current path](CODE-MAP.md).


```mermaid
erDiagram
    WORKFLOW_RUN ||--o{ WORKFLOW_TASK : schedules
    WORKFLOW_RUN ||--|{ RUN_EVENT : records
    WORKFLOW_RUN ||--o{ WORKFLOW_WAIT : suspends
    WORKFLOW_RUN ||--o{ RUN_SIGNAL : receives
    WORKFLOW_WAIT o|--o| RUN_SIGNAL : consumes
```

Plans and handler implementations live in the deployment. V3 stores a structural plan snapshot alongside the version. Legacy rows retain version-only matching. Use UUID primary keys for runs and tasks, bigint counters, timestamptz deadlines from the database clock and JSONB for bounded versioned data.

| Table | Fields and keys |
|---|---|
| workflow_run | id PK, name, definition_version, plan, business_key, input, status, next_index, revision, failure, original_failure, terminal_target, created_at, updated_at. Unique (name, business_key) across versions. |
| operation_receipt | operation_id PK, operation, input, output, created_at. The receiver commits local writes and the cached result together. |
| workflow_task | id PK, run_id FK, step_index, step_id, direction, idempotent, effect_unknown, state, available_at, attempt, owner, generation, lease_until, output, last_error. Unique (run_id, direction, step_index). Task ID is the stable operation ID. |
| run_event | run_id FK, sequence, kind, task_id when relevant, attempt, request_id when relevant, detail, occurred_at. PK (run_id, sequence). Sequence equals the resulting run revision. |
| workflow_wait | run_id FK, step_index, step_id, signal_key, due_at, state, consumed_delivery_id. PK (run_id, step_index). A timed sleep uses a deadline alone. |
| run_signal | run_id FK, delivery_id, signal_key, payload, received_at, disposition. PK (run_id, delivery_id). A matching delivery may be consumed at most once. |

**Constraints and indexes**

- Enforce nonnegative cursor and counters. A leased task requires owner and expiry. Validate the cursor against the pinned plan in the engine.
- Index ready tasks by (available_at, id), leased tasks by (lease_until, id), and unresolved waits by (due_at, run_id), each filtered by state. Use a partial unique index on run_id for outstanding tasks, another for open waits. Serialize cross-table checks on the run row.
- Record consumed deliveries with a unique (run_id, consumed_delivery_id) reference to run_signal. Deduplicate cancellation requests through a unique event key (run_id, kind, request_id) for non-null IDs.
- Keep one event per committed business transition. A claim or reclaim records an attempt event. Heartbeats update lease metadata alone. A rollback leaves no partial history.
- Use a dedicated schema and versioned SQL migrations applied before workers start. Preserve keys and receipts through the documented retry horizon. Do not purge unfinished runs.

## 6. Transaction boundaries and ordering

All operations that change a run acquire its row first, then its task or wait, then any matching signal. In [Chapter 6](CHAPTER-06.md), lockNext filters active runs by exact name and version pairs and ready forward tasks by cursor and database time. Chapter 9 combines READY tasks, expired leases and OPEN waits. Order by available_at, lease_until or due_at respectively, break ties by run ID and take one run with `FOR UPDATE OF r SKIP LOCKED`. Recheck expiry under the task lock. A permitted replay returns to READY with a persisted deadline. Otherwise record LEASE_REVIEW and block the task. Recheck eligibility under the lock. Keep batches small. Heartbeats may update a task alone with an owner and generation predicate and never acquire the run afterward.

| Transaction | Checks and writes before commit |
|---|---|
| Start | Validate definition and input. Insert by unique business key. On conflict compare version and stored JSONB input, return existing ID if equal or reject. Insert start event and initial task or wait together. |
| Claim | Check run status and ready time or expired lease. Verify repeat safety and remaining budget. Set owner, new generation, lease expiry and increment attempt. Record the claim. |
| Invoke | **Outside the claim transaction.** [Automatic idempotency](CHAPTER-08-5.md) wraps JDBC steps in an independent receipt transaction. External steps run between receipt lookup and result storage and require receiver deduplication. Resolve the handler, call it with stable task ID, and renew the lease for long work. A timeout cannot prove that a remote side effect stopped. |
| Finish | Verify revision, task identity, position, step ID, task state, owner, generation and unexpired lease. On success persist output, mark task succeeded, update run and append event. Insert the next task or wait in this same transaction unless terminal. |
| Retry | On eligible failure store the reason and a bounded jittered delay, release ownership and preserve index and operation ID. Unknown effects at exhaustion require review before cleanup. |
| Signal or deadline | Deduplicate delivery, store early signals, and atomically resolve the first eligible match. Check stored signals on wait entry. Under the run lock, a matching signal accepted before the deadline wins. At or after the deadline timeout wins. Record late inputs without scheduling duplicate work. |
| Cancel | Lock the run, persist intent and stop issuing forward tasks. Cancel untouched work and unresolved waits. An attempted task in backoff needs review. If already leased, capture a known effect before cleanup or enter REVIEW on uncertainty. |
| Review | Lock the run, match REVIEW and the expected revision, record evidence and resolve the blocked effect atomically. Confirm completion before leaving blocked cleanup. |
| Compensate | Use reverse order over successful compensable steps. Create one corrective task at a time with its own stable ID. Finish at the recorded terminal target. Escalate exhausted cleanup to REVIEW. |

**Worked race** · R17 has completed A. Worker W1 owns B generation 1. Its lease expires. W2 reclaims repeat-safe B as generation 2. W1 eventually reports success. Its update must affect zero current claims. No event, cursor change or C task is allowed from W1. Only a valid current report may commit the B → C transition.

## 7. How to verify the design

1. Apply a success twice against the advanced snapshot. Expect one cursor movement.
2. Submit a duplicate business key concurrently. Expect one run, one initial task and the same ID returned to matching callers.
3. Fail the transaction after updating the cursor but before inserting C. Expect neither change to commit.
4. Kill a worker after an independent receiver committed an effect. Count attempts separately from receiver receipts.
5. Race a due deadline with a matching signal. Check one resolution and one continuation.
6. Upgrade the definition while an old run waits. Confirm the original version is used or parked safely.

Run `./db verify` for the first three checks and Chapter 6 contention tests. Checks 4–6 require later chapters.
