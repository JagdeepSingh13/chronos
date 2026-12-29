# Chapter 1 · What problem are we solving?

Suppose you already have two Java services. One calculates a price. The other issues a receipt.

```java
var quote = pricing.quote(order);
return receipts.issue(order, quote);
```

If the JVM stops between these lines, the local variable disappears. Calling the whole method again could calculate a different price. What would the application need to remember to continue correctly?

## 1. Decide what survives a restart

We chose to record progress at method boundaries. For order O-42, the database should be able to tell us three things.

| Question | Answer after the first step commits |
|---|---|
| Which instructions are we following? | Version 1 of the receipt workflow |
| What already succeeded? | The quote step returned 750 cents |
| What can run next? | Issue the receipt using the saved quote |

The reusable list of steps is a **workflow definition**. Following that list for one order is a **run**. A **task** is one piece of work scheduled for that run. Trying the same task twice gives us two **attempts**.

## 2. Decide who owns each part

We chose an embedded library. Your Spring application already has the business services and knows how to construct them. Chronos can call those beans directly.

```text
Application  →  Chronos client  →  PostgreSQL stores the run and first task
Caller tick  →  claim a task    →  call a Spring method
             →  save the outcome and schedule the next task together
```

Why store the queue in PostgreSQL too? Imagine saving the quote and crashing before publishing a message to issue the receipt. The order would have a price but no pending work. A single database transaction lets both writes succeed or roll back together. A team using Kafka would still need to coordinate those writes and track progress for each order.

## 3. Draw the failure boundary

If the quote was committed, the next tick can load it. If the application dies after an external service issues a receipt but before Chronos saves the result, the database cannot tell whether that service acted. Retrying blindly could issue two receipts.

That distinction explains the design. We can protect workflow progress with transactions. Protecting an external effect also needs cooperation from the service that performs it.

## What we designed and what runs today

The [high-level design](HLD.md) shows the components. The [low-level design](LLD.md) describes their contracts and tables. Both include future work. [Chapter 7](CHAPTER-07.md) adds a worker that triggers steps automatically. Crash recovery comes later in the [roadmap](ROADMAP.md).

[Next · Why five Maven modules?](CHAPTER-02.md)
