package dev.chronos.engine;

import dev.chronos.engine.store.WorkflowStore.Invocation;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.lang.System.Logger.Level.WARNING;

/** One polling loop per slot. Only a free slot can take work out of PostgreSQL. */
public final class TaskWorker {

    private static final System.Logger log = System.getLogger(TaskWorker.class.getName());
    private final DefaultChronosClient client;
    private final long pollMillis;
    private final long heartbeatMillis;
    private final CountDownLatch stopping = new CountDownLatch(1);
    private volatile boolean aborted;
    private final ExecutorService slots;
    private final ScheduledThreadPoolExecutor heartbeats;

    public TaskWorker(DefaultChronosClient client, int concurrency, Duration pollInterval, Duration heartbeat) {
        this.client = client;
        pollMillis = pollInterval.toMillis();
        heartbeatMillis = heartbeat.toMillis();
        slots = Executors.newFixedThreadPool(concurrency, Thread.ofVirtual().name("chronos-slot-", 1).factory());
        heartbeats = new ScheduledThreadPoolExecutor(concurrency,
                Thread.ofVirtual().name("chronos-heartbeat-", 1).factory());
        heartbeats.setRemoveOnCancelPolicy(true);
        for (int i = 0; i < concurrency; i++) slots.execute(this::poll);
    }

    private void poll() {
        long backoff = 250;
        while (stopping.getCount() != 0) {
            long delay = pollMillis;
            try {
                long started = System.nanoTime();
                var task = client.reserveNext();
                if (task.isPresent()) {
                    // A slow claim or JVM pause can consume the lease before Java gets control.
                    var claim = task.get();
                    boolean slow = System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(heartbeatMillis);
                    if (!slow || client.renew(claim)) run(claim);
                    backoff = 250;
                    continue;
                }
                backoff = 250;
            } catch (RuntimeException ex) {
                if (aborted) return;
                // Spread reconnect attempts across replicas while the database is unavailable.
                delay = Math.max(pollMillis, ThreadLocalRandom.current().nextLong(backoff / 2, backoff + 1));
                backoff = Math.min(5_000, backoff * 2);
                // Do not log SQL parameters or blindly replay a failed completion.
                log.log(WARNING, "Worker cycle failed ({0}). Polling again after delay.", ex.getClass().getSimpleName());
            }
            try {
                if (stopping.await(delay, TimeUnit.MILLISECONDS)) return;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void run(Invocation task) {
        var lost = new AtomicBoolean();
        var renewal = heartbeats.scheduleWithFixedDelay(() -> renew(task, lost),
                heartbeatMillis, heartbeatMillis, TimeUnit.MILLISECONDS);
        try {
            client.execute(task, () -> aborted || lost.get());
        } catch (CancellationException ex) {
            if (!aborted && !lost.get()) throw ex;
        } finally {
            renewal.cancel(false);
        }
    }

    private void renew(Invocation task, AtomicBoolean lost) {
        boolean owned;
        try {
            owned = client.renew(task);
        } catch (RuntimeException ex) {
            // A connection failure is inconclusive. The next heartbeat can still succeed.
            log.log(WARNING, "Lease renewal failed for task {0}", task.context().operationId());
            return;
        }
        if (!owned) {
            // Only a definitive rejection invalidates this attempt. Never interrupt arbitrary user code.
            lost.set(true);
            log.log(WARNING, "Lease lost for task {0}. Discarding local result.", task.context().operationId());
            throw new CancellationException("Lease is no longer current");
        }
    }

    public void shutdown(Duration grace) {
        stopping.countDown(); // Wake idle slots immediately. Keep renewing running tasks.
        slots.shutdown();
        try {
            if (!slots.awaitTermination(grace.toMillis(), TimeUnit.MILLISECONDS)) {
                log.log(WARNING, "Chronos shutdown deadline reached. Interrupting active slots.");
                aborted = true;
                slots.shutdownNow();
            }
        } catch (InterruptedException ex) {
            aborted = true;
            slots.shutdownNow();
            Thread.currentThread().interrupt();
        } finally {
            heartbeats.shutdownNow();
        }
    }

    public boolean slotsStopped() {
        return slots.isTerminated();
    }
    
}
