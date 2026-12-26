package io.github.lunasaw.voglander.repository.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.MenuManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.mapper.MenuMapper;
import io.github.lunasaw.voglander.repository.mapper.RoleMapper;
import io.github.lunasaw.voglander.repository.mapper.RoleMenuMapper;
import io.github.lunasaw.voglander.repository.mapper.UserRoleMapper;
import io.github.lunasaw.voglander.service.tianyan.TianyanActors;
import io.github.lunasaw.voglander.web.api.menu.MenuController;

class DeviceEventMenuMigrationHttpTest {

    private static final String MIGRATION = "1.0.50-device-event-menu";
    private static final String QUERY = "Device:Device:Query";
    private final SqliteSchemaInitializer initializer = new SqliteSchemaInitializer();
    private final UserManager users = new UserManager();
    private final MenuManager menus = new MenuManager();
    private JdbcTemplate db;

    @BeforeEach
    void prepare(@TempDir Path directory) {
        var ds = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("menus.db"));
        ds.setDriverClassName("org.sqlite.JDBC");
        setField(initializer, "dataSource", ds);
        initializer.initSchemaIfEmpty();
        db = new JdbcTemplate(ds);
        var cfg = new MybatisConfiguration(new Environment("event-menus", new SpringManagedTransactionFactory(), ds));
        cfg.addMapper(UserRoleMapper.class);
        cfg.addMapper(RoleMenuMapper.class);
        cfg.addMapper(RoleMapper.class);
        cfg.addMapper(MenuMapper.class);
        var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
        setField(users, "roleMapper", session.getMapper(RoleMapper.class));
        setField(users, "userRoleMapper", session.getMapper(UserRoleMapper.class));
        setField(users, "roleMenuMapper", session.getMapper(RoleMenuMapper.class));
        setField(users, "menuMapper", session.getMapper(MenuMapper.class));
        setField(menus, "userManager", users);
    }

    @Test
    void freshInstallAndExistingRoleManagementUseRealMappersAndMenuTree() throws Exception {
        assertEquals(1, history());
        assertEquals(0, count("SELECT count(*) FROM tb_event_resource_acl"));
        assertTrue(users.hasActiveRolePermission(1L, QUERY));
        var device = deviceFor(1L);
        var pages = device.getJSONArray("children");
        assertTrue(pages.stream().map(JSONObject.class::cast).anyMatch(row -> "DeviceList".equals(row.getString("name"))));
        assertEvent(pages);
        createUserWithRole(712);
        assertFalse(users.hasActiveRolePermission(712L, QUERY));
        assertTrue(routes(712L).isEmpty());
        db.update("INSERT INTO tb_role_menu(role_id,menu_id) VALUES(712,500),(712,503)");
        assertTrue(users.hasActiveRolePermission(712L, QUERY));
        assertEquals(List.of(QUERY), users.getUserPermissions(712L));
        var onlyEvent = deviceFor(712L).getJSONArray("children");
        assertEquals(1, onlyEvent.size());
        assertEvent(onlyEvent);
        db.update("UPDATE tb_role SET status=0 WHERE id=712");
        assertFalse(users.hasActiveRolePermission(712L, QUERY));
        assertFalse(users.getUserPermissions(712L).contains(QUERY));
        assertFalse(routes(712L).toJSONString().contains("DeviceEventList"));
        assertEquals(0, count("SELECT count(*) FROM tb_event_resource_acl"));
    }

    @Test
    void resolvesActualParentAndDoesNotRestoreRevokedGrantOrPromoteQueryRole() throws Exception {
        prepareOldDatabase();
        createUserWithRole(712);
        db.update("INSERT INTO tb_role_menu(role_id,menu_id) VALUES (712,500),(712,501)");
        db.update("UPDATE tb_menu SET id=9700 WHERE id=500");
        db.update("UPDATE tb_menu SET parent_id=9700 WHERE parent_id=500");
        db.update("UPDATE tb_role_menu SET menu_id=9700 WHERE menu_id=500");
        var before = db.queryForList("SELECT * FROM tb_menu ORDER BY id");
        initializer.initSchemaIfEmpty();
        initializer.initSchemaIfEmpty();
        assertEquals(1, history());
        assertEquals(before, db.queryForList("SELECT * FROM tb_menu WHERE menu_code<>'DeviceEventList' ORDER BY id"));
        assertEquals(9700, count("SELECT parent_id FROM tb_menu WHERE menu_code='DeviceEventList'"));
        assertEvent(deviceFor(1L).getJSONArray("children"));
        assertTrue(users.hasActiveRolePermission(712L, QUERY));
        assertFalse(routes(712L).toJSONString().contains("DeviceEventList"));
        assertEquals(1, db.update("DELETE FROM tb_role_menu WHERE menu_id=503"));
        initializer.initSchemaIfEmpty();
        assertFalse(routes(1L).toJSONString().contains("DeviceEventList"));
        assertEquals(0, count("SELECT count(*) FROM tb_event_resource_acl"));
    }

    @Test
    void reuseAnExactExistingMenuAndSupplyOnlyTheMissingParentLink() throws Exception {
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", MIGRATION);
        db.update("UPDATE tb_menu SET id=9999 WHERE menu_code='DeviceEventList'");
        db.update("UPDATE tb_role_menu SET menu_id=9999 WHERE menu_id=503");
        createUserWithRole(752);
        db.update("INSERT INTO tb_role_menu(role_id,menu_id) VALUES(752,9999)");
        initializer.initSchemaIfEmpty();
        assertEquals(9999, count("SELECT id FROM tb_menu WHERE menu_code='DeviceEventList'"));
        assertEquals(List.of(500, 9999), db.queryForList(
            "SELECT menu_id FROM tb_role_menu WHERE role_id=752 ORDER BY menu_id", Integer.class));
        assertEvent(deviceFor(752L).getJSONArray("children"));
        assertEquals(0, count("SELECT count(*) FROM tb_event_resource_acl"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "INSERT INTO tb_menu(id,menu_code,menu_name,path) VALUES(503,'Custom','mine','/other')",
        "INSERT INTO tb_menu(id,menu_code,menu_name,path) VALUES(9710,'Other','mine','/device')",
        "INSERT INTO tb_menu(id,menu_code,menu_name,path,component) VALUES(9720,'Other','mine','/device/events','/other')",
        "INSERT INTO tb_menu(id,menu_code,menu_name,path) VALUES(9730,'DeviceEventList','mine','/wrong')",
        "UPDATE tb_menu SET status=0 WHERE menu_code='Device'",
        "INSERT INTO tb_role_menu(role_id,menu_id) VALUES(1,503)"
    })
    void conflictsLeaveCustomDataAndHistoryUntouched(String conflict) {
        prepareOldDatabase();
        db.execute(conflict);
        var before = db.queryForList("SELECT * FROM tb_menu ORDER BY id");
        var roles = db.queryForList("SELECT * FROM tb_role_menu ORDER BY id");
        assertThrows(RuntimeException.class, initializer::initSchemaIfEmpty);
        assertEquals(0, history());
        assertEquals(before, db.queryForList("SELECT * FROM tb_menu ORDER BY id"));
        assertEquals(roles, db.queryForList("SELECT * FROM tb_role_menu ORDER BY id"));
    }

    @Test
    void historyFailureRollsBackTheWholeChangeAndAllowsResume() {
        prepareOldDatabase();
        db.execute("CREATE TRIGGER fail_event_history BEFORE INSERT ON schema_migration_history "
            + "WHEN NEW.migration_key='1.0.50-device-event-menu' BEGIN SELECT RAISE(ABORT,'interrupted'); END");
        assertThrows(RuntimeException.class, initializer::initSchemaIfEmpty);
        assertEquals(0, history());
        assertEquals(0, count("SELECT count(*) FROM tb_menu WHERE menu_code='DeviceEventList'"));
        assertEquals(0, count("SELECT count(*) FROM tb_role_menu WHERE menu_id=503"));
        db.execute("DROP TRIGGER fail_event_history");
        initializer.initSchemaIfEmpty();
        assertEquals(1, history());
        assertEquals(1, count("SELECT count(*) FROM tb_role_menu WHERE menu_id=503"));
    }

    private void prepareOldDatabase() {
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", MIGRATION);
        db.update("DELETE FROM tb_role_menu WHERE menu_id=503");
        db.update("DELETE FROM tb_menu WHERE menu_code='DeviceEventList'");
    }

    private int count(String sql) {
        return db.queryForObject(sql, Integer.class);
    }

    private int history() {
        return db.queryForObject("SELECT count(*) FROM schema_migration_history WHERE migration_key=?", Integer.class, MIGRATION);
    }

    private void createUserWithRole(long id) {
        db.update("INSERT INTO tb_user(id,username,password,status) VALUES (?,?,?,1)", id, "viewer-" + id, UUID.randomUUID().toString());
        db.update("INSERT INTO tb_role(id,role_name,status) VALUES (?,?,1)", id, "viewer-" + id);
        db.update("INSERT INTO tb_user_role(user_id,role_id) VALUES (?,?)", id, id);
    }

    private JSONObject deviceFor(long id) throws Exception {
        return routes(id).stream().map(JSONObject.class::cast)
            .filter(root -> "Device".equals(root.getString("name")) && "/device".equals(root.getString("path")))
            .findFirst().orElseThrow();
    }

    private static void assertEvent(JSONArray pages) {
        var matched = pages.stream().map(JSONObject.class::cast)
            .filter(page -> "DeviceEventList".equals(page.getString("name"))).toList();
        assertEquals(1, matched.size());
        JSONObject item = matched.get(0);
        assertEquals("/device/events", item.getString("path"));
        assertEquals("/device-event/list", item.getString("component"));
        assertEquals("deviceEvent.title", item.getJSONObject("meta").getString("title"));
        assertFalse(item.getJSONObject("meta").getBooleanValue("hideInMenu"));
    }

    private JSONArray routes(long id) throws Exception {
        AuthService auth = mock(AuthService.class);
        var user = new UserDTO();
        user.setId(id);
        user.setStatus(1);
        String token = UUID.randomUUID().toString();
        when(auth.getUserByToken(token)).thenReturn(user);
        var controller = new MenuController();
        setField(controller, "menuManager", menus);
        setField(controller, "visionAuth", auth);
        setField(controller, "tianyanActors", mock(TianyanActors.class));
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var response = mvc.perform(get("/api/system/menu/permissions").contextPath("/api")
            .header("Authorization", "Bearer " + token)).andReturn().getResponse();
        assertEquals(200, response.getStatus());
        var body = JSON.parseObject(response.getContentAsByteArray());
        assertEquals(0, body.getInteger("code"));
        return body.getJSONArray("data");
    }
}
