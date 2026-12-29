package io.github.lunasaw.voglander.architecture;

import com.alibaba.fastjson2.JSON;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.*;

class BoundaryArchitectureTest {
    private static final Path ROOT = repositoryRoot();
    private static final Path REPORT = ROOT.resolve("voglander-web/target/architecture-scan.json");

    private static Path repositoryRoot() {
        Path current = Path.of("").toAbsolutePath();
        return Files.isDirectory(current.resolve("voglander-web")) ? current : current.getParent();
    }

    @Test
    void compiledProductionBoundaries() throws Exception {
        BoundaryScan scan = new BoundaryScan();
        for (String module : BoundaryScan.MODULES) {
            // Never inspect a stale sibling from a different embedded-zlm profile.
            Path classes = module.equals("web")
                ? Path.of(io.github.lunasaw.voglander.web.ApplicationWeb.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI())
                : ROOT.resolve("voglander-" + module + "/target/classes");
            Path source = ROOT.resolve("voglander-" + module + "/src/main/java");
            var uncompiled = new HashSet<Path>();
            try (var paths = Files.walk(source)) {
                paths.filter(p -> p.toString().endsWith(".java") && !p.endsWith("package-info.java"))
                    .forEach(uncompiled::add);
            }
            assertFalse(uncompiled.isEmpty(), "ARC-01 empty source " + source);
            try (var files = Files.walk(classes)) {
                List<Path> items = files.filter(path -> path.toString().endsWith(".class")).toList();
                assertFalse(items.isEmpty(), "ARC-01 empty scan " + classes);
                for (Path item : items) {
                    ClassNode node = new ClassNode();
                    new ClassReader(Files.readAllBytes(item)).accept(node, ClassReader.SKIP_FRAMES);
                    assertNotNull(node.sourceFile, "ARC-01 missing source metadata " + item);
                    Path origin = source.resolve(classes.relativize(item)).resolveSibling(node.sourceFile);
                    assertTrue(Files.isRegularFile(origin), "ARC-01 stale class or unexpected source " + item);
                    uncompiled.remove(origin);
                    scan.add(module, node);
                }
            }
            assertTrue(uncompiled.isEmpty(), "ARC-01 not compiled " + uncompiled);
        }
        scan.inspect();
        Files.writeString(REPORT.resolveSibling("architecture-review.json"), JSON.toJSONString(scan.reviews));
        var actual = scan.findings;
        Files.writeString(REPORT, JSON.toJSONString(actual.values()));
        Path debt = ROOT.resolve("scripts/governance/architecture/debt.json");
        assertTrue(Files.isRegularFile(debt), "Missing baseline " + debt);
        Map<String, Integer> allowed = new TreeMap<>();
        for (var entry : JSON.parseArray(Files.readString(debt))) {
            var row = (com.alibaba.fastjson2.JSONObject) entry;
            for (String required : List.of("audit", "reason", "batch", "retire", "owner", "fingerprint")) {
                assertFalse(row.getString(required) == null || row.getString(required).isBlank(), "missing " + required);
            }
            String key = row.getString("fingerprint");
            assertNull(allowed.put(key, row.getInteger("count")), "duplicate " + key);
            if (actual.containsKey(key)) {
                for (var field : actual.get(key).entrySet()) {
                    if (!field.getKey().equals("count")) assertEquals(field.getValue(), row.get(field.getKey()), key);
                }
            }
        }
        assertEquals("", difference(allowed, actual), "Reproduce: mvn -pl voglander-web -am "
            + "-Dtest=BoundaryArchitectureTest -Dsurefire.failIfNoSpecifiedTests=false test. "
            + "See docs/development/architecture-results.md and docs/development/references.md");
    }

    static String difference(Map<String, Integer> allowed, Map<String, Map<String, Object>> actual) {
        StringBuilder errors = new StringBuilder();
        actual.forEach((key, row) -> {
            int count = (Integer) row.get("count");
            if (count > allowed.getOrDefault(key, 0)) errors.append("\n新增或扩大 ").append(row);
        });
        allowed.forEach((key, count) -> {
            if (count == null || count < 1 || !actual.containsKey(key)
                || count > (Integer) actual.get(key).get("count")) errors.append("\n基线须清退 ").append(key);
        });
        return errors.toString();
    }

    @Test
    void multisetIsMonotone() {
        Map<String, Integer> allowed = Map.of("A", 2);
        assertEquals("", difference(allowed, Map.of("A", Map.of("count", 2))));
        assertFalse(difference(allowed, Map.of("A", Map.of("count", 3))).isEmpty());
        assertFalse(difference(allowed, Map.of("A", Map.of("count", 1))).isEmpty());
        assertFalse(difference(allowed, Map.of()).isEmpty());
        assertFalse(difference(Map.of(), Map.of("A", Map.of("count", 1))).isEmpty());
        assertFalse(difference(allowed, Map.of("B", Map.of("count", 2))).isEmpty());
    }

    // These classes compile in test scope and are never invoked or registered as beans.
    static class GoodWeb {
        Object page(io.github.lunasaw.voglander.manager.manager.DeviceManager manager,
                    io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO dto) {
            return manager.getPage(dto, 1, 10);
        }
        Object configure(org.springframework.jdbc.core.JdbcTemplate jdbc) { return new Store(jdbc); }
        private io.github.lunasaw.voglander.repository.entity.DeviceDO helper() { return null; }
    }

    record Store(org.springframework.jdbc.core.JdbcTemplate jdbc) {
        void save() { jdbc.update("update fixture set n=1"); }
    }

    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @org.springframework.web.bind.annotation.RequestMapping("/fixture")
    @interface Exposed {}

    static class AdditionalEntrypoints {
        @Exposed
        public io.github.lunasaw.voglander.repository.entity.DeviceDO leak() { return null; }
        void write(org.springframework.jdbc.core.simple.JdbcClient client) { client.sql("delete from fixture").update(); }
        void read(org.apache.ibatis.session.SqlSession session) { session.selectOne("fixture"); }
        void codec() { com.fasterxml.jackson.databind.json.JsonMapper.builder().build(); }
    }

    static class MapperBypass {
        void mapper(com.baomidou.mybatisplus.core.mapper.BaseMapper<?> mapper) { mapper.selectById(1L); }
        void methodRef(org.springframework.jdbc.core.JdbcTemplate jdbc) {
            java.util.function.Consumer<String> update = jdbc::execute;
        }
    }

    static class WrapperManager {
        void implicit(Object value) {
            new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<>(value);
        }
        void explicit() {
            new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<>();
        }
    }

    @Test
    void mapperJdbcReferenceAndImplicitPredicate() throws IOException {
        BoundaryScan scan = new BoundaryScan();
        fixture(scan, "web", MapperBypass.class);
        fixture(scan, "manager", WrapperManager.class);
        scan.inspect();
        assertEquals(3, scan.findings.size(), scan.findings::toString);
        assertTrue(scan.findings.values().stream().allMatch(row -> row.get("rule").equals("ORM-01")
            && !row.get("member").toString().startsWith("explicit(")));
        BoundaryScan additional = new BoundaryScan();
        fixture(additional, "web", AdditionalEntrypoints.class, Exposed.class);
        additional.inspect();
        assertEquals(List.of("MODEL-01", "ORM-01", "ORM-01", "WEB-01"),
            additional.findings.values().stream().map(r -> r.get("rule").toString()).sorted().toList());
    }

    static class BadWeb {
        @org.springframework.web.bind.annotation.GetMapping
        public List<Holder> route() { return null; }
        void bypass(com.baomidou.mybatisplus.extension.service.IService<?> service) { service.count(); }
        void duplicate(org.springframework.jdbc.core.JdbcTemplate jdbc) {
            jdbc.update("update fixture set n=1");
            jdbc.update("update fixture set n=1");
        }
        void serialization() { new com.fasterxml.jackson.databind.ObjectMapper(); }
        void unlock(io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil lock) { lock.unLock("fixture"); }
    }

    record Holder(List<io.github.lunasaw.voglander.repository.entity.DeviceDO> values) {}

    static class SampleManager {
        public List<Holder> leak() { return null; }
        public com.baomidou.mybatisplus.extension.plugins.pagination.Page<
            io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO> page() { return null; }
        void valid(io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil lock) { lock.unLock("fixture", "owner"); }
    }

    abstract static class ConcreteHandler implements io.github.lunasaw.voglander.service.live.protocol.MediaProtocolHandler {}
    static class Dispatch {
        boolean valid(Object input) { return input instanceof io.github.lunasaw.voglander.service.live.protocol.MediaProtocolHandler; }
        boolean bypass(Object input) { return input instanceof ConcreteHandler; }
    }

    private void fixture(BoundaryScan scan, String module, Class<?>... fixtures) throws IOException {
        for (Class<?> fixture : fixtures) {
            ClassNode node = new ClassNode();
            try (var bytes = fixture.getResourceAsStream("/" + fixture.getName().replace('.', '/') + ".class")) {
                new ClassReader(bytes).accept(node, ClassReader.SKIP_FRAMES);
            }
            scan.add(module, node);
        }
    }

    @Test
    void distinguishWiringAndCalls() throws IOException {
        BoundaryScan scan = new BoundaryScan();
        fixture(scan, "web", GoodWeb.class, BadWeb.class);
        fixture(scan, "repository", Store.class);
        fixture(scan, "manager", Holder.class, SampleManager.class);
        fixture(scan, "service", ConcreteHandler.class, Dispatch.class);
        scan.inspect();
        assertEquals(List.of("LOCK-01", "MGR-01", "MODEL-01", "ORM-01", "ORM-01", "SPI-01", "WEB-01"),
            scan.findings.values().stream().map(r -> r.get("rule").toString()).sorted().toList(), scan.findings::toString);
        assertTrue(scan.findings.values().stream().anyMatch(r -> r.get("member").toString().startsWith("duplicate(")
            && r.get("count").equals(2)));
        assertFalse(scan.findings.values().stream().anyMatch(r -> r.get("member").toString().startsWith("page(")
            || r.get("member").toString().startsWith("valid(") || r.get("class").toString().endsWith("GoodWeb")));
    }

    @Test
    void serviceBypassAndReverseDependencies() throws IOException {
        BoundaryScan scan = new BoundaryScan();
        assertThrows(IllegalStateException.class, scan::inspect);
        fixture(scan, "service", BadWeb.class);
        fixture(scan, "web", Holder.class);
        scan.inspect();
        assertTrue(scan.findings.values().stream().anyMatch(r -> r.get("rule").equals("SVC-01")));
        assertTrue(scan.findings.values().stream().anyMatch(r -> r.get("rule").equals("ARC-01")));
    }
}
