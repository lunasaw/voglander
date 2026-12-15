package io.github.lunasaw.voglander.manager.cluster;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaTopology.NodePolicy;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaTopology.RegionTag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class RegionalMediaPolicyCompatibilityTest {
    private static final long REVISION = 9_007_199_254_740_993L;
    private final ObjectMapper json = new ObjectMapper();
    @TempDir Path directory;

    @Test
    void preservesLegacyTagsEnumAndLongRevisionWithoutRewritingOnRead() throws Exception {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("policy.db"));
        var jdbc = new JdbcTemplate(source);
        try (var context = RegionalMediaPersistenceTest.open(source, json)) {
            var store = context.getBean(RegionalMediaStore.class);
            var document = legacyDocument();
            String original = document.toString();
            save(jdbc, original);
            var legacy = store.read().orElseThrow();
            assertEquals(REVISION, legacy.revision());
            assertEquals(new RegionTag("north", true), legacy.regionTags().get("north"));
            assertEquals(Set.of(Operation.ONVIF_PULL), legacy.nodes().get("media").operations());
            assertEquals(original, body(jdbc));

            save(jdbc, document.putNull("regionTags").toString());
            assertEquals(legacy, store.read().orElseThrow());
            document.withObject("/nodes/media").putArray("operations").add(1).add(1);
            save(jdbc, document.toString());
            assertEquals(legacy, store.read().orElseThrow());
            var next = store.replace(legacy, "operator");
            assertEquals(REVISION + 1, next.revision());
            assertEquals(json.writeValueAsString(next), body(jdbc));
            assertEquals(next, store.read().orElseThrow());
            assertEquals(next.revision(), store.audit(1).get(0).revision());
        }
    }

    @Test
    void honorsConfiguredUnknownFieldAndDuplicateKeyHandling() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("config.db"));
        var jdbc = new JdbcTemplate(source);
        var unknown = legacyDocument().put("future", true).toString();
        var prefix = json.createObjectNode().put("revision", 3).toString();
        var duplicate = prefix.substring(0, prefix.length() - 1) + "," + legacyDocument().toString().substring(1);
        try (var context = RegionalMediaPersistenceTest.open(source, Jackson2ObjectMapperBuilder.json().build())) {
            var store = context.getBean(RegionalMediaStore.class);
            save(jdbc, unknown);
            assertEquals(REVISION, store.read().orElseThrow().revision());
            save(jdbc, duplicate);
            assertEquals(REVISION, store.read().orElseThrow().revision());
        }
        try (var context = RegionalMediaPersistenceTest.open(source, json.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION))) {
            var store = context.getBean(RegionalMediaStore.class);
            assertCorrupt(store, jdbc, unknown);
            assertCorrupt(store, jdbc, duplicate);
            assertTrue(store.audit(10).isEmpty());
        }
    }

    @Test
    void rejectsInvalidBodiesAndSettingsWithoutChangingPolicyOrAudit() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("invalid.db"));
        var jdbc = new JdbcTemplate(source);
        try (var context = RegionalMediaPersistenceTest.open(source, json)) {
            var store = context.getBean(RegionalMediaStore.class);
            var invalidEnum = legacyDocument();
            invalidEnum.withObject("/nodes/media").putArray("operations").add("UNKNOWN");
            assertCorrupt(store, jdbc, invalidEnum.toString());
            assertCorrupt(store, jdbc, legacyDocument().toString().substring(1));
            assertCorrupt(store, jdbc, legacyDocument().put("revision", java.math.BigInteger.ONE.shiftLeft(63)).toString());
            save(jdbc, legacyDocument().putNull("nodes").toString());
            assertEquals("区域调度策略无效", assertThrows(IllegalArgumentException.class, store::read).getMessage());
            save(jdbc, json.nullNode().toString());
            assertThrows(NullPointerException.class, store::read);
            save(jdbc, "   ");
            assertEquals(RegionalMediaTopology.empty(), store.read().orElseThrow());

            save(jdbc, legacyDocument().toString());
            var before = jdbc.queryForMap("SELECT * FROM tb_regional_media_policy WHERE id=1");
            var current = store.read().orElseThrow();
            assertEquals("区域标签列表不能为空", assertThrows(IllegalArgumentException.class,
                () -> store.replaceRegionTags(REVISION, null, "user")).getMessage());
            assertEquals("请在区域标签页单独维护标签", assertThrows(IllegalArgumentException.class,
                () -> store.replace(current.withRegionTags(Map.of()), "user")).getMessage());
            var tags = new java.util.HashMap<>(current.regionTags());
            tags.put("north", new RegionTag("名称", null));
            assertEquals("区域标签标识或名称无效", assertThrows(IllegalArgumentException.class,
                () -> store.replaceRegionTags(REVISION, tags, "user")).getMessage());
            assertEquals(before, jdbc.queryForMap("SELECT * FROM tb_regional_media_policy WHERE id=1"));
            assertTrue(store.audit(10).isEmpty());
        }
    }

    private ObjectNode legacyDocument() {
        var node = new NodePolicy("north", 20, false, Set.of(Operation.ONVIF_PULL));
        ObjectNode document = json.valueToTree(new RegionalMediaTopology(
            REVISION, false, Map.of("cam", "north"), Map.of(), Map.of("media", node)));
        document.remove("regionTags");
        return document;
    }

    private static void assertCorrupt(RegionalMediaStore store, JdbcTemplate jdbc, String value) {
        save(jdbc, value);
        assertEquals("区域调度策略损坏", assertThrows(IllegalStateException.class, store::read).getMessage());
        assertEquals(value, body(jdbc));
    }

    private static void save(JdbcTemplate jdbc, String value) {
        assertEquals(1, jdbc.update("UPDATE tb_regional_media_policy SET revision=?,body=? WHERE id=1", REVISION, value));
    }

    private static String body(JdbcTemplate jdbc) {
        return jdbc.queryForObject("SELECT body FROM tb_regional_media_policy WHERE id=1", String.class);
    }
}
