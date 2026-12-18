package io.github.lunasaw.voglander.web.api.zlm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.luna.common.dto.ResultDTOUtils;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.PushProxyZlmWrapperService;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.dto.PushProxyDeleteRequest;
import io.github.lunasaw.voglander.manager.assembler.PushProxyAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.PushProxyDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.PushProxyManager;
import io.github.lunasaw.voglander.manager.service.impl.PushProxyServiceImpl;
import io.github.lunasaw.voglander.repository.entity.PushProxyDO;
import io.github.lunasaw.voglander.repository.mapper.PushProxyMapper;
import io.github.lunasaw.voglander.service.stream.impl.PushProxyBizServiceImpl;
import io.github.lunasaw.voglander.web.api.zlm.assembler.PushProxyWebAssembler;
import io.github.lunasaw.voglander.web.api.zlm.req.PushProxyUpdateReq;
import io.github.lunasaw.zlm.entity.StreamKey;

class PushProxyConditionalDeletionTest {
    private static final String ROWS = "SELECT * FROM tb_push_proxy ORDER BY id";
    private final ObjectMapper json = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);
    private final PushProxyBizServiceImpl service = spy(new PushProxyBizServiceImpl());
    private final MediaNodeManager nodes = mock(MediaNodeManager.class);
    private final PushProxyZlmWrapperService remote = mock(PushProxyZlmWrapperService.class);
    private final PushProxyServiceImpl storage = spy(new PushProxyServiceImpl());
    private MockMvc mvc;
    private JdbcTemplate db;
    private Cache cache;

    @TempDir
    Path directory;

    @BeforeEach
    void setUp() throws Exception {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("delete.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql")).execute(source);
        db = new JdbcTemplate(source);
        var config = new MybatisConfiguration();
        config.addMapper(PushProxyMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(config);
        setField(storage, "baseMapper", new SqlSessionTemplate(factory.getObject()).getMapper(PushProxyMapper.class));
        var manager = new PushProxyManager();
        var caches = new ConcurrentMapCacheManager("pushProxy");
        cache = caches.getCache("pushProxy");
        setField(manager, "pushProxyService", storage);
        setField(manager, "pushProxyAssembler", new PushProxyAssembler());
        setField(manager, "cacheManager", caches);
        setField(service, "pushProxyManager", manager);
        setField(service, "mediaNodeManager", nodes);
        setField(service, "zlmWrapperService", remote);
        var controller = new PushProxyController();
        setField(controller, "pushProxyBizService", service);
        setField(controller, "pushProxyManager", manager);
        setField(controller, "pushProxyWebAssembler", new PushProxyWebAssembler());
        mvc = MockMvcBuilders.standaloneSetup(controller).build();

        for (long id : List.of(1L, 2L)) {
            db.update("""
                INSERT INTO tb_push_proxy(id, app, stream, dst_url, server_id, proxy_key, status, online_status)
                VALUES (?, 'live', ?, 'rtmp://host.invalid/live', ?, ?, ?, 1)
                """, id, "stream-" + id, "node-" + id, "proxy-" + id, id == 1 ? 1 : 0);
            cache.put(id, "warm");
            cache.put("key:proxy-" + id, "warm");
        }
    }

    @Test
    void deleteOneRejectsBeforeLookingUpOrStoppingAStream() throws Exception {
        rejectIneffectiveSelectors("deleteOne");
    }

    @Test
    void deleteBatchRejectsBeforeReadingAnyRows() throws Exception {
        rejectIneffectiveSelectors("deleteBatch");
    }

    @Test
    void deletePushProxyRejectsBeforeChoosingAnyRow() throws Exception {
        rejectIneffectiveSelectors("deletePushProxy");
    }

    private void rejectIneffectiveSelectors(String action) throws Exception {
        var before = db.queryForList(ROWS);
        var protocolOnly = new PushProxyUpdateReq();
        protocolOnly.setSchema("rtsp");
        var otherFields = new PushProxyUpdateReq();
        otherFields.setDescription("unused");
        otherFields.setDstUrl("rtmp://host.invalid/unused");
        for (var request : List.of(new PushProxyUpdateReq(), protocolOnly, otherFields)) {
            var body = invoke(action, request);
            assertEquals(500, body.path("code").asInt(-1));
            assertEquals("请指定有效的推流代理删除条件", body.path("msg").asText());
            assertFalse(body.has("data"));
            verifyNoInteractions(storage, service, nodes, remote);
            assertEquals(before, db.queryForList(ROWS));
            assertWarm(1L);
            assertWarm(2L);
        }
    }

    @Test
    void terminationRejectsBeforeResolvingAnUnspecifiedTarget() {
        var before = db.queryForList(ROWS);
        var filter = new PushProxyDTO();
        filter.setSchema("rtsp");

        assertThrows(ServiceException.class, () -> service.deletePushProxyWithTermination(filter));

        verifyNoInteractions(storage, nodes, remote);
        assertEquals(before, db.queryForList(ROWS));
        assertWarm(1L);
        assertWarm(2L);
    }

    @Test
    void deleteOneStillAttemptsStopForTheSelectedStream() throws Exception {
        var request = new PushProxyUpdateReq();
        request.setId(2L);
        request.setSchema("rtsp");
        assertDeleted(invoke("deleteOne", request), "删除成功");
        verify(nodes).getDTOByServerId("node-2");
        verifyNoInteractions(remote);
    }

    @Test
    void stoppingChangesTheOnlineFilterButStillDeletesOnlyTheSelectedRow() {
        var stopped = new AtomicLong();
        useEnabledNode();
        when(remote.deletePushProxy(any())).thenAnswer(call -> {
            String key = call.getArgument(0, PushProxyDeleteRequest.class)
                .getProxyKey();
            stopped.set(Long.parseLong(key.substring("proxy-".length())));
            var flag = new StreamKey.StringDelFlag();
            flag.setFlag("true");
            return ResultDTOUtils.success(flag);
        });
        var condition = new PushProxyDTO();
        condition.setOnlineStatus(1);

        assertTrue(service.deletePushProxyWithTermination(condition));

        assertNull(condition.getId());
        assertEquals(1, condition.getOnlineStatus());
        assertOnlyOtherRowRemains(stopped.get());
        assertNull(cache.get(stopped.get()));
        assertNull(cache.get("key:proxy-" + stopped.get()));
    }

    @Test
    void disappearingStopTargetCannotRedirectDeletionToAnotherMatch() throws Exception {
        db.update("UPDATE tb_push_proxy SET status=0");
        var stopped = new AtomicLong();
        useEnabledNode();
        when(remote.deletePushProxy(any())).thenAnswer(call -> {
            String key = call.getArgument(0, PushProxyDeleteRequest.class)
                .getProxyKey();
            stopped.set(Long.parseLong(key.substring("proxy-".length())));
            assertEquals(1, db.update("DELETE FROM tb_push_proxy WHERE proxy_key=?", key));
            throw new IllegalStateException("timeout");
        });
        var request = new PushProxyUpdateReq();
        request.setStatus(0);

        var result = invoke("deleteOne", request);
        assertEquals(500, result.path("code").asInt(-1));
        assertEquals("删除失败", result.path("msg").asText());
        assertFalse(result.has("data"));
        assertOnlyOtherRowRemains(stopped.get());
    }

    @Test
    void targetRemovedBetweenFinalLookupAndDeleteIsStillAMiss() {
        var filter = new PushProxyDTO();
        filter.setId(2L);
        doAnswer(call -> {
            var row = call.getArgument(0, PushProxyDO.class);
            assertEquals(2L, row.getId());
            assertEquals(1, db.update("DELETE FROM tb_push_proxy WHERE id=?", row.getId()));
            return call.callRealMethod();
        }).when(storage).removeById(any(PushProxyDO.class));

        assertFalse(service.deletePushProxyWithTermination(filter));

        assertEquals(List.of(1L), db.queryForList("SELECT id FROM tb_push_proxy", Long.class));
        assertWarm(1L);
        verify(nodes).getDTOByServerId("node-2");
        verifyNoInteractions(remote);
    }

    @Test
    void failedDeleteOfAnExistingStopTargetStillReportsAnError() {
        var filter = new PushProxyDTO();
        filter.setId(2L);
        var before = db.queryForList(ROWS);
        doAnswer(call -> false).when(storage).removeById(any(PushProxyDO.class));

        var failure = assertThrows(ServiceException.class, () -> service.deletePushProxyWithTermination(filter));
        assertEquals(600005, failure.getCode());
        assertEquals(before, db.queryForList(ROWS));
        assertWarm(1L);
        assertWarm(2L);
    }

    @Test
    void deleteOneRetainsIdPriorityWhenNoStreamMatchesAllFields() throws Exception {
        var request = new PushProxyUpdateReq();
        request.setId(2L);
        request.setApp("live");
        request.setStream("stream-1");
        assertDeleted(invoke("deleteOne", request), "删除成功");
        verifyNoInteractions(nodes, remote);
    }

    private void useEnabledNode() {
        var node = new MediaNodeDTO();
        node.setEnabled(true);
        node.setHost("http://node.invalid");
        when(nodes.getDTOByServerId(anyString())).thenReturn(node);
    }

    private void assertOnlyOtherRowRemains(long selected) {
        assertTrue(selected == 1L || selected == 2L);
        long other = 3L - selected;
        assertEquals(List.of(other), db.queryForList("SELECT id FROM tb_push_proxy", Long.class));
        assertEquals(1, db.queryForObject("SELECT online_status FROM tb_push_proxy WHERE id=?", Integer.class, other));
        assertWarm(other);
        verify(remote).deletePushProxy(any());
    }

    @Test
    void batchHonorsZeroAndAnAdditionalNonFilteringField() throws Exception {
        var request = new PushProxyUpdateReq();
        request.setStatus(0);
        request.setDescription("unused");
        assertDeleted(invoke("deleteBatch", request), "批量删除成功");
        verifyNoInteractions(service, nodes, remote);
    }

    @Test
    void businessDeleteRetainsIdPriorityOverConflictingStream() throws Exception {
        var request = new PushProxyUpdateReq();
        request.setId(2L);
        request.setApp("live");
        request.setStream("stream-1");
        var result = invoke("deletePushProxy", request);
        assertDeleted(result, "操作成功");
        assertEquals(Boolean.TRUE, result.path("data").booleanValue());
        verifyNoInteractions(service, nodes, remote);
    }

    @Test
    void emptyStringRemainsAnEqualityFilterAndBatchNoMatchSucceeds() throws Exception {
        var before = db.queryForList(ROWS);
        var request = new PushProxyUpdateReq();
        request.setStream("");
        assertEquals(0, invoke("deleteBatch", request).path("code").asInt(-1));
        assertEquals(before, db.queryForList(ROWS));
        assertWarm(1L);
        assertWarm(2L);
        verifyNoInteractions(service, nodes, remote);
    }

    private JsonNode invoke(String action, PushProxyUpdateReq req) throws Exception {
        var result = mvc.perform(delete("/api/v1/push-proxy/" + action)
            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(req))).andReturn().getResponse();
        assertEquals(200, result.getStatus());
        return json.readTree(result.getContentAsByteArray());
    }

    private void assertWarm(long id) {
        assertEquals("warm", cache.get(id, String.class));
        assertEquals("warm", cache.get("key:proxy-" + id, String.class));
    }

    private void assertDeleted(JsonNode body, String message) {
        assertEquals(0, body.path("code").asInt(-1));
        assertEquals(message, body.path("msg").asText());
        assertEquals(List.of(1L), db.queryForList("SELECT id FROM tb_push_proxy", Long.class));
        assertWarm(1L);
        assertNull(cache.get(2L));
        assertNull(cache.get("key:proxy-2"));
    }
}
