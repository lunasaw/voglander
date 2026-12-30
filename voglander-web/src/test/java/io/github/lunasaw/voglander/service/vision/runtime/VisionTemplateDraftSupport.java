package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.HashMap;
import java.util.Map;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

abstract class VisionTemplateDraftSupport extends VisionPipelineContractSupport {
    static final String DRAFTS = TEMPLATES + "/drafts";
    static final String DETAIL = DRAFTS + "/{draftId}/detail";
    static final String SAVE = DRAFTS + "/{draftId}/save";
    static final String VALIDATE = DRAFTS + "/{draftId}/validate";
    static final String TRIAL = DRAFTS + "/{draftId}/trial";
    static final String RELEASE = DRAFTS + "/{draftId}/publish";
    private final Map<String, String> substitutions = new HashMap<>();
    String upgrade;
    String copy;

    JSONObject create(String binding, String key) {
        var sample = fixture(binding, "POST", DRAFTS);
        return JSONObject.of("sourceReleaseId", releaseId, "mode", sample.getString("mode"), "idempotencyKey", key);
    }

    JSONObject save(int version) {
        var saved = fixture("saveDraft", "POST", SAVE);
        return JSONObject.of("expectedVersion", version, "templateName", saved.get("templateName"),
            "confidenceMin", saved.get("confidenceMin"));
    }

    JSONObject version(int value) {
        return JSONObject.of("expectedVersion", value);
    }

    String create(String key) throws Exception {
        var reply = exchange(write(DRAFTS, create(key, key)), 1, 200);
        var sample = fixture(key, "POST", DRAFTS);
        var data = reply.getJSONObject("data");
        String draftId = data.getString("draftId");
        assertTrue(draftId.matches("vdraft_[0-9a-f]{32}"));
        bind(sample.getString("draftId"), draftId);
        if ("COPY".equals(sample.get("mode"))) {
            assertTrue(data.getString("templateId").matches("vtpl_[0-9a-f]{32}"));
            bind(sample.getString("templateId"), data.getString("templateId"));
        }
        assertEquals(resolved(key, "POST", DRAFTS), reply);
        check(get(DETAIL, draftId), "COPY".equals(sample.get("mode")) ? "draftCopied" : "draftUpgrade",
            "GET", DETAIL);
        return draftId;
    }

    void prepareUpgrade() throws Exception {
        upgrade = create("upgradeDraft");
        check(write(SAVE, save(1), upgrade), "saveDraft", "POST", SAVE);
        check(get(DETAIL, upgrade), "draftSaved", "GET", DETAIL);
        check(write(VALIDATE, version(2), upgrade), "validateDraft", "POST", VALIDATE);
        check(get(DETAIL, upgrade), "draftValidated", "GET", DETAIL);
    }

    void bind(String fixture, String real) {
        assertNotNull(fixture);
        assertNotNull(real);
        String prior = substitutions.putIfAbsent(fixture, real);
        if (prior != null) assertEquals(prior, real);
    }

    JSONObject resolved(String key, String method, String path) {
        String raw = expected(key, method, path).toJSONString();
        for (var entry : substitutions.entrySet()) {
            raw = raw.replace(JSON.toJSONString(entry.getKey()), JSON.toJSONString(entry.getValue()));
        }
        return JSON.parseObject(raw);
    }

    JSONObject check(MockHttpServletRequestBuilder request, String key, String method, String path) throws Exception {
        var actual = exchange(request, 1, 200);
        assertEquals(resolved(key, method, path), actual, key);
        return actual.getJSONObject("data");
    }
}
