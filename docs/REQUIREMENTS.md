# Chronos · v1 requirements

**Functional** describes what a caller can do. **Non-functional** describes the guarantees and constraints that should hold when the system does it. Each row includes an observable acceptance condition. Chapter numbers indicate where the complete behavior will be checked.

## Functional requirements

| ID | Behavior | Acceptance condition | Chapter |
|---|---|---|---|
| F01 | Register versioned workflows | Resolve the requested name and version and reject duplicate pairs or missing handlers. | 3, 10 |
| F02 | Start a run | Return a durable ID. An identical key and request return the same ID. Conflicting input is rejected. | 4–5 |
| F03 | Execute steps in order | A → B → C passes outputs forward. Stale or out-of-order results cannot advance the cursor. | 3, 5 |
| F04 | Inspect progress | Read the current position, status, failure and ordered history by ID after restart. | 4–5 |
| F05 | Schedule and claim work | Workers claim only due tasks, and unrelated runs can progress concurrently. | 6–7 |
| F06 | Retry failures | Persist the next eligible time, respect the retry budget and stop on permanent failure. | 8 |
| F07 | Recover interrupted work | Reclaim expired repeat-safe work. Park uncertain operations for review. | 8 |
| F08 | Wait and resume | A timer or matching signal can resume a wait once, including across a restart. | 9 |
| F09 | Cancel a run | Stop issuing forward tasks and resolve any in-flight effects before closing. | 9 |
| F10 | Compensate | Execute configured corrective steps in reverse order and recover interrupted cleanup. | 9 |
| F11 | Preserve definition versions | A run pinned to v1 still uses v1 after v2 deploys, or pauses if v1 is unavailable. | 9 |
| F12 | Embed through Spring Boot | A host adds the starter, registers handlers and supplies PostgreSQL. Schema preparation works with polling on or off. Startup and shutdown control workers. | 10–10.5 |
| F13 | Share work across replicas | A second JVM recovers eligible work after the first stops. | 12 |
| F14 | Diagnose failures | An operator can identify a stalled run and the last accepted transition using the API and metrics. | 13 |
| F15 | Author workflows using Spring annotations | Validate annotated methods at startup and restore a typed output after restarting the Spring context. | 6.5 |
| F16 | Protect annotated steps | Commit the JDBC effect and result together. Replay a saved result after restart. Reuse the operation ID for remote retries. | 8.5 |
| F17 | Reconcile uncertain effects | Reject stale review decisions and preserve the operator, evidence and decision in history. | 9 |
| F18 | Atomic host submission | On a supported shared Spring JDBC transaction a rollback leaves no run, event or task. Work becomes visible only after commit. | 10b, 11 |
| F19 | Unconfirmed delivery | A provider may have accepted a call even when all replies are lost. Unknown effects go to review before cleanup. | 10b, 11 |
| F20 | Validate reconciled output | A decision with an invalid typed result changes no state. Valid results remain readable after restart. | 10b |

## Non-functional requirements

| ID | Quality | How to verify | Chapter |
|---|---|---|---|
| N01 | Durability | Restart the JVM after each commit. All acknowledged progress remains available assuming PostgreSQL preserves the commit. | 4, 8 |
| N02 | Atomicity | Interrupt completion before enqueueing the next task. Neither the cursor change nor the partial result may commit. | 4–5 |
| N03 | Concurrency safety | A late worker with an expired or superseded claim cannot commit an outcome. | 6, 12 |
| N04 | Repeat safety | Every attempt uses the same logical operation ID. A cooperating receiver records one effect across a forced retry. | 8 |
| N05 | Resource bounds | Respect configured concurrency, release threads during durable waits and keep external calls outside database transactions. | 7, 9 |
| N06 | Maintainability | Build core independently. Its production code has no Spring or JDBC dependency. | 2 |
| N07 | Security and privacy | Require host authorization for management operations. Check logs and events for leaked secrets using marked inputs. | 10, 13–14 |
| N08 | Observability | Report queue age, retries, expired claims and completion latency. Keep run IDs out of metric labels. | 13 |
| N09 | Performance and scaling | Publish throughput, p50/p95/p99 latency and recovery time for one and two replicas under the same workload, with hardware and pool limits recorded. | 12, 15 |

**Chapter 10 status** · [The installed consumer](CHAPTER-10.md) verifies F12 and the three regression contracts F18–F20. Chapter 11 expands coverage to simultaneous host writes and interrupted commits.

**Current evidence** · The prototype checks registration and transition rules. Chapter 2 verifies N06. Chapter 4 covers concurrent starts, committed progress after restart and rollback on a failed next-task insert (F02, N01, N02) at the storage boundary. Chapter 5 verifies two-step output handoff, guarded completion and caller-driven retries. Chapter 6 verifies queue selection and stale completion rejection (F05, N03) with competing PostgreSQL connections. Chapter 6.5 checks annotated workflow discovery, proxy invocation, typed output handoff and retries across Spring contexts (F15). Chapter 7 tests bounded worker capacity, automatic retries, heartbeat ownership and shutdown with PostgreSQL (F05, F12, N03, N05). Chapter 8 checks a killed child JVM, receiver deduplication, stale results, retry deadlines across store restarts and live worker recovery (F06, F07, N01, N03, N04). Chapter 8.5 verifies JDBC rollback, replay across Spring contexts and a simulated lost provider response (F16). [Chapter 9](CHAPTER-09.md) exercises worker timers, duplicate delivery across restarts, deadline races, cancellation, cleanup recovery, incompatible plans and audited decisions (F08–F11, F17). Set performance thresholds after measuring a baseline. External effects require cooperation from the receiver.

[System design](HLD.md) · [Roadmap](ROADMAP.md)
