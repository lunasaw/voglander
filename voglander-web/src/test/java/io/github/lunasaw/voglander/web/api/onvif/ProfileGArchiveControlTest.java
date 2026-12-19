package io.github.lunasaw.voglander.web.api.onvif;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;

import static io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.ArchiveControl.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProfileGArchiveControlTest {
    @TempDir Path temp;
    private final ByteArrayOutputStream sent = spy(new ByteArrayOutputStream());
    private final Process worker = mock(Process.class);
    private final Runnable release = mock(Runnable.class);

    private void workerReplies(String messages) {
        when(worker.isAlive()).thenReturn(true);
        when(worker.getOutputStream()).thenReturn(sent);
        var responses = new ByteArrayInputStream(messages.getBytes(StandardCharsets.US_ASCII));
        when(worker.getErrorStream()).thenReturn(responses);
    }

    @Test
    void startupRequiresTheArchiveAndExplicitControlOptIn() throws Exception {
        String prefix = "voglander.onvif.cascade-archive.";
        var base = new ApplicationContextRunner().withUserConfiguration(OnvifCascadeArchiveSource.class)
            .withBean(OnvifRegistry.class, () -> mock(OnvifRegistry.class))
            .withBean(OnvifMedia.class, () -> mock(OnvifMedia.class))
            .withBean(OnvifNetwork.class, () -> mock(OnvifNetwork.class))
            .withBean(OnvifSoap.class, () -> mock(OnvifSoap.class))
            .withBean(OnvifCredentialBook.class, () -> mock(OnvifCredentialBook.class));
        base.withPropertyValues(prefix + "control-enabled=true").run(ctx ->
            assertTrue(ctx.getBeansOfType(OnvifCascadeArchiveSource.class).isEmpty()));
        var enabled = base.withPropertyValues(prefix + "enabled=true",
            prefix + "worker=" + Files.createFile(temp.resolve("worker.py")));
        enabled.run(ctx -> assertEquals(false, ReflectionTestUtils.getField(
            ctx.getBean(OnvifCascadeArchiveSource.class), "controlEnabled")));
        for (boolean active : new boolean[]{true, false}) {
            enabled.withPropertyValues(prefix + "control-enabled=" + active).run(ctx ->
                assertEquals(active, ReflectionTestUtils.getField(ctx.getBean(OnvifCascadeArchiveSource.class), "controlEnabled")));
        }
        enabled.withPropertyValues(prefix + "control-enabled=invalid").run(ctx -> assertNotNull(ctx.getStartupFailure()));
    }

    @Test
    void handshakeOnlyRetainsCommandPipeForExplicitV1Worker() throws Exception {
        byte[] settings = {42};
        workerReplies("PROFILE-G/1\nCONTROL\n");
        assertTrue(ProfileGArchiveControl.initialize(worker, settings, true));
        assertTrue(ProfileGArchiveControl.supported(worker));
        assertArrayEquals(new byte[]{42, 10}, sent.toByteArray());
        verify(sent, never()).close();
        sent.reset();
        workerReplies("PROFILE-G/1\nPLAYBACK\n");
        assertTrue(ProfileGArchiveControl.initialize(worker, settings, true));
        assertFalse(ProfileGArchiveControl.supported(worker));
        sent.reset();
        workerReplies("PROFILE-G/2\n");
        assertFalse(ProfileGArchiveControl.initialize(worker, settings, true));
        verify(sent).close();
        assertArrayEquals(settings, sent.toByteArray());
        sent.reset();
        workerReplies("PROFILE-G/1\nCONTROL\n");
        assertFalse(ProfileGArchiveControl.initialize(worker, settings, false));
        verify(sent, times(2)).close();
        assertArrayEquals(settings, sent.toByteArray());
    }

    @Test
    void sameCseqIsIdempotentAndDifferentSessionOrLateReplyCannotConfirmCommand() throws Exception {
        workerReplies("12 OK\n12 OK\n13 REJECTED\n14 UNSUPPORTED\n16 OK\n");
        var owned = new ProfileGArchiveControl(List.of(worker), 30, release, Runnable::run);
        var first = owned.execute(12, new Pause());
        assertEquals(Result.APPLIED, first.toCompletableFuture().get(1, TimeUnit.SECONDS));
        assertSame(first, owned.execute(12, new Pause()));
        assertEquals(Result.REJECTED, owned.execute(12, new Resume()).toCompletableFuture().join());
        assertEquals(Result.REJECTED, owned.execute(11, new Pause()).toCompletableFuture().join());
        assertEquals(Result.REJECTED, owned.execute(13, new Resume()).toCompletableFuture().join());
        assertEquals(Result.UNSUPPORTED, owned.execute(14, new Speed(2)).toCompletableFuture().join());
        assertEquals(Result.REJECTED, owned.execute(15, new Seek(7, 30)).toCompletableFuture().join());
        assertEquals("12 PAUSE\n13 RESUME\n14 SPEED 2.0\n15 SEEK 7 30\n", sent.toString(StandardCharsets.US_ASCII));
        when(worker.isAlive()).thenReturn(false);
        assertFalse(owned.active());
        assertEquals(Result.EXPIRED, owned.execute(17, new Pause()).toCompletableFuture().join());
    }

    @Test
    void byesCancelQueuedCommandsReleaseOnceAndRejectInFlightCompetition() {
        workerReplies("12 OK\n");
        var queue = new ArrayDeque<Runnable>();
        var owned = new ProfileGArchiveControl(List.of(worker), 30, release, queue::add);
        var pending = owned.execute(12, new Pause());
        assertTrue(owned.active());
        assertEquals(Result.BUSY, owned.execute(13, new Resume()).toCompletableFuture().join());
        assertSame(pending, owned.execute(12, new Pause()));
        assertEquals(1, queue.size());
        owned.run();
        owned.run();
        assertFalse(owned.active());
        assertEquals(Result.EXPIRED, pending.toCompletableFuture().join());
        queue.remove().run();
        assertEquals(0, sent.size());
        verify(release).run();
    }

    @Test
    void losingThePublisherOrCancellingBeforeRelayShutdownCannotCompleteAnotherControl() {
        workerReplies("12 OK\n");
        var publisher = mock(Process.class);
        when(publisher.isAlive()).thenReturn(true);
        var queue = new ArrayDeque<Runnable>();
        var owned = new ProfileGArchiveControl(List.of(worker, publisher), 30, release, queue::add);
        var first = owned.execute(12, new Pause());
        when(publisher.isAlive()).thenReturn(false);
        queue.remove().run();
        assertEquals(Result.EXPIRED, first.toCompletableFuture().join());
        assertFalse(owned.active());
        owned.cancel();
        verifyNoInteractions(release);
        assertEquals(0, sent.size());
        owned.run();
        owned.run();
        verify(release).run();
    }

    @Test
    void rejectsUnknownRepliesMissingAcknowledgementAndExhaustedExecutor() throws Exception {
        workerReplies("1 diagnostic\n");
        var owned = new ProfileGArchiveControl(List.of(worker), 30, release, Runnable::run);
        assertEquals(Result.REJECTED, owned.execute(1, new Pause()).toCompletableFuture().join());
        var full = new ProfileGArchiveControl(List.of(worker), 30, release, task -> {
            throw new RejectedExecutionException();
        });
        assertEquals(Result.BUSY, full.execute(2, new Pause()).toCompletableFuture().join());
        var silent = new ProfileGArchiveControl(List.of(worker), 30, release, task -> {});
        assertEquals(Result.REJECTED, silent.execute(3, new Pause()).toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertEquals("1 PAUSE\n", sent.toString(StandardCharsets.US_ASCII));
    }
}
