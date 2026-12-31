package dev.chronos.boot.worker;

import dev.chronos.engine.DefaultChronosClient;
import dev.chronos.engine.TaskWorker;
import java.time.Duration;
import org.springframework.context.SmartLifecycle;

/** Spring starts the worker after bean initialization and stops it before the DataSource closes. */
public final class ChronosWorker implements SmartLifecycle {
    private static final Duration SHUTDOWN_GRACE = Duration.ofSeconds(20);

    private final DefaultChronosClient client;
    private final WorkerProperties settings;
    private volatile boolean running;
    private TaskWorker worker;

    public ChronosWorker(DefaultChronosClient client, WorkerProperties settings) {
        this.client = client;
        this.settings = settings;
    }

    @Override
    public synchronized void start() {
        if (running) return;
        if (worker != null && !worker.slotsStopped()) {
            throw new IllegalStateException("Previous Chronos worker is still stopping");
        }

        worker = new TaskWorker(client, settings.concurrency(), settings.pollInterval(), settings.heartbeatInterval());
        running = true;
    }

    @Override
    public synchronized void stop() {
        if (!running) return;

        running = false;
        worker.shutdown(SHUTDOWN_GRACE);
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
