package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.method.HandlerMethod;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.web.api.role.req.RoleCreateReq;
import io.github.lunasaw.voglander.web.api.role.req.RoleUpdateReq;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;

@DirtiesContext
class RoleWriteAuthorizationHttpTest extends BaseAsyncTest {
    private static final String ROOT = "/system/role";
    @TempDir static Path directory;
    @Autowired JdbcTemplate db;
    @Autowired TestRestTemplate client;
    @Autowired JwtAuthInterceptor interceptor;

    private final String name = "role-" + UUID.randomUUID();
    private final String member = "member-" + UUID.randomUUID();
    private final RoleUpdateReq update = new RoleUpdateReq(name + "-edited", name, 0, List.of());
    private RuntimeHttp http;
    private String adminToken;
    private String memberToken;
    private Long memberRole;
    private RoleCreateReq create;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("roles.db") + "?busy_timeout=10000");
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("local.sip.server.enabled", () -> false);
        properties.add("local.sip.client.enabled", () -> false);
        properties.add("mybatis-plus.configuration.log-impl", () -> "org.apache.ibatis.logging.nologging.NoLoggingImpl");
    }

    @BeforeEach
    void setUp() throws Exception {
        String file = db.queryForObject("SELECT file FROM pragma_database_list WHERE name='main'", String.class);
        assertTrue(Files.isSameFile(directory.resolve("roles.db"), Path.of(file)));
        http = new RuntimeHttp(port, JSONObject.of("POST " + ROOT, 200, "PUT " + ROOT + "/{id}", 200,
            "DELETE " + ROOT + "/{id}", 200, "GET " + ROOT + "/{id}", 200));
        db.update("INSERT INTO tb_user(username, password) VALUES (?, ?)", member, UUID.randomUUID().toString());
        Long userId = db.queryForObject("SELECT id FROM tb_user WHERE username=?", Long.class, member);
        db.update("INSERT INTO tb_role(role_name) VALUES (?)", member);
        memberRole = roleId(member);
        db.update("INSERT INTO tb_user_role(user_id,role_id) VALUES (?,?)", userId, memberRole);
        memberToken = JwtUtils.generateAccessToken(userId, member);
        adminToken = JwtUtils.generateAccessToken(1L, "admin");
        create = new RoleCreateReq(name, name, 1, List.of(menuId("System:Role:List")));
    }

    @AfterEach
    void cleanUp() {
        // 临时库未验证时禁止写入。
        if (http == null) return;
        db.update("DELETE FROM tb_user_role WHERE user_id IN (SELECT id FROM tb_user WHERE username=?)", member);
        db.update("DELETE FROM tb_user WHERE username=?", member);
        db.update("DELETE FROM tb_role_menu WHERE role_id IN (SELECT id FROM tb_role WHERE role_name IN (?,?,?))",
            member, name, update.getName());
        db.update("DELETE FROM tb_role WHERE role_name IN (?,?,?)", member, name, update.getName());
    }

    // Apifox 9147851 / vgl-11 至 vgl-13
    @ParameterizedTest
    @CsvSource({"/system/role, POST", "/system/role/list, GET", "/system/role/910027, DELETE GET PUT"})
    void roleOptionsReturnOnlyMetadata(String path, String methods) {
        assertRoleStateUnchanged(() -> {
            var response = client.exchange(path, HttpMethod.OPTIONS, HttpEntity.EMPTY, byte[].class);
            assertEquals(HttpStatus.OK, response.getStatusCode());
            assertNull(response.getBody());
            for (String method : methods.split(" ")) {
                assertTrue(response.getHeaders().getAllow().contains(HttpMethod.valueOf(method)), method);
            }
        });
    }

    @Test
    void otherOptionsStillRequireAuthentication() throws Exception {
        var other = client.exchange("/api/v1/media-node-capabilities/1", HttpMethod.OPTIONS, HttpEntity.EMPTY, byte[].class);
        assertEquals(HttpStatus.UNAUTHORIZED, other.getStatusCode());

        // 显式业务方法即使同路径、同签名，也不能取得框架自动 OPTIONS 的豁免。
        class BusinessOptions {
            public HttpHeaders handle() {
                return new HttpHeaders();
            }
        }
        var request = new MockHttpServletRequest("OPTIONS", ROOT);
        request.setServletPath(ROOT);
        var response = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(request, response, new HandlerMethod(new BusinessOptions(), "handle")));
        assertEquals(401, response.getStatus());
    }

    @Test
    void deniedWritesPreserveRoleAndGrants() throws Exception {
        denied("POST", ROOT, null, JSONObject.from(create), 401);
        denied("POST", ROOT, memberToken, JSONObject.from(create), 403);
        long id = createRole(adminToken);
        String path = ROOT + "/" + id;
        var before = http.get(path, adminToken);
        denied("PUT", path, null, JSONObject.from(update), 401);
        denied("PUT", path, memberToken, JSONObject.from(update), 403);
        denied("DELETE", path, null, null, 401);
        denied("DELETE", path, memberToken, null, 403);
        assertEquals(before, http.get(path, adminToken));
        editAndReadBack(id, adminToken);
        deleteAndReadBack(id, adminToken);
    }

    @Test
    void eachWriteRequiresItsOwnPermission() throws Exception {
        grantOnly("System:Role:Create");
        long id = createRole(memberToken);
        String path = ROOT + "/" + id;
        denied("PUT", path, memberToken, JSONObject.from(update), 403);
        grantOnly("System:Role:Edit");
        denied("POST", ROOT, memberToken, JSONObject.from(create), 403);
        editAndReadBack(id, memberToken);
        denied("DELETE", path, memberToken, null, 403);
        grantOnly("System:Role:Delete");
        denied("PUT", path, memberToken, JSONObject.from(update), 403);
        deleteAndReadBack(id, memberToken);
    }

    @Test
    void disabledGrantCannotAuthorizeUntilRestored() throws Exception {
        grantOnly("System:Role:Edit");
        long id = createRole(adminToken);
        // 同时保留一个启用但无编辑权限的角色，避免仅检查是否存在启用角色。
        db.update("INSERT INTO tb_user_role(user_id,role_id) SELECT user_id,? FROM tb_user_role WHERE role_id=?",
            id, memberRole);
        String path = ROOT + "/" + id;
        var before = http.get(path, adminToken);
        setGrantStatus(0);
        denied("PUT", path, memberToken, JSONObject.from(update), 403);
        assertEquals(before, http.get(path, adminToken));
        setGrantStatus(1);
        editAndReadBack(id, memberToken);
    }

    private void setGrantStatus(int status) throws Exception {
        var edit = new RoleUpdateReq(member, member, status, List.of(menuId("System:Role:Edit")));
        String path = ROOT + "/" + memberRole;
        http.json("PUT", path, adminToken, JSONObject.from(edit), null, 200, 0);
        var role = http.get(path, adminToken);
        assertEquals(status, role.getInteger("status"));
        assertEquals(edit.getPermissions(), role.getJSONArray("permissions").toJavaList(Long.class));
    }

    private void denied(String method, String path, String token, JSONObject body, int status) {
        assertRoleStateUnchanged(() -> http.json(method, path, token, body, null, status, status));
    }

    private void assertRoleStateUnchanged(Executable request) {
        // 关联记录也比较主键和时间，避免删掉再插回相同权限时误判为未写入。
        var roles = db.queryForList("SELECT * FROM tb_role ORDER BY id");
        var grants = db.queryForList("SELECT * FROM tb_role_menu ORDER BY id");
        var memberships = db.queryForList("SELECT * FROM tb_user_role ORDER BY id");
        assertAll(request,
            () -> assertEquals(roles, db.queryForList("SELECT * FROM tb_role ORDER BY id")),
            () -> assertEquals(grants, db.queryForList("SELECT * FROM tb_role_menu ORDER BY id")),
            () -> assertEquals(memberships, db.queryForList("SELECT * FROM tb_user_role ORDER BY id")));
    }

    private long createRole(String token) throws Exception {
        http.json("POST", ROOT, token, JSONObject.from(create), null, 200, 0);
        long id = roleId(name);
        var role = http.get(ROOT + "/" + id, adminToken);
        assertEquals(name, role.getString("name"));
        assertEquals(create.getPermissions(), role.getJSONArray("permissions").toJavaList(Long.class));
        return id;
    }

    private void editAndReadBack(long id, String token) throws Exception {
        http.json("PUT", ROOT + "/" + id, token, JSONObject.from(update), null, 200, 0);
        var role = http.get(ROOT + "/" + id, adminToken);
        assertEquals(update.getName(), role.getString("name"));
        assertEquals(update.getStatus(), role.getInteger("status"));
        assertTrue(role.getJSONArray("permissions").isEmpty());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_role_menu WHERE role_id=?", Integer.class, id));
    }

    private void deleteAndReadBack(long id, String token) throws Exception {
        http.json("DELETE", ROOT + "/" + id, token, null, null, 200, 0);
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_role WHERE id=?", Integer.class, id));
    }

    private void grantOnly(String permission) {
        db.update("DELETE FROM tb_role_menu WHERE role_id=?", memberRole);
        db.update("INSERT INTO tb_role_menu(role_id,menu_id) VALUES (?,?)", memberRole, menuId(permission));
    }

    private Long roleId(String roleName) {
        return db.queryForObject("SELECT id FROM tb_role WHERE role_name=?", Long.class, roleName);
    }

    private Long menuId(String permission) {
        return db.queryForObject("SELECT id FROM tb_menu WHERE permission=?", Long.class, permission);
    }
}
