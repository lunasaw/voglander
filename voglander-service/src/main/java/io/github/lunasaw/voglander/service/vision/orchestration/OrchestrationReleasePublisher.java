package io.github.lunasaw.voglander.service.vision.orchestration;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/** Small CAS publisher used by the POC and by isolated control-plane tests. */
public final class OrchestrationReleasePublisher {
    private final OrchestrationCompiler compiler;
    private final Map<String, Release> current = new ConcurrentHashMap<>();

    public OrchestrationReleasePublisher() {
        this(new OrchestrationCompiler());
    }

    public OrchestrationReleasePublisher(OrchestrationCompiler compiler) {
        this.compiler = Objects.requireNonNull(compiler);
    }

    public Release publish(String orchestrationId, long expectedRevision, String graphJson) {
        if (orchestrationId == null || orchestrationId.isBlank()) {
            throw new OrchestrationValidationException(OrchestrationErrorCode.ORCHESTRATION_GRAPH_INVALID,
                "orchestration id is required");
        }
        CompiledExecutionPlan plan = compiler.compile(graphJson);
        synchronized (current) {
            Release previous = current.get(orchestrationId);
            long actual = previous == null ? 0 : previous.revision();
            if (actual != expectedRevision) {
                throw new OrchestrationValidationException(OrchestrationErrorCode.ORCHESTRATION_RELEASE_CAS_CONFLICT,
                    "orchestration release revision changed");
            }
            Release next = new Release(orchestrationId, actual + 1, plan, Instant.now().toEpochMilli());
            current.put(orchestrationId, next);
            return next;
        }
    }

    public Release current(String orchestrationId) {
        return current.get(orchestrationId);
    }

    public record Release(String orchestrationId, long revision, CompiledExecutionPlan plan, long publishedAtMs) { }
}
