package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.stream.LongStream;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import io.github.lunasaw.voglander.BaseAsyncTest;

@DirtiesContext
class ManagementPagingHttpTest extends BaseAsyncTest {

    @TempDir static Path directory;
    private static final String PASSWORD = UUID.randomUUID().toString();
    @Autowired JdbcTemplate db;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("paging.db") + "?busy_timeout=10000");
        properties.add("spring.datasource.dynamic.datasource.master.hikari.connection-init-sql",
            () -> "PRAGMA reverse_unordered_selects = ON");
        properties.add("voglander.bootstrap.admin-password", () -> PASSWORD);
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("local.sip.server.enabled", () -> false);
        properties.add("local.sip.client.enabled", () -> false);
        properties.add("mybatis-plus.configuration.log-impl", () -> "org.apache.ibatis.logging.nologging.NoLoggingImpl");
    }

    @Test
    void equalCreationTimesHaveStablePagesAndFiltersCountOnlyMatches() throws Exception {
        String file = db.queryForObject("SELECT file FROM pragma_database_list WHERE name='main'", String.class);
        assertTrue(Files.isSameFile(directory.resolve("paging.db"), Path.of(file)));
        RuntimeHttp http = new RuntimeHttp(port, JSONObject.of(
            "GET /system/role/list", 200, "GET /user/list", 200,
            "GET /api/v1/mediaNode/pageListByEntity/{page}/{size}", 200,
            "GET /api/v1/mediaNode/pageList/{page}/{size}", 200));
        String token = http.json("POST", "/auth/login", null, JSONObject.of("username", "admin", "password", PASSWORD),
            null, 200, 0).getString("accessToken");
        // Include the two bootstrap roles and the bootstrap user in the 21 rows.
        try {
            seed();
            assertAll(
                () -> check(http, token, "/system/role/list?pageNum=%d&pageSize=20", "&name="),
                () -> check(http, token, "/user/list?pageNum=%d&pageSize=20", "&username="),
                () -> check(http, token, "/api/v1/mediaNode/pageListByEntity/%d/20", "?serverId="),
                () -> assertPage(http.get("/api/v1/mediaNode/pageList/2/20", token), 21, List.of(21L)));
        } finally {
            db.update("DELETE FROM tb_media_node WHERE server_id LIKE 'paging-%'");
            db.update("DELETE FROM tb_user WHERE username LIKE 'paging-%'");
            db.update("DELETE FROM tb_role WHERE role_name LIKE 'paging-%'");
        }
    }

    private void seed() {
        // Force a query plan where sorting on the timestamp alone does not order ties by ascending ID.
        db.execute("CREATE INDEX paging_roles ON tb_role(create_time DESC, id DESC)");
        db.execute("CREATE INDEX paging_users ON tb_user(create_time DESC, id DESC)");
        for (int id = 1; id <= 21; id++) {
            String name = "paging-" + id;
            if (id > 2) {
                db.update("INSERT INTO tb_role(id, role_name) VALUES (?, ?)", id, name);
            }
            if (id > 1) {
                db.update("INSERT INTO tb_user(id, username, password) VALUES (?, ?, ?)", id, name, UUID.randomUUID().toString());
            }
            db.update("INSERT INTO tb_media_node(id, server_id, host, secret, enabled) VALUES (?, ?, ?, ?, 0)",
                id, name, "http://127.0.0.1", UUID.randomUUID().toString());
        }
        db.update("UPDATE tb_role SET create_time = CURRENT_TIMESTAMP");
        db.update("UPDATE tb_user SET create_time = CURRENT_TIMESTAMP");
    }

    private static void check(RuntimeHttp http, String token, String path, String filter) throws Exception {
        String first = path.formatted(1);
        assertPage(http.get(first, token), 21, LongStream.rangeClosed(1, 20).boxed().toList());
        assertPage(http.get(path.formatted(2), token), 21, List.of(21L));
        assertPage(http.get(first + filter + "paging-21", token), 1, List.of(21L));
        assertPage(http.get(first + filter + "paging-absent", token), 0, List.of());
    }

    private static void assertPage(JSONObject data, int total, List<Long> ids) {
        assertEquals(total, data.get("total"));
        assertEquals(ids, data.getJSONArray("items").stream().map(row -> ((JSONObject) row).getLong("id")).toList());
    }
}
