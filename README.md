# Chronos

Chronos runs one Java operation at a time and saves progress in PostgreSQL. The application tells it when to advance.

## Watch one run

With Java 25, Maven and Docker Desktop, run these from the repository root.

```sh
./db trace
./db trace retry
```

Each command starts a real Spring Boot test context and creates a fresh local run. A turns the input into uppercase. B reads A’s stored result. The retry version makes A fail once. Compare **index** (successful steps) with **revision** (committed changes).

## Watch two runs share the queue

Run `./db trace queue` to see Run 2 advance while Run 1 is locked. [Chapter 6](docs/CHAPTER-06.md) explains how `tickNext()` chooses work without a run ID.

## Read just three methods first

1. [DefaultChronosClient.execute](chronos-engine/src/main/java/dev/chronos/engine/DefaultChronosClient.java) takes a reserved task, calls Java, then saves the result.
2. [WorkflowRun.apply](chronos-core/src/main/java/dev/chronos/core/WorkflowRun.java) decides whether the position moves.
3. [JdbcWorkflowStore.commit](chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcWorkflowStore.java) saves that decision and creates the next task in one transaction.

[Follow the run through every file](docs/CODE-MAP.md) · [Spring setup](docs/CHAPTER-05.md) · [PostgreSQL setup](docs/CHAPTER-04.md)

## What's working

The client supports start, tick, tickNext, inspect and history. A tick runs at most one eligible handler on the caller's thread. A retry needs another tick. A wait can be saved but cannot yet resume. An abandoned five-minute lease has no automatic recovery. No standalone server is required.

Use `mvn test` for offline checks, `./db verify` for the full PostgreSQL suite and `./db stop` to stop the local database. The trace command uses the test host only. It never calls a business service.

## Reference for later

[Build](docs/CHAPTER-02.md) · [Domain](docs/CHAPTER-03.md) · [Target architecture](docs/HLD.md) · [Detailed design](docs/LLD.md) · [Requirements](docs/REQUIREMENTS.md) · [Decisions](docs/DECISIONS.md) · [Roadmap](docs/ROADMAP.md)
