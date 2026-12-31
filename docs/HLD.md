# Chronos · High-level design

[Requirements](REQUIREMENTS.md) · [Roadmap](ROADMAP.md) · [Low-level design](LLD.md) · [Design decisions](DECISIONS.md)

**Current baseline** · Embedded Spring Boot, five Maven modules and PostgreSQL. [Chapter 10](CHAPTER-10.md) verifies host transaction participation, external effect uncertainty and typed resolution in a separate consumer.

[Follow the code](CODE-MAP.md) · [Worker](CHAPTER-07.md) · [Recovery](CHAPTER-08.md) · [Receipts](CHAPTER-08-5.md) · [Long-running workflows](CHAPTER-09.md)

## 1. Start with the problem

Imagine a Java method that calls A, then B, then C. The JVM knows which instruction to run next while the method is alive. Kill the process and that position disappears. Starting the method again from the top could repeat work.

Chronos lets a host describe those calls as **named steps**. At each boundary it saves which steps succeeded and what should happen next. On restart a worker can read the next task. Recovery happens at step boundaries. An interrupted Java method starts again at its entry point.

| Word | Meaning in this design | For our trace |
|---|---|---|
| Definition | A versioned plan shared across runs | D version 1 contains A → B → C |
| Run | One execution of that plan | R17 |
| Activity | Host code that performs a step | The Java handler for B |
| Task | Durable instruction to do that work | R17, forward, B |
| Attempt | One claim of that task by a worker | B attempt 1, then attempt 2 |
| Snapshot | Current position and status | One successful step, ready for B |
| History | Ordered record of accepted changes | A completed, B claimed, B reclaimed |
| Lease | Time-limited permission to finish a task | Worker 1 owns B until its deadline |

**Key distinction.** B can have two attempts while R17 still contains only one logical B task. We use this distinction to recover from crashes.

## 2. What the library promises

The [requirements register](REQUIREMENTS.md) maps each capability and quality constraint to a verification chapter.

A developer registers a versioned plan and Java handlers as Spring beans. They start a run with a stable business key and input, get a run ID after the start transaction commits, and can inspect its progress. The engine executes steps in order, exposes outputs to later steps, waits for signals or deadlines, retries eligible failures and runs explicitly defined corrective actions.

The host owns authentication, authorization, business rules, database access credentials, external clients and any HTTP endpoints. Chronos owns durable coordination within one trusted application and database namespace. Each replica runs the same library and compatible definitions. All replicas down means work pauses. Overdue work becomes eligible when a compatible replica returns.

**First release constraints**

- Sequential workflows with explicit step boundaries. No arbitrary Java stack restoration, parallel graphs, distributed database or separate orchestration server.
- PostgreSQL holds authoritative current state. History supports diagnosis. Recovery reads current rows without rerunning completed code.
- At-least-once delivery for recoverable work while workers and storage are available and retry policy permits. External operations may repeat. Exactly-once external effects require a suitable receiver contract.
- A committed start survives loss of the application process, assuming the database preserves the commit. Database backup, failover and disaster recovery belong to the host.
- Bound worker concurrency, payload sizes and retry counts. Avoid network calls while a database transaction is open. Measure performance before publishing throughput or latency claims.

## 3. Where the pieces live today

```mermaid
flowchart TD
    subgraph Host["Spring Boot application"]
        B["ChronosAutoConfiguration"] --> D["AnnotatedWorkflows"]
        D --> R["WorkflowRegistry"]
        D --> M["MethodActivity"]
        H["Application service"] --> C["ChronosClient / DefaultChronosClient"]
        W["ChronosWorker / TaskWorker"] -->|claim, execute, renew| C
        C --> R
        C -->|invoke after claim commits| M
        M --> F["Spring workflow bean"]
        M --> I["JdbcIdempotency"]
        C -->|WorkflowStore| J["JdbcWorkflowStore"]
        J --> R
        J --> P["WorkflowRun decisions"]
        J --> T["WaitInbox"]
    end
    J --> DB[("PostgreSQL")]
    I --> DB
    T --> DB
    F -->|participating JDBC writes| DB
    F -->|operation ID| E["External receiver"]
```

**Submission** · The client resolves a pinned plan and calls the store. The store commits the snapshot, event and first task or wait. A standalone start commits immediately. When a compatible host transaction is active its commit controls visibility.

**Execution** · Manual ticks and background workers share the same client execution path. The JDBC store owns each short claim and finish transaction. It calls pure transition rules and processes due waits. The method adapter invokes the Spring bean between those commits. A protected JDBC step has its own receipt transaction. The host handles authorization and remote provider contracts.

### Integration boundary · Chapter 10

```mermaid
flowchart LR
    App["Host application"] --> API["Application client"]
    Ops["Authorized operator"] --> Review["Review API and typed result validation"]
    Driver["Worker or manual driver"] --> Exec["Shared execution path"]
    API --> Submit["Start in compatible host transaction"]
    Business["Host business write"] --> Unit["One Spring JDBC commit"]
    Submit --> Unit
    Unit --> DB[("PostgreSQL")]
    Review --> Store["Guarded store commands"]
    Exec --> Store
    Store --> DB
```

**Current contract** · A business write and a start on the same supported Spring JDBC transaction become visible together. A rollback removes both. A standalone start still opens its own transaction. Workers continue to claim committed tasks independently. Unresolved external effects enter review before compensation. The operator path validates the actual blocked step's result before it can release dependent work.

Spring exposes one engine through three interfaces. Applications submit and query through `ChronosClient`. Manual execution uses `ManualDriver`. Authorized review uses `WorkflowOperator`. The host verifies permissions and evidence. Schema initialization runs before the store is available, independently of background polling.

## 4. Follow R17 from submission to completion

1. **Register.** At startup the host supplies D v1 and its handlers. The registry rejects duplicate keys. The client checks handler availability on start and filters runnable keys for polling.
2. **Start.** The client resolves D v1. One transaction writes R17 at index 0, the start event and task A. An enlisted start becomes visible only after host commit. The client returns R17. A repeated start with the same key and matching request returns R17 again.
3. **Claim.** A worker briefly locks the ready work, records ownership and commits. Other workers can claim other runs.
4. **Execute.** The worker invokes A outside that transaction. It passes input, earlier results and a stable operation ID.
5. **Advance.** One transaction verifies ownership, records A’s result, advances the cursor to 1, appends history and creates B. If the commit fails, none of those updates becomes visible.
6. **Continue.** B and C follow the same path. Completing C commits index 3 and COMPLETED with no further task.

| Committed checkpoint | Successful prefix | Current work | What a restart sees |
|---|---|---|---|
| Start | Empty | A ready | Claim A |
| A committed | A | B ready | Claim B |
| B claimed | A | B leased | Wait for expiry or completion |
| B committed | A, B | C ready | Claim C |
| C committed | A, B, C | None | Leave R17 alone |

## 5. The hardest crash

```mermaid
sequenceDiagram
    participant W1 as Worker 1
    participant DB as PostgreSQL
    participant X as External receiver
    participant W2 as Worker 2
    W1->>DB: Claim B, generation 1, commit
    W1->>X: Apply operation R17/forward/B
    X-->>W1: Receipt 42
    Note over W1,DB: Worker 1 crashes before saving the receipt
    W2->>DB: After expiry reclaim B, generation 2
    W2->>X: Repeat operation R17/forward/B
    X-->>W2: Return saved receipt 42 if deduplication is supported
    W2->>DB: Verify generation 2, finish B and enqueue C atomically
```

Two identifiers solve different problems. **Generation changes** on every claim so a late worker cannot overwrite newer database state. **Operation ID stays fixed** so a cooperating receiver can recognize a repeat. Rejecting an old database write cannot undo an outside call. When the effect is uncertain and unsafe to repeat, pause for review and reconcile it before continuing.

## 6. Long waits, failures and cancellation

| Situation | Design response |
|---|---|
| Temporary handler failure | Store the next eligible time and release the worker. Retry the same task within its budget. |
| Confirmed failure or exhausted refusals without earlier uncertainty | Keep the cursor at the unfinished step. Fail or start configured compensation. |
| Wait for approval | Persist a wait and release the thread. A matching signal or due deadline may resolve it once. |
| Cancellation during a call | Stop scheduling new forward work. Resolve the in-flight result before deciding what needs compensation. |
| Corrective action fails | Retry the corrective task within its policy, then park for review. |
| Old plan unavailable | Workers skip unsupported plans. Restore a compatible deployment to continue the pinned run. |
| Database unavailable | Stop claiming. A lost acknowledgment requires checking committed state before retry. |

## 7. Scale and operate

Start with one JVM. Add replicas against the same database using short claims and per-run serialization. The ceiling depends on database contention, connection pool capacity and handler latency. Leave connections for host traffic. Shut down by stopping claims, allowing bounded time for in-flight work, then letting unfinished leases expire.

Measure queue age, end-to-end run duration, execution time, retries, expired claims and review backlog. Include run IDs in access-controlled logs, never as unbounded metric labels. Store small versioned payloads, redact errors, and keep credentials out of history. Retain start keys, operation receipts and signal IDs through the full retry and reconciliation window.

**Design checkpoint.** If the JVM disappears immediately after B has committed, which durable record causes C to run? If it disappears just before B commits, why might the receiver see B twice? The [LLD](LLD.md) defines the transactions that make those answers precise.
