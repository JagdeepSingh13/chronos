# Chapter 8.5 · Automatic idempotency

A worker credits ₹500 to a wallet. PostgreSQL commits. Before Chronos can mark the step complete, the JVM stops. The next worker sees an expired lease. How does it know the wallet already got the money?

**A receipt is a saved answer for one operation.** Chapter 8 put the receipt logic in a callback. Now Chronos wraps the Spring method for you.

## 1 · Write the step

Assume the application already has a wallet repository backed by Spring JDBC.

```java
@Step(order = 1)
@Retry(maxAttempts = 3)
@Idempotent
public void credit(Credit input) {
    wallets.credit(input.walletId(), input.amount());
}
```

- `@Retry` gives the step three attempts total, including the original.
- `@Idempotent` selects JDBC by default. Chronos saves the result in the same transaction as the credit. A void method saves an empty result.
- Without `@Retry`, the budget stays at one. An expired final attempt enters `REVIEW`, even if a receipt exists.

## 2 · Follow one attempt

[ChronosAutoConfiguration](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/ChronosAutoConfiguration.java) supplies a receipt helper from the application's single or primary DataSource. At startup [MethodActivity](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/workflow/MethodActivity.java) reads the annotation and marks the step eligible for crash replay.

```text
Claim task T and commit the lease
    ↓
Open a separate JDBC transaction
    Reserve receipt T
    Invoke the Spring method → credit ₹500
    Encode and save the result in receipt T
Commit the credit and receipt together
    ↓
Finish task T and advance the workflow
```

The task UUID stays the same across attempts. [JdbcIdempotency](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcIdempotency.java) uses it as the receipt's primary key. If two workers overlap, PostgreSQL makes the second insert wait for the first transaction to finish.

| When does execution stop? | What survives? | What a permitted retry does |
|---|---|---|
| Before receipt commit | Neither write | Calls the method again |
| After receipt commit, before finish | Credit and result | Returns the result without invoking the method |
| After finish | Completed step | Continues from the next step |

A `RetryableStepException` escapes the transaction before Chronos catches it. That order rolls back partial writes before scheduling another attempt. An unexpected exception still sends the run to review.

**JDBC boundary.** Use Spring JDBC on the same DataSource and thread. Keep the step short. Leave a pool connection available for lease renewal. An ordinary writable `@Transactional` step can join the transaction. Chronos rejects incompatible transaction settings on the step, but cannot inspect nested service code. Independent commits, other databases, asynchronous writes and HTTP requests fall outside this guarantee.

## 3 · Call a remote provider

```java
@Step(order = 2)
@Retry(maxAttempts = 3)
@Idempotent(mode = Idempotent.Mode.EXTERNAL)
public Receipt charge(Order order, ActivityContext ctx) {
    return payments.charge(order.amount(), ctx.operationId().toString());
}
```

Chronos checks its local receipt first. On a miss it calls the method outside the receipt transaction, then stores the successful response. If the provider charged the card but the response was lost, the next request carries the same key. **The provider must recognize that key and return the original result**, including for concurrent requests. Chronos requires the context parameter and cannot verify that the client forwards it. Keep the request stable across attempts. Leave `@Idempotent` off if the provider cannot deduplicate.

## 4 · Prove it

Run `./db trace idempotency`. [AutomaticIdempotencyTest.restart](../chronos-spring-boot-starter/src/test/java/dev/chronos/boot/AutomaticIdempotencyTest.java) commits a credit, deliberately skips finish, closes Spring and expires the test lease in a fresh context. The table permits duplicates. The test checks both the original random result and the total credited, ₹500. Chapter 8's `./db trace recovery` separately kills a child JVM.

**Upgrade from Chapter 8.** Rebuild workflow classes. Remove the old `idempotent` argument from `@Retry`. Choose the mode that matches the actual effect. Keep existing workflow versions on their original receiver contract and publish a new version when it changes. V2 already contains the receipt table. Keep receipts for the full replay window. A fresh workflow start has new task IDs, so keep using a business key for duplicate submissions.

[Previous · Recovery](CHAPTER-08.md) · [Next · Long-running workflows](CHAPTER-09.md) · [Roadmap](ROADMAP.md)
