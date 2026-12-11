package io.github.lunasaw.voglander.web.api.vision.plugin;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
@ConditionalOnProperty(name = "voglander.vision-plugins.enabled", havingValue = "true")
public class VisionPluginStore {
    private static final String COLS = "site_key, plugin_id, plugin_version, zip_sha256, manifest_sha256, runtime_profiles, "
        + "request_key, upload_ref, lifecycle_state, revision, updated_epoch_ms, evidence_sha256, image_set";
    private final JdbcTemplate jdbc;

    public VisionPluginStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    record Row(String site, String pluginId, String version, String zipSha, String manifestSha, String profiles,
        String requestKey, String uploadRef, String state, long revision, long updatedAt, String evidenceSha, String imageSet) {
        VisionPluginRegistry.Item item() {
            return new VisionPluginRegistry.Item(pluginId, version, zipSha, manifestSha, List.of(profiles.split(",")),
                state, revision, Instant.ofEpochMilli(updatedAt));
        }
        Row updated(String next,long now,String report,String images) {
            return new Row(site,pluginId,version,zipSha,manifestSha,profiles,requestKey,uploadRef,next,revision+1,now,report,images);
        }
    }

    void insert(Row r) {
        jdbc.update("INSERT INTO tb_vision_plugin_version ("+COLS+") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
            r.site(),r.pluginId(),r.version(),r.zipSha(),r.manifestSha(),r.profiles(),r.requestKey(),r.uploadRef(),r.state(),
            r.revision(),r.updatedAt(),r.evidenceSha(),r.imageSet());
    }

    Row byRequest(String site,String requestKey) {
        return jdbc.query("SELECT "+COLS+" FROM tb_vision_plugin_version WHERE site_key=? AND request_key=?",
            VisionPluginStore::row,site,requestKey).stream().findFirst().orElse(null);
    }

    Row find(String site,String pluginId,String version) {
        return jdbc.query("SELECT "+COLS+" FROM tb_vision_plugin_version WHERE site_key=? AND plugin_id=? AND plugin_version=?",
            VisionPluginStore::row,site,pluginId,version).stream().findFirst().orElse(null);
    }

    List<Row> list(String site) {
        return jdbc.query("SELECT "+COLS+" FROM tb_vision_plugin_version WHERE site_key=? ORDER BY updated_epoch_ms DESC, plugin_id, plugin_version LIMIT 100",
            VisionPluginStore::row,site);
    }

    boolean transition(Row current,String next,long expected,long now,String report,String images) {
        return jdbc.update("""
            UPDATE tb_vision_plugin_version SET lifecycle_state=?,revision=revision+1,updated_epoch_ms=?,evidence_sha256=?,image_set=?
            WHERE site_key=? AND plugin_id=? AND plugin_version=? AND lifecycle_state=? AND revision=?
            """,next,now,report,images,current.site(),current.pluginId(),current.version(),current.state(),expected)==1;
    }

    private static Row row(ResultSet rs,int i) throws SQLException {
        return new Row(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),
            rs.getString(7),rs.getString(8),rs.getString(9),rs.getLong(10),rs.getLong(11),rs.getString(12),rs.getString(13));
    }
}
