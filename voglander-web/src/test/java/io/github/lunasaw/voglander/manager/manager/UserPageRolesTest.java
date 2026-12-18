package io.github.lunasaw.voglander.manager.manager;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.stream.LongStream;

import javax.sql.DataSource;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import io.github.lunasaw.voglander.manager.domaon.dto.MenuDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.RoleDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.impl.RoleServiceImpl;
import io.github.lunasaw.voglander.manager.service.impl.UserServiceImpl;
import io.github.lunasaw.voglander.repository.config.MybatisPlusConfig;
import io.github.lunasaw.voglander.repository.mapper.MenuMapper;
import io.github.lunasaw.voglander.repository.mapper.RoleMapper;
import io.github.lunasaw.voglander.repository.mapper.RoleMenuMapper;
import io.github.lunasaw.voglander.repository.mapper.UserMapper;
import io.github.lunasaw.voglander.repository.mapper.UserRoleMapper;
import io.github.lunasaw.voglander.web.api.user.UserController;
import io.github.lunasaw.voglander.web.api.user.req.UserQueryReq;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class UserPageRolesTest {
    @TempDir
    Path directory;

    private int queryCount;
    private final UserServiceImpl service = new UserServiceImpl();
    private final UserManager users = new UserManager();
    private final MenuManager menus = new MenuManager();
    private JdbcTemplate db;

    @BeforeEach
    void setup() {
        initialize(new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("users.db")));
    }

    private void initialize(DataSource source) {
        db = new JdbcTemplate(source);
        db.execute("""
            CREATE TABLE tb_user (id INTEGER PRIMARY KEY, username VARCHAR(80), password TEXT, nickname TEXT,
                email TEXT, phone TEXT, avatar TEXT, status INTEGER, last_login TIMESTAMP NULL, extend TEXT,
                create_time TIMESTAMP NULL, update_time TIMESTAMP NULL)
            """);
        db.execute("""
            CREATE TABLE tb_role (id INTEGER PRIMARY KEY, role_name TEXT, description TEXT, status INTEGER,
                extend TEXT, create_time TIMESTAMP NULL, update_time TIMESTAMP NULL)
            """);
        db.execute("""
            CREATE TABLE tb_user_role (id INTEGER PRIMARY KEY, user_id INTEGER, role_id INTEGER, create_time TIMESTAMP NULL)
            """);
        db.execute("CREATE UNIQUE INDEX uk_user_role ON tb_user_role (user_id, role_id)");
        var cfg = new MybatisConfiguration(new Environment("users", new SpringManagedTransactionFactory(), counting(source)));
        var plugins = new MybatisPlusConfig();
        setField(plugins, "dataSource", source);
        cfg.addInterceptor(plugins.mybatisPlusInterceptor());
        cfg.addMapper(UserMapper.class);
        cfg.addMapper(UserRoleMapper.class);
        cfg.addMapper(RoleMapper.class);
        cfg.addMapper(MenuMapper.class);
        cfg.addMapper(RoleMenuMapper.class);
        var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
        setField(users, "roleMapper", session.getMapper(RoleMapper.class));
        setField(users, "userMapper", session.getMapper(UserMapper.class));
        setField(users, "userRoleMapper", session.getMapper(UserRoleMapper.class));
        setField(users, "roleMenuMapper", session.getMapper(RoleMenuMapper.class));
        setField(users, "menuMapper", session.getMapper(MenuMapper.class));
        setField(menus, "userManager", users);
        var roles = new RoleManager();
        setField(roles, "roleMapper", session.getMapper(RoleMapper.class));
        var roleService = new RoleServiceImpl();
        setField(roleService, "roleManager", roles);
        setField(service, "roleService", roleService);
        setField(service, "baseMapper", session.getMapper(UserMapper.class));
        setField(service, "userManager", users);
        db.update("""
            INSERT INTO tb_role (id, role_name, description, status, extend, create_time) VALUES
            (10, 'first', NULL, 1, 'extra', '2020-01-01 01:02:03'),
            (20, 'hidden', NULL, 0, NULL, NULL), (30, 'last', 'detail', 1, NULL, NULL)
            """);
        db.update("""
            INSERT INTO tb_user_role (id, user_id, role_id) VALUES
            (1,1,30),(2,1,20),(3,1,10),(4,1,99),(5,2,20),(6,3,30),(7,5,99)
            """);
    }

    private void seed(int count) {
        db.batchUpdate("INSERT INTO tb_user (id, username, status, create_time) VALUES (?, ?, ?, '2021-02-03 04:05:06')",
            LongStream.rangeClosed(1, count).mapToObj(id -> new Object[]{id, "member" + id, id == 2 ? 0 : 1}).toList());
    }

    private UserDTO page(int number, int size) {
        var dto = new UserDTO();
        dto.setPageNum(number);
        dto.setPageSize(size);
        return dto;
    }

    @Test
    void oneAndFiftyRowsUseConstantQueries() {
        seed(50);
        var first = service.getUserList(page(1, 1));
        assertEquals(50, first.getTotal());
        assertEquals(1, first.getRecords().size());
        int one = queryCount;
        queryCount = 0;
        var full = service.getUserList(page(1, 50));
        assertEquals(50, full.getTotal());
        assertEquals(LongStream.rangeClosed(1, 50).boxed().toList(), full.getRecords().stream().map(UserDTO::getId).toList());
        assertEquals(List.of(4, 4), List.of(one, queryCount), "SQL counts for 1 and 50 users");
    }

    @Test
    void oversizedPageLoadsAllBatchesWithoutSplittingAUsersRoles() {
        seed(1001);
        db.update("""
            INSERT INTO tb_user_role (id,user_id,role_id) VALUES
            (11,500,30),(12,501,10),(13,1000,20),(14,1001,30),(15,1001,99)
            """);
        var result = service.getUserList(page(1, 1001));
        assertEquals(1001, result.getTotal());
        assertEquals(24, queryCount);
        var rows = result.getRecords();
        assertEquals(30L, rows.get(499).getRoles().get(0).getId());
        assertEquals(10L, rows.get(500).getRoles().get(0).getId());
        assertTrue(rows.get(999).getRoles().isEmpty());
        assertEquals(List.of(20L), rows.get(999).getRoleIds());
        assertEquals(users.getUserRoleIds(1001L), rows.get(1000).getRoleIds());
        assertEquals(30L, rows.get(1000).getRoles().get(0).getId());
    }

    @Test
    void pageMatchesIndependentRoleReadsAndFilteredTotals() {
        seed(6);
        var rows = service.getUserList(page(1, 6)).getRecords();
        assertEquals(6, rows.size());
        for (UserDTO user : rows) {
            var detail = service.getUserById(user.getId());
            assertEquals(detail.getRoleIds(), user.getRoleIds());
            assertArrayEquals(JSON.toJSONBytes(detail.getRoles()), JSON.toJSONBytes(user.getRoles()));
        }
        assertEquals(List.of(10L, 20L, 30L, 99L), rows.get(0).getRoleIds());
        assertEquals(List.of(10L, 30L), rows.get(0).getRoles().stream().map(RoleDTO::getId).toList());
        assertEquals(List.of(20L), rows.get(1).getRoleIds());
        assertTrue(rows.get(1).getRoles().isEmpty());
        assertTrue(rows.get(3).getRoleIds().isEmpty());
        assertTrue(rows.get(3).getRoles().isEmpty());
        assertEquals(List.of(99L), rows.get(4).getRoleIds());
        assertTrue(rows.get(4).getRoles().isEmpty());
        var filter = page(2, 4);
        filter.setStatus(1);
        var last = service.getUserList(filter);
        assertEquals(5, last.getTotal());
        assertEquals(6L, last.getRecords().get(0).getId());
        queryCount = 0;
        filter.setPageNum(3);
        var empty = service.getUserList(filter);
        assertEquals(5, empty.getTotal());
        assertTrue(empty.getRecords().isEmpty());
        assertEquals(1, queryCount);
        filter.setUsername("missing' OR 1=1 --");
        assertEquals(0, service.getUserList(filter).getTotal());
    }

    @Test
    void usernameAndPageKeepExistingVisibilityAndNulls() {
        seed(3);
        String marker = UUID.randomUUID().toString();
        db.update("UPDATE tb_user SET password=?, extend=? WHERE id=1", marker, marker);
        assertNull(service.getUserByUsername(null));
        assertNull(service.getUserByUsername("  "));
        assertNull(service.getUserByUsername("missing"));
        assertNull(service.getUserByUsername("member2"));
        assertEquals(0, service.getUserForLogin("member2").getStatus());
        var member = service.getUserByUsername("member1");
        assertEquals(1L, member.getId());
        assertNull(member.getEmail());
        assertNull(member.getLastLogin());
        assertTrue(marker.equals(member.getPassword()));
        assertEquals(users.getUserRoleIds(1L), member.getRoleIds());
        assertEquals(2, member.getRoles().size());
        var controller = new UserController();
        setField(controller, "userManager", users);
        var response = controller.getUserList(new UserQueryReq());
        assertEquals(0, response.getCode());
        assertEquals(3L, response.getData().getTotal());
        assertFalse(JSON.toJSONString(response).contains(marker));
        var row = response.getData().getItems().get(0);
        assertEquals(member.getRoleIds(), row.getRoleIds());
        assertEquals(2, row.getRoles().size());
        assertNull(row.getLastLoginTime());
        assertNull(row.getEmail());
        db.update("UPDATE tb_user SET status=0 WHERE id=1");
        assertNull(service.getUserByUsername("member1"));
        assertEquals(0, service.getUserById(1L).getStatus());
    }

    @Test
    void menuSelectionPreservesRoleLinksAndActiveGrantCheck() {
        db.execute("""
            CREATE TABLE tb_menu (id INTEGER PRIMARY KEY, parent_id INTEGER, menu_code TEXT, menu_name TEXT,
                menu_type INTEGER, path TEXT, component TEXT, icon TEXT, sort_order INTEGER, status INTEGER,
                permission TEXT, meta TEXT, extend TEXT, create_time TIMESTAMP NULL, update_time TIMESTAMP NULL)
            """);
        db.execute("CREATE TABLE tb_role_menu (id INTEGER PRIMARY KEY, role_id INTEGER, menu_id INTEGER, create_time TIMESTAMP NULL)");
        db.update("""
            INSERT INTO tb_menu (id,parent_id,menu_code,sort_order,status,permission) VALUES
            (1,0,'parent',5,1,NULL),(2,1,'child',1,1,'Read'),(3,0,'hidden',2,0,'Write'),(4,0,'legacy',3,1,'Legacy')
            """);
        db.update("""
            INSERT INTO tb_role_menu (id,role_id,menu_id) VALUES
            (1,10,1),(2,10,2),(3,30,2),(4,30,3),(5,20,4)
            """);
        assertTrue(menus.getUserMenus(null).isEmpty());
        assertTrue(menus.getUserMenus(4L).isEmpty());
        assertTrue(menus.getUserMenus(5L).isEmpty());
        assertEquals(List.of(2L, 4L, 1L), users.getUserMenuDTOs(1L).stream().map(MenuDTO::getId).toList());
        assertEquals(List.of(2L, 4L, 1L), users.userMenuRows(1L).stream().map(row -> row.getId()).toList());
        var visible = menus.getUserMenus(1L);
        assertEquals(List.of(2L, 4L, 1L), visible.stream().map(MenuDTO::getId).toList());
        assertNull(visible.get(2).getPermission());
        assertNotNull(visible.get(2).getMeta());
        assertEquals("child", menus.buildMenuTree(visible).get(1).getChildren().get(0).getMenuCode());
        assertTrue(users.hasActiveRolePermission(1L, "Read"));
        assertFalse(users.hasActiveRolePermission(1L, "read"));
        assertFalse(users.hasActiveRolePermission(1L, "Write"));
        assertFalse(users.hasActiveRolePermission(1L, "Legacy"));
        assertEquals(List.of("Legacy"), users.getUserPermissions(2L));
        db.update("UPDATE tb_menu SET status=0 WHERE id=2");
        assertFalse(users.hasActiveRolePermission(1L, "Read"));
        assertEquals(List.of(4L, 1L), menus.getUserMenus(1L).stream().map(MenuDTO::getId).toList());
    }

    @Test
    void legacyDuplicateLinksRemainVisibleInBothLists() {
        seed(2);
        db.execute("DROP INDEX uk_user_role");
        db.update("INSERT INTO tb_user_role (id,user_id,role_id) VALUES (8,1,30)");
        var user = service.getUserList(page(1, 2)).getRecords().get(0);
        assertEquals(users.getUserRoleIds(1L), user.getRoleIds());
        assertEquals(2, user.getRoleIds().stream().filter(id -> id == 30L).count());
        assertEquals(2, user.getRoles().stream().filter(role -> role.getId() == 30L).count());
        assertArrayEquals(JSON.toJSONBytes(service.getUserById(1L).getRoles()), JSON.toJSONBytes(user.getRoles()));
    }

    // Count JDBC prepares on the current database, including MyBatis-Plus cached count statements.
    private DataSource counting(DataSource source) {
        return new DelegatingDataSource(source) {
            @Override
            public Connection getConnection() throws SQLException {
                Connection connection = super.getConnection();
                return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        try {
                            Object result = method.invoke(connection, args);
                            if ("prepareStatement".equals(method.getName())) {
                                queryCount++;
                            }
                            return result;
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
            }
        };
    }
}
