package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.util.Arrays;
import java.util.List;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequestWrapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.method.HandlerMethod;

import io.github.lunasaw.voglander.web.filter.RepeatableFilter;
import io.github.lunasaw.voglander.web.filter.RepeatedlyRequestWrapper;

class VisionTemplateBoundaryContractTest extends VisionPipelineContractSupport {
    @Test
    void publisherStillRequiresAnEmptyBodyAndAuthenticatesBeforeBinding() throws Exception {
        var input = fixture("grant", "POST", GRANTS);
        expect(write(PUBLISH, input), 0, "publish401", "POST", PUBLISH);
        expect(write(PUBLISH, input), 1, "publish400", "POST", PUBLISH);
        expect(post(PUBLISH).content(" "), 1, "publish400", "POST", PUBLISH);
        expect(get(TEMPLATES), 1, "templatesAdminEmpty", "GET", TEMPLATES);
        publish();
    }

    @Test
    void allTwelveIdentifierPositionsRejectPunctuationAndOverlengthWithoutWriting() throws Exception {
        setupAssignments();
        start();
        for (String bad : List.of("invalid.id", "a".repeat(129))) {
            expect(get(GRANTS, bad), 1, "grants400", "GET", GRANTS);
            expect(get(CHANNELS, bad), 31, "channels400", "GET", CHANNELS);
            expect(write(GRANTS, fixture("revoke", "POST", GRANTS), bad), 1, "grant400", "POST", GRANTS);
            expect(write(CONTROL, JSONObject.of("action", "STOP"), bad), 31, "control400", "POST", CONTROL);
            for (String field : List.of("deviceId", "channelId", "releaseId")) {
                if (!"releaseId".equals(field)) {
                    var grant = fixture("revoke", "POST", GRANTS);
                    grant.put(field, bad);
                    expect(write(GRANTS, grant, releaseId), 1, "grant400", "POST", GRANTS);
                }
                var input = source(null);
                input.put(field, bad);
                expect(write(PREVIEW, input), 31, "preview400", "POST", PREVIEW);
                input.put("idempotencyKey", "invalid");
                expect(write(TASKS, input), 31, "start400", "POST", TASKS);
            }
        }
        expect(get(GRANTS, releaseId), 1, "grantsBoth", "GET", GRANTS);
        expect(get(TASKS), 31, "tasksAccepted", "GET", TASKS);
        assertEquals("RUNNING", state());
        verifyNoInteractions(worker, snapshots);
    }

    @Test
    void fourJsonActionsCountEveryByteIncludingTrailingWhitespace() throws Exception {
        setupAssignments();
        start();
        var grant = fixture("revoke", "POST", GRANTS);
        var stop = JSONObject.of("action", "STOP");
        expect(post(GRANTS, releaseId).contentType(MediaType.APPLICATION_JSON).content(pad(grant, 8193)),
            1, "grant400", "POST", GRANTS);
        expect(post(PREVIEW).contentType(MediaType.APPLICATION_JSON).content(pad(source(null), 8193)),
            31, "preview400", "POST", PREVIEW);
        expect(post(TASKS).contentType(MediaType.APPLICATION_JSON).content(pad(source("extra"), 8193)),
            31, "start400", "POST", TASKS);
        expect(post(CONTROL, taskId).contentType(MediaType.APPLICATION_JSON).content(pad(stop, 8193)),
            31, "control400", "POST", CONTROL);
        assertEquals("RUNNING", state());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tb_vision_template_request", Integer.class));
        expect(get(GRANTS, releaseId), 1, "grantsBoth", "GET", GRANTS);
        expect(post(PREVIEW).contentType(MediaType.APPLICATION_JSON).content(pad(source(null), 8192)),
            32, "preview403", "POST", PREVIEW);
        expect(post(TASKS).contentType(MediaType.APPLICATION_JSON).content(pad(source("extra"), 8192)),
            31, "start", "POST", TASKS);
        expect(post(CONTROL, taskId).contentType(MediaType.APPLICATION_JSON).content(pad(stop, 8192)),
            31, "control", "POST", CONTROL);
        expect(post(GRANTS, releaseId).contentType(MediaType.APPLICATION_JSON).content(pad(grant, 8192)),
            1, "revoke", "POST", GRANTS);
        expect(get(GRANTS, releaseId), 1, "grantsReview", "GET", GRANTS);
        verifyNoInteractions(worker, snapshots);
    }

    @Test
    void repeatableFilterPreservesChunkedBodiesAndTrailingNewlinesForAllLegacyWrites() throws Exception {
        Filter chunked = (request, response, chain) -> {
            var http = (MockHttpServletRequest) request;
            http.removeHeader("Content-Length");
            http.addHeader("Transfer-Encoding", "chunked");
            chain.doFilter(new HttpServletRequestWrapper(http) {
                @Override public int getContentLength() { return -1; }
                @Override public long getContentLengthLong() { return -1L; }
            }, response);
        };
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(chunked, new RepeatableFilter()).build();
        expect(post(PUBLISH).contentType(MediaType.APPLICATION_JSON).content("\r\n"), 1, "publish400", "POST", PUBLISH);
        setupAssignments();
        start();
        var revoke = fixture("revoke", "POST", GRANTS);
        var stop = JSONObject.of("action", "STOP");
        expect(lines(post(GRANTS, releaseId), revoke, 8193), 1, "grant400", "POST", GRANTS);
        expect(lines(post(PREVIEW), source(null), 8193), 31, "preview400", "POST", PREVIEW);
        expect(lines(post(TASKS), source("two"), 8193), 31, "start400", "POST", TASKS);
        expect(lines(post(CONTROL, taskId), stop, 8193), 31, "control400", "POST", CONTROL);
        assertEquals("RUNNING", state());
        expect(get(GRANTS, releaseId), 1, "grantsBoth", "GET", GRANTS);
        expect(lines(post(PREVIEW), source(null), 8192), 32, "preview403", "POST", PREVIEW);
        expect(lines(post(TASKS), source("two"), 8192), 31, "start", "POST", TASKS);
        expect(lines(post(CONTROL, taskId), stop, 8192), 31, "control", "POST", CONTROL);
        expect(lines(post(GRANTS, releaseId), revoke, 8192), 1, "revoke", "POST", GRANTS);
        verifyNoInteractions(worker, snapshots);
    }

    private MockHttpServletRequestBuilder lines(MockHttpServletRequestBuilder request, JSONObject input, int size) {
        byte[] bytes = pad(input, size);
        bytes[size - 2] = '\r';
        bytes[size - 1] = '\n';
        return request.contentType(MediaType.APPLICATION_JSON).content(bytes);
    }

    @Test
    void repeatableFilterOnlyBypassesVisionWritePaths() throws Exception {
        var filter = new RepeatableFilter();
        for (String path : List.of(TASKS + "-archive", TEMPLATES + "-archive/drafts", "/api/v1/vision/plugins/tasks")) {
            var request = new MockHttpServletRequest("POST", path);
            request.setContentType(MediaType.APPLICATION_JSON_VALUE);
            request.setContent(JSON.toJSONBytes(JSONObject.of("action", "STOP")));
            filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
                var wrapped = assertInstanceOf(RepeatedlyRequestWrapper.class, req);
                assertArrayEquals(request.getContentAsByteArray(), wrapped.getInputStream().readAllBytes());
                assertArrayEquals(request.getContentAsByteArray(), wrapped.getInputStream().readAllBytes());
            });
        }
    }

    static byte[] pad(JSONObject input, int length) {
        byte[] bytes = JSON.toJSONBytes(input);
        byte[] padded = Arrays.copyOf(bytes, length);
        Arrays.fill(padded, bytes.length, length, (byte) ' ');
        return padded;
    }

    @Test
    void detailAndLegacyReadRoutesDoNotShadowEachOther() throws Exception {
        route(GRANTS, "drafts", "grants", "grants404");
        route(CHANNELS, "drafts", "channels", "channels403");
        route(TEMPLATES + "/drafts/{draftId}/detail", "grants", "detail", "draft404");
        route(TEMPLATES + "/drafts/{draftId}/detail", "channels", "detail", "draft404");
    }

    private void route(String path, String id, String method, String sample) throws Exception {
        var result = mvc.perform(get(path, id).header("Authorization", "Bearer actor1")).andReturn();
        assertEquals(method, assertInstanceOf(HandlerMethod.class, result.getHandler()).getMethod().getName());
        expect(get(path, id), 1, sample, "GET", path);
    }
}
