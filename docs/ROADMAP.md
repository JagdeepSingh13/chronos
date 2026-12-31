# Chronos · Build roadmap

[HLD](HLD.md) · [LLD](LLD.md) · [Decisions](DECISIONS.md)

**[Chapter 10 complete](CHAPTER-10.md) · Next up · Chapter 11** · [Follow the code](CODE-MAP.md) · [Requirements](REQUIREMENTS.md)

Start with [the problem Chronos solves](CHAPTER-01.md) or jump to [the Spring API](CHAPTER-06-5.md). The completed chapters below link to the implementation walkthroughs.

| Chapter | What to learn and build | Exit checkpoint |
|---|---|---|
| [1 · System design](CHAPTER-01.md) | Trace A → B → C through the JVM and PostgreSQL. Agree on boundaries, recovery guarantees, schema and dependency direction. | Explain why a crash before and after the B commit leads to different next tasks. |
| [2 · Project foundation](CHAPTER-02.md) | Convert the root to a Maven aggregator with Java 21 and Boot dependency management. Move existing core and Boot packages with their tests. Set up the five module dependencies from the LLD. | A root build passes existing checks. Core compiles without Boot. The imports resource is packaged in auto-configuration. |
| [3 · Domain and API](CHAPTER-03.md) | Define versioned plans, stable step IDs, run states, typed outcomes, policies, client and activity contracts. Preserve the M1 transition cases. | Trace success, stale outcome, exhausted failure and wait entry. Reject invalid definitions before a run starts. |
| [4 · Storage](CHAPTER-04.md) | Create migrations and Spring JDBC implementations for the five tables. Define the transaction boundary and lock order. Use real PostgreSQL in focused integration checks. | A failed write rolls back state and history together. Concurrent starts converge on one matching business key. |
| [5 · Execution engine](CHAPTER-05.md) | Build the coordinator, pure decisions, start and inspect paths, handler resolution, output handoff and finalization. Invoke one step under caller control. | One accepted completion writes the result, current state, event and next work together. Repeating it creates no extra task. |
| [6 · Task queue](CHAPTER-06.md) | Implement due selection, short claims, ownership, generation and lease predicates. | Competing claimers cannot acquire the same valid lease. A stale completion writes nothing. |
| [6.5 · Spring annotations](CHAPTER-06-5.md) | Discover workflow beans, validate ordered steps, bind typed inputs and pass saved results between methods. | A second Spring context can finish an annotated workflow using the first context’s saved output. |
| [7 · Worker runtime](CHAPTER-07.md) | Connect the claim loop, executor, bounded concurrency, renewals, backpressure and graceful stop. | One process drains eligible work without holding the claim transaction through handler calls. |
| [8 · Recovery](CHAPTER-08.md) | Add bounded retries, backoff, safe reclaim, receiver deduplication contract and review for uncertain effects. | Repeat the B crash experiment. Verify independent effects and attempts separately. Restart during backoff. |
| [8.5 · Automatic idempotency](CHAPTER-08-5.md) | Wrap annotated Spring methods in JDBC receipt handling and cache external results. | Recover one committed credit after restart. Reuse the provider key after a lost response. |
| [9 · Long-running workflows](CHAPTER-09.md) | 9a · Persist waits and signals. 9b · Coordinate cancellation and compensation. 9c · Verify version compatibility and audited review resolution. | One winner per wait. Corrective work survives restart. An old execution never silently changes versions. |
| [10a · Integration audit](CHAPTER-10-AUDIT.md) | Inspect every module and consume the installed starter from an independent project. | Done. Reproduced A1–A3 and verified a Spring restart on PostgreSQL. |
| [10b · Correctness](CHAPTER-10.md) | A1–A3. Join host writes, preserve effect uncertainty and validate review results. | The installed starter enforces all three regression checks. |
| [10c · Developer API](CHAPTER-10.md) | A4, A7. Separate application, manual and operator interfaces. Report blocked corrections and signal dispositions. | A buffered approval and verified result reach the dependent step across restart. |
| [10d · Boot integration](CHAPTER-10.md) | A8–A10. Schema ownership, override checks, IDE metadata, DTO compatibility and Java 21 baseline. | Verified on Java 21 and 25 with Boot 4.1.1 and PostgreSQL 17, including upgrades from V1–V3. |
| [10.5 · Simplification](CHAPTER-10-5.md) | One application client, five Boot settings and isolated lease checks. | The independent consumer verifies the settings, schema ownership and restart behavior. |

## Integration and release plan

The [audit IDs](CHAPTER-10-AUDIT.md) identify the original findings. The first release targets one trusted application using PostgreSQL.

| Chapter | Work and audit references | Exit check |
|---|---|---|
| 11 · Transactional reliability | A1, A2, A11. Extend 10b to concurrent submissions, other host commands, nested transactions and receipt boundaries. | Concurrent duplicates produce one run. Exercise rollback of each enlisted command, connection loss during commit and independently committed nested writes. Document unsupported configurations. |
| 12 · Multiple replicas | A5, A6. Run independent JVMs against one database, kill one during execution, interrupt connectivity and roll versions. | Demonstrate lease recovery, stale-write rejection, bounded pool use and graceful shutdown. Incompatible replicas leave old work for compatible workers. |
| 13 · Observability | A5, A12. Add optional Actuator health, Micrometer metrics and safe diagnostic events. | Diagnose queue age, renewal loss, retries and blocked runs without high-cardinality metric labels or leaked payloads. |
| 14 · Optional operator UI | A4, A12. Reuse the authorized operator interface for timelines and reconciliation. | Verify access control, audit trail and redaction. The starter works without a UI. Defer the UI if it delays the library. |
| 15 · Performance and retention | A6, A11. Measure poll plans, load, recovery time and storage growth. Define retention and cleanup. | Publish reproducible throughput and p50/p95/p99 results with hardware and database settings. Prove cleanup preserves live workflows and deduplication windows. |
| 16 · Distribution | Publish a versioned starter, compatibility policy, upgrade guide and automated release checks. | A clean consumer resolves published artifacts without a local install. Demonstrate onboarding, upgrade, restart and rollback. |

## Next · Chapter 11

Start with concurrent keyed submissions inside host transactions. Exercise competing commits, rollback and connection loss. Define which additional commands should enlist. Keep worker leases and receipt transactions independent.
