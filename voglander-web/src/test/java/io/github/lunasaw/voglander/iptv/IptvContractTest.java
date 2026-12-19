package io.github.lunasaw.voglander.iptv;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.util.JwtUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IptvContractTest extends BaseAsyncTest {
    @TempDir static Path directory;
    @Autowired private JdbcTemplate db;
    private final HttpClient client = HttpClient.newHttpClient();
    private String admin;
    private String member;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("iptv.db") + "?busy_timeout=10000");
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("local.sip.server.enabled", () -> false);
        properties.add("local.sip.client.enabled", () -> false);
        properties.add("iptv.api.enable", () -> true);
        properties.add("iptv.api.base-url", () -> "http://127.0.0.1:1/api");
        properties.add("voglander.task.runtime-enabled", () -> false);
    }

    @BeforeEach
    void reset() {
        admin = JwtUtils.generateAccessToken(1L, "admin");
        member = JwtUtils.generateAccessToken(434L, "iptv-member");
        db.update("DELETE FROM tb_role_menu WHERE menu_id IN (43401,43402)");
        db.update("DELETE FROM tb_user_role WHERE role_id=434");
        db.update("DELETE FROM tb_role WHERE id=434");
        db.update("DELETE FROM tb_user WHERE id=434");
        db.update("DELETE FROM tb_menu WHERE id IN (43401,43402)");
        db.update("INSERT INTO tb_user(id,username,password) VALUES (434,'iptv-member',?)", UUID.randomUUID().toString());
        db.update("INSERT INTO tb_role(id,role_name) VALUES (434,'iptv-role')");
        db.update("INSERT INTO tb_user_role(user_id,role_id) VALUES (434,434)");
        db.update("INSERT INTO tb_menu(id,menu_code,menu_name,menu_type,permission) VALUES "
            + "(43401,'iptvView','IPTV query',3,'iptv:view'),(43402,'iptvSync','IPTV sync',3,'iptv:sync')");
    }

    @Test
    void checksAuthenticationBeforeBindingAndRechecksActiveGrants() throws Exception {
        String expired = JwtUtils.generateAccessToken(1L, "admin", UUID.randomUUID().toString(),
            Instant.now().minus(JwtUtils.ACCESS_LIFETIME).minusSeconds(120));
        for (String path : List.of("/channel/page?page=invalid", "/channel/get", "/sync/log/page", "/sync/trigger")) {
            assertThat(call(null, path, 401)).doesNotContainKey("data");
            assertThat(call(expired, path, 401)).doesNotContainKey("data");
            assertThat(call(member, path, 403)).doesNotContainKey("data");
            assertThat(call(admin, path, 403)).doesNotContainKey("data");
        }
        call(null, "/statistics?token=" + admin, 401);
        db.update("INSERT INTO tb_role_menu(role_id,menu_id) VALUES(434,43401),(434,43402)");
        success(member, "/statistics");
        call(member, "/sync/trigger?mode=full", 403);
        call(member, "/sync/log/page", 403);
        db.update("UPDATE tb_role SET status=0 WHERE id=434");
        call(member, "/statistics", 403);
        db.update("UPDATE tb_role SET status=1 WHERE id=434");
        db.update("DELETE FROM tb_role_menu WHERE role_id=434 AND menu_id=43401");
        call(member, "/statistics", 403);
        assertNoWork();
    }

    @Test
    void rejectsDisabledRuntimeUnsupportedModesAndExtraPayloads() throws Exception {
        db.update("INSERT INTO tb_role_menu(role_id,menu_id) VALUES(1,43401)");
        call(admin, "/sync/log/page", 403);
        call(admin, "/sync/trigger?mode=full", 403);
        db.update("INSERT INTO tb_role_menu(role_id,menu_id) VALUES(1,43402)");
        for (String path : List.of("/sync/trigger", "/sync/trigger?mode=bad",
            "/sync/trigger?mode=full&mode=incremental", "/sync/trigger?mode=full&userId=1",
            "/sync/log/page?status=other", "/sync/log/page?page=-1", "/channel/get?id=0",
            "/channel/get?id=not-an-id", "/channel/page?page=0", "/channel/page?size=-1",
            "/channel/page?page=2147483648", "/channel/page?language=zh,,en")) {
            error(path, "参数错误");
        }
        error("/channel/page?size=1001", "单页最大 1000 条");
        error("/sync/log/page?size=1001", "单页最大 1000 条");
        error("/channel/get?id=555555", "频道不存在");
        error("/sync/trigger?mode=full", "同步任务未启用");
        error("/sync/trigger?mode=INCREMENTAL", "同步任务未启用");
        var request = HttpRequest.newBuilder(uri("/sync/trigger?mode=full")).header("Authorization", "Bearer " + admin)
            .POST(HttpRequest.BodyPublishers.ofString("unexpected")).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(JSON.parseObject(response.body()).getString("msg")).isEqualTo("参数错误");
        assertThat(success(admin, "/sync/log/page").getJSONObject("data").getLongValue("total")).isZero();
        db.update("DELETE FROM tb_role_menu WHERE role_id=1 AND menu_id=43402");
        call(admin, "/sync/log/page", 403);
        assertNoWork();
    }

    @Test
    void servesLiteralSearchTypedFieldsArraysStatisticsAndNulls() throws Exception {
        db.update("INSERT INTO tb_role_menu(role_id,menu_id) VALUES(1,43401)");
        var created = LocalDateTime.of(2026, 1, 2, 3, 4, 5);
        db.update("INSERT INTO tb_iptv_channel(channel_id,name,country_code,create_time,update_time) VALUES (?,?,?,?,?)",
            "Demo.CN", "100%_' demo", "CN", created, created);
        db.update("INSERT INTO tb_iptv_category(category_id,name) VALUES('news','新闻')");
        db.update("INSERT INTO tb_iptv_country(country_code,name) VALUES('CN','中国')");
        db.update("INSERT INTO tb_iptv_language(language_code,name) VALUES('zho','中文')");
        db.update("INSERT INTO tb_iptv_channel_category(channel_id,category_id) VALUES('Demo.CN','news')");
        db.update("INSERT INTO tb_iptv_channel_language(channel_id,language_code) VALUES('Demo.CN','zho')");
        var data = success(admin, "/channel/page?name=%25_%27&country=CN,US&language=zh,en&category=news")
            .getJSONObject("data");
        assertThat(data.getIntValue("total")).isEqualTo(1);
        var channel = data.getJSONArray("items").getJSONObject(0);
        assertThat(channel.get("id")).isInstanceOf(Number.class);
        assertThat(channel.get("channelId")).isEqualTo("Demo.CN");
        assertThat(channel).containsEntry("logo", null);
        assertThat(channel.getJSONArray("categoryIds")).containsExactly("news");
        assertThat(channel.getJSONArray("languageCodes")).containsExactly("zho");
        assertThat(channel.get("createTime")).isInstanceOf(Number.class);
        assertThat(channel.get("updateTime")).isEqualTo(channel.get("createTime"));
        assertThat(success(admin, "/channel/get?id=" + channel.get("id")).getJSONObject("data")).isEqualTo(channel);
        assertThat(success(admin, "/channel/page?category=unknown").getJSONObject("data").getIntValue("total")).isZero();
        for (String type : List.of("country", "category", "language")) {
            var items = success(admin, "/" + type + "/list").getJSONArray("data");
            assertThat(items).hasSize(1);
            assertThat(items.getJSONObject(0)).containsKeys("id", "name", type + ("category".equals(type) ? "Id" : "Code"));
        }
        var total = success(admin, "/statistics").getJSONObject("data");
        assertThat(total).hasSize(4);
        assertThat(total.values()).containsOnly(1);
        assertThat(success(admin, "/channel/statistics").getJSONObject("data")).isEqualTo(total);
        for (String type : List.of("category", "country")) {
            var items = success(admin, "/statistics/" + type).getJSONArray("data");
            assertThat(items.getJSONObject(0).getLongValue("channelCount")).isEqualTo(1);
        }
    }

    private void assertNoWork() {
        assertThat(db.queryForObject("SELECT COUNT(*) FROM tb_iptv_sync_log", Long.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM tb_biz_task WHERE task_type='IPTV_SYNC'", Long.class)).isZero();
    }

    private JSONObject success(String token, String path) throws Exception {
        var response = call(token, path, 200);
        assertThat(response).containsEntry("code", 0).containsEntry("msg", "success").containsKey("data");
        return response;
    }

    private void error(String path, String message) throws Exception {
        assertThat(call(admin, path, 200)).containsEntry("code", 500).containsEntry("msg", message)
            .containsEntry("data", null);
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + "/iptv" + path);
    }

    private JSONObject call(String token, String path, int status) throws Exception {
        var builder = HttpRequest.newBuilder(uri(path));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (path.startsWith("/sync/trigger")) {
            builder.POST(HttpRequest.BodyPublishers.noBody());
        }
        var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(status);
        var body = JSON.parseObject(response.body());
        if (status != 200) {
            assertThat(body.getIntValue("code")).isEqualTo(status);
        }
        return body;
    }
}
