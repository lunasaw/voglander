package io.github.lunasaw.voglander.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.spy;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.Map;

import javax.sql.DataSource;

import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;

import io.github.lunasaw.voglander.manager.assembler.AlarmAssembler;
import io.github.lunasaw.voglander.manager.manager.AlarmManager;
import io.github.lunasaw.voglander.manager.service.impl.AlarmServiceImpl;
import io.github.lunasaw.voglander.repository.mapper.AlarmMapper;
import io.github.lunasaw.voglander.web.api.alarm.assembler.AlarmWebAssembler;
import io.github.lunasaw.voglander.web.api.alarm.controller.AlarmController;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;

/** Legacy alarm HTTP and mapper path on the very same temporary database as the event writer. */
public final class LegacyAlarmFixture {
    private final MockMvc http;
    private final AlarmManager manager;

    public LegacyAlarmFixture(DataSource source) throws Exception {
        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AlarmMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        var paging = new MybatisPlusInterceptor();
        paging.addInnerInterceptor(new PaginationInnerInterceptor(com.baomidou.mybatisplus.annotation.DbType.SQLITE));
        factory.setPlugins(paging);
        var service = new AlarmServiceImpl();
        setField(service, "baseMapper", new SqlSessionTemplate(factory.getObject()).getMapper(AlarmMapper.class));
        manager = spy(new AlarmManager());
        setField(manager, "alarmService", service);
        setField(manager, "alarmAssembler", new AlarmAssembler());
        var controller = new AlarmController();
        setField(controller, "alarmManager", manager);
        setField(controller, "alarmWebAssembler", new AlarmWebAssembler());
        var proxy = new AspectJProxyFactory(controller);
        proxy.setProxyTargetClass(true);
        proxy.addAspect(ControllerExceptionLogAspect.class);
        Object target = proxy.getProxy();
        http = MockMvcBuilders.standaloneSetup(target).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    public AlarmManager manager() {
        return manager;
    }

    public JSONObject list(String deviceId) throws Exception {
        return request("/api/v1/alarm/getPage", Map.of("deviceId", deviceId)).getJSONObject("data");
    }

    public void acknowledge(long id) throws Exception {
        assertTrue(request("/api/v1/alarm/ack", Map.of("id", id)).getBooleanValue("data"));
        var result = http.perform(get("/api/v1/alarm/get/" + id)).andReturn().getResponse();
        assertEquals(200, result.getStatus());
        var reply = JSON.parseObject(result.getContentAsByteArray());
        assertEquals(0, reply.getInteger("code"));
        assertEquals(1, reply.getJSONObject("data").getInteger("ackStatus"));
    }

    private JSONObject request(String route, Object body) throws Exception {
        var result = http.perform(post(route).contentType("application/json").content(JSON.toJSONBytes(body)))
            .andReturn().getResponse();
        assertEquals(200, result.getStatus());
        var reply = JSON.parseObject(result.getContentAsByteArray());
        assertEquals(0, reply.getInteger("code"));
        return reply;
    }
}
