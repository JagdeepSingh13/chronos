package dev.chronos.api;

import java.util.Optional;
import java.util.UUID;

/** Drive execution without a worker. Empty means no Java method ran this poll. */
public interface ManualDriver {
    Optional<ChronosClient.RunView> tick(UUID runId);
    Optional<ChronosClient.RunView> tickNext();
}
