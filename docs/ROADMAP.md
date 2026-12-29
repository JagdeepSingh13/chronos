# Chronos · Build roadmap

[HLD](HLD.md) · [LLD](LLD.md) · [Decisions](DECISIONS.md)

**[Chapter 9 complete](CHAPTER-09.md)** · [Follow the code](CODE-MAP.md) · [Requirements](REQUIREMENTS.md)

Start with [the problem Chronos solves](CHAPTER-01.md) or jump to [the Spring API](CHAPTER-06-5.md). The completed chapters below link to the implementation walkthroughs.

| Chapter | What to learn and build | Exit checkpoint |
|---|---|---|
| [1 · System design](CHAPTER-01.md) | Trace A → B → C through the JVM and PostgreSQL. Agree on boundaries, recovery guarantees, schema and dependency direction. | Explain why a crash before and after the B commit leads to different next tasks. |
| [2 · Project foundation](CHAPTER-02.md) | Convert the root to a Maven aggregator with Java 25 and Boot dependency management. Move existing core and Boot packages with their tests. Set up the five module dependencies from the LLD. | A root build passes existing checks. Core compiles without Boot. The imports resource is packaged in auto-configuration. |
| [3 · Domain and API](CHAPTER-03.md) | Define versioned plans, stable step IDs, run states, typed outcomes, policies, client and activity contracts. Preserve the M1 transition cases. | Trace success, stale outcome, exhausted failure and wait entry. Reject invalid definitions before a run starts. |
| [4 · Storage](CHAPTER-04.md) | Create migrations and Spring JDBC implementations for the five tables. Define the transaction boundary and lock order. Use real PostgreSQL in focused integration checks. | A failed write rolls back state and history together. Concurrent starts converge on one matching business key. |
| [5 · Execution engine](CHAPTER-05.md) | Build the coordinator, pure decisions, start and inspect paths, handler resolution, output handoff and finalization. Invoke one step under caller control. | One accepted completion writes the result, current state, event and next work together. Repeating it creates no extra task. |
| [6 · Task queue](CHAPTER-06.md) | Implement due selection, short claims, ownership, generation and lease predicates. | Competing claimers cannot acquire the same valid lease. A stale completion writes nothing. |
| [6.5 · Spring annotations](CHAPTER-06-5.md) | Discover workflow beans, validate ordered steps, bind typed inputs and pass saved results between methods. | A second Spring context can finish an annotated workflow using the first context’s saved output. |
| [7 · Worker runtime](CHAPTER-07.md) | Connect the claim loop, executor, bounded concurrency, renewals, backpressure and graceful stop. | One process drains eligible work without holding the claim transaction through handler calls. |
| [8 · Recovery](CHAPTER-08.md) | Add bounded retries, backoff, safe reclaim, receiver deduplication contract and review for uncertain effects. | Repeat the B crash experiment. Verify independent effects and attempts separately. Restart during backoff. |
| [8.5 · Automatic idempotency](CHAPTER-08-5.md) | Wrap annotated Spring methods in JDBC receipt handling and cache external results. | Recover one committed credit after restart. Reuse the provider key after a lost response. |
| [9 · Long-running workflows](CHAPTER-09.md) | 9a · Persist waits and signals. 9b · Coordinate cancellation and compensation. 9c · Verify version compatibility and audited review resolution. | One winner per wait. Corrective work survives restart. An old execution never silently changes versions. |
| 10 · Boot distribution | Complete the starter, host DataSource integration, typed settings, bean overrides and lifecycle hooks. | A minimal Spring context discovers Chronos through the packaged dependency, runs work, shuts down and resumes against the same database. |
| 11 · Multiple replicas | Exercise two JVMs against one database. Verify claim fairness, expiry, rolling upgrades, capacity limits and database interruption. | Stop one replica during B. Surviving workers recover eligible work. A delayed stale result cannot advance the run. |
| 12 · Evidence and release | Publish queue and run metrics, contention profiles, reproducible failure scripts, API guide, versioning policy and measured benchmarks. | A new checkout reproduces an end-to-end run and a crash. Account for every submitted run and compare receiver receipts with task history. |

## Release boundaries

- **After Chapter 5** · One persisted step under explicit control. No unattended worker yet.
- **After Chapter 7** · Optional Spring worker with bounded concurrency, lease renewal and graceful shutdown.
- **After Chapter 8** · A single-process sequential engine with recovery for repeat-safe tasks.
- **After Chapter 9** · Durable signals and timers, cancellation, reverse cleanup and audited review.
- **After Chapter 10** · An installable embedded Boot starter.
- **After Chapter 12** · A documented portfolio release with measured limits.

## Next · Chapter 10

Verify that a separate Spring Boot application can install the starter, configure storage and resume work after restarting.
