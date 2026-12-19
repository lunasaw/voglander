package io.github.lunasaw.voglander.repository.entity;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Business-task menu and permission schema")
class BusinessTaskPermissionSchemaTest {

    private static final List<String> SCHEMAS = Arrays.asList(
        "sql/voglander.sql", "sql/voglander-sqlite.sql", "sql/voglander-postgresql.sql",
        "sql/migration/mysql/1.0.9-durable-business-task-engine.sql",
        "sql/migration/sqlite/1.0.9-durable-business-task-engine.sql",
        "sql/migration/postgresql/1.0.9-durable-business-task-engine.sql",
        "sql/migration/mysql/1.0.10-menu-restructure.sql",
        "sql/migration/sqlite/1.0.10-menu-restructure.sql",
        "sql/migration/postgresql/1.0.10-menu-restructure.sql");

    @Test
    void allSchemas_shouldDefineTaskQueryControlMenusAndAdminGrant() throws IOException {
        for (String file : SCHEMAS) {
            String sql = Files.readString(projectRoot().resolve(file), StandardCharsets.UTF_8)
                .replaceAll("(?m)--.*$", "").replace("`", "").replace("temp.", "").replaceAll("\\s*,\\s*", ",");
            assertMenu(sql, file, 800, 0, "TaskManagement", 1, "");
            assertMenu(sql, file, 801, 800, "TaskCenter", 2, "Task:Query");
            assertMenu(sql, file, 80101, 801, "TaskQuery", 3, "Task:Query");
            assertMenu(sql, file, 80102, 801, "TaskControl", 3, "Task:Control");
            String source = file.contains("/sqlite/") ? "vog_ready_menu" :
                file.startsWith("sql/migration/") ? "vog_menu_plan" : "tb_menu";
            String grant = "INTOtb_role_menu(role_id,menu_id)SELECT1,idFROM" + source
                + (file.contains("1.0.10-") ? "WHEREidNOTIN(500,600)ANDsource_idISNULL" : "WHEREidIN(800,801,80101,80102)");
            assertTrue(sql.replaceAll("\\s+", "").contains(grant), file + " 缺少完整的任务菜单管理员授权");
        }
    }

    private void assertMenu(String sql, String file, int id, int parent, String code, int type, String permission) {
        // Match the permission column of this tuple, never an unrelated button or a JSON label.
        String prefix = "(" + id + "," + parent + ",'" + code + "',";
        String row = Pattern.quote(prefix) + "'[^']*'," + type + ",(?:[^,();]+,){5}'" + permission + "',";
        assertTrue(Pattern.compile(row).matcher(sql).find(), file + " 权限映射错误 " + code);
    }

    private Path projectRoot() {
        Path current = Paths.get("").toAbsolutePath();
        while (current != null && !Files.exists(current.resolve("sql/voglander-sqlite.sql"))) {
            current = current.getParent();
        }
        return current;
    }
}
