package io.github.lunasaw.voglander.service.vision.runtime;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.alibaba.fastjson2.JSON;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineStateMachine;
import io.github.lunasaw.voglander.client.domain.vision.VisionStateMutationResult.Status;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.service.image.ImageValidationService;
import io.github.lunasaw.voglander.service.vision.orchestration.CanonicalJsonHasher;
import io.github.lunasaw.voglander.service.vision.orchestration.CompiledExecutionPlan;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonRuntimeProperties;
import lombok.RequiredArgsConstructor;

/** No capture, asset persistence, task, checkpoint or event outbox is reachable from this fixed-input path. */
@Component
@RequiredArgsConstructor
@EnableConfigurationProperties(VisionTemplateTrial.Inputs.class)
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public final class VisionTemplateTrial {
    private final Inputs inputs;
    private final VisionTemplateInference inference;
    private final ImageValidationService validation;
    private final ImageProperties limits;
    private final VisionPythonRuntimeProperties runtime;

    @ConfigurationProperties(prefix = "voglander.vision-runtime.trial")
    public record Inputs(String emptyJpeg, String personJpeg) { }

    public record Sample(String sample, String sha256, boolean hasPerson, double confidence) { }
    public record Trial(boolean passed, String modelSha256, String graphSha256, List<Sample> samples,
                        List<String> events) { }

    private record Frame(String label, byte[] content, String digest) { }

    Trial run(String draftId, CompiledExecutionPlan plan, String modelSha, Runnable recheck) {
        long start = System.nanoTime();
        Runnable check = () -> {
            if (Thread.currentThread().isInterrupted() || System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(180)) {
                throw unavailable();
            }
            recheck.run();
        };
        Frame empty = read("EMPTY", inputs.emptyJpeg());
        Frame person = read("PERSON", inputs.personJpeg());
        String run = "vtrial_" + UUID.randomUUID().toString().replace("-", "");
        var state = new VisionPipelineStateMachine();
        state.acquireLease(run, 1);
        var samples = new ArrayList<Sample>();
        var events = new ArrayList<String>();
        long version = 0;
        for (Frame input : List.of(empty, person, empty)) {
            String frame = run + "_" + samples.size();
            var context = new VisionNodeExecutionContext(run, run, 1, frame, Instant.now(),
                new VisionNodeExecutionContext.Source("fixed", input.label()),
                new VisionNodeExecutionContext.Orchestration(draftId, plan.graphSha256()), 1, Set.of());
            var result = inference.observe(context, plan, input.content(), check);
            samples.add(new Sample(input.label(), input.digest(), result.hasPerson(), result.confidence()));
            var change = state.apply(run, "publishEvent", "personPresence", result.hasPerson(), version, 1,
                null, null, frame, result.observedAt());
            if (!change.accepted()) throw unavailable();
            version = change.state().version();
            if (change.status() == Status.CHANGED) events.add(result.hasPerson() ? "APPEARED" : "LEFT");
        }
        boolean passed = !samples.get(0).hasPerson() && samples.get(1).hasPerson() && !samples.get(2).hasPerson()
            && events.equals(List.of("APPEARED", "LEFT"));
        return new Trial(passed, modelSha, plan.graphSha256(), List.copyOf(samples), List.copyOf(events));
    }

    /** Re-read configured content both when accepting the observations and when promoting the exact tested version. */
    String proof(String id, int testedVersion, String validationDigest, Trial result) {
        var empty = read("EMPTY", inputs.emptyJpeg()).digest();
        var person = read("PERSON", inputs.personJpeg()).digest();
        var frames = result.samples();
        if (frames.size() != 3 || !empty.equals(frames.get(0).sha256()) || !person.equals(frames.get(1).sha256())
            || !empty.equals(frames.get(2).sha256())) throw VisionTemplateService.conflict();
        return CanonicalJsonHasher.canonicalHash(JSON.toJSONString(List.of(id, testedVersion, validationDigest, result)));
    }

    private Frame read(String label, String configured) {
        if (configured == null || configured.isBlank()) throw unavailable();
        try {
            var path = Path.of(configured);
            long max = Math.min(limits.getStorage().getMaxUploadBytes(), Math.min(runtime.getMaxImageBytes(), 10 * 1024 * 1024));
            if (!path.isAbsolute() || !path.equals(path.normalize()) || !Files.isRegularFile(path, NOFOLLOW_LINKS)
                || max <= 0 || Files.size(path) > max) throw unavailable();
            byte[] bytes;
            try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
                bytes = input.readNBytes((int) max + 1);
            }
            validation.inspect(new ByteArrayInputStream(bytes), bytes.length, "image/jpeg", max,
                limits.getCollection().getMaxPixels());
            return new Frame(label, bytes, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        } catch (IOException | NoSuchAlgorithmException | IllegalArgumentException | SecurityException | ServiceException failure) {
            throw unavailable();
        }
    }

    private static VisionRuntimeException unavailable() {
        return new VisionRuntimeException(VisionStableErrorCode.VISION_SOURCE_UNAVAILABLE);
    }
}
