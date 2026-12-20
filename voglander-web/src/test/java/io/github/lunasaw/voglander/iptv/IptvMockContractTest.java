package io.github.lunasaw.voglander.iptv;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.common.constant.CacheConstants;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.*;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskCreateResultDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskExecutionDTO;
import io.github.lunasaw.voglander.manager.manager.iptv.IptvCatalogManager;
import io.github.lunasaw.voglander.manager.manager.iptv.IptvSyncLogManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.domain.iptv.IptvExecution;
import io.github.lunasaw.voglander.repository.entity.IptvSyncLogDO;
import io.github.lunasaw.voglander.repository.mapper.IptvSyncLogMapper;
import io.github.lunasaw.voglander.service.iptv.IptvSyncHandler;
import io.github.lunasaw.voglander.service.iptv.IptvSyncService;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;
import io.github.lunasaw.voglander.service.task.LongTaskHandlerRegistry;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.iptv.IptvAuthorization;
import io.github.lunasaw.voglander.web.api.iptv.IptvController;
import io.github.lunasaw.voglander.web.api.iptv.IptvSyncController;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionOperations;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

class IptvMockContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final IptvCatalogManager catalog = mock(IptvCatalogManager.class);
    private final IptvSyncLogMapper storage = mock(IptvSyncLogMapper.class);
    private final IptvSyncLogManager logs = new IptvSyncLogManager(storage);
    private final BizTaskCreateService creator = mock(BizTaskCreateService.class);
    private final RedisLockUtil lock = mock(RedisLockUtil.class);
    private final List<IptvSyncLogDO> rows = new ArrayList<>();
    private final JsonNode steps;
    private final MockMvc mvc;
    private String readId;

    IptvMockContractTest() throws Exception {
        Path file = Path.of("scripts/backend-regression/iptv-287.json");
        if (!Files.exists(file)) file = Path.of("..").resolve(file);
        byte[] bytes = Files.readAllBytes(file);
        assertEquals("75cb8278b33ebe35c89611e3dfc657b24e23b22368b7afe990bb89072a06b842",
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        steps = JSON.readTree(bytes).required("steps");
        assertEquals(27, steps.size());
        var auth = mock(AuthService.class);
        when(auth.getUserByToken("qaToken")).thenReturn(user(1));
        when(auth.getUserByToken("qaMemberToken")).thenReturn(user(2));
        when(auth.hasActiveRolePermission(1L, "iptv:sync")).thenReturn(true);
        when(auth.hasActiveRolePermission(1L, "iptv:view")).thenReturn(true);
        var handlers = new LongTaskHandlerRegistry(List.of(new IptvSyncHandler(null, null, logs)));
        var service = new IptvSyncService(handlers, lock, creator, logs, TransactionOperations.withoutTransaction());
        mvc = MockMvcBuilders.standaloneSetup(new IptvController(catalog), new IptvSyncController(service, logs))
            .addInterceptors(new IptvAuthorization(new AuthenticatedUserResolver(auth), auth))
            .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private static UserDTO user(long id) {
        var user = new UserDTO();
        user.setId(id);
        user.setStatus(1);
        return user;
    }

    private JsonNode call(int number) throws Exception {
        var step = steps.required(number - 1);
        var req = request(HttpMethod.valueOf(step.get("method").asText().toUpperCase(Locale.ROOT)), step.get("path").asText());
        if (step.has("token")) req.header("Authorization", "Bearer " + step.get("token").asText());
        step.required("query").fields().forEachRemaining(e -> {
            String value = e.getValue().asText();
            req.param(e.getKey(), value.equals("{{iptvReadId}}") ? readId : value);
        });
        var response = mvc.perform(req).andReturn().getResponse();
        assertEquals(step.required("http").asInt(), response.getStatus(), "step " + number);
        var body = JSON.readTree(response.getContentAsByteArray());
        assertEquals(step.required("code"), body.required("code"), "step " + number);
        if (number <= 14) assertTrue(body.path("data").isMissingNode() || body.path("data").isNull());
        return body.path("data");
    }

    @Test
    void rejectsBeforeAdmissionOrCatalogAccess() throws Exception {
        for (int i = 1; i <= 14; i++) call(i);
        assertTrue(call(15).isNull());
        assertTrue(call(16).isNull());
        verifyNoInteractions(storage, creator, catalog, lock);
    }

    @Test
    void channelPageDetailDictionariesAndAliasesAgree() throws Exception {
        var row = new Channel(71L, "sample", "Channel", null, "CN", List.of("news"), List.of("zh"), null, null);
        when(catalog.page(new Query(null, null, List.of(), List.of()), 1, 5)).thenReturn(new Listing<>(1, List.of(row)));
        when(catalog.byId(row.id())).thenReturn(row);
        for (var dimension : Dimension.values()) {
            when(catalog.list(dimension)).thenReturn(List.of(new Entry(1L, dimension.endpoint(), "Sample")));
        }
        when(catalog.byCategory()).thenReturn(List.of(new Distribution("news", "News", 1)));
        when(catalog.byCountry()).thenReturn(List.of(new Distribution("CN", "China", 1)));
        when(catalog.totals()).thenReturn(new Totals(1, 1, 1, 1));
        var page = call(17);
        assertEquals(1, page.get("total").intValue());
        assertEquals(1, page.required("items").size());
        var first = page.at("/items/0");
        assertTrue(first.required("id").isIntegralNumber());
        readId = first.get("id").asText();
        var detail = call(18);
        assertEquals(first, detail);
        assertTrue(detail.required("categoryIds").isArray());
        assertTrue(detail.required("languageCodes").isArray());
        for (int i = 19; i <= 23; i++) {
            JsonNode rows = call(i);
            assertTrue(rows.isArray());
            assertEquals(1, rows.size());
        }
        var stats = call(24);
        assertEquals(1, stats.required("channelCount").asInt());
        assertEquals(stats, call(25));
    }

    @Test
    void manualSyncReadsTheReservedExecutionAndItsTerminalState() throws Exception {
        var task = new BizTaskDTO();
        task.setTaskId("task");
        var execution = new BizTaskExecutionDTO();
        execution.setExecutionId("exec");
        when(creator.createResult(any())).thenReturn(new BizTaskCreateResultDTO(true, task, execution));
        when(lock.generateLockValue()).thenReturn("owner");
        when(lock.tryLock(CacheConstants.IPTV_SYNC_LOCK, "owner", 10, 1)).thenReturn(true);
        when(storage.insert(any(IptvSyncLogDO.class))).thenAnswer(call -> {
            IptvSyncLogDO row = call.getArgument(0);
            row.setId(71L);
            row.setAddedCount(0);
            row.setUpdatedCount(0);
            row.setSkippedCount(0);
            rows.add(row);
            return 1;
        });
        when(storage.selectCount(any())).thenAnswer(call -> (long) rows.size());
        when(storage.selectPageByStatus(null, 0, 5)).thenAnswer(call -> List.copyOf(rows));
        var id = call(26).required("syncLogId");
        assertTrue(id.isIntegralNumber() && id.longValue() > 0);
        verify(lock).unLock(CacheConstants.IPTV_SYNC_LOCK, "owner");
        var log = call(27).at("/items/0");
        assertEquals(id, log.required("id"));
        assertEquals("RUNNING", log.get("status").asText());
        assertEquals("MANUAL", log.get("triggerType").asText());
        assertEquals("INCREMENTAL", log.get("syncType").asText());
        assertEquals(1, rows.size());
        var row = rows.get(0);
        var claim = new IptvSync.Claim(row.getTaskId(), row.getExecutionId(), 1, IptvSync.Mode.INCREMENTAL);
        when(storage.finish(eq(new IptvExecution("task", "exec", 1, "INCREMENTAL")), any(), any(),
            eq("SUCCESS"), isNull(), isNull())).thenAnswer(call -> {
                row.setStatus(call.getArgument(3));
                row.setEndTime(call.getArgument(2));
                row.setActiveSlot(null);
                return 1;
            });
        logs.complete(claim);
        var completed = call(27).at("/items/0");
        assertEquals(id, completed.required("id"));
        assertEquals("SUCCESS", completed.required("status").asText());
        assertTrue(completed.required("endTime").isIntegralNumber());
        assertNull(row.getActiveSlot());
    }
}
