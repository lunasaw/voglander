package io.github.lunasaw.voglander.web.api.business.zlm;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.github.lunasaw.voglander.intergration.wrapper.zlm.embedded.EmbeddedZlmProcess;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager;
import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager.Value;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.live.EmbeddedZlmService;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;
import org.junit.jupiter.api.*;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class EmbeddedZlmContractTest {
    private static final String URL = "/business-settings/embedded-zlm";
    private final RuntimeSettingsManager settings = mock(RuntimeSettingsManager.class);
    private final EmbeddedZlmProcess process = mock(EmbeddedZlmProcess.class);
    private final EmbeddedZlmProcess.Child child = mock(EmbeddedZlmProcess.Child.class);
    private final AuthService auth = mock(AuthService.class);
    private EmbeddedZlmService service;
    private MockMvc mvc;
    private Value saved;
    private String token = "Bearer admin";

    @BeforeEach
    void setup() throws Exception {
        var admin = new UserDTO();
        admin.setId(1L);
        admin.setStatus(1);
        when(auth.getUserByToken("admin")).thenReturn(admin);
        when(process.platform()).thenReturn("macos-arm64");
        when(process.supported()).thenReturn(true);
        when(process.launch(anyString())).thenReturn(child);
        when(child.alive()).thenReturn(true);
        when(child.healthy()).thenReturn(true);
        when(child.stop()).thenReturn(true);
        when(settings.read(any())).thenAnswer(call -> Optional.ofNullable(saved));
        when(settings.compareAndSet(any(), anyBoolean(), anyLong())).thenAnswer(call -> {
            saved = new Value(call.getArgument(1), call.<Long>getArgument(2) + 1, Instant.now());
            return Optional.of(saved);
        });
        start();
    }

    private void start() {
        service = new EmbeddedZlmService(settings, process);
        service.restore("http://127.0.0.1:9988");
        mvc = MockMvcBuilders.standaloneSetup(new EmbeddedZlmController(auth, service)).build();
    }

    @AfterEach void close() {
        service.shutdown();
    }

    private void expect(String scenario, String body) throws Exception {
        var expected = SharedApifox.response("page:BusinessSettings:zlm" + scenario, body == null ? "GET" : "PUT", URL);
        var request = body == null ? get(URL) : put(URL).contentType(MediaType.APPLICATION_JSON).content(body);
        mvc.perform(request.header("Authorization", token)).andExpect(status().is(expected.status()))
            .andExpect(header().string("Cache-Control", "no-store")).andExpect(content().json(expected.body(), true));
    }

    private void awaitState(String state) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!state.equals(service.read().state()) && System.nanoTime() < end) Thread.sleep(10);
        assertEquals(state, service.read().state());
    }

    private static final String ENABLE = "{\"enabled\":true,\"expectedVersion\":0}";
    private static final String DISABLE = "{\"enabled\":false,\"expectedVersion\":1}";

    @Test void oneProcessAndRestartRestore() throws Exception {
        expect("Default", null);
        expect("Enable", ENABLE);
        awaitState("RUNNING");
        expect("Running", null);
        expect("AlreadyRunning", ENABLE.replace("0", "1"));
        expect("VersionConflict", ENABLE);
        verify(process).launch(anyString());
        service.shutdown();
        assertTrue(saved.enabled());
        start();
        awaitState("RUNNING");
        verify(process, times(2)).launch(anyString());
        expect("Disable", DISABLE);
        awaitState("STOPPED");
        expect("Stopped", null);
        expect("AlreadyStopped", DISABLE.replace("1", "2"));
        verify(child, times(2)).stop();
        assertFalse(saved.enabled());
    }

    @Test void lateProbeCannotReviveStoppedProcess() throws Exception {
        var probing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(child.healthy()).thenAnswer(call -> {
            probing.countDown();
            return release.await(3, TimeUnit.SECONDS);
        });
        expect("Enable", ENABLE);
        assertTrue(probing.await(2, TimeUnit.SECONDS));
        expect("Starting", null);
        expect("Disable", DISABLE);
        expect("Stopping", null);
        release.countDown();
        awaitState("STOPPED");
    }

    @Test void unexpectedExitAndStopRetry() throws Exception {
        when(child.alive()).thenReturn(false);
        expect("Enable", ENABLE);
        awaitState("FAILED");
        expect("ProcessExited", null);
        when(child.alive()).thenReturn(true);
        expect("Enable", ENABLE.replace("0", "1"));
        awaitState("RUNNING");
        when(child.stop()).thenReturn(false, true);
        expect("Disable", DISABLE);
        awaitState("FAILED");
        expect("StopFailed", null);
        expect("Disable", DISABLE.replace("1", "2"));
        awaitState("STOPPED");
    }

    @Test void invalidRequestAndPermissions() throws Exception {
        for (String body : new String[]{ENABLE.replace("0", "-1"), ENABLE.replace("0", "0.5"),
                ENABLE.replace("0", "9007199254740992"), ENABLE.replace("true", "\"true\""),
                ENABLE.replace("}", ",\"path\":\"invalid\"}")}) expect("InvalidRequest", body);
        token = "Bearer guest";
        expect("ReadForbidden", null);
        expect("WriteForbidden", ENABLE);
        verify(settings, never()).compareAndSet(any(), anyBoolean(), anyLong());
    }

    @Test void rejectsUnsafeStartsWithoutSaving() throws Exception {
        when(process.supported()).thenReturn(false);
        when(process.platform()).thenReturn("linux-x86_64");
        when(process.packageIssue()).thenReturn("UNSUPPORTED_PLATFORM");
        when(process.preflight()).thenReturn("UNSUPPORTED_PLATFORM", "PORT_IN_USE", "BINARY_MISSING", "HOOK_DISABLED");
        expect("Unsupported", null);
        expect("UnsupportedWrite", ENABLE);
        expect("PortConflict", ENABLE);
        expect("MissingWrite", ENABLE);
        expect("Dependencies", ENABLE);
        verify(process, never()).launch(any());
        assertNull(saved);
    }

    @Test void storageErrorsNeverMasqueradeAsOff() throws Exception {
        doThrow(new IllegalStateException()).when(settings).compareAndSet(any(), anyBoolean(), anyLong());
        expect("WriteUnavailable", ENABLE);
        when(settings.read(any())).thenThrow(new IllegalStateException());
        expect("ReadUnavailable", null);
        verify(process, never()).launch(any());
    }

    @Test void automaticWhenUnconfiguredAndExplicitOffSurvivesRestart() throws Exception {
        when(process.enabledByDefault()).thenReturn(true);
        service.restore("http://127.0.0.1:9988");
        awaitState("RUNNING");
        assertTrue(service.read().enabled());
        assertEquals(0, service.read().version());
        assertNull(saved);
        service.save(false, 0);
        awaitState("STOPPED");
        service.shutdown();
        start();
        assertFalse(service.read().enabled());
        assertEquals("STOPPED", service.read().state());
        verify(process).launch(anyString());
    }

    @Test void startupConflictIsVisibleAndRetryable() throws Exception {
        when(process.enabledByDefault()).thenReturn(true);
        when(process.preflight()).thenReturn("PORT_IN_USE", (String) null);
        service.restore("http://127.0.0.1:9988");
        assertEquals("FAILED", service.read().state());
        assertEquals("PORT_IN_USE", service.read().reason());
        verify(process, never()).launch(anyString());
        service.save(true, 0);
        awaitState("RUNNING");
    }
}
