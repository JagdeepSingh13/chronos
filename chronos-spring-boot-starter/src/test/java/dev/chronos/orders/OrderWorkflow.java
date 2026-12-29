package dev.chronos.orders;

import dev.chronos.api.ActivityContext;
import dev.chronos.api.RetryableStepException;
import dev.chronos.boot.annotation.FromStep;
import dev.chronos.boot.annotation.Retry;
import dev.chronos.boot.annotation.Step;
import dev.chronos.boot.annotation.Workflow;
import org.springframework.transaction.annotation.Transactional;

@Workflow(name = "order-receipts", version = 1)
public class OrderWorkflow {
    public record Order(String id, int quantity) {}
    public record Quote(int cents) {}
    public record Receipt(String orderId, int totalCents) {}

    public interface PricingService {
        int total(int quantity);
    }

    private final PricingService pricing;

    public OrderWorkflow(PricingService pricing) {
        this.pricing = pricing;
    }

    @Step(order = 1)
    @Transactional(readOnly = true)
    public Quote quote(Order order) {
        return new Quote(pricing.total(order.quantity()));
    }

    @Step(order = 2)
    @Retry(maxAttempts = 2, delay = "0s")
    public Receipt issue(Order order, @FromStep("quote") Quote quote, ActivityContext context) {
        // Simulate a service that explicitly refused the first attempt before any effect.
        if (context.attempt() == 1) throw new RetryableStepException("Service busy");
        return new Receipt(order.id(), quote.cents());
    }
}
