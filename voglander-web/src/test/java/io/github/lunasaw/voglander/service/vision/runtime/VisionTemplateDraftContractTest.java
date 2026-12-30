package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Order;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import io.github.lunasaw.voglander.client.domain.image.ImageContent;
import io.github.lunasaw.voglander.client.domain.image.SnapshotContent;
import io.github.lunasaw.voglander.client.domain.vision.VisionStateMutationResult.Status;
import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport.PythonWorkerJob;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport.PythonWorkerResponse;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager;
import io.github.lunasaw.voglander.service.image.CaptureStreamLease;
import io.github.lunasaw.voglander.service.image.ImageStorageReconciliationService;
import io.github.lunasaw.voglander.service.vision.orchestration.CanonicalJsonHasher;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonRuntimeProperties;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class VisionTemplateDraftContractTest extends VisionTemplateDraftSupport {
    private static final String EVENTS = TASKS + "/{taskId}/events";
    private static final String ORIGINAL = EVENTS + "/{eventId}/original";

    @TempDir static Path samples;
    @Autowired VisionPythonRuntimeProperties runtime;
    @Autowired VisionPipelineBindings bindings;
    @MockitoSpyBean VisionTemplateManager templates;
    @MockitoSpyBean BizTaskManager commands;
    @MockitoBean ImageStorageService storage;
    @MockitoBean ImageStorageReconciliationService scheduledInventory;

    private final List<PythonWorkerJob> observed = new ArrayList<>();
    private byte[] empty;
    private byte[] person;
    private boolean detect = true;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("voglander.vision-runtime.trial.empty-jpeg", () -> samples.resolve("empty.jpg").toString());
        properties.add("voglander.vision-runtime.trial.person-jpeg", () -> samples.resolve("person.jpg").toString());
    }

    @BeforeEach
    void inputs() throws Exception {
        Path file = samples.resolve("empty.jpg");
        assertTrue(ImageIO.write(new BufferedImage(8, 6, BufferedImage.TYPE_INT_RGB), "jpeg", file.toFile()));
        empty = Files.readAllBytes(file);
        person = Base64.getDecoder().decode(fixture("preview", "POST", PREVIEW).getString("imageBase64"));
        Files.write(samples.resolve("person.jpg"), person);
        var sample = fixture("trialDraft", "POST", TRIAL).getJSONObject("trial");
        bind(sample.getString("modelSha256"), runtime.getModelAssetSha256());
        bind(sample.getJSONArray("samples").getJSONObject(0).getString("sha256"), sha(empty));
        bind(sample.getJSONArray("samples").getJSONObject(1).getString("sha256"), sha(person));
        when(supervisor.isReady(any())).thenReturn(true);
        when(worker.execute(any(), any(), any())).thenAnswer(call -> {
            PythonWorkerJob job = call.getArgument(0);
            observed.add(job);
            var image = images.read(job.imageAssetRef(), job.grant());
            boolean positive = java.util.Arrays.equals(image.bytes(), person);
            if (!positive) assertArrayEquals(empty, image.bytes());
            assertEquals(sha(image.bytes()), image.sha256());
            call.<Runnable>getArgument(2).run();
            return PythonWorkerResponse.success(Map.of("hasPerson", positive && detect,
                "confidence", positive && detect ? 0.91d : 0d, "imageAssetRef", job.imageAssetRef(),
                "observedAt", job.context().observedAt().toString()));
        });
    }

    @Test
    void independentCopySurvivesOfficialUpgradeAndPublishesItsOwnImmutableRoot() throws Exception {
        publish();
        check(get(DRAFTS), "draftsEmpty", "GET", DRAFTS);
        copy = create("copyDraft");
        check(get(DRAFTS), "draftsCopy", "GET", DRAFTS);
        upgrade = create("upgradeDraft");
        assertNotEquals(copy, upgrade);
        check(write(SAVE, save(1), upgrade), "saveDraft", "POST", SAVE);
        check(get(DRAFTS), "drafts", "GET", DRAFTS);
        var page = exchange(get(DRAFTS).param("pageSize", "1").param("pageNum", "2"), 1, 200).getJSONObject("data");
        assertEquals(2, page.getIntValue("total"));
        assertEquals(copy, page.getJSONArray("items").getJSONObject(0).getString("draftId"));
        check(write(VALIDATE, version(2), upgrade), "validateDraft", "POST", VALIDATE);
        trial();
        assertIsolated();
        String next = promote();
        var versions = check(get(DRAFTS), "draftsV2", "GET", DRAFTS);
        assertEquals(next, versions.getJSONArray("versions").getJSONObject(0).get("releaseId"));
        check(get(DETAIL, copy), "draftCopied", "GET", DETAIL);
        check(write(DRAFTS, create("copyDraft", "copyDraft")), "copyDraft", "POST", DRAFTS);
        assertEquals(exchange(get(DETAIL, upgrade), 1, 200),
            exchange(write(DRAFTS, create("upgradeDraft", "upgradeDraft")), 1, 200));
        expect(write(DRAFTS, create("copyDraft", "fresh")), 1, "copyDraft409", "POST", DRAFTS);
        var copyResult = publishCopy(copy);
        assertNotEquals(next, copyResult.getString("publishedReleaseId"));
        assertEquals(0.65, copyResult.getDoubleValue("confidenceMin"));
        assertEquals(1, copyResult.getIntValue("revision"));
        assertNotEquals("builtin-person-presence", copyResult.getString("templateId"));
        var catalog = exchange(get(TEMPLATES), 1, 200).getJSONObject("data").getJSONArray("items");
        assertEquals(3, catalog.size());
        assertEquals(copyResult.get("publishedReleaseId"), catalog.getJSONObject(2).get("releaseId"));
        assertEquals(copyResult.getString("templateName") + " v1", catalog.getJSONObject(2).get("templateName"));
        for (var job : observed.subList(3, 6)) assertEquals(0.65d, job.params().get("confidenceMin"));
        assertIsolated();
    }

    @Test
    void failedObservationsAreRecordedWhileTransportFailureAndSampleDriftCannotPublish() throws Exception {
        publish();
        prepareUpgrade();
        when(supervisor.isReady(any())).thenReturn(false);
        expect(write(TRIAL, version(3), upgrade), 1, "trialDraft503", "POST", TRIAL);
        check(get(DETAIL, upgrade), "draftValidated", "GET", DETAIL);
        when(supervisor.isReady(any())).thenReturn(true);
        detect = false;
        trial();
        expect(write(RELEASE, version(4), upgrade), 1, "publishDraft409", "POST", RELEASE);
        var revalidated = exchange(write(VALIDATE, version(4), upgrade), 1, 200).getJSONObject("data");
        assertEquals("VALIDATED", revalidated.get("state"));
        assertFalse(revalidated.containsKey("trial"));
        detect = true;
        var tested = exchange(write(TRIAL, version(5), upgrade), 1, 200).getJSONObject("data");
        assertEquals("TESTED", tested.get("state"));
        var file = samples.resolve("person.jpg");
        Files.write(file, empty);
        expect(write(RELEASE, version(6), upgrade), 1, "publishDraft409", "POST", RELEASE);
        Files.write(file, new byte[] { 0 });
        expect(write(RELEASE, version(6), upgrade), 1, "publishDraft503", "POST", RELEASE);
        assertEquals(tested, exchange(get(DETAIL, upgrade), 1, 200).getJSONObject("data"));
        var saved = exchange(write(SAVE, save(6), upgrade), 1, 200).getJSONObject("data");
        assertFalse(saved.containsKey("trial"));
        assertEquals("DRAFT", saved.get("state"));
        expect(write(RELEASE, version(7), upgrade), 1, "publishDraft409", "POST", RELEASE);
        expect(write(TRIAL, version(7), upgrade), 1, "trialDraft409", "POST", TRIAL);
        expect(get(TEMPLATES), 1, "templatesAdminFull", "GET", TEMPLATES);
        assertIsolated();
    }

    @Test
    void lateTrialCannotRestoreAuthorityOrOverwriteANewerSave() throws Exception {
        publish();
        prepareUpgrade();
        doAnswer(call -> {
            PythonWorkerJob job = call.getArgument(0);
            observed.add(job);
            db.update("UPDATE tb_user SET status=0 WHERE id=1");
            call.<Runnable>getArgument(2).run();
            throw new AssertionError("inactive administrator");
        }).when(worker).execute(any(), any(), any());
        expect(write(TRIAL, version(3), upgrade), 1, "trialDraft403", "POST", TRIAL);
        db.update("UPDATE tb_user SET status=1 WHERE id=1");
        check(get(DETAIL, upgrade), "draftValidated", "GET", DETAIL);
        doAnswer(call -> {
            PythonWorkerJob job = call.getArgument(0);
            observed.add(job);
            exchange(write(SAVE, save(3), upgrade), 1, 200);
            call.<Runnable>getArgument(2).run();
            throw new AssertionError("stale draft");
        }).when(worker).execute(any(), any(), any());
        expect(write(TRIAL, version(3), upgrade), 1, "trialDraft409", "POST", TRIAL);
        var current = exchange(get(DETAIL, upgrade), 1, 200).getJSONObject("data");
        assertEquals(4, current.getIntValue("version"));
        assertEquals("DRAFT", current.getString("state"));
        assertFalse(current.containsKey("trial"));
        assertEquals(2, observed.size());
        for (var job : observed) assertThrows(IOException.class, () -> images.read(job.imageAssetRef(), job.grant()));
        assertIsolated();
    }

    @Test
    void changedArtifactInvalidatesValidationAndTestEvidence() throws Exception {
        publish();
        prepareUpgrade();
        var digest = db.queryForObject("SELECT contract_sha256 FROM tb_vision_plugin_contract", String.class);
        db.update("UPDATE tb_vision_plugin_contract SET contract_sha256=?", "0".repeat(64));
        expect(write(TRIAL, version(3), upgrade), 1, "trialDraft409", "POST", TRIAL);
        expect(write(VALIDATE, version(3), upgrade), 1, "validateDraft409", "POST", VALIDATE);
        verifyNoInteractions(worker);
        db.update("UPDATE tb_vision_plugin_contract SET contract_sha256=?", digest);
        trial();
        db.update("UPDATE tb_vision_plugin_contract SET contract_sha256=?", "0".repeat(64));
        expect(write(RELEASE, version(4), upgrade), 1, "publishDraft409", "POST", RELEASE);
        check(get(DETAIL, upgrade), "draftTested", "GET", DETAIL);
        assertEquals(List.of(releaseId), db.queryForList("SELECT revision_id FROM tb_vision_orchestration_revision", String.class));
        assertIsolated();
    }

    @Test
    void managedCopyGetsIndependentPermissionsAndRunsUnderTemplateTaskRules() throws Exception {
        setupAssignments();
        copy = create("copyDraft");
        var published = publishCopy(copy);
        String copied = published.getString("publishedReleaseId");
        expect(get(GRANTS, copied), 1, "grantsEmpty", "GET", GRANTS);
        var request = source("copy-task");
        request.put("releaseId", copied);
        expect(write(TASKS, request), 31, "start403", "POST", TASKS);
        expect(write(GRANTS, fixture("grant", "POST", GRANTS), copied), 1, "grant", "POST", GRANTS);
        taskId = exchange(write(TASKS, request), 31, 200).getJSONObject("data").getString("taskId");
        var binding = bindings.verify("31", payload(taskId)).binding();
        assertEquals(copied, binding.release());
        assertEquals(published.getString("templateId"), binding.orchestration());
        assertEquals("VISION_PERSON_TEMPLATE", db.queryForObject("SELECT biz_key FROM tb_biz_task WHERE task_id=?",
            String.class, taskId));
        assertFalse(review.canReview(32, taskId));
        var upgradeRequest = create("upgradeDraft", "copy-upgrade");
        upgradeRequest.put("sourceReleaseId", copied);
        var second = exchange(write(DRAFTS, upgradeRequest), 1, 200).getJSONObject("data");
        var upgraded = publishCopy(second.getString("draftId"));
        assertEquals(published.getString("templateId"), upgraded.getString("templateId"));
        assertEquals(2, upgraded.getIntValue("revision"));
        assertEquals(copied, bindings.verify("31", payload(taskId)).binding().release());
        expect(get(GRANTS, upgraded.getString("publishedReleaseId")), 1, "grantsEmpty", "GET", GRANTS);
        control("STOP", 31, "control");
        expect(post(PUBLISH), 1, "publishAdmin", "POST", PUBLISH);
    }

    @Test
    void administratorCopyRemainsBoundAndChecksLiveAccessAfterUpgrade() throws Exception {
        setupAssignments();
        copy = create("copyDraft");
        String copied = publishCopy(copy).getString("publishedReleaseId");
        var request = source("admin-copy");
        request.put("releaseId", copied);
        taskId = exchange(write(TASKS, request), 1, 200).getJSONObject("data").getString("taskId");
        assertEquals(expected("start", "POST", TASKS), exchange(write(TASKS, request), 1, 200));
        var active = claim();
        assertEquals(Status.BASELINED, apply(active, "first", true, 0).status());
        var change = create("upgradeDraft", "admin-copy-upgrade");
        change.put("sourceReleaseId", copied);
        String id = exchange(write(DRAFTS, change), 1, 200).getJSONObject("data").getString("draftId");
        String current = publishCopy(id).getString("publishedReleaseId");
        assertNotEquals(copied, current);
        assertEquals(copied, bindings.verify("1", payload(taskId)).binding().release());
        expect(get(GRANTS, copied), 1, "grantsEmpty", "GET", GRANTS);
        expect(get(GRANTS, current), 1, "grantsEmpty", "GET", GRANTS);
        expect(get(CHANNELS, copied), 1, "channels403", "GET", CHANNELS);
        expect(get(CHANNELS, current), 1, "channels", "GET", CHANNELS);
        expect(write(TASKS, request), 1, "start", "POST", TASKS);
        assertTrue(review.canReview(1, taskId));
        var now = LocalDateTime.now();
        assertTrue(executions.renew(active.executionId(), active.token(), now, now.plusMinutes(1)));
        assertEquals(Status.CHANGED, apply(active, "last", false, 1).status());
        control("PAUSE", 1, "control");
        control("RESUME", 1, "control");
        db.update("UPDATE tb_user SET status=0 WHERE id=1");
        assertFalse(review.canReview(1, taskId));
        control("STOP", 1, "control403");
        assertFalse(executions.renew(active.executionId(), active.token(), now, now.plusMinutes(1)));
        assertFalse(apply(active, "late", true, 2).accepted());
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    void channelReadRejectsAnUpgradeAndNewHistoricalGrantDuringLookup() throws Exception {
        setupAssignments();
        var additional = fixture("grant", "POST", GRANTS);
        additional.put("channelId", "other");
        db.update("INSERT INTO tb_device_channel(device_id,channel_id,status,name) VALUES (?,'other',1,'other')",
            additional.getString("deviceId"));
        expect(get(CHANNELS, releaseId), 31, "channels", "GET", CHANNELS);
        prepareUpgrade();
        trial();

        // Commit both changes after the initial current-version check, before the real channel query.
        doAnswer(call -> {
            exchange(write(RELEASE, version(4), upgrade), 1, 200);
            assertFalse(templates.selectable(releaseId));
            exchange(write(GRANTS, additional, releaseId), 1, 200);
            var rows = (List<?>) call.callRealMethod();
            assertEquals(2, rows.size());
            return rows;
        }).when(templates).cameras(31, releaseId);
        expect(get(CHANNELS, releaseId), 31, "channels403", "GET", CHANNELS);
        verify(templates, times(2)).cameras(31, releaseId);
    }

    @Test
    void historicTaskKeepsItsBindingControlsAndEvidenceWhileNewWorkNeedsANewGrant() throws Exception {
        setupAssignments();
        start();
        expect(write(TASKS, source("admin-reuse")), 1, "start", "POST", TASKS);
        var active = claim();
        var before = payload(taskId);
        assertEquals(Status.BASELINED, apply(active, "first", true, 0).status());
        prepareUpgrade();
        trial();
        String next = promote();
        assertTrue(menu.canEnter(31));
        assertTrue(menu.canEnter(32));
        assertFalse(menu.canEnter(33));
        assertEquals(resolved("templatesHistoryUse", "GET", TEMPLATES), exchange(get(TEMPLATES), 31, 200));
        assertEquals(resolved("templatesHistoryReview", "GET", TEMPLATES), exchange(get(TEMPLATES), 32, 200));
        expect(get(TEMPLATES), 33, "templatesEmpty", "GET", TEMPLATES);
        expect(get(CHANNELS, releaseId), 31, "channels403", "GET", CHANNELS);
        expect(write(PREVIEW, source(null)), 31, "preview403", "POST", PREVIEW);
        expect(write(TASKS, source("fresh")), 31, "start403", "POST", TASKS);
        expect(get(CHANNELS, releaseId), 1, "channels403", "GET", CHANNELS);
        expect(write(PREVIEW, source(null)), 1, "preview403", "POST", PREVIEW);
        expect(write(TASKS, source("admin-new")), 1, "start403", "POST", TASKS);
        expect(write(TASKS, source("admin-reuse")), 1, "start", "POST", TASKS);
        var adminPage = exchange(get(TASKS), 1, 200).getJSONObject("data");
        assertEquals(1, adminPage.getIntValue("total"));
        assertEquals(1, adminPage.getJSONArray("items").size());
        var historical = adminPage.getJSONArray("items").getJSONObject(0);
        assertEquals(releaseId, historical.getString("releaseId"));
        assertTrue(historical.getBooleanValue("canControl"));
        assertTrue(historical.getBooleanValue("canReview"));
        control("PAUSE", 1, "control");
        verify(commands).pause(argThat(command -> "1".equals(command.getActorId()) && taskId.equals(command.getTaskId())));
        control("RESUME", 1, "control");
        assertEquals("31", db.queryForObject("SELECT owner_id FROM tb_biz_task WHERE task_id=?", String.class, taskId));
        expect(write(TASKS, source("one")), 31, "start", "POST", TASKS);
        verifyNoInteractions(leases, snapshots);

        assertEquals(before, payload(taskId));
        var original = bindings.verify("31", before);
        assertEquals(releaseId, original.binding().release());
        assertTrue(VisionTemplateGraph.detectorConfig(original.plan()).isEmpty());
        var now = LocalDateTime.now();
        assertTrue(executions.renew(active.executionId(), active.token(), now, now.plusMinutes(1)));
        control("PAUSE", 31, "control");
        var changed = apply(active, "last", false, 1);
        assertEquals(Status.CHANGED, changed.status());
        expect(get(TASKS), 31, "tasksPaused", "GET", TASKS);
        control("RESUME", 31, "control");
        expect(get(TASKS), 31, "tasks", "GET", TASKS);
        assertEvidence(changed.eventId());

        var startNext = source("for-new-release");
        startNext.put("releaseId", next);
        expect(write(TASKS, startNext), 31, "start403", "POST", TASKS);
        expect(write(GRANTS, fixture("grant", "POST", GRANTS), next), 1, "grant", "POST", GRANTS);
        assertEquals(resolved("templatesBothUse", "GET", TEMPLATES), exchange(get(TEMPLATES), 31, 200));
        String fresh = exchange(write(TASKS, startNext), 31, 200).getJSONObject("data").getString("taskId");
        assertNotEquals(taskId, fresh);
        var updated = bindings.verify("31", payload(fresh));
        assertEquals(next, updated.binding().release());
        assertEquals(0.75d, ((Number) VisionTemplateGraph.detectorConfig(updated.plan()).get("confidenceMin")).doubleValue());
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM tb_biz_task WHERE biz_key='VISION_PERSON_TEMPLATE'", Integer.class));
        assertPreview(next);
        grant("revoke");
        assertEquals("CANCELLING", state());
        assertEquals("RUNNING", db.queryForObject("SELECT state FROM tb_biz_task WHERE task_id=?", String.class, fresh));
        expect(write(TASKS, source("one")), 31, "start403", "POST", TASKS);
        control("RESUME", 31, "control403");
        grant("grant");
        assertFalse(executions.renew(active.executionId(), active.token(), now, now.plusMinutes(1)));
        assertFalse(apply(active, "late", true, 2).accepted());
        expect(get(CHANNELS, releaseId), 31, "channels403", "GET", CHANNELS);
        assertTrue(review.canReview(32, taskId));
        grant("revokeReview");
        assertTrue(review.canReview(1, taskId));
        expect(get(EVENTS, taskId), 32, "events403", "GET", EVENTS);
        expect(get(ORIGINAL, taskId, changed.eventId()), 32, "original403", "GET", ORIGINAL);
        grant("grantReview");
        assertTrue(review.canReview(32, taskId));
        assertFalse(review.canReview(32, fresh));
    }

    private JSONObject payload(String id) {
        return JSON.parseObject(db.queryForObject("SELECT payload FROM tb_biz_task WHERE task_id=?", String.class, id));
    }

    private void assertEvidence(String eventId) throws Exception {
        db.update("UPDATE tb_vision_asset_retention_request SET status='SUCCEEDED' WHERE task_id=?", taskId);
        db.update("UPDATE tb_image_asset SET retention_policy='EVENT_EVIDENCE',checksum=?,file_size=? WHERE owner_id=?",
            sha(person), person.length, taskId);
        when(storage.open("last")).thenAnswer(c -> new ImageContent(new ByteArrayInputStream(person), person.length));
        var page = exchange(get(EVENTS, taskId), 32, 200).getJSONObject("data");
        assertEquals(1, page.getIntValue("total"));
        var event = page.getJSONArray("items").getJSONObject(0);
        assertEquals(eventId, event.getString("eventId"));
        assertEquals(taskId, event.getString("taskId"));
        assertEquals("READY", event.getString("evidenceStatus"));
        var response = mvc.perform(get(ORIGINAL, taskId, eventId).header("Authorization", "Bearer actor32"))
            .andReturn().getResponse();
        assertEquals(200, response.getStatus());
        assertEquals("no-store", response.getHeader("Cache-Control"));
        assertEquals("image/jpeg", response.getContentType());
        assertArrayEquals(person, response.getContentAsByteArray());
        assertEquals(page, exchange(get(EVENTS, taskId), 1, 200).getJSONObject("data"));
        var original = mvc.perform(get(ORIGINAL, taskId, eventId).header("Authorization", "Bearer actor1"))
            .andReturn().getResponse();
        assertEquals(200, original.getStatus());
        assertEquals("no-store", original.getHeader("Cache-Control"));
        assertEquals("image/jpeg", original.getContentType());
        assertArrayEquals(person, original.getContentAsByteArray());
        for (long actor : List.of(31L, 33L)) {
            expect(get(EVENTS, taskId), actor, "events403", "GET", EVENTS);
            expect(get(ORIGINAL, taskId, eventId), actor, "original403", "GET", ORIGINAL);
        }
        verify(storage, times(2)).open("last");
    }

    private void assertPreview(String release) throws Exception {
        var lease = mock(CaptureStreamLease.class);
        when(lease.getNodeServerId()).thenReturn("test");
        when(lease.getSnapshotUrl()).thenReturn("rtsp://127.0.0.1/test");
        when(leases.acquire(any(), any())).thenReturn(lease);
        when(snapshots.capture(any())).thenAnswer(c -> new SnapshotContent(new ByteArrayInputStream(person),
            person.length, Instant.now(), () -> {}));
        var preview = source(null);
        preview.put("releaseId", release);
        assertTrue(exchange(write(PREVIEW, preview), 31, 200).getJSONObject("data").getBooleanValue("hasPerson"));
        assertEquals(4, observed.size());
        assertEquals(0.75d, observed.get(3).params().get("confidenceMin"));
        assertEquals(observed.get(0).context().orchestration().graphSha256(),
            observed.get(3).context().orchestration().graphSha256());
        verify(lease).close();
    }

    @Test
    @Order(Integer.MAX_VALUE)
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    void storageFailureAfterReleaseInsertLeavesTheTestedDraftAndPointerUntouched() throws Exception {
        publish();
        prepareUpgrade();
        trial();
        db.execute("""
            CREATE TRIGGER fail_promotion BEFORE UPDATE OF published_release_id ON tb_vision_template_draft
            BEGIN SELECT RAISE(ABORT,'test'); END
            """);
        try {
            expect(write(RELEASE, version(4), upgrade), 1, "publishDraft503", "POST", RELEASE);
            check(get(DETAIL, upgrade), "draftTested", "GET", DETAIL);
            expect(get(TEMPLATES), 1, "templatesAdminFull", "GET", TEMPLATES);
            assertEquals(List.of(releaseId), db.queryForList("SELECT revision_id FROM tb_vision_orchestration_revision",
                String.class));
        } finally {
            db.execute("DROP TRIGGER fail_promotion");
        }
        promote();
    }

    private void trial() throws Exception {
        String graph = db.queryForObject("SELECT graph_json FROM tb_vision_template_draft WHERE draft_id=?", String.class, upgrade);
        String hash = CanonicalJsonHasher.sha256(graph);
        bind(fixture("trialDraft", "POST", TRIAL).getJSONObject("trial").getString("graphSha256"), hash);
        check(write(TRIAL, version(3), upgrade), detect ? "trialDraft" : "trialFailed", "POST", TRIAL);
        check(get(DETAIL, upgrade), detect ? "draftTested" : "draftTrialFailed", "GET", DETAIL);
        assertEquals(List.of("EMPTY", "PERSON", "EMPTY"),
            observed.stream().map(job -> job.context().source().channelId()).toList());
        for (var job : observed) {
            assertEquals(hash, job.context().orchestration().graphSha256());
            assertEquals(0.75d, job.params().get("confidenceMin"));
            assertEquals("1.0.0", job.plugin().version());
            assertThrows(IOException.class, () -> images.read(job.imageAssetRef(), job.grant()));
        }
    }

    private String promote() throws Exception {
        var response = exchange(write(RELEASE, version(4), upgrade), 1, 200);
        String next = response.getJSONObject("data").getString("publishedReleaseId");
        assertTrue(next.matches("vrel_[a-f0-9]{32}"));
        assertNotEquals(releaseId, next);
        bind(fixture("publishDraft", "POST", RELEASE).getString("publishedReleaseId"), next);
        assertEquals(resolved("publishDraft", "POST", RELEASE), response);
        check(get(DETAIL, upgrade), "draftPublished", "GET", DETAIL);
        check(write(RELEASE, version(4), upgrade), "publishDraft", "POST", RELEASE);
        expect(write(SAVE, save(5), upgrade), 1, "saveDraft409", "POST", SAVE);
        var catalog = check(get(TEMPLATES), "templatesAdminFullV2", "GET", TEMPLATES);
        assertEquals(catalog.getJSONArray("items").getJSONObject(0), exchange(post(PUBLISH), 1, 200).getJSONObject("data"));
        expect(get(GRANTS, next), 1, "grantsEmpty", "GET", GRANTS);
        return next;
    }

    private JSONObject publishCopy(String id) throws Exception {
        exchange(write(VALIDATE, version(1), id), 1, 200);
        var tested = exchange(write(TRIAL, version(2), id), 1, 200).getJSONObject("data");
        assertEquals("TESTED", tested.get("state"));
        return exchange(write(RELEASE, version(3), id), 1, 200).getJSONObject("data");
    }

    private void assertIsolated() {
        verifyNoInteractions(leases, snapshots, storage);
        for (String table : List.of("tb_biz_task", "tb_biz_task_execution", "tb_vision_pipeline_task",
            "tb_vision_pipeline_state", "tb_vision_pipeline_checkpoint", "tb_vision_asset_retention_request",
            "tb_vision_pipeline_transition", "tb_vision_plugin_event", "tb_vision_plugin_event_outbox", "tb_image_asset")) {
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class), table);
        }
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
