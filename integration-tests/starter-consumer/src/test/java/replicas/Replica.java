package replicas;

import dev.chronos.api.ActivityContext;
import dev.chronos.boot.annotation.*;
import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Configuration;

/** A separate Spring Boot process using only the installed starter. EOF shuts down the context. */
public class Replica {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Host {}

    private static String node;
    private static Path gates;

    static String url() {
        return "jdbc:postgresql://127.0.0.1:" + Integer.parseInt(System.getenv("AUDIT_PORT")) + "/replicas";
    }

    public static void main(String[] args) throws Exception {
        node = args[0];
        gates = Path.of(args[1]);
        var boot = new SpringApplicationBuilder(Host.class, Safe.class, Unsafe.class);
        if (node.equals("a")) boot.sources(Legacy.class);
        try (var context = boot.run(
                "--spring.datasource.url=" + url() + "?ApplicationName=chronos-" + node,
                "--spring.datasource.username=" + (node.equals("a") ? "replica_a" : "postgres"),
                "--spring.datasource.hikari.maximum-pool-size=1",
                "--spring.datasource.hikari.connection-timeout=500",
                "--chronos.schema.initialize=false",
                "--chronos.worker.enabled=true",
                "--chronos.worker.concurrency=2",
                "--chronos.worker.poll-interval=50ms",
                "--chronos.worker.lease-duration=3s")) {
            Files.createFile(gates.resolve(node + ".ready"));
            System.in.read();
        }
    }

    @Workflow(name = "delivery", version = 1)
    static class Legacy {
        @Step(order = 1)
        public String send(String input) {
            return node;
        }
    }

    @Workflow(name = "delivery", version = 2)
    static class Safe {
        @Step(order = 1)
        @Retry(maxAttempts = 2)
        @Idempotent(mode = Idempotent.Mode.EXTERNAL)
        public String send(String input, ActivityContext ctx) throws Exception {
            // Simulated receiver: atomic create accepts each operation exactly once across JVMs.
            try {
                Files.createFile(gates.resolve("effect-" + ctx.operationId()));
                Files.createFile(gates.resolve(input + ".accepted-" + node));
            } catch (FileAlreadyExistsException duplicate) {
                // A replay can retrieve the same operation ID after a lost response.
            }
            return respond(input, ctx);
        }
    }

    @Workflow(name = "unsafe")
    static class Unsafe {
        @Step(order = 1)
        @Retry(maxAttempts = 2)
        public String send(String input, ActivityContext ctx) throws Exception {
            return respond(input, ctx);
        }
    }

    private static String respond(String input, ActivityContext ctx) throws IOException, InterruptedException {
        Files.writeString(gates.resolve(input + "." + ctx.attempt()), node + ":" + ctx.operationId(),
                StandardOpenOption.CREATE_NEW);
        if (ctx.attempt() == 1 && input.startsWith("hold-")) {
            long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            while (!Files.exists(gates.resolve(input + ".release"))) {
                if (System.nanoTime() >= deadline) throw new IllegalStateException("Test gate expired");
                Thread.sleep(25);
            }
        }
        return ctx.operationId().toString();
    }
}
