package io.github.lunasaw.voglander.web.api.runtime.fields;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.common.util.PasswordUtils;
import io.github.lunasaw.voglander.manager.domaon.dto.DeptReq;
import io.github.lunasaw.voglander.web.api.role.req.RoleUpdateReq;
import io.github.lunasaw.voglander.web.api.user.req.UserUpdateReq;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class IdentityFieldsIT extends FieldHttp {
    @AfterEach
    void clean() {
        db.update("DELETE FROM tb_user WHERE username LIKE 'field-page-%'");
        db.update("DELETE FROM tb_role WHERE role_name LIKE 'field-page-%'");
        db.update("DELETE FROM tb_user_role WHERE user_id IN (31,32,61)");
        db.update("DELETE FROM tb_user WHERE id IN (31,32,61)");
        db.update("DELETE FROM tb_role_menu WHERE role_id IN (21,22,61)");
        db.update("DELETE FROM tb_role WHERE id IN (21,22,61)");
        db.update("DELETE FROM tb_menu WHERE menu_code LIKE 'field-%'");
    }

    @Test
    void permissionCodes() throws Exception {
        String password = UUID.randomUUID().toString();
        db.update("INSERT INTO tb_user(id,username,password) VALUES(31,'fieldmember',?)", PasswordUtils.encode(password));
        String member = login("fieldmember", password);
        String path = "/auth/codes";
        assertEquals(response(17899757).get("data"), call("GET", path, member, null, 200, 0).get("data"));
        db.update("INSERT INTO tb_role(id,role_name) VALUES(21,'fieldrole')");
        db.update("INSERT INTO tb_user_role(user_id,role_id) VALUES(31,21)");
        db.update("INSERT INTO tb_role_menu(role_id,menu_id) VALUES(21,70101)");
        var codes = call("GET", path, member, null, 200, 0).getJSONArray("data");
        assertEquals(List.of("Image:Asset:Query"), codes);
        var full = call("GET", path, admin, null, 200, 0).getJSONArray("data");
        assertTrue(full.containsAll(codes));
        assertTrue(full.contains("Image:Asset:Delete"));
    }

    @Test
    void departments() throws Exception {
        String path = "/system/dept/list";
        db.update("DELETE FROM tb_dept");
        assertEquals(rows(17900962), list(path));
        var root = rows(17900961).get(0);
        insertDept(root);
        var single = list(path);
        assertEquals(1, single.size());
        assertNull(single.get(0).get("children"));
        insertDept(root.getJSONArray("children").getJSONObject(0));
        insertDept(rows(17900961).get(1));
        checkTree(rows(17900961), list(path));
        var extra = rows(17900963).get(0).getJSONArray("children").getJSONObject(1);
        insertDept(extra);
        checkTree(rows(17900963), list(path));
        var rename = extra.to(DeptReq.class);
        rename.setName("Updated");
        write("PUT", "/system/dept/12", rename);
        var updated = list(path).stream().filter(d -> "10".equals(d.get("id"))).findFirst().orElseThrow();
        var child = updated.getJSONArray("children").toJavaList(JSONObject.class).stream()
            .filter(d -> "12".equals(d.get("id"))).findFirst().orElseThrow();
        assertEquals(rename.getName(), child.get("name"));
        assertEquals("10", child.get("parentId"));
    }

    private void insertDept(JSONObject row) {
        db.update("INSERT INTO tb_dept(id,parent_id,dept_name,leader,remark) VALUES(?,?,?,?,?)",
            row.get("id"), row.get("parentId"), row.get("name"), row.get("leader"), row.get("remark"));
    }

    private void checkTree(List<JSONObject> expected, List<JSONObject> actual) {
        assertEquals(expected.size(), actual.size());
        for (var row : expected) {
            var found = actual.stream().filter(d -> row.get("id").equals(d.get("id"))).findFirst().orElseThrow();
            same(row, found, "id", "parentId", "status", "name", "sortOrder", "leader", "phone", "email", "remark");
            time(found, "createTime");
            assertTrue(found.containsKey("children"));
            if (row.get("children") == null) assertNull(found.get("children"));
            else checkTree(row.getJSONArray("children").toJavaList(JSONObject.class),
                found.getJSONArray("children").toJavaList(JSONObject.class));
        }
    }

    private void addRole(JSONObject role) {
        db.update("INSERT INTO tb_role(id,role_name,description,create_time) VALUES(?,?,?,?)",
            role.get("id"), role.get("name"), role.get("remark"), "2025-01-01 00:00:00");
        for (Object id : role.getJSONArray("permissions")) {
            db.update("INSERT OR IGNORE INTO tb_menu(id,menu_code,menu_name,permission) VALUES(?,?,?,?)",
                id, "field-" + id, "Field " + id, "Field:Read:" + id);
            db.update("INSERT INTO tb_role_menu(role_id,menu_id) VALUES(?,?)", role.get("id"), id);
        }
    }

    @Test
    void roles() throws Exception {
        String list = "/system/role/list?name=";
        page(get(list + "absent"), 0, 0);
        rows(17900971).forEach(this::addRole);
        addRole(rows(17900972).get(0));
        for (int id = 23; id <= 40; id++) {
            db.update("INSERT INTO tb_role(id,role_name,create_time) VALUES(?,?,'2025-01-01 00:00:00')",
                id, "field-page-" + id + "专员");
        }
        String query = list + "%E4%B8%93%E5%91%98&pageSize=20&pageNum=";
        var first = page(get(query + 1), 21, 20);
        assertEquals(IntStream.rangeClosed(21, 40).boxed().toList(), first.stream().map(r -> r.get("id")).toList());
        checkRoles(17900971, first.subList(0, 2));
        checkRoles(17900972, page(get(query + 2), 21, 1));
        db.update("DELETE FROM tb_role WHERE role_name LIKE 'field-page-%'");
        for (int state : List.of(17900973, 17900974)) {
            var command = rows(state).get(0).to(RoleUpdateReq.class);
            write("PUT", "/system/role/21", command);
            if (state == 17900973) checkRoles(state, page(get(query + 1), 3, 3).subList(0, 2));
            else checkRoles(state, page(get("/system/role/list?pageSize=20"), 5, 5).stream()
                .filter(r -> List.of(21, 22).contains(r.get("id"))).toList());
        }
    }

    private void checkRoles(int state, List<JSONObject> actual) {
        assertEquals(rows(state).size(), actual.size());
        for (var role : rows(state)) {
            var found = actual.stream().filter(r -> r.get("id").equals(role.get("id"))).findFirst().orElseThrow();
            same(role, found, "id", "name", "status", "remark", "permissions");
            time(found, "createTime");
            time(found, "updateTime");
        }
    }

    @Test
    void users() throws Exception {
        String list = "/user/list?username=";
        page(get(list + "absent"), 0, 0);
        var role = rows(17900971).get(0);
        addRole(role);
        for (int state : List.of(17900975, 17900977)) {
            for (var user : rows(state)) {
                db.update("""
                    INSERT INTO tb_user(id,username,nickname,email,password,create_time)
                    VALUES(?,?,?,?,?,'2025-01-01 00:00:00')
                    """, user.get("id"), user.get("username"), user.get("nickname"), user.get("email"), PASSWORD);
                db.update("INSERT INTO tb_user_role(user_id,role_id) VALUES(?,?)", user.get("id"), role.get("id"));
            }
        }
        for (int id = 33; id <= 50; id++) {
            db.update("INSERT INTO tb_user(id,username,email,password,create_time) VALUES(?,?,?,?,'2025-01-01 00:00:00')",
                id, "field-page-" + id, id + "@example.invalid", UUID.randomUUID().toString());
        }
        String query = "/user/list?email=example.invalid&pageSize=20&pageNum=";
        var first = page(get(query + 1), 21, 20);
        assertEquals(IntStream.rangeClosed(31, 50).boxed().toList(), first.stream().map(r -> r.get("id")).toList());
        checkUser(rows(17900975).get(0), first.get(0), role);
        checkUser(rows(17900975).get(1), first.get(1), role);
        checkUser(rows(17900977).get(0), page(get(query + 2), 21, 1).get(0), role);
        checkUser(response(17901010).getJSONObject("data"), get("/user/31"), role);
        var updated = rows(17900979).get(0);
        var change = new UserUpdateReq();
        change.setId(updated.getLong("id"));
        change.setNickname(updated.getString("nickname"));
        change.setStatus(updated.getInteger("status"));
        change.setRoleIds(updated.getJSONArray("roleIds").toJavaList(Long.class));
        write("PUT", "/user/31", change);
        checkUser(updated, get("/user/31"), role);
        checkUser(updated, page(get(list + "alpha"), 1, 1).get(0), role);
        db.update("DELETE FROM tb_user_role WHERE user_id=32");
        db.update("UPDATE tb_user SET last_login=CURRENT_TIMESTAMP WHERE id=32");
        for (var row : List.of(get("/user/32"), page(get(list + "beta"), 1, 1).get(0))) {
            time(row, "lastLoginTime");
            assertEquals(List.of(), row.get("roleIds"));
            assertEquals(List.of(), row.get("roles"));
        }
    }

    private void checkUser(JSONObject user, JSONObject found, JSONObject role) {
        same(user, found, "id", "username", "nickname", "status", "roleIds", "email", "phone", "avatar", "lastLoginTime");
        time(found, "createTime");
        time(found, "updateTime");
        var roles = found.getJSONArray("roles");
        assertEquals(1, roles.size());
        var linked = roles.getJSONObject(0);
        same(role, linked, "id", "name", "remark", "status");
        time(linked, "createTime");
        time(linked, "updateTime");
        assertEquals(List.of(), linked.get("permissions")); // UserWebAssembler only populates role metadata.
    }
}
