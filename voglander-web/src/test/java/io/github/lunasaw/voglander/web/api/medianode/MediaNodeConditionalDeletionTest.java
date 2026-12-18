package io.github.lunasaw.voglander.web.api.medianode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;

import java.io.IOException;
import java.net.SocketException;
import java.nio.file.Path;
import java.util.List;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.service.impl.MediaNodeServiceImpl;
import io.github.lunasaw.voglander.repository.entity.MediaNodeDO;
import io.github.lunasaw.voglander.repository.mapper.MediaNodeMapper;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.sqlite.SQLiteDataSource;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class MediaNodeConditionalDeletionTest {

    private static final String ROUTE = "/api/v1/mediaNode/deleteByCondition";
    private static final String ROW_QUERY = "SELECT * FROM tb_media_node ORDER BY id";

    @TempDir
    Path directory;

    private final ObjectMapper json = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);
    private JdbcTemplate db;
    private MediaNodeServiceImpl storage;
    private MockMvc mvc;
    private Cache cache;

    @BeforeEach
    void setUp() throws Exception {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + directory.resolve("media-nodes.db"));
        db = new JdbcTemplate(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql")).execute(source);
        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(MediaNodeMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        var mapper = new SqlSessionTemplate(factory.getObject()).getMapper(MediaNodeMapper.class);
        storage = spy(new MediaNodeServiceImpl());
        setField(storage, "baseMapper", mapper);
        var caches = new ConcurrentMapCacheManager("mediaNode");
        cache = caches.getCache("mediaNode");
        var manager = new MediaNodeManager();
        setField(manager, "mediaNodeService", storage);
        setField(manager, "cacheManager", caches);
        var controller = new MediaNodeController();
        setField(controller, "mediaNodeManager", manager);
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();

        seed(1L, "first", "192.0.2.1", 0, 1);
        seed(2L, "second", "192.0.2.2", 1, 0);
    }

    @Test
    void unreadableDeleteConditionsNeverReachStorage() throws Exception {
        var before = db.queryForList(ROW_QUERY);
        for (Object input : List.of(List.of(1), 1, false, "bad", "", "  ", new byte[0],
            json.writeValueAsBytes(null), java.util.Map.of("id", "bad"), "Broken pipe",
            java.util.Map.of("id", "Connection reset"), java.util.Map.of("id", "connection was aborted"))) {
            byte[] bytes = input instanceof byte[] raw ? raw : json.writeValueAsBytes(input);
            var response = mvc.perform(delete(ROUTE).contentType(MediaType.APPLICATION_JSON).content(bytes))
                .andReturn().getResponse();
            assertEquals(200, response.getStatus());
            JsonNode body = json.readTree(response.getContentAsByteArray());
            assertEquals(500, body.path("code").asInt());
            assertEquals("请提供有效的媒体节点删除条件", body.path("msg").asText());
            assertFalse(body.has("data"));
        }
        verifyNoInteractions(storage);
        assertEquals(before, db.queryForList(ROW_QUERY));
        assertCachesRetained();
    }

    @Test
    void disconnectedReaderStillSuppressesTheResponse() {
        var request = new MockHttpServletRequest("DELETE", ROUTE);
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, ROUTE);
        var advice = new GlobalExceptionHandler();
        for (IOException cause : List.of(new SocketException("Connection reset"), new IOException("Broken pipe"))) {
            var failure = new HttpMessageNotReadableException("read failed", cause, new MockHttpInputMessage(new byte[0]));
            assertNull(advice.handleRuntimeException(failure, request));
        }
    }

    @Test
    void unrelatedMissingBodyKeepsItsBindingMessage() throws Exception {
        var response = mvc.perform(delete("/api/v1/mediaNode/deleteIds").contentType(MediaType.APPLICATION_JSON))
            .andReturn().getResponse();
        assertEquals(200, response.getStatus());
        JsonNode body = json.readTree(response.getContentAsByteArray());
        assertEquals(500, body.path("code").asInt());
        assertTrue(body.path("msg").asText().startsWith("Required request body is missing:"));
        assertFalse(body.has("data"));
        verifyNoInteractions(storage);
        assertCachesRetained();
    }

    @Test
    void rejectsEmptySelectorBeforeQuery() throws Exception {
        assertRejected(new MediaNodeDO());
    }

    @Test
    void rejectsIdOnlyBeforeQuery() throws Exception {
        var selector = new MediaNodeDO();
        selector.setId(1L);
        assertRejected(selector);
    }

    @Test
    void rejectsHookEnabledOnlyBeforeQuery() throws Exception {
        var selector = new MediaNodeDO();
        selector.setHookEnabled(true);
        assertRejected(selector);
    }

    @Test
    void matchingServerIdDeletesOnlyTargetAndItsCacheKeys() throws Exception {
        var selector = new MediaNodeDO();
        selector.setServerId("second");
        assertTargetDeleted(selector, 2L, "second");
    }

    @Test
    void supportedSelectorWithNonMatchingIdAndHookStillDeletesTarget() throws Exception {
        var selector = new MediaNodeDO();
        selector.setServerId("second");
        selector.setId(1L);
        selector.setHookEnabled(false);
        assertTargetDeleted(selector, 2L, "second");
    }

    @Test
    void explicitlyFalseEnabledIsAValidFilter() throws Exception {
        var selector = new MediaNodeDO();
        selector.setEnabled(false);
        assertTargetDeleted(selector, 2L, "second");
    }

    @Test
    void validSelectorWithoutMatchesReturnsZeroAndPreservesRows() throws Exception {
        var selector = new MediaNodeDO();
        selector.setServerId("missing");
        var before = db.queryForList(ROW_QUERY);

        JsonNode response = request(selector);

        assertEquals(0, response.path("code").asInt(-1));
        assertEquals("成功删除 0 个节点", response.path("msg").asText());
        assertEquals(before, db.queryForList(ROW_QUERY));
        assertCachesRetained();
    }

    private void seed(long id, String serverId, String host, int hookEnabled, int enabled) {
        db.update("INSERT INTO tb_media_node (id, server_id, host, secret, hook_enabled, enabled) VALUES (?, ?, ?, ?, ?, ?)",
            id, serverId, host, "fixture", hookEnabled, enabled);
        // Populate keys independently so setup cannot satisfy any storage call expected from the delete.
        cache.put(id, serverId);
        cache.put("unique:" + serverId, serverId);
    }

    private void assertRejected(MediaNodeDO selector) throws Exception {
        var before = db.queryForList(ROW_QUERY);

        JsonNode response = request(selector);

        assertEquals(500, response.path("code").asInt(-1));
        assertEquals("按条件删除失败: 请指定有效的节点筛选条件", response.path("msg").asText());
        verifyNoInteractions(storage);
        assertEquals(before, db.queryForList(ROW_QUERY));
        assertCachesRetained();
    }

    private void assertTargetDeleted(MediaNodeDO selector, long id, String serverId) throws Exception {
        var survivor = db.queryForMap("SELECT * FROM tb_media_node WHERE id = 1");

        JsonNode response = request(selector);

        assertEquals(0, response.path("code").asInt(-1));
        assertEquals("成功删除 1 个节点", response.path("msg").asText());
        assertEquals(List.of(survivor), db.queryForList(ROW_QUERY));
        assertNull(cache.get(id));
        assertNull(cache.get("unique:" + serverId));
        assertNotNull(cache.get(1L));
        assertNotNull(cache.get("unique:first"));
    }

    private void assertCachesRetained() {
        assertNotNull(cache.get(1L));
        assertNotNull(cache.get("unique:first"));
        assertNotNull(cache.get(2L));
        assertNotNull(cache.get("unique:second"));
    }

    private JsonNode request(MediaNodeDO selector) throws Exception {
        var response = mvc.perform(delete(ROUTE).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsBytes(selector))).andReturn().getResponse();
        assertEquals(200, response.getStatus());
        JsonNode body = json.readTree(response.getContentAsByteArray());
        assertFalse(body.has("data"));
        return body;
    }
}
