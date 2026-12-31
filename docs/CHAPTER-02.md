# Chapter 2 · Why did we create five Maven modules?

In the examples, `client` is the application’s `ChronosClient` and `driver` is the [ManualDriver](../chronos-core/src/main/java/dev/chronos/api/ManualDriver.java). Spring supplies both through the same engine bean.

We want a developer to add **one dependency** to a Spring application. Inside Chronos, we want to change a retry rule without starting Spring or PostgreSQL. We used Maven modules to make both possible.

A module is a group of code with its own build file and dependencies. All five modules run inside the same application. You deploy one Spring Boot app.

## What did we put where?

Follow a single call to `driver.tick(id)` through the project we have today.

| Module | Job in that call |
|---|---|
| [starter](../chronos-spring-boot-starter/pom.xml) | Brings the required libraries and PostgreSQL driver into the application. Its own JAR can be empty. |
| [autoconfigure](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/ChronosAutoConfiguration.java) | Gives Spring the instructions to construct the client and store. |
| [engine](../chronos-engine/src/main/java/dev/chronos/engine/DefaultChronosClient.java) | Asks for work, calls the Java method and sends its result to storage. |
| [storage-jdbc](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcWorkflowStore.java) | Reads and updates the PostgreSQL rows for this run. |
| [core](../chronos-core/src/main/java/dev/chronos/core/WorkflowRun.java) | Decides whether the result allows the run to advance. |

In this chapter we created the module boundaries and moved the existing Java rules and Spring configuration into them. Later chapters filled in the engine and storage code.

## 1 · Start at the root

Open the [root POM](../pom.xml). A POM is Maven's project description. The group ID identifies the project family, the artifact ID names one build output, and the version identifies a release or development snapshot.

```xml
<packaging>pom</packaging>
```

The root now builds a project description. Its two jobs are easy to confuse.

- **Aggregation** · The root lists five paths in `<modules>`. One command builds them together.
- **Inheritance** · Each child names `chronos-parent` in `<parent>`. This gives it the shared version, Java 21 settings and build defaults inherited from Spring Boot 4.1.1.

The root can do both jobs. To see the difference, compare the root's module list with the parent block in `chronos-core/pom.xml`.

## 2 · Follow one dependency

Open `chronos-engine/pom.xml`. The engine uses WorkflowRun, which lives in core.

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

## 3 · How does Spring find our library?

The application scans its own packages. Chronos lives in a different package, so we put the fully qualified name of our configuration class in the [Boot imports file](../chronos-spring-boot-autoconfigure/src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports). Boot reads that file from the dependency and loads our configuration.

That explains why adding the starter is enough to discover Chronos. The application still supplies its database and workflow beans.

## 4 · Verify the boundary

```sh
mvn clean verify
jdeps -s chronos-core/target/chronos-core-*.jar
jar tf chronos-spring-boot-autoconfigure/target/chronos-spring-boot-autoconfigure-*.jar
```

Maven clears generated output, compiles, runs checks and packages libraries. Expect six successful projects including the parent. At Chapter 2 the core JAR references only java.base. The auto-configuration JAR contains the Boot imports resource and ChronosAutoConfiguration.class.

The starter intentionally contains dependencies only. The duplicate workflow warning is from a test that deliberately registers an invalid configuration.

**Checkpoint** · If a new retry rule only needs an attempt count and policy, put the calculation in core. Put the decision to schedule work in engine and the SQL that saves its due time in storage.

[Requirements](REQUIREMENTS.md) · [Dependency diagram](LLD.md) · [Next · Model one run](CHAPTER-03.md)
