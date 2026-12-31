package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.util.Set;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.service.vision.orchestration.CanonicalJsonHasher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class VisionCanvasContractTest extends VisionCanvasSupport {
    @ParameterizedTest
    @ValueSource(strings = {"Partial", "Empty", "Isolated"})
    void incompleteSubgraphsReloadButCannotAdvance(String variant) throws Exception {
        read(CANVAS, draft, "draftCanvas");
        check(get(DRAFTS), 1, "draftsCanvasInitial", "GET", DRAFTS);
        save("saveCanvas" + variant);
        check(get(DRAFTS), 1, "draftsCanvasPartial", "GET", DRAFTS);
        read(CANVAS, draft, "draftCanvas" + variant);
        read(DETAIL, draft, "detailCanvasPartial");
        action(VALIDATE, 2, "validateDraft409");
        action(TRIAL, 2, "trialDraft409");
        action(PUBLISH, 2, "publishDraft409");
        assertTrue(jobs.isEmpty());
        assertEquals(initial, current);
        save("saveCanvasRepaired");
        read(CANVAS, draft, "draftCanvasRepaired");
        read(DETAIL, draft, "detailCanvasRepaired");
    }

    @Test
    void scalarSavePreservesTopologyLayoutAndIndependentThreshold() throws Exception {
        save("saveCanvas");
        read(DETAIL, draft, "draftSaved");
        var settings = data("saveCanvasSettings", "POST", SAVE);
        settings.keySet().retainAll(Set.of("templateName", "confidenceMin"));
        settings.put("expectedVersion", 2);
        check(write(SAVE, settings), 1, "saveCanvasSettings", "POST", SAVE);
        read(CANVAS, draft, "draftCanvasSettings");
        read(DETAIL, draft, "detailCanvasSettings");
    }

    @Test
    void removingDetectorRetainsLastThresholdWithoutRecreatingTheMissingNode() throws Exception {
        save("saveCanvas");
        var empty = input("saveCanvasEmpty");
        empty.put("expectedVersion", 2);
        exchange(write(CANVAS, empty), 1, 200);
        var read = exchange(get(DETAIL, draft), 1, 200).getJSONObject("data");
        assertEquals(data("draftSaved", "GET", DETAIL).get("confidenceMin"), read.get("confidenceMin"));
        var settings = data("saveCanvasSettings", "POST", SAVE);
        settings.keySet().retainAll(Set.of("templateName", "confidenceMin"));
        settings.put("expectedVersion", 3);
        exchange(write(SAVE, settings), 1, 200);
        var canvas = exchange(get(CANVAS, draft), 1, 200).getJSONObject("data");
        assertEquals(settings.get("templateName"), canvas.get("templateName"));
        assertFalse(canvas.getBooleanValue("complete"));
        assertTrue(canvas.getJSONArray("nodes").isEmpty());
        assertTrue(canvas.getJSONArray("edges").isEmpty());
        var page = exchange(get(DRAFTS), 1, 200).getJSONObject("data");
        assertEquals(settings.get("confidenceMin"), page.getJSONArray("items").getJSONObject(0).get("confidenceMin"));
        action(VALIDATE, 4, "validateDraft409");
    }

    @Test
    void legacyFourStepDraftStillPublishesAndReplaysAfterUpgrade() throws Exception {
        var settings = data("saveDraft", "POST", SAVE);
        settings.keySet().retainAll(Set.of("templateName", "confidenceMin"));
        settings.put("expectedVersion", 1);
        check(write(SAVE, settings), 1, "saveDraft", "POST", SAVE);
        action(VALIDATE, 2, "validateDraft");
        // P1's original trial fixture uses a synthetic graph digest. Pin the actual pre-canvas graph separately.
        var legacyHash = CanonicalJsonHasher.sha256(store.get(1, draft).graphJson());
        assertEquals("f054f7915b8d94792ade9ccf0b296381a99ac2b8bd51013fc59e552a2b9c03b3", legacyHash);
        bind(data("trialDraft", "POST", TRIAL).getJSONObject("trial").getString("graphSha256"), legacyHash);
        action(TRIAL, 3, "trialDraft");
        var reply = exchange(write(PUBLISH, JSONObject.of("expectedVersion", 4)), 1, 200);
        bind(data("publishDraft", "POST", PUBLISH).getString("publishedReleaseId"), current);
        assertEquals(expected("publishDraft", "POST", PUBLISH), reply);
        action(PUBLISH, 4, "publishDraft");
        read(DETAIL, draft, "draftPublished");
        var canvas = exchange(get(RELEASE, current), 1, 200).getJSONObject("data");
        assertEquals(4, canvas.getJSONArray("nodes").size());
        assertEquals(data("draftCanvas", "GET", CANVAS).get("edges"), canvas.get("edges"));
        assertEquals(settings.get("confidenceMin"), canvas.getJSONArray("nodes").getJSONObject(2)
            .getJSONObject("config").get("confidenceMin"));
        assertNull(store.get(1, draft).layoutJson());
        assertEquals(current, access.publish(1).releaseId());
    }
}
