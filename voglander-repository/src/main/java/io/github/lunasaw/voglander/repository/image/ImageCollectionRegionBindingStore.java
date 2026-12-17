package io.github.lunasaw.voglander.repository.image;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Durable single-site settings, shared by app replicas using the same database. */
@Repository
public class ImageCollectionRegionBindingStore {
    private final JdbcTemplate jdbc;

    public ImageCollectionRegionBindingStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Row(long revision, String regionVersion, String contents) {}

    public Row current() {
        return jdbc.queryForObject("SELECT revision, region_version, contents FROM tb_image_collection_region_setting WHERE id = 1",
            (rs, n) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3)));
    }

    /** One compare-and-set covers the complete replacement so no reader sees a partial assignment set. */
    public boolean replace(long expectedRevision, String regionVersion, String contents) {
        return jdbc.update("UPDATE tb_image_collection_region_setting "
            + "SET revision = revision + 1, region_version = ?, contents = ?, updated_at = CURRENT_TIMESTAMP "
            + "WHERE id = 1 AND revision = ?", regionVersion, contents, expectedRevision) == 1;
    }
}
