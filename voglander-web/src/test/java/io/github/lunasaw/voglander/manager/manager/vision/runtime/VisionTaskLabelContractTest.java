package io.github.lunasaw.voglander.manager.manager.vision.runtime;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateTaskMapper;
import io.github.lunasaw.voglander.service.vision.runtime.VisionReleaseService;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTaskLabelService;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateService;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;
import io.github.lunasaw.voglander.web.api.vision.pipeline.VisionTaskLabelController;
import io.github.lunasaw.voglander.web.filter.RepeatableFilter;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

/** #559-L. Only storage, grant sources and event facts are simulated. */
class VisionTaskLabelContractTest {
    private static final String LIST = "/api/v1/vision/pipeline-tasks/organized";
    private static final String SAVE = "/api/v1/vision/pipeline-tasks/{taskId}/labels";
    private static final String PREFIX = "page:VisionPipeline:";
    private final AuthService auth = mock(AuthService.class);
    private final UserManager users = mock(UserManager.class);
    private final VisionTemplateMapper grants = mock(VisionTemplateMapper.class);
    private final VisionTemplateTaskMapper tasks = mock(VisionTemplateTaskMapper.class);
    private final VisionPipelineEventReadManager events = mock(VisionPipelineEventReadManager.class);
    private final LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
    private VisionTaskLabelStore store;
    private MockMvc mvc;
    private String release;

    @BeforeEach
    void setup() {
        var items = data("organized", LIST).getJSONArray("items");
        store = new VisionTaskLabelStore(items.getJSONObject(0), items.getJSONObject(1));
        release = items.getJSONObject(1).getString("releaseId");
        for (long id : List.of(1L, 31L, 32L, 33L)) {
            var actor = new UserDTO();
            actor.setId(id);
            actor.setStatus(1);
            when(auth.getUserByToken("actor" + id)).thenReturn(actor);
            when(grants.enabled(id)).thenReturn(1);
        }
        when(grants.lockTemplate()).thenAnswer(call -> store.lockTemplate());
        when(grants.version(release)).thenReturn(new VisionTemplateMapper.Version(VisionTemplateMapper.OFFICIAL, 1, false));
        when(users.hasEnabledUserGrant(eq(31L), anyString())).thenReturn(true);
        for (int i = 0; i < items.size(); i++) {
            var row = items.getJSONObject(i);
            var task = row.getString("taskId");
            String device = row.getString("deviceId"), channel = row.getString("channelId");
            when(tasks.byId(task)).thenReturn(new VisionTemplateTaskMapper.Identity(task, "31", release, device, channel, 15));
            when(grants.useGrant(31L, release, device, channel)).thenAnswer(call -> store.revoked ? null : task);
        }
        var change = items.getJSONObject(1).getJSONObject("latestEvent");
        var event = new VisionPipelineEventReadManager.Change(store.first, change.getString("eventId"),
            Instant.ofEpochMilli(change.getLongValue("observedTime")), change.getBooleanValue("beforeHasPerson"),
            change.getBooleanValue("afterHasPerson"), VisionPipelineEventReadManager.Status.READY, null, 1);
        when(events.latest(eq("default"), anyList())).thenAnswer(call ->
            !store.accepted && call.<List<String>>getArgument(1).contains(store.first)
                ? Map.of(store.first, event) : Map.of());
        var templates = new VisionTemplateManager(grants, tasks, null);
        var access = new VisionTemplateService(templates, users, mock(VisionReleaseService.class));
        var service = new VisionTaskLabelService(access, templates, new VisionTemplateTaskManager(tasks, events),
            new VisionTaskLabelManager(store, events));
        var advice = new TransactionInterceptor();
        advice.setTransactionManager(store);
        advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(service);
        proxy.addAdvice(advice);
        validator.afterPropertiesSet();
        var controller = new VisionTaskLabelController(new AuthenticatedUserResolver(auth), validator,
            (VisionTaskLabelService) proxy.getProxy());
        mvc = MockMvcBuilders.standaloneSetup(controller).setValidator(validator).addFilters(new RepeatableFilter())
            .addInterceptors(new JwtAuthInterceptor(auth)).build();
    }

    @AfterEach
    void closeValidator() {
        validator.close();
    }

    @Test
    void listRequiresBearer() throws Exception {
        expect(get(LIST).param("token", "actor1"), 0, "organized401", LIST);
        verifyNoInteractions(tasks, users);
    }

    @Test
    void writeRequiresBearerBeforeBinding() throws Exception {
        expect(post(SAVE, store.first), 0, "saveLabels401", SAVE);
        verifyNoInteractions(tasks, users);
    }

    @Test
    void writesReplaceTheWholeSetAndClearingRetainsVersion() throws Exception {
        expect(get(LIST), 1, "organized", LIST);
        expect(byId(store.first), 1, "organizedFirst", LIST);
        expect(byId(store.second), 1, "organizedSecond", LIST);
        save("saveLabels", 31);
        expect(get(LIST), 1, "organizedTagged", LIST);
        expect(byId(store.first), 31, "organizedFirstTagged", LIST);
        save("editLabels", 1);
        expect(get(LIST), 1, "organizedEdited", LIST);
        expect(byId(store.first), 31, "organizedFirstEdited", LIST);
        save("clearLabelsAfterEdit", 31);
        expect(get(LIST), 1, "organizedClearedAfterEdit", LIST);
        expect(write("saveLabels"), 1, "saveLabels409", SAVE);
        expect(byId(store.first), 31, "organizedFirstClearedAfterEdit", LIST);
    }

    @Test
    void exactIntersectionsAndVisibilityApplyBeforePaging() throws Exception {
        save("saveLabels", 1);
        var labels = data("saveLabels", SAVE);
        String group = labels.getString("groupName"), tag = labels.getJSONArray("tags").getString(1);
        expect(get(LIST).param("pageSize", "1"), 1, "organizedPageOne", LIST);
        expect(get(LIST).param("pageSize", "1").param("pageNum", "2"), 1, "organizedPageTwo", LIST);
        expect(get(LIST).param("groupName", ""), 1, "organizedSecond", LIST);
        expect(get(LIST).param("groupName", group).param("tag", tag).param("pageSize", "1"),
            1, "organizedFirstTagged", LIST);
        expect(byId(store.first).param("groupName", group).param("tag", tag).param("releaseId", release),
            31, "organizedFirstTagged", LIST);
        expect(byId(store.second).param("tag", tag), 1, "organizedEmpty", LIST);
        expect(get(LIST).param("groupName", "").param("tag", tag), 1, "organizedEmpty", LIST);
        expect(get(LIST).param("tag", tag.substring(1)), 1, "organizedEmpty", LIST);
        expect(get(LIST).param("releaseId", release + "x"), 1, "organizedEmpty", LIST);
        expect(get(LIST), 33, "organizedEmpty", LIST);
        save("saveLabelsSecond", 1);
        expect(byId(store.second), 1, "organizedSecondTagged", LIST);
        expect(get(LIST).param("tag", tag), 1, "organizedBothTagged", LIST);
    }

    @Test
    void repeatedBatchLabelsNeverOverwriteEvenWhenTaskWasCleared() throws Exception {
        store.accepted = true;
        expect(get(LIST), 1, "organizedAccepted", LIST);
        expect(byId(store.first), 1, "organizedFirstAccepted", LIST);
        expect(byId(store.second), 1, "organizedSecondAccepted", LIST);
        save("saveLabels", 1);
        expect(byId(store.first), 1, "organizedFirstTaggedAccepted", LIST);
        expect(get(LIST), 1, "organizedOneTaggedAccepted", LIST);
        expect(write("saveLabels"), 31, "saveLabels409", SAVE);
        expect(byId(store.first), 1, "organizedReusedTagged", LIST);
        save("saveLabelsSecond", 1);
        expect(byId(store.second), 1, "organizedSecondTaggedAccepted", LIST);
        expect(get(LIST), 1, "organizedBothTaggedAccepted", LIST);
        save("clearLabels", 1);
        expect(write("saveLabels"), 1, "saveLabels409", SAVE);
        expect(byId(store.first), 1, "organizedReused", LIST);
    }

    @Test
    void stoppedTaskCanBeEditedByOwnerOrAdminButReviewerCannotWrite() throws Exception {
        store.stopped = true;
        save("saveLabels", 31);
        expect(byId(store.first), 31, "organizedStopped", LIST);
        expect(byId(store.first), 1, "organizedStopped", LIST);
        expect(get(LIST), 32, "organizedReview", LIST);
        expect(write("saveLabels"), 32, "saveLabels403", SAVE);
        expect(write("clearLabels"), 32, "saveLabels403", SAVE);
        expect(byId(store.first), 32, "organizedReview", LIST);
        save("clearLabels", 1);
        expect(byId(store.first), 31, "organizedStoppedCleared", LIST);
    }

    @Test
    void useOnlyOwnerCanOrganizeWithoutReadingReviewEvents() throws Exception {
        save("saveLabelsSecond", 31);
        var result = perform(byId(store.second), 31);
        assertEquals(200, result.getStatus());
        var page = JSON.parseObject(result.getContentAsString(UTF_8)).getJSONObject("data");
        assertEquals(1, page.getIntValue("total"));
        var item = page.getJSONArray("items").getJSONObject(0);
        assertEquals(store.second, item.getString("taskId"));
        assertTrue(item.getBooleanValue("canEditLabels"));
        assertFalse(item.getBoolean("canReview"));
        assertFalse(item.containsKey("latestEvent"));
        verify(events).latest("default", List.of());
        when(users.hasEnabledUserGrant(eq(31L), anyString())).thenReturn(false);
        expect(byId(store.second), 31, "organizedEmpty", LIST);
        expect(byId(store.second), 1, "organizedSecondTagged", LIST);
    }

    @Test
    void permissionLossIsCheckedBeforeReportingConflicts() throws Exception {
        save("saveLabels", 1);
        expect(write("editLabels"), 33, "saveLabels403", SAVE);
        expect(postBody(store.first + "x", request("saveLabels")), 1, "saveLabels403", SAVE);
        when(users.hasEnabledUserGrant(eq(31L), anyString())).thenReturn(false);
        expect(write("saveLabels"), 31, "saveLabels403", SAVE);
        when(users.hasEnabledUserGrant(eq(31L), anyString())).thenReturn(true);
        store.revoked = true;
        expect(write("editLabels"), 31, "saveLabels403", SAVE);
        expect(get(LIST), 31, "organizedEmpty", LIST);
        when(grants.enabled(1L)).thenReturn(0);
        expect(get(LIST), 1, "organized403", LIST);
        expect(write("editLabels"), 1, "saveLabels403", SAVE);
        when(grants.enabled(1L)).thenReturn(1);
        expect(byId(store.first), 1, "organizedFirstTagged", LIST);
    }

    @Test
    void concurrentFirstWritesHaveExactlyOneWinner() throws Exception {
        store.contenders = new CountDownLatch(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var owner = pool.submit(() -> perform(write("saveLabels"), 31));
            var admin = pool.submit(() -> perform(write("saveLabels"), 1));
            var responses = List.of(owner.get(10, TimeUnit.SECONDS), admin.get(10, TimeUnit.SECONDS));
            assertEquals(List.of(200, 409), responses.stream().map(MockHttpServletResponse::getStatus).sorted().toList());
            for (var response : responses) {
                check(response, response.getStatus() == 200 ? "saveLabels" : "saveLabels409", SAVE);
            }
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
        expect(byId(store.first), 1, "organizedFirstTagged", LIST);
    }

    @Test
    void staleVersionCannotOverwriteAnInterveningEdit() throws Exception {
        save("saveLabels", 1);
        var concurrent = data("organizedConflict", LIST).getJSONArray("items").getJSONObject(0);
        var winner = postBody(store.first, project(concurrent));
        assertEquals(200, perform(winner, 31).getStatus());
        expect(write("editLabels"), 1, "saveLabels409", SAVE);
        expect(byId(store.first), 1, "organizedConflict", LIST);
        expect(get(LIST), 1, "organizedConflictPage", LIST);
    }

    @Test
    void partialTagInsertionRollsBackBothTablesAndCanRetry() throws Exception {
        store.failTags = true;
        expect(write("saveLabels"), 1, "saveLabels503", SAVE);
        expect(byId(store.first), 1, "organizedFirst", LIST);
        store.failTags = false;
        save("saveLabels", 1);
        store.failTags = true;
        expect(write("editLabels"), 1, "saveLabels503", SAVE);
        expect(byId(store.first), 31, "organizedFirstTagged", LIST);
        store.failRead = true;
        expect(get(LIST), 1, "organized503", LIST);
        store.failRead = false;
        save("clearLabels", 1);
        expect(get(LIST), 1, "organizedCleared", LIST);
        expect(byId(store.first), 1, "organizedFirstCleared", LIST);
    }

    @Test
    void queryChecksIdentifiersPageBoundsAndExactSingleTag() throws Exception {
        for (String name : List.of("tag", "taskId", "releaseId")) {
            expect(get(LIST).param(name, ""), 1, "organized400", LIST);
        }
        expect(get(LIST).param("tag", "a", "b"), 1, "organized400", LIST);
        expect(get(LIST).param("tag", "a\u007f"), 1, "organized400", LIST);
        expect(get(LIST).param("groupName", " x"), 1, "organized400", LIST);
        expect(get(LIST).param("pageNum", "0"), 1, "organized400", LIST);
        expect(get(LIST).param("pageSize", "101"), 1, "organized400", LIST);
        expect(get(LIST).param("pageSize", "0"), 1, "organized400", LIST);
        expect(get(LIST).param("pageNum", "x"), 1, "organized400", LIST);
        expect(get(LIST).param("releaseId", "a.b"), 1, "organized400", LIST);
        expect(get(LIST).param("taskId", "a".repeat(129)), 1, "organized400", LIST);
        expect(get(LIST).param("pageSize", "100"), 1, "organized", LIST);
    }

    @Test
    void strictJsonAndByteLimitAreCheckedBeforeWriting() throws Exception {
        var raw = request("saveLabels");
        var duplicate = raw.substring(0, raw.length() - 1) + "," + raw.substring(1);
        for (var invalid : List.of(duplicate, raw + raw, raw + " ".repeat(8193 - raw.getBytes(UTF_8).length))) {
            expect(postBody(store.first, invalid), 1, "saveLabels400", SAVE);
        }
        expect(postBody(store.first, raw).contentType(MediaType.TEXT_PLAIN), 1, "saveLabels400", SAVE);
        expect(postBody("invalid.task", raw), 1, "saveLabels400", SAVE);
        var extra = JSON.parseObject(raw);
        extra.put("taskId", store.second);
        expect(postBody(store.first, extra.toJSONString()), 1, "saveLabels400", SAVE);
        for (var key : List.of("expectedVersion", "groupName", "tags")) {
            var missing = JSON.parseObject(raw);
            missing.remove(key);
            expect(postBody(store.first, missing.toJSONString()), 1, "saveLabels400", SAVE);
        }
        expect(byId(store.first), 1, "organizedFirst", LIST);
        expect(postBody(store.first, raw + " ".repeat(8192 - raw.getBytes(UTF_8).length)), 1, "saveLabels", SAVE);
        expect(byId(store.first), 1, "organizedFirstTagged", LIST);
    }

    @Test
    void malformedFieldsDoNotChangeLabels() throws Exception {
        for (Object value : List.of(-1, false, 1.0, "0", Integer.MAX_VALUE, Long.MAX_VALUE)) {
            rejectField("expectedVersion", value);
        }
        for (Object value : List.of(true, "🟢".repeat(33), " a", "a\u00a0", "\u3000a", "a\nb")) {
            rejectField("groupName", value);
        }
        for (Object value : List.of(true, "", List.of(""), List.of("🟢".repeat(21)), List.of("a", "a"),
            List.of("a", 1), Arrays.asList("a", null), List.of("a\tb"), List.of("a "), List.of(" a"),
            List.of("a", "b", "c", "d", "e", "f", "g", "h", "i"))) {
            rejectField("tags", value);
        }
        expect(byId(store.first), 1, "organizedFirst", LIST);
    }

    @Test
    void lastWritableVersionAdvancesOnceWithoutOverflow() throws Exception {
        store.seedVersion(store.first, Integer.MAX_VALUE - 1);
        var input = JSON.parseObject(request("saveLabels"));
        input.put("expectedVersion", Integer.MAX_VALUE - 1);
        var result = perform(postBody(store.first, input.toJSONString()), 1);
        assertEquals(200, result.getStatus());
        assertEquals(Integer.MAX_VALUE,
            JSON.parseObject(result.getContentAsString(UTF_8)).getJSONObject("data").getIntValue("labelVersion"));
        expect(postBody(store.first, input.toJSONString()), 1, "saveLabels409", SAVE);
        rejectField("expectedVersion", Integer.MAX_VALUE);
        var read = perform(byId(store.first), 31);
        assertEquals(200, read.getStatus());
        var after = JSON.parseObject(read.getContentAsString(UTF_8)).getJSONObject("data").getJSONArray("items");
        assertEquals(Integer.MAX_VALUE, after.getJSONObject(0).getIntValue("labelVersion"));
        assertEquals(input.getJSONArray("tags"), after.getJSONObject(0).getJSONArray("tags"));
    }

    @Test
    void unicodeLimitsAndCaseSensitiveMembershipUseCodePoints() throws Exception {
        String group = "🟢".repeat(32), upper = "A" + "🟢".repeat(19);
        var tags = List.of(upper, upper.toLowerCase(java.util.Locale.ROOT), "z", "a", "B", "b", "c", "d");
        var input = JSON.parseObject(request("saveLabels"));
        input.put("groupName", group);
        input.put("tags", tags);
        var response = perform(postBody(store.first, input.toJSONString()), 31);
        assertEquals(200, response.getStatus());
        var result = perform(get(LIST).param("groupName", group).param("tag", upper), 31);
        assertEquals(200, result.getStatus());
        var page = JSON.parseObject(result.getContentAsString(UTF_8)).getJSONObject("data");
        assertEquals(1, page.getIntValue("total"));
        var item = page.getJSONArray("items").getJSONObject(0);
        assertEquals(tags, item.getJSONArray("tags"));
        assertEquals(group, item.getString("groupName"));
        expect(get(LIST).param("tag", "Z"), 31, "organizedEmpty", LIST);
    }

    private void rejectField(String key, Object value) throws Exception {
        var input = JSON.parseObject(request("saveLabels"));
        input.put(key, value);
        expect(postBody(store.first, input.toJSONString()), 1, "saveLabels400", SAVE);
    }

    private void save(String key, long actor) throws Exception {
        expect(write(key), actor, key, SAVE);
    }

    private MockHttpServletRequestBuilder byId(String task) {
        return get(LIST).param("taskId", task);
    }

    private MockHttpServletRequestBuilder write(String key) {
        var labels = data(key, SAVE);
        return postBody(labels.getString("taskId"), project(labels));
    }

    private MockHttpServletRequestBuilder postBody(String task, String body) {
        return post(SAVE, task).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private String request(String key) {
        return project(data(key, SAVE));
    }

    // The frozen write result supplies the exact ordered values and the next version.
    private String project(JSONObject labels) {
        return JSON.toJSONString(new VisionTaskLabelController.LabelsReq(labels.getIntValue("labelVersion") - 1,
            labels.getString("groupName"), labels.getList("tags", String.class)));
    }

    private JSONObject data(String key, String path) {
        return JSON.parseObject(sample(key, path).body()).getJSONObject("data");
    }

    private SharedApifox.Response sample(String key, String path) {
        return SharedApifox.response(PREFIX + key, path.equals(LIST) ? "GET" : "POST", path);
    }

    private MockHttpServletResponse perform(MockHttpServletRequestBuilder request, long actor) throws Exception {
        if (actor > 0) request.header("Authorization", "Bearer actor" + actor);
        return mvc.perform(request).andReturn().getResponse();
    }

    private void expect(MockHttpServletRequestBuilder request, long actor, String key, String path) throws Exception {
        check(perform(request, actor), key, path);
    }

    private void check(MockHttpServletResponse response, String key, String path) throws Exception {
        var expected = sample(key, path);
        assertEquals(expected.status(), response.getStatus(), key);
        assertEquals("no-store", response.getHeader("Cache-Control"));
        assertEquals(JSON.parseObject(expected.body()), JSON.parseObject(response.getContentAsString(UTF_8)), key);
    }
}
