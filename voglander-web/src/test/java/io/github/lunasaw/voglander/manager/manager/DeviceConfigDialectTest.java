package io.github.lunasaw.voglander.manager.manager;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.luna.common.exception.BaseException;

import io.github.lunasaw.voglander.manager.service.DeviceConfigService;
import io.github.lunasaw.voglander.repository.entity.DeviceConfigDO;
import io.github.lunasaw.voglander.repository.mapper.DeviceConfigMapper;

class DeviceConfigDialectTest {
    @BeforeAll
    static void registerColumns() {
        new MybatisConfiguration().addMapper(DeviceConfigMapper.class);
    }

    private AnnotationConfigApplicationContext open(String product, DeviceConfigService service) throws SQLException {
        var source = mock(DataSource.class);
        var connection = mock(Connection.class);
        var metadata = mock(DatabaseMetaData.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn(product);
        when(metadata.getURL()).thenReturn("jdbc:" + product + ":test");

        var context = new AnnotationConfigApplicationContext();
        context.registerBean(DataSource.class, () -> source);
        context.registerBean(DeviceConfigService.class, () -> service);
        context.register(DeviceConfigManager.class);
        context.refresh();
        return context;
    }

    private DeviceConfigService expecting(List<?> ids) {
        var service = mock(DeviceConfigService.class);
        var expected = ids.iterator();
        when(service.getOne(any())).thenAnswer(call -> {
            LambdaQueryWrapper<?> query = call.getArgument(0);
            String sql = query.getSqlSegment();
            assertTrue(sql.contains("device_id =") && sql.contains("config_key =") && sql.endsWith("limit 1"), sql);
            var values = query.getParamNameValuePairs().values();
            assertEquals(2, values.size());
            var id = expected.next();
            assertTrue(values.contains(id), () -> "expected " + id.getClass() + " " + id + ", got " + values);
            assertTrue(values.contains("mode"));
            return new DeviceConfigDO();
        });
        return service;
    }

    @Test
    void postgresBindsSystemAndDecimalDeviceIdsAsLong() throws SQLException {
        var service = expecting(List.of(0L, 0L, 42L, 42L, Long.MIN_VALUE, Long.MAX_VALUE));
        try (var context = open("PostgreSQL", service)) {
            var manager = context.getBean(DeviceConfigManager.class);
            assertNull(manager.getSystemValue("mode"));
            assertEquals("default", manager.getSystemValueWithDefault("mode", "default"));
            for (String id : List.of("00042", "+42", "-9223372036854775808", "9223372036854775807")) {
                assertEquals("default", manager.getByValue(id, "mode", "default"));
            }
            verify(service, times(6)).getOne(any());
        }
    }

    @Test
    void postgresKeepsInvalidAndOutOfRangeIdsUnchanged() throws SQLException {
        var ids = List.of("", " ", " 42", "42 ", "camera", "1.0", "0x1", "9223372036854775808", "-9223372036854775809");
        var service = expecting(ids);
        try (var context = open("PostgreSQL", service)) {
            var manager = context.getBean(DeviceConfigManager.class);
            ids.forEach(id -> assertNull(manager.getByValue(id, "mode", null)));
            verify(service, times(ids.size())).getOne(any());
        }
    }

    @Test
    void otherDialectsKeepStringBindings() throws SQLException {
        for (String product : List.of("SQLite", "MySQL")) {
            var service = expecting(List.of("0", "00042", "42"));
            try (var context = open(product, service)) {
                var manager = context.getBean(DeviceConfigManager.class);
                assertNull(manager.getSystemValue("mode"));
                assertNull(manager.getByValue("00042", "mode", null));
                assertNull(manager.getByValue("42", "mode", null));
                verify(service, times(3)).getOne(any());
            }
        }
    }

    @Test
    void nullIdAndKeyAreRejectedBeforeQuery() throws SQLException {
        var service = mock(DeviceConfigService.class);
        try (var context = open("PostgreSQL", service)) {
            var manager = context.getBean(DeviceConfigManager.class);
            assertThrows(BaseException.class, () -> manager.getByValue(null, "mode", null));
            assertThrows(BaseException.class, () -> manager.getByValue("42", null, null));
            assertThrows(BaseException.class, () -> manager.getSystemValue(null));
            verifyNoInteractions(service);
        }
    }
}
