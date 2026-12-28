# Chronos
An embedded Spring Boot workflow engine under development.

**Chapter 3 complete.** [Follow the domain model and public API walkthrough](docs/CHAPTER-03.md). Chapter 4 adds persistent storage. The current Java prototype registers definitions and applies reported outcomes to immutable run snapshots. Workers, PostgreSQL persistence, automatic recovery and worker lifecycle integration remain planned.

[Chapter 2 tutorial](docs/CHAPTER-02.md) · [Functional and non-functional requirements](docs/REQUIREMENTS.md)

## Design references

1. [High-level design](docs/HLD.md) — follow one run through the host JVM and database.
2. [Low-level design](docs/LLD.md) — inspect class boundaries, the state machine, database keys and transaction rules.
3. [Decision log](docs/DECISIONS.md) — review trade-offs and direct upcoming choices.
4. [Chapter roadmap](docs/ROADMAP.md) — follow the implementation sequence and checkpoints.

## Inspect today's prototype

Use Java 25 and Maven. Run `mvn test` at the project root. A duplicate definition warning is expected during the negative startup check. There is no standalone server.

Open `chronos-core/src/main/java/dev/chronos/core/WorkflowRun.java`. Follow apply() from the current position through step validation to the returned snapshot. In JShell, run `jshell --class-path chronos-core/target/classes` after building and paste these lines.

```java
import dev.chronos.core.*;
import java.util.List;
var d = new WorkflowDefinition("D", List.of("A", "B", "C"));
var start = new WorkflowRun("R17", d, 0);
var afterA = start.apply(new StepOutcome.Success("A"));
afterA.nextStep()
var failed = afterA.apply(new StepOutcome.Failure("B", "timeout"));
failed.failureReason()
failed.nextStep()
/exit
```

The caller supplies the results. The design documents show how future workers will obtain those results from real handlers and commit them safely.
