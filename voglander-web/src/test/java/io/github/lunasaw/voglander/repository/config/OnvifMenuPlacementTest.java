package io.github.lunasaw.voglander.repository.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.sqlite.SQLiteDataSource;

class OnvifMenuPlacementTest {
    @TempDir Path temp;

    @Test
    void migratesExistingEntryAndPreservesRouteOperationsAndLeastPrivilege() throws Exception {
        var ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + temp.resolve("menus.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.12-onvif-devices.sql")).execute(ds);
        var jdbc = new JdbcTemplate(ds);
        assertEquals(300L, jdbc.queryForObject("SELECT parent_id FROM tb_menu WHERE menu_code='MediaOnvif'", Long.class));
        jdbc.update("INSERT INTO tb_role_menu(role_id,menu_id) VALUES (93,306)");
        jdbc.update("INSERT INTO tb_role_menu(role_id,menu_id) VALUES (94,402)");
        var migrator = new SqliteOnvifSchemaMigrator(ds);
        migrator.run(null);
        migrator.run(null);

        assertEquals(500L, jdbc.queryForObject("SELECT parent_id FROM tb_menu WHERE id=306", Long.class));
        assertEquals("/media/onvif", jdbc.queryForObject("SELECT path FROM tb_menu WHERE id=306", String.class));
        assertEquals("Media:Onvif:List", jdbc.queryForObject("SELECT permission FROM tb_menu WHERE id=306", String.class));
        assertEquals("Media:Onvif:Operate", jdbc.queryForObject("SELECT permission FROM tb_menu WHERE id=30601", String.class));
        assertEquals(0, jdbc.queryForObject(
            "SELECT count(*) FROM tb_menu WHERE menu_code IN ('ProtocolLab', 'ProtocolLabGb28181', 'ProtocolLabOnvif')", Integer.class));
        assertEquals(List.of(306L, 500L), jdbc.queryForList(
            "SELECT menu_id FROM tb_role_menu WHERE role_id=93 ORDER BY menu_id", Long.class));
        assertEquals(List.of(), jdbc.queryForList(
            "SELECT menu_id FROM tb_role_menu WHERE role_id=94 ORDER BY menu_id", Long.class));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM tb_role_menu WHERE role_id=1 AND menu_id=306", Integer.class));
    }
}
