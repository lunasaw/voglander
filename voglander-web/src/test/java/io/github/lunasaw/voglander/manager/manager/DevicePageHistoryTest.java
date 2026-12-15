package io.github.lunasaw.voglander.manager.manager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import io.github.lunasaw.voglander.manager.assembler.DeviceAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceQueryDTO;
import io.github.lunasaw.voglander.manager.service.impl.DeviceServiceImpl;
import io.github.lunasaw.voglander.repository.config.MybatisPlusConfig;
import io.github.lunasaw.voglander.repository.mapper.DeviceMapper;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class DevicePageHistoryTest {
    private final DeviceManager devices = new DeviceManager();
    private JdbcTemplate db;

    @BeforeEach
    void setup(@TempDir Path directory) {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("page.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql")).execute(source);
        db = new JdbcTemplate(source);
        var cfg = new MybatisConfiguration(new Environment("page", new SpringManagedTransactionFactory(), source));
        var plugins = new MybatisPlusConfig();
        setField(plugins, "dataSource", source);
        cfg.addInterceptor(plugins.mybatisPlusInterceptor());
        cfg.addMapper(DeviceMapper.class);
        var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
        var service = new DeviceServiceImpl();
        setField(service, "baseMapper", session.getMapper(DeviceMapper.class));
        setField(devices, "deviceService", service);
        setField(devices, "deviceAssembler", new DeviceAssembler());
        devices.configureDatabase(source);
    }

    private void insert(long id, String registered, String heartbeat) {
        db.update("""
            INSERT INTO tb_device (id,device_id,ip,port,server_ip,register_time,keepalive_time,create_time)
            VALUES (?,?,'local',5060,'local',?,?,'2026-01-01 12:00:00')
            """, id, "page-" + id, registered, heartbeat);
    }

    @Test
    void resolvesTiesByAscendingIdAcrossPages() {
        db.execute("CREATE INDEX page_ties ON tb_device(create_time DESC,id DESC)");
        for (int i = 7; i >= 1; i--) {
            insert(i, "2026-01-01 12:00:00", "2026-01-01 12:00:00");
        }
        db.update("UPDATE tb_device SET create_time='2026-01-02 12:00:00' WHERE id=4");
        var ids = new ArrayList<Long>();
        for (int page = 1; page <= 5; page++) {
            var result = devices.getPage(new DeviceQueryDTO(), page, 2);
            assertEquals(7L, result.getTotal());
            ids.addAll(result.getRecords().stream().map(DeviceDTO::getId).toList());
        }
        assertEquals(List.of(4L, 1L, 2L, 3L, 5L, 6L, 7L), ids);
    }

    @Test
    void preservesHistoricalFractionsAndRoundTripsBothBounds() {
        String first = "2026-01-01 00:00:00.123456";
        String second = "2026-01-01 00:00:01.000100";
        insert(1, first, second);
        insert(2, "2026-01-01T00:00:00.122999", "2026-01-01 00:00:01.999999");
        var q = new DeviceQueryDTO();
        q.setKeepaliveTimeEnd(LocalDateTime.parse("2026-01-01T00:00:01.000"));
        q.setRegisterTimeStart(LocalDateTime.parse("2026-01-01T00:00:00.123"));
        var page = devices.getPage(q, 1, 2);
        assertEquals(1, page.getTotal());
        var record = page.getRecords().get(0);
        assertEquals(LocalDateTime.parse(first.replace(' ', 'T')), record.getRegisterTime());
        assertEquals(LocalDateTime.parse(second.replace(' ', 'T')), record.getKeepaliveTime());
        var other = devices.getPage(new DeviceQueryDTO(), 1, 2).getRecords().stream()
            .filter(d -> d.getId() == 2L).findFirst().orElseThrow();
        assertEquals(122999000, other.getRegisterTime().getNano());
        assertEquals(999999000, other.getKeepaliveTime().getNano());
        assertEquals(first, db.queryForObject("SELECT register_time FROM tb_device WHERE id=1", String.class));
        assertEquals(second, db.queryForObject("SELECT keepalive_time FROM tb_device WHERE id=1", String.class));
    }
}
