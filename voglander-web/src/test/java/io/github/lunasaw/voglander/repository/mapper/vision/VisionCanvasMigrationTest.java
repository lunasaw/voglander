package io.github.lunasaw.voglander.repository.mapper.vision;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;

/** Check the shipped schema and mapper contracts without opening a database. */
class VisionCanvasMigrationTest {
    private static final String SCRIPT = "1.0.65-vision-template-canvas.sql";

    @ParameterizedTest
    @ValueSource(strings = {"sqlite", "postgresql", "mysql"})
    void shipsTheSameAdditiveSchemaForInstallAndUpgrade(String dialect) throws Exception {
        var root = Files.isDirectory(Path.of("sql/migration")) ? Path.of("sql") : Path.of("../sql");
        var migration = root.resolve("migration").resolve(dialect).resolve(SCRIPT);
        String sql = Files.readString(migration);
        String suffix = "mysql".equals(dialect) ? "" : "-" + dialect;
        assertTrue(Files.readString(root.resolve("voglander" + suffix + ".sql")).contains(sql));
        for (String table : List.of("tb_vision_template_canvas", "tb_vision_pipeline_task_label", "tb_vision_pipeline_task_tag")) {
            assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS " + table + " ("));
        }
        assertFalse(sql.matches("(?is).*\\b(drop|alter|delete|truncate|update|replace)\\b.*"));
        assertTrue(sql.contains("draft_id VARCHAR(64) NOT NULL PRIMARY KEY"));
        assertTrue(sql.contains("label_version BIGINT NOT NULL CHECK (label_version >= 1)"));
        assertTrue(sql.contains("PRIMARY KEY (task_id, tag_order)"));
        assertTrue(sql.contains("UNIQUE (tag, task_id)"));
        assertTrue(sql.contains("idx_vision_task_label_group"));
        if ("sqlite".equals(dialect)) {
            var packaged = new ClassPathResource("db/migration/sqlite/" + SCRIPT);
            assertArrayEquals(Files.readAllBytes(migration), packaged.getContentAsByteArray());
        } else if ("mysql".equals(dialect)) {
            assertEquals(3, sql.split("COLLATE utf8mb4_bin", -1).length - 1);
        } else {
            assertEquals(2, sql.split("COLLATE \"C\"", -1).length - 1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"sqlite", "postgresql", "mysql"})
    void bindsLayoutsAndGuardsEveryDraftWriteByOwnerVersionAndPublication(String dialect) {
        var config = new MybatisConfiguration();
        config.setDatabaseId(dialect);
        config.addMapper(VisionTemplateDraftMapper.class);
        for (var method : List.of("get", "replay", "page")) {
            var read = statement(config, method);
            assertTrue(read.contains("c.draft_id=tb_vision_template_draft.draft_id"));
            assertTrue(read.contains("owner_id=?"));
        }
        for (var method : List.of("save", "validate", "trial", "publish")) {
            assertTrue(statement(config, method).contains("owner_id=? AND draft_id=? AND version=? AND published_release_id IS NULL"));
        }
        assertTrue(statement(config, "layoutForRelease").contains("d.published_release_id=? AND d.state='PUBLISHED'"));
        assertTrue(statement(config, "updateLayout").contains("layout_json=? WHERE draft_id=?"));
        assertTrue(statement(config, "insertLayout").contains("VALUES (?,?)"));
    }

    private static String statement(MybatisConfiguration config, String name) {
        return config.getMappedStatement(VisionTemplateDraftMapper.class.getName() + "." + name)
            .getBoundSql(Map.of()).getSql().replaceAll("\\s+", " ");
    }
}
