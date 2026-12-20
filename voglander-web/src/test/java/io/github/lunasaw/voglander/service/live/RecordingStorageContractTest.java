package io.github.lunasaw.voglander.service.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateCommand;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateContext;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.TaskCancellationToken;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.RecordingArchiveManager;
import io.github.lunasaw.voglander.manager.manager.RecordingPlanManager;
import io.github.lunasaw.voglander.manager.manager.RecordingStorageManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.entity.RecordingArchiveDO;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;
import io.github.lunasaw.voglander.web.api.live.controller.RecordingStorageController;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionOperations;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

/** Voglander Apifox 6629203 / 6336767, 550062361–550062365, scenario 9186219, 2026-12-19T15:44:39Z. */
class RecordingStorageContractTest {
    private static final String DIGEST = "912b5e3814bc75ff1575ad1b3493c5f1b60d5b00e4e97290d85e3192ccd6a56f";
    private static final String BASE = "/api/v1/recording-storage/";
    private static final String NODE = "node-a";
    private static final String URL = BASE + NODE + "/";
    private static final String DEVICE = "34020000001320000001";
    private static final String CHANNEL = "34020000001320000002";
    private static final long DAY = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();
    private static final long NOW = Instant.parse("2026-03-01T00:00:00Z").toEpochMilli();
    private static final Path ROOT = Path.of("/mock/node-a");
    private static final Path STAGED = ROOT.resolve(".voglander-recording-quarantine/owned.mp4");
    private static final RecordingArchiveMount.Metadata ORIGINAL =
        new RecordingArchiveMount.Metadata(1000, 1024, "a".repeat(64));
    private final RecordingStorageFixture db = new RecordingStorageFixture();
    private final RecordingArchiveMount mount = mock(RecordingArchiveMount.class);
    private final RecordingStorageVolume volume = mock(RecordingStorageVolume.class);
    private final RecordingStorageVolume.Isolation isolation = mock(RecordingStorageVolume.Isolation.class);
    private final RecordingPlanManager plans = mock(RecordingPlanManager.class);
    private final MediaNodeManager nodes = mock(MediaNodeManager.class);
    private final UserManager users = mock(UserManager.class);
    private final AuthService auth = mock(AuthService.class);
    private final Clock clock = mock(Clock.class);
    private final LongTaskContext worker = mock(LongTaskContext.class);
    private final BizTaskCreateService queue = mock(BizTaskCreateService.class);
    private final List<TaskCreateCommand> submitted = new ArrayList<>();
    private final ObjectMapper json = new ObjectMapper();
    private RecordingArchiveFiles files;
    private RecordingArchiveDO eligible;
    private RecordingStorageTask task;
    private MockMvc mvc;
    private JsonNode samples;

    @BeforeEach
    void setup() throws Exception {
        try (var data = getClass().getResourceAsStream("/recording-storage/484.json")) {
            assertNotNull(data);
            byte[] bytes = data.readAllBytes();
            assertEquals(DIGEST, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
            samples = json.readTree(bytes);
        }
        when(auth.getUserByToken("contract-admin")).thenReturn(actor(1));
        when(auth.getUserByToken("contract-member")).thenReturn(actor(2));
        when(users.hasEnabledUserGrant(1L, "Media:Node:List")).thenReturn(true);
        when(users.hasEnabledUserGrant(1L, "Device:Cmd:Live")).thenReturn(true);
        when(clock.millis()).thenReturn(NOW);
        when(worker.heartbeat()).thenReturn(true);
        when(worker.cancellationToken()).thenReturn(mock(TaskCancellationToken.class));
        when(queue.createResult(any())).thenAnswer(call -> {
            submitted.add(call.getArgument(0));
            return null;
        });
        var props = new RecordingArchiveProperties();
        for (String name : List.of(NODE, "node-down")) {
            var node = new MediaNodeDTO();
            node.setId(NODE.equals(name) ? 9L : 10L);
            node.setEnabled(true);
            node.setServerId(name);
            when(nodes.getDTOByServerId(name)).thenReturn(node);
            props.getRoots().put(name, "/mock/" + name);
            props.getZones().put(name, "UTC");
        }
        files = new RecordingArchiveFiles(mount, nodes, props);
        when(mount.identity(ROOT)).thenReturn("volume-one");
        when(mount.identity(Path.of("/mock/node-down"))).thenThrow(new IOException("unmounted"));
        when(mount.inspect(any())).thenReturn(ORIGINAL);
        when(volume.space(ROOT)).thenReturn(new RecordingStorageVolume.Space(10_485_760, 6_291_456));
        when(volume.prepare(eq(ROOT), any(), any())).thenReturn(isolation);
        when(isolation.move()).thenReturn(STAGED);
        index();
        configure(false);
    }

    private static UserDTO actor(long id) {
        var user = new UserDTO();
        user.setId(id);
        user.setStatus(1);
        return user;
    }

    private void index() throws Exception {
        String stream = "plan_" + RecordingArchiveFiles.hash(NODE + "\n" + DEVICE + "\n" + CHANNEL).substring(0, 32)
            + "_" + "1".repeat(32);
        when(mount.entries(any())).thenAnswer(call -> {
            var path = call.getArgument(0, Path.class);
            if (path.endsWith("record-plan")) return Stream.of(stream);
            if (!path.endsWith("2026-01-01")) return Stream.empty();
            if (path.getParent().endsWith(stream)) {
                return Stream.of("2026-01-01-00-00-01-1.mp4", "2026-01-01-00-00-02-2.mp4", "2026-01-01-00-00-03-3.mp4");
            }
            return Stream.of("2026-01-01-00-00-04-4.mp4");
        });
        var scan = files.scan(files.source(NODE), DEVICE, CHANNEL, DAY, DAY + 600_000, NOW);
        assertTrue(scan.complete());
        assertEquals(4, scan.rows().size());
        new RecordingArchiveManager(db.archives).publish("review", NODE, DEVICE, CHANNEL, DAY, DAY + 600_000,
            scan.rows(), scan.complete());
        eligible = at(1);
        at(2).setProtectedUntil(NOW + 1);
        when(plans.containsClosedRun(eq(NODE), eq(9L), eq(DEVICE), eq(CHANNEL), eq(stream), eq(DAY + 1000), eq(DAY + 2000)))
            .thenReturn(true);
    }

    private RecordingArchiveDO at(int second) {
        return db.rows.values().stream().filter(r -> r.getStartedAt() == DAY + second * 1000L).findFirst().orElseThrow();
    }

    private void configure(boolean automatic) {
        var archives = new RecordingArchiveManager(db.archives);
        var policies = new RecordingStorageManager(db.policies, archives);
        var storage = new RecordingStorage(policies, archives, plans, users, files, mount, volume, automatic, clock);
        mvc = standaloneSetup(new RecordingStorageController(auth, storage))
            .addInterceptors(new JwtAuthInterceptor(auth)).build();
        task = new RecordingStorageTask(storage, policies, queue, TransactionOperations.withoutTransaction());
    }

    private void expect(MockHttpServletRequestBuilder request, String example) throws Exception {
        String expected = samples.required("responses").required(example).asText();
        int code = json.readTree(expected).required("code").asInt();
        var response = mvc.perform(request.with(r -> {
            r.setServletPath(r.getRequestURI());
            return r;
        })).andExpect(status().is(code == 0 ? 200 : code))
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)).andReturn().getResponse();
        assertEquals(json.readTree(expected), json.readTree(response.getContentAsString(StandardCharsets.UTF_8)));
    }

    private void read(String action, String example) throws Exception {
        expect(get(URL + action).header("Authorization", "Bearer contract-admin"), example);
    }

    private void write(String input, String expected) throws Exception {
        expect(put(URL + "policy").header("Authorization", "Bearer contract-admin").contentType(MediaType.APPLICATION_JSON)
            .content(samples.required("requests").required(input).asText()), expected);
    }

    private TaskCreateCommand schedule() throws Exception {
        configure(true);
        write("save", "automatic");
        task.submitDue();
        task.submitDue();
        assertEquals(1, submitted.size());
        var command = submitted.get(0);
        assertTrue(TaskConstant.isDomainOnly(command.taskType()));
        assertEquals(task.taskType(), command.taskType());
        task.validate(new TaskCreateContext(command.ownerType(), command.ownerId(), command.organizationId(),
            command.subjectType(), command.subjectId()), command.payload());
        return command;
    }

    @Test
    void disabledByDefault() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(RecordingStorageController.class, RecordingStorage.class,
                RecordingStorageTask.class, RecordingStorageVolume.class);
            context.refresh();
            assertTrue(context.getBeansOfType(RecordingStorageController.class).isEmpty());
            assertTrue(context.getBeansOfType(RecordingStorageTask.class).isEmpty());
        }
    }

    @Test
    void apifoxScenario() throws Exception {
        expect(get(URL + "capacity"), "401");
        // b3-484-denied submits the same JSON bytes as the later administrator save.
        expect(put(URL + "policy").header("Authorization", "Bearer contract-member").contentType(MediaType.APPLICATION_JSON)
            .content(samples.required("requests").required("save").asText()), "403");
        read("policy", "initial");
        expect(get(URL + "policy").header("Authorization", "Bearer contract-member"), "403");
        expect(get(BASE + "node-missing/capacity").header("Authorization", "Bearer contract-admin"), "404");
        expect(get(BASE + "node-down/capacity").header("Authorization", "Bearer contract-admin"), "503");
        read("capacity", "capacity");
        read("policy", "initial");
        write("invalid", "400");
        write("save", "save");
        write("stale", "409");
        read("policy", "save");
        read("preview", "preview");
        read("capacity", "capacity");
        read("cleanup", "idle");
        write("disable", "disabled");
        read("policy", "disabled");
        verify(volume, never()).prepare(any(), any(), any());
        verify(db.archives, never()).claimDeletion(any(), anyLong());
    }

    @Test
    void automaticPrunesOnlyOneClosedRun() throws Exception {
        var command = schedule();
        task.execute(worker, command.payload());
        read("cleanup", "success");
        task.execute(worker, command.payload());
        read("cleanup", "success");
        verify(isolation).delete();
        assertEquals("DELETED", eligible.getState());
        for (int i = 2; i <= 4; i++) assertEquals("ACTIVE", at(i).getState());
    }

    @Test
    void policyDisabledBeforeExecution() throws Exception {
        var command = schedule();
        write("disable", "disabled");
        task.execute(worker, command.payload());
        read("cleanup", "idle");
        read("policy", "disabled");
        verifyNoInteractions(isolation);
    }

    @Test
    void quarantineFingerprintMismatch() throws Exception {
        var command = schedule();
        when(mount.inspect(STAGED)).thenReturn(new RecordingArchiveMount.Metadata(1000, 1024, "b".repeat(64)));
        assertThrows(IllegalStateException.class, () -> task.execute(worker, command.payload()));
        read("cleanup", "failure");
        assertEquals("DELETING", eligible.getState());
        verify(isolation, never()).delete();
    }

    @Test
    void authorizationAndAmbiguousInput() throws Exception {
        expect(get(URL + "capacity").param("token", "contract-admin"), "401");
        expect(get(URL + "policy").header("Authorization", "Bearer contract-admin").param("nodeId", NODE), "400");
        when(users.hasEnabledUserGrant(1L, "Media:Node:List")).thenReturn(false);
        write("save", "403");
        when(users.hasEnabledUserGrant(1L, "Media:Node:List")).thenReturn(true);
        read("policy", "initial");
        read("cleanup", "idle");
        verifyNoInteractions(isolation);
    }

    @Test
    void protectedAndPartialResults() throws Exception {
        write("save", "save");
        when(db.archives.readers(eligible.getSegmentKey())).thenReturn(1);
        read("preview", "none");
        when(db.archives.readers(eligible.getSegmentKey())).thenReturn(0);
        eligible.setProtectedUntil(NOW + 1000);
        read("preview", "none");
        var unknown = new RecordingArchiveDO();
        unknown.setState("DELETING");
        unknown.setSegmentKey("f".repeat(64));
        db.rows.put(unknown.getSegmentKey(), unknown);
        read("capacity", "partial");
        verifyNoInteractions(isolation);
    }

    @Test
    void grantWonBeforeClaim() throws Exception {
        var command = schedule();
        read("preview", "preview");
        when(db.archives.readers(eligible.getSegmentKey())).thenReturn(0, 1);
        task.execute(worker, command.payload());
        read("preview", "none");
        assertEquals("ACTIVE", eligible.getState());
        assertNull(db.row.getPendingKey());
        verifyNoInteractions(isolation);
    }

    @Test
    void revokedDuringIsolation() throws Exception {
        var command = schedule();
        when(isolation.move()).thenAnswer(call -> {
            when(users.hasEnabledUserGrant(1L, "Device:Cmd:Live")).thenReturn(false);
            return STAGED;
        });
        assertThrows(IllegalStateException.class, () -> task.execute(worker, command.payload()));
        read("cleanup", "403");
        when(users.hasEnabledUserGrant(1L, "Device:Cmd:Live")).thenReturn(true);
        read("cleanup", "failure");
        verify(isolation, never()).delete();
    }

    @Test
    void changedMountHasNoInheritedAuthorization() throws Exception {
        var command = schedule();
        when(mount.identity(ROOT)).thenReturn("replaced");
        read("policy", "initial");
        assertThrows(IllegalStateException.class, () -> task.execute(worker, command.payload()));
        read("cleanup", "idle");
        when(mount.identity(ROOT)).thenReturn("volume-one");
        read("cleanup", "failure");
        verifyNoInteractions(isolation);
    }

    @Test
    void policyChangeCannotRaceDeletion() throws Exception {
        var command = schedule();
        when(isolation.move()).thenAnswer(call -> {
            write("disable", "409");
            read("policy", "automatic");
            return STAGED;
        });
        task.execute(worker, command.payload());
        read("cleanup", "success");
        write("disable", "disabled");
        read("cleanup", "success");
        verify(isolation).delete();
    }

    @Test
    void partitionFailsClosedOnUnknownResult() throws Exception {
        var command = schedule();
        doThrow(new IOException("unknown")).when(isolation).delete();
        assertThrows(IllegalStateException.class, () -> task.execute(worker, command.payload()));
        read("cleanup", "failure");
        task.execute(worker, command.payload());
        read("cleanup", "failure");
        verify(isolation).delete();
        assertEquals("DELETING", eligible.getState());
    }

    @Test
    void cancellationBeforeDelete() throws Exception {
        var command = schedule();
        when(isolation.move()).thenAnswer(call -> {
            when(worker.heartbeat()).thenReturn(false);
            return STAGED;
        });
        assertThrows(IllegalStateException.class, () -> task.execute(worker, command.payload()));
        read("cleanup", "failure");
        verify(isolation, never()).delete();
    }

    @Test
    void unsupportedIsolationReleasesClaimBeforeMove() throws Exception {
        var command = schedule();
        when(volume.prepare(eq(ROOT), any(), any())).thenThrow(new IOException("unsupported"));
        assertThrows(IllegalStateException.class, () -> task.execute(worker, command.payload()));
        read("cleanup", "failure");
        assertEquals("ACTIVE", eligible.getState());
        verifyNoInteractions(isolation);
    }

    @Test
    void scanResumesPastFirstPage() throws Exception {
        for (int i = 0; i < 32; i++) {
            var deleted = new RecordingArchiveDO();
            deleted.setState("DELETED");
            deleted.setSegmentKey("%064x".formatted(i));
            db.rows.put(deleted.getSegmentKey(), deleted);
        }
        var command = schedule();
        task.execute(worker, command.payload());
        verifyNoInteractions(isolation);
        assertEquals("%064x".formatted(31), db.row.getScanAfter());
        when(clock.millis()).thenReturn(NOW + 300_000);
        task.submitDue();
        assertEquals(2, submitted.size());
        task.execute(worker, submitted.get(1).payload());
        read("cleanup", "success");
        assertEquals("", db.row.getScanAfter());
        verify(isolation).delete();
    }

    @Test
    void expiredWorkerCannotDeleteOrLoseItsPin() throws Exception {
        var command = schedule();
        when(isolation.move()).thenAnswer(call -> {
            when(clock.millis()).thenReturn(NOW + 1_000_000);
            read("cleanup", "failure");
            task.submitDue();
            assertEquals(1, submitted.size());
            write("disable", "409");
            return STAGED;
        });
        assertThrows(IllegalStateException.class, () -> task.execute(worker, command.payload()));
        read("cleanup", "failure");
        verify(isolation, never()).delete();
        assertEquals("DELETING", eligible.getState());
    }
}
