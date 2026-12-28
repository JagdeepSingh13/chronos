# Chapter 2 · Build Chronos with Maven

**Goal** · Compile the workflow rules without Spring, then let Spring discover those rules when a host adds the library. Open the repository root in your IDE and follow the files in order.

## 1 · Start at the root

Open `pom.xml`. A POM is Maven's project description. The group ID identifies the project family, the artifact ID names one build output, and the version identifies a release or development snapshot.

```xml
<packaging>pom</packaging>
```

The root now builds a project description. Its two jobs are easy to confuse.

- **Aggregation** · The root lists five paths in `<modules>`. One command builds them together.
- **Inheritance** · Each child names `chronos-parent` in `<parent>`. This gives it the shared version, Java 25 settings and build defaults inherited from Spring Boot 4.1.1.

The root can do both jobs. To see the difference, compare the root's module list with the parent block in `chronos-core/pom.xml`.

## 2 · Follow one dependency

Open `chronos-engine/pom.xml`. The engine will need WorkflowRun, which lives in core.

```xml
<dependency>
  <groupId>dev.chronos</groupId>
  <artifactId>chronos-core</artifactId>
</dependency>
```

Where is the version? The root's `dependencyManagement` supplies it. A child still declares which libraries it uses. This keeps Spring and SQL off the core compile classpath.

**Try it** · From the project root, run the following command.

```sh
mvn -pl chronos-engine -am test
```

`-pl` selects the engine. `-am` also builds the projects it needs. Look for parent → core → engine in the build summary. Storage and Spring integration sit downstream, so Maven skips them.

## 3 · Find the code

| Open this module | What belongs here | Why it is separate |
|---|---|---|
| chronos-core | WorkflowRun, WorkflowDefinition, WorkflowRegistry and StepOutcome | Rules are usable without a Spring context. JUnit is test-only. |
| chronos-engine | Future coordinator and workers | Scheduling and execution can depend on the rules without knowing SQL. |
| chronos-storage-jdbc | Spring JDBC dependency and future PostgreSQL repositories | SQL and row mapping stay in one place. |
| chronos-spring-boot-autoconfigure | ChronosAutoConfiguration, Boot discovery file and integration checks | Spring can find the registry without scanning the host's packages. |
| chronos-spring-boot-starter | Dependencies on auto-configuration, storage, Boot JDBC and the runtime PostgreSQL driver | Consumers will add one dependency. |

Moving files changed their Maven module. Their Java package names stayed the same. Open `WorkflowRun.java` in core and follow its import in the Boot integration test.

## 4 · Verify the boundary

```sh
mvn clean verify
jdeps -s chronos-core/target/chronos-core-*.jar
jar tf chronos-spring-boot-autoconfigure/target/chronos-spring-boot-autoconfigure-*.jar
```

Maven clears generated output, compiles, runs checks and packages libraries. Expect six successful projects including the parent. At Chapter 2 the core JAR references only java.base. The auto-configuration JAR contains the Boot imports resource and ChronosAutoConfiguration.class.

Empty JAR warnings for engine and storage are expected until implementation begins. The starter intentionally contains dependencies only. The duplicate workflow warning is from a test that deliberately registers an invalid configuration.

**Checkpoint** · If a new retry rule only needs an attempt count and policy, put the calculation in core. Put the decision to schedule work in engine and the SQL that saves its due time in storage.

[Requirements](REQUIREMENTS.md) · [Dependency diagram](LLD.md) · [Chapter 3 plan](ROADMAP.md)
