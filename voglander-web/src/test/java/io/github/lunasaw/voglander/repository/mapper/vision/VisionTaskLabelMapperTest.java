package io.github.lunasaw.voglander.repository.mapper.vision;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTaskLabelMapper.Filter;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.ParameterMapping;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Builds the real dynamic mapper statements without opening a data source. */
class VisionTaskLabelMapperTest {
    @ParameterizedTest
    @ValueSource(strings = {"sqlite", "mysql", "postgresql"})
    void filtersAuthorizedTasksBeforePagingAndLoadsAllTags(String dialect) {
        var config = new MybatisConfiguration();
        config.setDatabaseId(dialect);
        config.addMapper(VisionTaskLabelMapper.class);
        var filter = new Filter("task", "release", "group", "quoted'_%");
        var count = bind(config, "count", Map.of("filter", filter));
        var page = bind(config, "page", Map.of("filter", filter));
        var names = List.of("actor", "actor", "use", "owner", "filter.taskId", "filter.releaseId",
            "filter.groupName", "filter.tag");
        assertEquals(names, count.getParameterMappings().stream().map(ParameterMapping::getProperty).toList());
        var filters = normalized(count).substring("SELECT COUNT(*) ".length());
        assertTrue(filters.contains("u.id=1 OR g.can_review=1 OR (?=1 AND t.owner_id=? AND g.can_use=1)"));
        assertTrue(filters.contains("AND p.task_id=? AND p.release_id=? AND l.group_name=? AND EXISTS"));
        assertTrue(filters.contains("f.tag=? AND f.task_id=p.task_id"));
        var sql = normalized(page);
        assertFalse(sql.contains(filter.tag()));
        assertTrue(sql.contains(filters + " ORDER BY t.create_time DESC,t.task_id DESC LIMIT ? OFFSET ?"));
        assertTrue(sql.indexOf("LIMIT") < sql.indexOf("LEFT JOIN tb_vision_pipeline_task_tag a"));
        assertTrue(sql.endsWith("ORDER BY q.create_time DESC,q.task_id DESC,a.tag_order"));
        assertEquals(dialect.equals("postgresql"), sql.contains("CAST(s.last_observed_at AS TIMESTAMP)"));
        var empty = new Filter(null, null, "", null);
        var absent = new Filter(null, null, null, null);
        assertTrue(normalized(bind(config, "count", Map.of("filter", empty)))
            .contains("AND (l.task_id IS NULL OR l.group_name='')"));
        var all = normalized(bind(config, "count", Map.of("filter", absent)));
        assertFalse(all.contains("l.group_name"));
        assertFalse(all.contains("tb_vision_pipeline_task_tag"));
        assertTrue(normalized(bind(config, "insertFirst", Map.of())).contains("WHERE p.task_id=? AND l.task_id IS NULL"));
        assertTrue(normalized(bind(config, "replaceGroup", Map.of())).endsWith("WHERE task_id=? AND label_version=?"));
        assertTrue(normalized(bind(config, "deleteTags", Map.of())).endsWith("WHERE task_id=?"));
        var insert = bind(config, "insertTags", Map.of("taskId", "id", "tags", List.of("X", "x")));
        assertEquals(6, insert.getParameterMappings().size());
        assertFalse(insert.getSql().contains("X"));
    }

    private static BoundSql bind(MybatisConfiguration config, String method, Map<String, ?> args) {
        return config.getMappedStatement(VisionTaskLabelMapper.class.getName() + "." + method).getBoundSql(args);
    }

    private static String normalized(BoundSql statement) {
        return statement.getSql().replaceAll("\\s+", " ").trim();
    }
}
