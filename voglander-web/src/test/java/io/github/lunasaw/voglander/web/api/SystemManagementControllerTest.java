package io.github.lunasaw.voglander.web.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.manager.domaon.dto.DeptReq;
import io.github.lunasaw.voglander.web.api.dept.DeptController;
import io.github.lunasaw.voglander.web.api.dept.vo.DeptResp;
import io.github.lunasaw.voglander.web.api.user.UserController;
import io.github.lunasaw.voglander.web.api.user.req.UserCreateReq;
import io.github.lunasaw.voglander.web.api.user.req.UserUpdateReq;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@DirtiesContext
class SystemManagementControllerTest extends BaseAsyncTest {
    @TempDir static Path directory;
    @Autowired private UserController users;
    @Autowired private DeptController departments;
    @Autowired private JdbcTemplate db;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("management.db") + "?busy_timeout=10000");
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("local.sip.server.enabled", () -> false);
        properties.add("local.sip.client.enabled", () -> false);
        properties.add("mybatis-plus.configuration.log-impl", () -> "org.apache.ibatis.logging.nologging.NoLoggingImpl");
    }

    @BeforeEach
    void checkDatabase() throws Exception {
        String file = db.queryForObject("SELECT file FROM pragma_database_list WHERE name='main'", String.class);
        assertTrue(Files.isSameFile(directory.resolve("management.db"), Path.of(file)));
    }

    private UserCreateReq member() {
        String name = "member" + UUID.randomUUID().toString().substring(0, 8);
        return new UserCreateReq(name, UUID.randomUUID().toString().substring(0, 16), name,
            name + "@example.invalid", "13900000009", null, 1, List.of(1L));
    }

    @Test
    void createCheckUpdateAndDeleteUserPreserveRoleStateAndRejections() {
        UserCreateReq req = member();
        Long id = users.createUser(req).getData();
        try {
            assertTrue(users.checkUsername(req.getUsername(), null).getData());
            assertTrue(users.checkEmail(req.getEmail(), null).getData());
            assertTrue(users.checkPhone(req.getPhone(), null).getData());
            assertFalse(users.checkUsername(req.getUsername(), id).getData());
            assertFalse(users.checkEmail(req.getEmail(), id).getData());
            assertFalse(users.checkPhone(req.getPhone(), id).getData());
            assertFalse(users.checkPhone(" ", null).getData());
            var duplicate = users.createUser(req);
            assertEquals(600005, duplicate.getCode());
            assertEquals("用户名已存在", duplicate.getMsg());
            assertEquals(List.of(1L), users.getUserById(id).getData().getRoleIds());
            var update = new UserUpdateReq(-1L, null, "changed", null, null, null, 0, null);
            assertTrue(users.updateUser(id, update).getData());
            assertEquals(id, update.getId());
            var changed = users.getUserById(id).getData();
            assertEquals("changed", changed.getNickname());
            assertEquals(0, changed.getStatus());
            assertTrue(changed.getRoleIds().isEmpty());
            assertTrue(users.deleteUser(id).getData());
            assertFalse(users.checkUsername(req.getUsername(), null).getData());
            assertEquals(600005, users.getUserById(id).getCode());
            assertEquals(600005, users.updateUser(id, update).getCode());
            assertEquals(600005, users.deleteUser(id).getCode());
        } finally {
            clean(id);
        }
    }

    @Test
    void roleInsertFailureRollsBackProfileAndPreviousGrants() {
        var req = member();
        Long id = users.createUser(req).getData();
        try {
            db.execute("""
                CREATE TRIGGER reject_grant BEFORE INSERT ON tb_user_role
                WHEN NEW.role_id=2 BEGIN SELECT RAISE(ABORT, 'rejected'); END
                """);
            var update = new UserUpdateReq(id, null, "changed", null, null, null, 0, List.of(2L));
            var failed = users.updateUser(id, update);
            assertEquals(500, failed.getCode());
            assertEquals("账户服务暂不可用", failed.getMsg());
            var original = users.getUserById(id).getData();
            assertEquals(req.getNickname(), original.getNickname());
            assertEquals(1, original.getStatus());
            assertEquals(List.of(1L), original.getRoleIds());
        } finally {
            db.execute("DROP TRIGGER IF EXISTS reject_grant");
            clean(id);
        }
    }

    private void clean(Long id) {
        db.update("DELETE FROM tb_user_role WHERE user_id=?", id);
        db.update("DELETE FROM tb_user WHERE id=?", id);
    }

    @Test
    void departmentDuplicateAndInvalidParentLeaveOriginalTree() {
        var req = new DeptReq();
        req.setName("department-" + UUID.randomUUID());
        req.setParentId("0");
        req.setStatus(1);
        req.setSortOrder(1);
        var result = departments.createDept(req);
        assertTrue(result.isSuccess());
        String id = result.getData().toString();
        try {
            assertFalse(departments.createDept(req).isSuccess());
            req.setParentId(id);
            assertFalse(departments.updateDept(id, req).isSuccess());
            assertEquals("0", ((DeptResp) departments.getDeptById(id).getData()).getParentId());
            assertTrue(departments.getDeptList().getData().stream().anyMatch(item -> id.equals(item.getId())));
        } finally {
            assertTrue(departments.deleteDept(id).isSuccess());
        }
        assertFalse(departments.getDeptById(id).isSuccess());
    }
}
