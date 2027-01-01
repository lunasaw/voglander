package io.github.lunasaw.voglander.service.vision.python;

import io.github.lunasaw.voglander.client.vision.ImageAccessGrant;
import io.github.lunasaw.voglander.client.vision.PythonPluginExecutor;
import io.github.lunasaw.voglander.client.vision.PythonRuntimeSupervisor;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** Platform adapter for the first Python node. It validates both sides of the trust boundary. */
@Service
@EnableConfigurationProperties(VisionPythonRuntimeProperties.class)
@ConditionalOnProperty(prefix = "voglander.vision-runtime", name = "enabled", havingValue = "true")
public final class VisionPythonPluginExecutor implements PythonPluginExecutor {
    private static final String PLUGIN_ID = "lunasaw.yolo-person";
    private static final String VERSION = "1.0.0";
    private static final String DETECTOR_INSTANCE = "yolo-person-default";
    private static final Pattern SAFE_VALUE = Pattern.compile("[A-Za-z0-9_.-]{1,128}");
    private static final Set<String> OUTPUT_KEYS = Set.of("hasPerson", "confidence", "imageAssetRef", "observedAt");

    private final PythonWorkerTransport transport;
    private final PythonRuntimeSupervisor supervisor;
    private final TrustedPythonPluginCatalog catalog;
    private final VisionPythonRuntimeProperties properties;
    private final Clock clock;
    private final ConcurrentMap<String, AtomicBoolean> inFlight = new ConcurrentHashMap<>();
    // The local plugin has exactly one synchronous predictor. Keep ownership through stop(), so
    // a cancelled or timed-out job can never tear down another task's newly started worker.
    private final PythonWorkerControl worker;

    public VisionPythonPluginExecutor(PythonWorkerTransport transport, PythonRuntimeSupervisor supervisor,
                                      ObjectProvider<TrustedPythonPluginCatalog> catalog,
                                      VisionPythonRuntimeProperties properties) {
        this(transport, supervisor, catalog.getIfAvailable(TrustedPythonPluginCatalog::empty), properties, Clock.systemUTC());
    }

    /** Spring constructor keeps the outer runtime switch independent from the Python child switch. */
    @Autowired
    public VisionPythonPluginExecutor(ObjectProvider<PythonWorkerTransport> transport,
                                      ObjectProvider<PythonRuntimeSupervisor> supervisor,
                                      ObjectProvider<TrustedPythonPluginCatalog> catalog,
                                      VisionPythonRuntimeProperties properties) {
        this(transport.getIfAvailable(UnavailableTransport::new), supervisor.getIfAvailable(UnavailableSupervisor::new),
            catalog, properties);
    }

    public VisionPythonPluginExecutor(PythonWorkerTransport transport, PythonRuntimeSupervisor supervisor,
                                      TrustedPythonPluginCatalog catalog, VisionPythonRuntimeProperties properties, Clock clock) {
        this.transport = Objects.requireNonNull(transport);
        this.supervisor = Objects.requireNonNull(supervisor);
        this.worker = new PythonWorkerControl(supervisor);
        this.catalog = Objects.requireNonNull(catalog);
        this.properties = Objects.requireNonNull(properties);
        this.clock = Objects.requireNonNull(clock);
    }

    public PythonWorkerControl worker() { return worker; }

    public Optional<TrustedPythonPluginCatalog.TrustedPlugin> trusted(String instanceId) {
        if (!properties.isEnabled() || !DETECTOR_INSTANCE.equals(instanceId)
            || supervisor instanceof UnavailableSupervisor || transport instanceof UnavailableTransport) return Optional.empty();
        return catalog.findByInstanceId(instanceId).filter(plugin -> knownNodePin(plugin.pin()))
            .filter(plugin -> !(supervisor instanceof LocalPythonRuntimeSupervisor local)
                || local.supportsDetection(plugin.pin()));
    }

    /** Host-only hooks marking actual side effects, never sent to the worker. */
    private record RetryAdmission(TrustedPythonPluginCatalog.TrustedPlugin binding, Runnable beforeLaunch,
                                  Runnable beforeDispatch) { }

    public VisionNodeResult recompute(VisionNodeExecutionContext context, TrustedPythonPluginCatalog.TrustedPlugin binding,
                                     ImageAccessGrant grant, double confidenceMin, Runnable checkActive) {
        return recompute(context, binding, grant, confidenceMin, checkActive, () -> { }, () -> { });
    }

    public VisionNodeResult recompute(VisionNodeExecutionContext context, TrustedPythonPluginCatalog.TrustedPlugin binding,
                                     ImageAccessGrant grant, double confidenceMin, Runnable checkActive,
                                     Runnable beforeLaunch, Runnable beforeDispatch) {
        var admission = new RetryAdmission(binding, beforeLaunch, beforeDispatch);
        Duration remaining = Duration.between(clock.instant(), grant.expiresAt());
        if (remaining.toMillis() <= 0) return failure(VisionStableErrorCode.VISION_GRANT_EXPIRED);
        Duration timeout = properties.getJobTimeout();
        return perform(context, binding.pin(), grant.imageAssetRef(), grant, Map.of("confidenceMin", confidenceMin),
            remaining.compareTo(timeout) < 0 ? remaining : timeout, checkActive, admission);
    }

    @Override
    public VisionNodeResult execute(VisionNodeExecutionContext context, PythonWorkerTransport.PluginPin supplied,
                                    String imageAssetRef, ImageAccessGrant grant, Map<String, Object> params,
                                    Duration timeout) {
        return execute(context, supplied, imageAssetRef, grant, params, timeout, () -> { });
    }

    @Override
    public VisionNodeResult execute(VisionNodeExecutionContext context, PythonWorkerTransport.PluginPin supplied,
        String imageAssetRef, ImageAccessGrant grant, Map<String, Object> params, Duration timeout, Runnable checkActive) {
        return perform(context, supplied, imageAssetRef, grant, params, timeout, checkActive, null);
    }

    private VisionNodeResult perform(VisionNodeExecutionContext context, PythonWorkerTransport.PluginPin supplied,
        String imageAssetRef, ImageAccessGrant grant, Map<String, Object> params, Duration timeout, Runnable checkActive,
        RetryAdmission retry) {
        if (!properties.isEnabled()) return failure(VisionStableErrorCode.VISION_PYTHON_WORKER_UNAVAILABLE);
        if (context == null || supplied == null || !validAsset(imageAssetRef) || grant == null
            || !imageAssetRef.equals(grant.imageAssetRef()) || !grant.isValid(clock)
            || grant.fencingToken() != context.fencingToken()
            || timeout == null || timeout.isZero() || timeout.isNegative()) {
            return failure(grant != null && !grant.isValid(clock) ? VisionStableErrorCode.VISION_GRANT_EXPIRED
                : VisionStableErrorCode.VISION_PLUGIN_INPUT_INVALID);
        }
        var trusted = catalog.findByInstanceId(supplied.pluginInstanceId()).orElse(null);
        if (trusted == null || !samePin(supplied, trusted.pin()) || !knownNodePin(supplied)
            || retry != null && !retry.binding().equals(trusted)) {
            return failure(VisionStableErrorCode.VISION_PLUGIN_PIN_INVALID);
        }
        Map<String, Object> safeParams = normalizedParams(params);
        if (safeParams == null) return failure(VisionStableErrorCode.VISION_PLUGIN_INPUT_INVALID);
        String flightKey = context.taskId() + "\u0000" + context.frameId();
        var cancelled = new AtomicBoolean();
        if (inFlight.putIfAbsent(flightKey, cancelled) != null) return failure(VisionStableErrorCode.VISION_FRAME_BUSY);
        Runnable poll = () -> {
            if (cancelled.get()) throw new CancellationException();
            check(checkActive);
        };
        boolean acquired = false;
        try {
            long until = System.nanoTime() + timeout.toNanos();
            do {
                long remaining = until - System.nanoTime();
                if (remaining <= 0) return failure(VisionStableErrorCode.VISION_FRAME_BUSY);
                acquired = worker.predictor.tryLock(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(200)), TimeUnit.NANOSECONDS);
                if (!acquired) poll.run();
            } while (!acquired);
            if (cancelled.get()) return failure(VisionStableErrorCode.VISION_RUNTIME_REVOKED);
            if (!grant.isValid(clock)) return failure(VisionStableErrorCode.VISION_GRANT_EXPIRED);
            poll.run();
            if (catalog.findByInstanceId(supplied.pluginInstanceId()).filter(trusted::equals).isEmpty()) {
                return failure(VisionStableErrorCode.VISION_PLUGIN_PIN_INVALID);
            }
            if (!grant.isValid(clock)) return failure(VisionStableErrorCode.VISION_GRANT_EXPIRED);
            if (!worker.ensureStarted(trusted, retry == null ? null : () -> check(retry.beforeLaunch()))) {
                return failure(VisionStableErrorCode.VISION_PYTHON_WORKER_UNAVAILABLE);
            }
            if (!grant.isValid(clock)) return failure(VisionStableErrorCode.VISION_GRANT_EXPIRED);
            poll.run();
            var jobId = "job_" + java.util.UUID.randomUUID().toString().replace("-", "");
            // Launch and guard checks can consume most of the remaining original grant.
            if (retry != null) {
                Duration remaining = Duration.between(clock.instant(), grant.expiresAt());
                if (remaining.toMillis() <= 0) return failure(VisionStableErrorCode.VISION_GRANT_EXPIRED);
                if (remaining.compareTo(timeout) < 0) timeout = remaining;
            }
            long deadline = Math.addExact(clock.millis(), timeout.toMillis());
            if (retry != null) deadline = Math.min(deadline, grant.expiresAt().toEpochMilli());
            var job = new PythonWorkerTransport.PythonWorkerJob(jobId, context, trusted.pin(), imageAssetRef, grant,
                safeParams, deadline);
            PythonWorkerTransport.PythonWorkerResponse response;
            if (retry != null) check(retry.beforeDispatch());
            try {
                response = transport.execute(job, timeout, poll);
            } catch (CancellationException aborted) {
                worker.abort(trusted);
                throw aborted;
            }
            if (cancelled.get() || Thread.currentThread().isInterrupted()
                || response != null && !response.succeeded() && "TIMEOUT".equals(response.errorCode())) {
                worker.abort(trusted);
                if (cancelled.get()) return failure(VisionStableErrorCode.VISION_RUNTIME_REVOKED);
                return failure(VisionStableErrorCode.VISION_PYTHON_WORKER_TIMEOUT);
            }
            return validateResponse(response, imageAssetRef);
        } catch (CancellationException aborted) {
            if (aborted.getCause() instanceof RuntimeException signal) throw signal;
            return failure(VisionStableErrorCode.VISION_RUNTIME_REVOKED);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return failure(VisionStableErrorCode.VISION_RUNTIME_REVOKED);
        } catch (ArithmeticException | IllegalArgumentException error) {
            return failure(VisionStableErrorCode.VISION_PLUGIN_INPUT_INVALID);
        } catch (RuntimeException error) {
            return failure(VisionStableErrorCode.VISION_PYTHON_WORKER_UNAVAILABLE);
        } finally {
            if (acquired) worker.predictor.unlock();
            inFlight.remove(flightKey, cancelled);
        }
    }

    private static void check(Runnable hostCheck) {
        try {
            hostCheck.run();
        } catch (RuntimeException rejected) {
            // Preserve the exact host signal instead of mapping it to a Python provider error.
            var abort = new CancellationException();
            abort.initCause(rejected);
            throw abort;
        }
    }

    @Override
    public void cancel(String taskId, String frameId) {
        if (taskId == null || frameId == null) return;
        var cancelled = inFlight.get(taskId + "\u0000" + frameId);
        if (cancelled != null) cancelled.set(true);
    }

    private VisionNodeResult validateResponse(PythonWorkerTransport.PythonWorkerResponse response, String imageAssetRef) {
        if (response == null) return failure(VisionStableErrorCode.VISION_PYTHON_PROTOCOL_INVALID);
        if (!response.succeeded()) return failure(mapError(response.errorCode()));
        var output = normalizedOutput(response.output(), imageAssetRef, clock);
        return output == null ? failure(VisionStableErrorCode.VISION_PLUGIN_OUTPUT_INVALID) : VisionNodeResult.success(output);
    }

    // The UDS boundary must not return arbitrary worker fields. Validate custom transports here too.
    static Map<String, Object> normalizedOutput(Map<?, ?> output, String imageAssetRef, Clock clock) {
        if (output == null || !output.keySet().equals(OUTPUT_KEYS)
            || !(output.get("hasPerson") instanceof Boolean hasPerson)
            || !(output.get("confidence") instanceof Number number)
            || !imageAssetRef.equals(output.get("imageAssetRef"))
            || !(output.get("observedAt") instanceof String timestamp)) {
            return null;
        }
        double confidence = number.doubleValue();
        if (!Double.isFinite(confidence) || confidence < 0 || confidence > 1) return null;
        Instant observed;
        try {
            observed = Instant.parse(timestamp);
        } catch (java.time.format.DateTimeParseException invalid) {
            return null;
        }
        if (observed.isAfter(clock.instant().plusSeconds(30))) return null;
        return Map.of("hasPerson", hasPerson, "confidence", confidence,
            "imageAssetRef", imageAssetRef, "observedAt", observed.toString());
    }

    static String safeErrorCode(String code) {
        return mapError(code) == VisionStableErrorCode.VISION_PYTHON_WORKER_UNAVAILABLE ? "WORKER_UNAVAILABLE" : code;
    }

    private static VisionStableErrorCode mapError(String code) {
        if (code == null) return VisionStableErrorCode.VISION_PYTHON_PROTOCOL_INVALID;
        return switch (code) {
            case "GRANT_EXPIRED" -> VisionStableErrorCode.VISION_GRANT_EXPIRED;
            case "ASSET_NOT_READY" -> VisionStableErrorCode.VISION_ASSET_NOT_READY;
            case "ASSET_READ_FAILED" -> VisionStableErrorCode.VISION_ASSET_READ_FAILED;
            case "OUTPUT_INVALID" -> VisionStableErrorCode.VISION_PLUGIN_OUTPUT_INVALID;
            case "TIMEOUT" -> VisionStableErrorCode.VISION_PYTHON_WORKER_TIMEOUT;
            case "PROTOCOL_INVALID" -> VisionStableErrorCode.VISION_PYTHON_PROTOCOL_INVALID;
            case "PLUGIN_PIN_INVALID" -> VisionStableErrorCode.VISION_PLUGIN_PIN_INVALID;
            default -> VisionStableErrorCode.VISION_PYTHON_WORKER_UNAVAILABLE;
        };
    }

    private static VisionNodeResult failure(VisionStableErrorCode code) { return VisionNodeResult.failure(code, code.name()); }
    private static boolean validAsset(String value) { return value != null && SAFE_VALUE.matcher(value).matches(); }
    private boolean knownNodePin(PythonWorkerTransport.PluginPin pin) {
        return PLUGIN_ID.equals(pin.pluginId()) && VERSION.equals(pin.version())
            && DETECTOR_INSTANCE.equals(pin.pluginInstanceId()) && properties.getProfile().equals(pin.profile());
    }
    private static boolean samePin(PythonWorkerTransport.PluginPin a, PythonWorkerTransport.PluginPin b) {
        return a.pluginId().equals(b.pluginId()) && a.pluginInstanceId().equals(b.pluginInstanceId())
            && a.version().equals(b.version()) && a.bundleSha256().equals(b.bundleSha256())
            && a.profile().equals(b.profile()) && a.modelAssetId().equals(b.modelAssetId())
            && a.modelAssetSha256().equals(b.modelAssetSha256());
    }
    static Map<String, Object> normalizedParams(Map<String, Object> params) {
        if (params == null || params.isEmpty()) return Map.of("confidenceMin", 0.65d);
        if (!params.keySet().equals(Set.of("confidenceMin"))) return null;
        Object value = params.get("confidenceMin");
        if (!(value instanceof Number number)) return null;
        double confidence = number.doubleValue();
        return Double.isFinite(confidence) && confidence >= 0 && confidence <= 1 ? Map.of("confidenceMin", confidence) : null;
    }

    private static final class UnavailableTransport implements PythonWorkerTransport {
        @Override public PythonWorkerResponse execute(PythonWorkerJob job, Duration timeout) {
            return PythonWorkerResponse.failure("WORKER_UNAVAILABLE", "worker disabled");
        }
    }
    private static final class UnavailableSupervisor implements PythonRuntimeSupervisor {
        @Override public void start(PythonWorkerTransport.PluginPin plugin) { }
        @Override public boolean isReady(PythonWorkerTransport.PluginPin plugin) { return false; }
        @Override public void stop(PythonWorkerTransport.PluginPin plugin) { }
    }
}
