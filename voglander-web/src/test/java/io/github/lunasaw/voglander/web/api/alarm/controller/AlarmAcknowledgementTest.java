package io.github.lunasaw.voglander.web.api.alarm.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.manager.manager.AlarmManager;
import io.github.lunasaw.voglander.manager.service.impl.AlarmServiceImpl;
import io.github.lunasaw.voglander.repository.mapper.AlarmMapper;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.sqlite.SQLiteDataSource;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AlarmAcknowledgementTest {
    private static final String ALL = "SELECT * FROM tb_alarm ORDER BY id";
    private final ObjectMapper json = new ObjectMapper();
    @TempDir
    Path directory;
    private JdbcTemplate db;
    private MockMvc mvc;
    private AlarmManager manager;
    private long id;
    private long other;

    @BeforeEach
    void prepare() throws Exception {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + directory.resolve("alarms.db"));
        db = new JdbcTemplate(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql")).execute(source);
        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AlarmMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        var store = new AlarmServiceImpl();
        setField(store, "baseMapper", new SqlSessionTemplate(factory.getObject()).getMapper(AlarmMapper.class));
        manager = spy(new AlarmManager());
        setField(manager, "alarmService", store);
        var controller = new AlarmController();
        setField(controller, "alarmManager", manager);
        var proxy = new AspectJProxyFactory(controller);
        proxy.setProxyTargetClass(true);
        proxy.addAspect(ControllerExceptionLogAspect.class);
        Object target = proxy.getProxy();
        mvc = MockMvcBuilders.standaloneSetup(target).setControllerAdvice(new GlobalExceptionHandler()).build();
        db.update("INSERT INTO tb_alarm(device_id) VALUES (?), (?)", "alarm-1", "alarm-2");
        var ids = db.queryForList("SELECT id FROM tb_alarm ORDER BY id", Long.class);
        id = ids.get(0);
        other = ids.get(1);
    }

    private JsonNode acknowledge(Object request) throws Exception {
        var response = mvc.perform(post("/api/v1/alarm/ack").contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsBytes(request))).andReturn().getResponse();
        assertEquals(200, response.getStatus());
        return json.readTree(response.getContentAsByteArray());
    }

    @Test
    void confirmsOnlyTheChosenAlarmAndAcceptsRepeatedAcknowledgements() throws Exception {
        var untouched = db.queryForList(ALL).get(1);
        for (Object value : List.of(id, Long.toString(id), (double) id)) {
            var result = acknowledge(Map.of("id", value, "extra", other));
            assertEquals(0, result.path("code").asInt(-1));
            assertTrue(result.path("data").isBoolean());
            assertTrue(result.path("data").booleanValue());
            assertEquals(1, db.queryForObject("SELECT ack_status FROM tb_alarm WHERE id = ?", Integer.class, id));
            assertEquals(untouched, db.queryForList(ALL).get(1));
        }
    }

    @Test
    void missingIdAndUnknownAlarmKeepTheirMessagesAndNeverWrite() throws Exception {
        var original = db.queryForList(ALL);
        for (var input : List.of(Map.of(), Map.of("other", id), Collections.singletonMap("id", null))) {
            var result = acknowledge(input);
            assertEquals(500, result.path("code").asInt());
            assertEquals("告警ID不能为空", result.path("msg").asText());
            assertFalse(result.has("data"));
            assertEquals(original, db.queryForList(ALL));
        }
        verifyNoInteractions(manager);
        var absent = acknowledge(Map.of("id", other + 1));
        assertEquals(600006, absent.path("code").asInt());
        assertEquals("数据不存在", absent.path("msg").asText());
        assertEquals(original, db.queryForList(ALL));
    }

    @Test
    void rejectsInvalidLongValuesIncludingUnknownFieldsBeforeWriting() throws Exception {
        var original = db.queryForList(ALL);
        for (var bad : List.of("invalid", true, List.of(id), BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE))) {
            for (var input : List.of(Map.of("id", bad), Map.of("id", id, "extra", bad))) {
                var result = acknowledge(input);
                assertEquals(500, result.path("code").asInt());
                assertFalse(result.has("data"));
                assertEquals(original, db.queryForList(ALL));
            }
        }
    }
}
