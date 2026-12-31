package io.github.lunasaw.voglander.service.vision.runtime;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionOrchestrationRevisionMapper.Snapshot;
import org.junit.jupiter.api.Test;

class VisionCanvasRejectionTest extends VisionCanvasSupport {
    private void deny(long actor, int status, String draftId, String releaseId) throws Exception {
        check(get(CANVAS, draftId), actor, "draftCanvas" + status, "GET", CANVAS);
        check(get(RELEASE, releaseId), actor, "releaseCanvas" + status, "GET", RELEASE);
        check(post(CANVAS, draftId).contentType("application/json").content(input("saveCanvas").toJSONString()),
            actor, "saveCanvas" + status, "POST", CANVAS);
    }

    @Test
    void allThreeRoutesRequireAuthenticatedEnabledAdministratorAndHideFailures() throws Exception {
        deny(0, 401, draft, initial);
        deny(31, 403, draft, initial);
        deny(1, 400, "!", "!");
        deny(1, 404, initial, draft);
        when(templates.enabled(1)).thenReturn(0);
        deny(1, 403, draft, initial);
        when(templates.enabled(1)).thenThrow(new IllegalStateException("private storage diagnostic"));
        deny(1, 503, draft, initial);
        doReturn(1).when(templates).enabled(1);
        read(CANVAS, draft, "draftCanvas");
        assertNull(store.get(1, draft).layoutJson());
    }

    @Test
    void unreadableDraftCanvasReturnsUnavailableWithoutChangingStorage() throws Exception {
        var original = store.get(1, draft);
        for (String kind : List.of("zlm.getSnap", "yolo.person")) {
            // Exercise both the invalid node binding and unresolvable detector settings.
            String broken = original.graphJson().replace(kind, "event.reporter");
            assertNotEquals(original.graphJson(), broken);
            store.replaceGraph(draft, broken);
            rejectStoredCanvas(CANVAS, draft, "draftCanvas503");
        }
        store.replaceGraph(draft, original.graphJson());
        assertEquals(original, store.get(1, draft));
        read(CANVAS, draft, "draftCanvas");
    }

    @Test
    void mismatchedReleaseDigestReturnsUnavailableWithoutChangingStorage() throws Exception {
        var original = revisions.get(initial);
        assertNotEquals(original.graphSha(), original.planSha());
        revisions.put(initial, new Snapshot(original.owner(), original.templateId(), initial, original.revision(),
            original.graph(), original.planSha(), original.plan(), original.planSha()));
        rejectStoredCanvas(RELEASE, initial, "releaseCanvas503");
        revisions.put(initial, original);
        read(RELEASE, initial, "releaseCanvas");
    }

    private void rejectStoredCanvas(String path, String id, String binding) throws Exception {
        var before = store.get(1, draft);
        var releases = Map.copyOf(revisions);
        var pointer = current;
        read(path, id, binding);
        assertEquals(before, store.get(1, draft));
        assertEquals(releases, revisions);
        assertEquals(pointer, current);
        assertTrue(jobs.isEmpty());
    }

    private void reject(Consumer<JSONObject> mutation) throws Exception {
        var body = input("saveCanvas");
        mutation.accept(body);
        check(write(CANVAS, body), 1, "saveCanvas400", "POST", CANVAS);
    }

    @Test
    void rejectsUnsupportedNodesBadPortsCyclesMissingEndpointsBranchesAndMerges() throws Exception {
        reject(body -> body.getJSONArray("nodes").getJSONObject(0).put("kind", "other"));
        reject(body -> body.getJSONArray("nodes").getJSONObject(3).put("id", "person"));
        reject(body -> body.getJSONArray("nodes").getJSONObject(3).put("kind", "yolo.person"));
        reject(body -> body.getJSONArray("nodes").getJSONObject(3).put("plugin", body.get("templateName")));
        reject(body -> body.getJSONArray("nodes").add(body.getJSONArray("nodes").get(0)));
        reject(body -> body.getJSONArray("nodes").remove(3));
        reject(body -> body.getJSONArray("edges").add(body.getJSONArray("edges").get(0)));
        reject(body -> body.getJSONArray("edges").set(1, body.getJSONArray("edges").get(0)));
        reject(body -> body.getJSONArray("edges").getJSONObject(2).put("to", "person"));
        reject(body -> body.getJSONArray("edges").getJSONObject(3).put("to", "asset"));
        reject(body -> body.getJSONArray("edges").getJSONObject(0).put("to", "person"));
        reject(body -> body.getJSONArray("edges").getJSONObject(2).put("to", "publishEvent"));
        reject(body -> body.getJSONArray("edges").getJSONObject(3).put("from", "person"));
        reject(body -> body.getJSONArray("edges").getJSONObject(0).put("fromPort", "image"));
        reject(body -> body.getJSONArray("edges").getJSONObject(1).put("toPort", "result"));
        reject(body -> body.getJSONArray("edges").getJSONObject(2).put("plan", body.get("nodes")));
        reject(body -> body.getJSONArray("edges").getJSONObject(0).remove("toPort"));
        read(CANVAS, draft, "draftCanvas");
        assertNull(store.get(1, draft).layoutJson());
    }

    @Test
    void strictBindingPreservesByteLimitAndRejectsCoercionOrAdditionalFields() throws Exception {
        for (var extra : List.of("el", "script", "url", "plan", "graphJson", "id", "complete")) {
            reject(body -> body.put(extra, body.get("templateName")));
        }
        for (Object value : List.of(0, -1, 2147483648L, true, "1", new BigDecimal("1.0"))) {
            reject(body -> body.put("expectedVersion", value));
        }
        for (var name : List.of("", " start", "end　", "\ufeffname", "line\nline", "图".repeat(65))) {
            reject(body -> body.put("templateName", name));
        }
        for (Object invalid : List.of(-1, "0", false, new BigDecimal("1.0"))) {
            reject(body -> body.getJSONArray("nodes").getJSONObject(0).put("x", invalid));
        }
        reject(body -> body.getJSONArray("nodes").getJSONObject(0).put("x", 2401));
        reject(body -> body.getJSONArray("nodes").getJSONObject(0).put("y", 1601));
        reject(body -> body.getJSONArray("nodes").getJSONObject(3).remove("config"));
        reject(body -> body.getJSONArray("nodes").getJSONObject(3).getJSONObject("config").clear());
        reject(body -> body.getJSONArray("nodes").getJSONObject(0).getJSONObject("config").put("confidenceMin", 0));
        for (Object invalid : List.of(-1, new BigDecimal("1.0001"), true, "0.85")) {
            reject(body -> body.getJSONArray("nodes").getJSONObject(3).getJSONObject("config").put("confidenceMin", invalid));
        }
        var text = input("saveCanvas").toJSONString();
        int offset = text.indexOf(JSON.toJSONString("confidenceMin"));
        int end = text.indexOf('}', offset);
        String duplicate = text.substring(0, end) + "," + text.substring(offset);
        String limit = text + "\n".repeat(8192 - text.getBytes(UTF_8).length);
        for (var invalid : List.of(duplicate, limit + "\n", text + text, text + ",")) {
            check(post(CANVAS, draft).contentType("application/json").content(invalid), 1, "saveCanvas400", "POST", CANVAS);
        }
        check(post(CANVAS, draft).contentType("text/plain").content(text), 1, "saveCanvas400", "POST", CANVAS);
        var malformed = text.getBytes(UTF_8);
        malformed[malformed.length / 2] = (byte) 0xff;
        check(post(CANVAS, draft).contentType("application/json").content(malformed), 1, "saveCanvas400", "POST", CANVAS);
        read(CANVAS, draft, "draftCanvas");
        check(post(CANVAS, draft).contentType("application/json").content(limit), 1, "saveCanvas", "POST", CANVAS);
        read(CANVAS, draft, "draftCanvasSaved");
    }

    @Test
    void layoutFailureRollsBackGraphVersionAndExistingProof() throws Exception {
        store.failLayout = true;
        check(write(CANVAS, input("saveCanvas")), 1, "saveCanvas503", "POST", CANVAS);
        read(CANVAS, draft, "draftCanvas");
        store.failLayout = false;
        save("saveCanvas");
        action(VALIDATE, 2, "validateDraft");
        action(TRIAL, 3, "trialCanvasPassed");
        var tested = store.get(1, draft);
        store.failLayout = true;
        var empty = input("saveCanvasEmpty");
        empty.put("expectedVersion", tested.version());
        check(write(CANVAS, empty), 1, "saveCanvas503", "POST", CANVAS);
        assertEquals(tested, store.get(1, draft));
        read(DETAIL, draft, "detailCanvasPassed");
        read(CANVAS, draft, "draftCanvasPassed");
    }

    @Test
    void concurrentWritersCannotOverwriteTheWinningVersion() throws Exception {
        var start = new CyclicBarrier(2);
        Callable<JSONObject> save = () -> {
            var request = write(CANVAS, input("saveCanvas")).header("Authorization", "Bearer actor1");
            start.await(10, TimeUnit.SECONDS);
            var result = mvc.perform(request).andReturn().getResponse();
            var body = JSON.parseObject(result.getContentAsString(UTF_8));
            assertEquals(result.getStatus() == 200 ? 0 : 409, body.getIntValue("code"));
            assertTrue(result.getStatus() == 200 || result.getStatus() == 409);
            return body;
        };
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(save);
            var second = pool.submit(save);
            var replies = List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
            assertTrue(replies.contains(expected("saveCanvas", "POST", CANVAS)));
            assertTrue(replies.contains(expected("saveCanvas409", "POST", CANVAS)));
        } finally {
            pool.shutdownNow();
        }
        check(write(CANVAS, input("saveCanvasStrict")), 1, "saveCanvas409", "POST", CANVAS);
        read(CANVAS, draft, "draftCanvasSaved");
    }

    @Test
    void reverseInputAndLayoutOnlyEditsPreserveRuntimeHashesAndClearTrial() throws Exception {
        var request = input("saveCanvas");
        Collections.reverse(request.getJSONArray("nodes"));
        Collections.reverse(request.getJSONArray("edges"));
        check(write(CANVAS, request), 1, "saveCanvas", "POST", CANVAS);
        action(VALIDATE, 2, "validateDraft");
        action(TRIAL, 3, "trialCanvasPassed");
        var prior = store.get(1, draft);
        var moved = input("saveCanvasAfterTrial");
        var first = moved.getJSONArray("nodes").getJSONObject(0);
        first.put("x", 2400);
        first.put("y", 1600);
        var saved = exchange(write(CANVAS, moved), 1, 200);
        assertEquals(first, saved.getJSONObject("data").getJSONArray("nodes").get(0));
        assertEquals(saved, exchange(get(CANVAS, draft), 1, 200));
        var after = store.get(1, draft);
        assertEquals(prior.graphJson(), after.graphJson());
        assertNotEquals(prior.layoutJson(), after.layoutJson());
        read(DETAIL, draft, "detailCanvasAfterTrial");
        action(PUBLISH, 4, "publishDraft409");
        action(TRIAL, 5, "trialDraft409");
    }
}
