package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;

import io.github.lunasaw.voglander.client.domain.image.SnapshotContent;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager.Grant;
import io.github.lunasaw.voglander.service.image.CaptureStreamLease;

class VisionTemplatePreviewGrantTest extends VisionPipelineContractSupport {
    @Autowired VisionTemplateService templates;

    enum Window { CAPTURE, WORKER_POLL, BEFORE_RESPONSE }

    @ParameterizedTest
    @EnumSource(Window.class)
    void aRestoredPermissionCannotAuthorizeAnEarlierPreview(Window window) throws Exception {
        setupAssignments();
        var src = source(null);
        String device = src.getString("deviceId");
        String channel = src.getString("channelId");
        Runnable revokeAndRestore = () -> {
            templates.assign(1, releaseId, new Grant(31, device, channel, false, false));
            templates.assign(1, releaseId, new Grant(31, device, channel, true, false));
        };
        var sample = fixture("preview", "POST", PREVIEW);
        byte[] jpeg = Base64.getDecoder().decode(sample.getString("imageBase64"));
        var attempts = new AtomicInteger();
        var aborted = new AtomicInteger();
        var closed = new AtomicInteger();
        var lease = mock(CaptureStreamLease.class);
        when(lease.getNodeServerId()).thenReturn("test");
        when(lease.getSnapshotUrl()).thenReturn("rtsp://127.0.0.1/test");
        when(leases.acquire(any(), any())).thenReturn(lease);
        when(snapshots.capture(any())).thenAnswer(call -> {
            if (attempts.incrementAndGet() == 1) {
                if (window == Window.CAPTURE) revokeAndRestore.run();
            } else {
                // An unrelated grant and a review-only edit cannot interrupt continuous use.
                templates.assign(1, releaseId, new Grant(33, device, channel, true, false));
                templates.assign(1, releaseId, new Grant(31, device, channel, true, true));
            }
            return new SnapshotContent(new ByteArrayInputStream(jpeg), jpeg.length, Instant.now(), closed::incrementAndGet);
        });
        var jobRef = new AtomicReference<PythonWorkerTransport.PythonWorkerJob>();
        when(supervisor.isReady(any())).thenReturn(true);
        when(worker.execute(any(), any(), any())).thenAnswer(call -> {
            PythonWorkerTransport.PythonWorkerJob job = call.getArgument(0);
            jobRef.set(job);
            assertArrayEquals(jpeg, images.read(job.imageAssetRef(), job.grant()).bytes());
            if (attempts.get() == 1 && window != Window.CAPTURE) {
                revokeAndRestore.run();
                if (window == Window.WORKER_POLL) {
                    try {
                        call.<Runnable>getArgument(2).run();
                    } catch (CancellationException cancellation) {
                        aborted.incrementAndGet();
                        throw cancellation;
                    }
                }
            }
            return PythonWorkerTransport.PythonWorkerResponse.success(Map.of("hasPerson", sample.getBoolean("hasPerson"),
                "confidence", sample.getDouble("confidence"), "imageAssetRef", job.imageAssetRef(),
                "observedAt", Instant.ofEpochMilli(sample.getLongValue("observedTime")).toString()));
        });

        expect(write(PREVIEW, src), 31, "preview403", "POST", PREVIEW);
        assertEquals(window == Window.WORKER_POLL ? 1 : 0, aborted.get());
        if (window == Window.CAPTURE) {
            verifyNoInteractions(worker);
        } else {
            var prior = jobRef.get();
            assertNotNull(prior);
            assertThrows(IOException.class, () -> images.read(prior.imageAssetRef(), prior.grant()));
        }
        var current = exchange(write(PREVIEW, src), 31, 200).getJSONObject("data");
        sample.put("elapsedMs", current.get("elapsedMs"));
        assertEquals(sample, current);
        assertEquals(2, closed.get());
        verify(lease, times(2)).close();
        for (String table : List.of("tb_biz_task", "tb_vision_pipeline_state", "tb_vision_plugin_event", "tb_image_asset")) {
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
        }
    }
}
