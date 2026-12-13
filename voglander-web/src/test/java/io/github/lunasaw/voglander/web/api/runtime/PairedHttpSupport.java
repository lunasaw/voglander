package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import io.github.lunasaw.voglander.common.util.PasswordUtils;
import io.github.lunasaw.voglander.config.CacheTestConfig;
import io.github.lunasaw.voglander.config.TestRedisConfig;

@ActiveProfiles("test")
@Import({CacheTestConfig.class, TestRedisConfig.class})
@DirtiesContext
abstract class PairedHttpSupport {
    @TempDir static Path directory;
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    ContractHttp http;
    String admin;
    String member;
    final String adminPassword = UUID.randomUUID().toString();

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry registry) {
        isolate(registry, directory);
    }

    static void isolate(DynamicPropertyRegistry registry, Path directory) {
        registry.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("acceptance.db") + "?busy_timeout=10000&transaction_mode=IMMEDIATE");
        registry.add("user.home", directory::toString);
        registry.add("voglander.image.storage.local-root", () -> directory.resolve("images").toString());
        registry.add("server.address", () -> "127.0.0.1");
        registry.add("sse.type", () -> "local");
        registry.add("logging.level.root", () -> "WARN");
        registry.add("logging.level.io.github.lunasaw.voglander", () -> "WARN");
        registry.add("logging.level.io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect", () -> "OFF");
        registry.add("mybatis-plus.configuration.log-impl", () -> "org.apache.ibatis.logging.nologging.NoLoggingImpl");
        for (String flag : new String[]{"local.sip.enable", "local.sip.server.enabled", "local.sip.client.enabled",
            "sip.enable", "voglander.stream-proxy.scheduled-sync.enabled"}) registry.add(flag, () -> "false");
    }

    @BeforeEach
    void connect() throws Exception {
        String actual = jdbc.queryForObject("SELECT file FROM pragma_database_list WHERE name='main'", String.class);
        assertTrue(Files.isSameFile(directory.resolve("acceptance.db"), Path.of(actual)));
        http = new ContractHttp(port);
        assertEquals(1, jdbc.update("UPDATE tb_user SET password=? WHERE id=1 AND username='admin'",
            PasswordUtils.encode(adminPassword)));
        String password = UUID.randomUUID().toString();
        assertEquals(1, jdbc.update("INSERT INTO tb_user(id,username,password) VALUES(?,?,?)",
            2, "contract-member", PasswordUtils.encode(password)));
        admin = login("admin", adminPassword);
        member = login("contract-member", password);
        http.member = member;
    }

    String login(String account, String password) throws Exception {
        var data = http.json("preview:468952853", "POST", "/auth/login", null,
            Map.of("username", account, "password", password)).getJSONObject("data");
        assertInstanceOf(String.class, data.get("accessToken"));
        assertFalse(data.getString("accessToken").isBlank());
        return data.getString("accessToken");
    }

    int count(String query, Object... args) {
        return jdbc.queryForObject(query, Integer.class, args);
    }

    @AfterEach
    void saveEvidence(TestInfo info) throws Exception {
        if (http != null) {
            try {
                jdbc.update("DELETE FROM tb_user WHERE id=2 AND username='contract-member'");
            } finally {
                http.record(info.getTestMethod().orElseThrow().getName());
            }
        }
    }
}
