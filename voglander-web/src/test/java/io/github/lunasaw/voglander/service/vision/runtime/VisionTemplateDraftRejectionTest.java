package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.nio.charset.StandardCharsets;
import java.util.List;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import io.github.lunasaw.voglander.web.filter.RepeatableFilter;

class VisionTemplateDraftRejectionTest extends VisionTemplateDraftSupport {
    private record Operation(String key, String path, JSONObject body) {
        String method() { return body == null ? "GET" : "POST"; }
        MockHttpServletRequestBuilder request(String id) {
            if (body == null) return get(path, id);
            return post(path, id).contentType(MediaType.APPLICATION_JSON).content(JSON.toJSONBytes(body));
        }
    }

    private List<Operation> actions() {
        return List.of(new Operation("drafts", DRAFTS, null), new Operation("draft", DETAIL, null),
            new Operation("copyDraft", DRAFTS, create("copyDraft", "request")), new Operation("saveDraft", SAVE, save(1)),
            new Operation("validateDraft", VALIDATE, version(1)), new Operation("trialDraft", TRIAL, version(1)),
            new Operation("publishDraft", RELEASE, version(1)));
    }

    @Test
    void allOperationsRequireEnabledAdministratorAndCheckUnknownResources() throws Exception {
        setupAssignments();
        String id = create("upgradeDraft");
        for (var op : actions()) {
            expect(op.request(id), 0, op.key() + "401", op.method(), op.path());
            expect(op.request(id), 31, op.key() + "403", op.method(), op.path());
            if (op.path().contains("{draftId}")) {
                expect(op.request("missing"), 1, op.key() + "404", op.method(), op.path());
                expect(op.request("invalid.id"), 1, op.key() + "400", op.method(), op.path());
            }
        }
        var missing = create("copyDraft", "different");
        missing.put("sourceReleaseId", "unknown");
        expect(write(DRAFTS, missing), 1, "copyDraft404", "POST", DRAFTS);
        for (String value : List.of("0", "-1", "101", "2147483648")) {
            expect(get(DRAFTS).param("pageSize", value), 1, "drafts400", "GET", DRAFTS);
        }
        expect(get(DRAFTS).param("pageNum", "0"), 1, "drafts400", "GET", DRAFTS);
        check(get(DETAIL, id), "draftUpgrade", "GET", DETAIL);
        db.update("UPDATE tb_user SET status=0 WHERE id=1");
        for (var op : actions()) expect(op.request(id), 1, op.key() + "403", op.method(), op.path());
        verifyNoInteractions(worker, snapshots);
    }

    @Test
    void strictJsonRejectsOversizeDuplicateCoercedAndClientOwnedFields() throws Exception {
        publish();
        String id = create("upgradeDraft");
        for (var op : actions()) {
            if (op.body() == null) continue;
            var bytes = VisionTemplateBoundaryContractTest.pad(op.body(), 8193);
            expect(op.request(id).content(bytes), 1, op.key() + "400", "POST", op.path());
            expect(op.request(id).contentType(MediaType.TEXT_PLAIN), 1, op.key() + "400", "POST", op.path());
            var extra = new JSONObject(op.body());
            extra.put("trial", fixture("trialDraft", "POST", TRIAL).get("trial"));
            expect(write(op.path(), extra, id), 1, op.key() + "400", "POST", op.path());
        }
        var valid = save(1);
        String json = valid.toJSONString();
        String field = JSON.toJSONString("expectedVersion");
        for (String malformed : List.of(json.replace(field, field + ":1," + field),
            json.replace(field, field + ":null," + field), json + json, json.replace("1,", "01,"),
            json.replace("}", ",}"), json.replace(field, field + ":1,\"\\u0065xpectedVersion\""),
            json.replace(field, "'expectedVersion'"), json.replace(field, "/* field */" + field))) {
            assertNotEquals(json, malformed);
            expect(post(SAVE, id).contentType(MediaType.APPLICATION_JSON).content(malformed.getBytes(StandardCharsets.UTF_8)),
                1, "saveDraft400", "POST", SAVE);
        }
        for (Object value : List.of(0, -1, 1.2, "1", true, 2147483648L)) {
            valid.put("expectedVersion", value);
            expect(write(SAVE, valid, id), 1, "saveDraft400", "POST", SAVE);
        }
        valid = save(1);
        for (Object value : List.of(-0.01, 1.01, "0.75", true)) {
            valid.put("confidenceMin", value);
            expect(write(SAVE, valid, id), 1, "saveDraft400", "POST", SAVE);
        }
        valid = save(1);
        for (String value : List.of("", " a", "a\u3000", "a\tb", "测".repeat(65))) {
            valid.put("templateName", value);
            expect(write(SAVE, valid, id), 1, "saveDraft400", "POST", SAVE);
        }
        for (String key : List.of("", "a b", "a".repeat(129))) {
            expect(write(DRAFTS, create("copyDraft", key)), 1, "copyDraft400", "POST", DRAFTS);
        }
        check(get(DETAIL, id), "draftUpgrade", "GET", DETAIL);
        check(post(SAVE, id).contentType(MediaType.APPLICATION_JSON).content(VisionTemplateBoundaryContractTest.pad(save(1), 8192)),
            "saveDraft", "POST", SAVE);
        String name = "𠀀".repeat(64);
        var bounds = save(2);
        bounds.put("templateName", name);
        bounds.put("confidenceMin", 0);
        var saved = exchange(write(SAVE, bounds, id), 1, 200).getJSONObject("data");
        assertEquals(name, saved.getString("templateName"));
        assertEquals(0, saved.getIntValue("confidenceMin"));
    }

    @Test
    void rawBodyLimitSurvivesTheApplicationRepeatableFilter() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(new RepeatableFilter()).build();
        publish();
        var copyRequest = create("copyDraft", "check-byte-count");
        byte[] bytes = VisionTemplateBoundaryContractTest.pad(copyRequest, 8193);
        bytes[8192] = '\n';
        expect(post(DRAFTS).contentType(MediaType.APPLICATION_JSON).content(bytes), 1, "copyDraft400", "POST", DRAFTS);
        check(get(DRAFTS), "draftsEmpty", "GET", DRAFTS);
    }

    @Test
    void unavailableDraftStorageUsesClosedErrorsOnEveryOperation() throws Exception {
        publish();
        String id = create("upgradeDraft");
        db.execute("ALTER TABLE tb_vision_template_draft RENAME TO unavailable_drafts");
        try {
            for (var op : actions()) expect(op.request(id), 1, op.key() + "503", op.method(), op.path());
        } finally {
            db.execute("ALTER TABLE unavailable_drafts RENAME TO tb_vision_template_draft");
        }
        check(get(DETAIL, id), "draftUpgrade", "GET", DETAIL);
        verifyNoInteractions(worker, snapshots);
    }

    @Test
    void conflictsAndUnconfiguredSamplesDoNotAdvanceTheDraft() throws Exception {
        publish();
        prepareUpgrade();
        expect(write(DRAFTS, create("copyDraft", "upgradeDraft")), 1, "copyDraft409", "POST", DRAFTS);
        expect(write(SAVE, save(1), upgrade), 1, "saveDraft409", "POST", SAVE);
        expect(write(VALIDATE, version(2), upgrade), 1, "validateDraft409", "POST", VALIDATE);
        expect(write(TRIAL, version(2), upgrade), 1, "trialDraft409", "POST", TRIAL);
        expect(write(TRIAL, version(3), upgrade), 1, "trialDraft503", "POST", TRIAL);
        expect(write(RELEASE, version(3), upgrade), 1, "publishDraft409", "POST", RELEASE);
        check(get(DETAIL, upgrade), "draftValidated", "GET", DETAIL);
        expect(get(TEMPLATES), 1, "templatesAdminFull", "GET", TEMPLATES);
        verifyNoInteractions(worker, snapshots);
    }
}
