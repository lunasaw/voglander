package io.github.lunasaw.voglander.repository.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.Set;

import org.junit.jupiter.api.Test;

/** Read only the packaged DDL. These checks do not start Spring or open a database. */
class SqliteAuthorityInventoryTest {
    private static final Set<String> CANVAS = Set.of("tb_vision_template_canvas",
        "tb_vision_pipeline_task_label", "tb_vision_pipeline_task_tag");

    @Test
    void freshInstallIncludesCompleteCanvasGroup() throws Exception {
        var installed = SqliteTestSchema.authorityTables();
        assertEquals(67, installed.size());
        installed.removeAll(SqliteTestSchema.historicalTables());
        assertEquals(CANVAS, installed);
    }

    @Test
    void upgradedSiteGainsOnlyTheCanvasGroupWhenComparingWithFreshInstall() throws Exception {
        var upgraded = SqliteTestSchema.historicalTables();
        assertEquals(64, upgraded.size());
        assertTrue(Collections.disjoint(upgraded, CANVAS));
        var installed = SqliteTestSchema.authorityTables();
        installed.removeAll(CANVAS);
        assertEquals(upgraded, installed);
    }

    @Test
    void runtimeAndBaseInstallationOverlapOnlyOnTheThreeNewTables() throws Exception {
        var runtime = SqliteTestSchema.visionRuntimeTables();
        assertEquals(19, runtime.size());
        assertTrue(Collections.disjoint(runtime, SqliteTestSchema.historicalTables()));
        runtime.retainAll(SqliteTestSchema.authorityTables());
        assertEquals(CANVAS, runtime);
    }
}
