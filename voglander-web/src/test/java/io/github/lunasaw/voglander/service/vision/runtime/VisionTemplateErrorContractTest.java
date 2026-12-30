package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.filter.CorsFilter;

import io.github.lunasaw.voglander.common.constant.Constants;

class VisionTemplateErrorContractTest extends VisionPipelineContractSupport {
    @BeforeEach
    void installApplicationFiltersAndCreateActiveTask() throws Exception {
        // WebApplicationContext supplies the registered MVC interceptors, including JwtAuthInterceptor.
        mvc = MockMvcBuilders.webAppContextSetup(context)
            .addFilters(context.getBean(CorsFilter.class),
                context.getBean("repeatableFilterRegistration", FilterRegistrationBean.class).getFilter(),
                context.getBean("traceFilterRegistration", FilterRegistrationBean.class).getFilter())
            .alwaysExpect(header().exists(Constants.X_TRACE_ID))
            .alwaysExpect(result -> {
                // A missing bearer must stop in preHandle, before controller binding or exception handling.
                if (result.getResponse().getStatus() == 401) assertNull(result.getResolvedException());
            }).build();
        setupAssignments();
        start();
        clearInvocations(auth);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"grants401", "grant401", "channels401", "preview401", "start401", "tasks401", "control401"})
    void missingBearerCannotUseQueryCredentials(String key) throws Exception {
        rejected(key, 0);
        verifyNoInteractions(auth);
    }

    @Test
    void disabledAccountCannotReadCatalog() throws Exception {
        assertEquals(1, db.update("UPDATE tb_user SET status=0 WHERE id=31"));
        rejected("templates403", 31);
    }

    @Test
    void operatorCannotRevokeAnAssignment() throws Exception {
        rejected("grant403", 31);
    }

    @Test
    void publishDoesNotReplaceARevokedOfficialRevision() throws Exception {
        assertEquals(1, db.update("UPDATE tb_vision_orchestration_revision SET revoked_at=CURRENT_TIMESTAMP WHERE revision_id=?",
            releaseId));
        rejected("publish409", 1);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"templates503", "publish503", "grants503", "grant503", "channels503", "start503",
        "tasks503", "control503"})
    void unavailableStorageFailsClosed(String key) throws Exception {
        // Fail a real lookup. The test transaction is isolated and rolls back both setup and DDL.
        // Publishing as administrator reads the revision even when no assignment exists.
        boolean publication = "publish503".equals(key);
        db.execute(publication ? "ALTER TABLE tb_vision_orchestration_revision RENAME TO unavailable_revision"
            : "ALTER TABLE tb_vision_template_grant RENAME TO unavailable_grants");
        try {
            long actor = switch (key) {
                case "templates503", "publish503", "grants503", "grant503" -> 1;
                default -> 31;
            };
            rejected(key, actor);
        } finally {
            db.execute(publication ? "ALTER TABLE unavailable_revision RENAME TO tb_vision_orchestration_revision"
                : "ALTER TABLE unavailable_grants RENAME TO tb_vision_template_grant");
        }
    }

    private void rejected(String key, long actor) throws Exception {
        // total_changes() is connection-local. Both probes share the enclosing SQLite test transaction.
        long before = changes();
        switch (key) {
            case "templates403", "templates503" -> check(get(TEMPLATES), actor, key, "GET", TEMPLATES);
            case "publish409", "publish503" -> check(post(PUBLISH), actor, key, "POST", PUBLISH);
            case "grants401", "grants503" -> check(get(GRANTS, releaseId), actor, key, "GET", GRANTS);
            case "grant401", "grant403", "grant503" ->
                check(write(GRANTS, fixture("revoke", "POST", GRANTS), releaseId), actor, key, "POST", GRANTS);
            case "channels401", "channels503" -> check(get(CHANNELS, releaseId), actor, key, "GET", CHANNELS);
            case "preview401" -> check(write(PREVIEW, source(null)), actor, key, "POST", PREVIEW);
            case "start401", "start503" -> check(write(TASKS, source("new-request")), actor, key, "POST", TASKS);
            case "tasks401", "tasks503" -> check(get(TASKS), actor, key, "GET", TASKS);
            case "control401", "control503" ->
                check(write(CONTROL, JSONObject.of("action", "STOP"), taskId), actor, key, "POST", CONTROL);
            default -> throw new AssertionError(key);
        }
        assertEquals(before, changes(), key);
        assertEquals("RUNNING", state());
        verifyNoInteractions(leases, snapshots, supervisor, worker);
    }

    private long changes() {
        return db.queryForObject("SELECT total_changes()", Long.class);
    }

    private void check(MockHttpServletRequestBuilder request, long actor, String key, String method, String path)
        throws Exception {
        if (actor == 0) request.queryParam("token", "actor1");
        // expect checks the exact method/path fixture, HTTP status, no-store and the complete JSON envelope.
        expect(request, actor, key, method, path);
    }
}
