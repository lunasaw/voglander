package io.github.lunasaw.voglander.repository.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.POST;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.util.PasswordUtils;
import io.github.lunasaw.voglander.web.api.auth.vo.LoginReq;

@DirtiesContext
@ContextConfiguration(initializers = BusinessTaskMenuMigrationHttpTest.ProductionAdvice.class)
class BusinessTaskMenuMigrationHttpTest extends BaseAsyncTest {
    private static final String TASK = "/api/v1/business-tasks/statistics";
    private static final String CASCADE = "/api/v1/cascade/platform/getPage";
    @TempDir static Path directory;
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate transaction;
    @Autowired TestRestTemplate client;

    // ApplicationWeb scans the entire test classpath, including nested standalone MVC fixtures.
    // Keep the application's own exception handlers when testing the actual HTTP denial contract.
    static class ProductionAdvice implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext context) {
            context.addBeanFactoryPostProcessor(factory -> {
                for (String name : factory.getBeanDefinitionNames()) {
                    if (!(factory.getBeanDefinition(name) instanceof AnnotatedBeanDefinition bean)
                        || !bean.getMetadata().hasAnnotation(RestControllerAdvice.class.getName())
                        || bean.getMetadata().getEnclosingClassName() == null) continue;
                    Class<?> type = factory.getType(name, false);
                    var testClasses = BusinessTaskMenuMigrationHttpTest.class.getProtectionDomain().getCodeSource();
                    if (type != null && testClasses != null && testClasses.equals(type.getProtectionDomain().getCodeSource())) {
                        ((BeanDefinitionRegistry) factory).removeBeanDefinition(name);
                    }
                }
            });
        }
    }

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("menus.db") + "?busy_timeout=10000");
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("local.sip.server.enabled", () -> false);
        properties.add("local.sip.client.enabled", () -> false);
        properties.add("sip.server.enabled", () -> false);
        properties.add("sip.client.enabled", () -> false);
        properties.add("mybatis-plus.configuration.log-impl", () -> "org.apache.ibatis.logging.nologging.NoLoggingImpl");
    }

    @Test
    void repeatedUpgrade_shouldPreserveAuthenticatedAccessAndMenuParents() throws Exception {
        String file = db.queryForObject("SELECT file FROM pragma_database_list WHERE name='main'", String.class);
        assertTrue(Files.isSameFile(directory.resolve("menus.db"), Path.of(file)));
        db.update("INSERT INTO tb_menu(id,parent_id,menu_code,menu_name,menu_type,path,component,permission)"
            + " VALUES(600,0,'Cascade','cascade.title',1,'/cascade','','')");
        db.update("UPDATE tb_menu SET parent_id=600,path=substr(path,8) WHERE id IN (601,602)");
        var task = account(4511, 800, 801);
        var cascade = account(4512, 600, 601);
        var member = account(4513);
        check(task, "Task:Query", "/task", "/task/center");
        check(cascade, "Cascade:Platform:List", "/cascade", "/cascade/platform");
        check(member, null, null, null);

        var scripts = new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/sqlite/1.0.9-durable-business-task-engine.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.10-menu-restructure.sql"));
        for (int i = 0; i < 2; i++) {
            transaction.executeWithoutResult(status -> scripts.execute(db.getDataSource()));
            check(task, "Task:Query", "/task", "/task/center");
            check(cascade, "Cascade:Platform:List", "/device", "/device/cascade/platform");
            check(member, null, null, null);
        }
        call(GET, TASK, null, null, 401, 401);
        call(POST, CASCADE, null, null, 401, 401);
    }

    private LoginReq account(int id, int... menus) {
        var login = new LoginReq("menu-" + id, UUID.randomUUID().toString());
        db.update("INSERT INTO tb_user(id,username,password) VALUES(?,?,?)", id,
            login.getUsername(), PasswordUtils.encode(login.getPassword()));
        db.update("INSERT INTO tb_role(id,role_name) VALUES(?,?)", id, login.getUsername());
        db.update("INSERT INTO tb_user_role(user_id,role_id) VALUES(?,?)", id, id);
        for (int menu : menus) db.update("INSERT INTO tb_role_menu(role_id,menu_id) VALUES(?,?)", id, menu);
        return login;
    }

    private void check(LoginReq login, String permission, String parent, String child) {
        String token = call(POST, "/auth/login", null, login, 200, 0).getJSONObject("data").getString("accessToken");
        var codes = call(GET, "/auth/codes", token, null, 200, 0).getJSONArray("data");
        assertEquals(permission == null ? List.of() : List.of(permission), codes);
        var roots = call(GET, "/system/menu/permissions", token, null, 200, 0).getJSONArray("data");
        assertEquals(parent == null ? 0 : 1, roots.size());
        if (parent != null) {
            var root = roots.getJSONObject(0);
            assertEquals(parent, root.getString("path"));
            var children = root.getJSONArray("children");
            assertEquals(1, children.size());
            assertEquals(child, children.getJSONObject(0).getString("path"));
        }
        boolean query = "Task:Query".equals(permission);
        call(GET, TASK, token, null, query ? 200 : 403, query ? 0 : 720006);
        // The existing platform list requires authentication only. Menu visibility is checked separately.
        call(POST, CASCADE, token, null, 200, 0);
    }

    private JSONObject call(HttpMethod method, String path, String token, LoginReq login, int status, int code) {
        var headers = new HttpHeaders();
        if (token != null) headers.setBearerAuth(token);
        var response = client.exchange(path, method, new HttpEntity<>(login, headers), String.class);
        assertEquals(status, response.getStatusCode().value(), path);
        var json = JSON.parseObject(response.getBody());
        assertNotNull(json, path);
        assertEquals(code, json.getInteger("code"), path);
        if (status == 200) assertNotNull(json.get("data"), path);
        else assertNull(json.get("data"), path);
        return json;
    }
}
