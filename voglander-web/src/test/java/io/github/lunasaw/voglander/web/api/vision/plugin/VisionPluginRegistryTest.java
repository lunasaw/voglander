package io.github.lunasaw.voglander.web.api.vision.plugin;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import io.github.lunasaw.voglander.manager.manager.VisionPluginVersionManager;
import io.github.lunasaw.voglander.repository.vision.VisionPluginVersionStore;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;

class VisionPluginRegistryTest {
    @TempDir Path home;
    private static final String ZIP = "a".repeat(64);
    private static final String MANIFEST = "b".repeat(64);
    private static final String REPORT = "c".repeat(64);
    private static final String CPU = "linux-64-cpu";
    private static final String GPU = "linux-64-cuda";

    @Test void trustedProofGateAndImmutableVersionLifecycleSurviveRestart() {
        var store = store();
        var service = registry(store);
        var imported = service.register("request-key-1", "upload-1", ZIP);
        assertEquals("UPLOADED", imported.state());
        assertEquals(imported, service.register("request-key-1", "upload-1", ZIP));
        assertStatus(HttpStatus.CONFLICT, () -> service.register("request-key-1", "upload-2", ZIP));
        assertStatus(HttpStatus.CONFLICT, () -> service.register("request-key-2", "upload-2", "d".repeat(64)));
        assertStatus(HttpStatus.CONFLICT, () -> service.publish("com.example.counter", "1.0.0", 0));
        assertStatus(HttpStatus.CONFLICT, () -> service.approve("com.example.counter", "1.0.0", 0));

        service.advanceTrusted("com.example.counter", "1.0.0", "verified", 0);
        service.advanceTrusted("com.example.counter", "1.0.0", "built", 1);
        assertStatus(HttpStatus.BAD_REQUEST, () -> service.advanceTrusted("com.example.counter", "1.0.0", "missing-profile", 2));
        assertStatus(HttpStatus.BAD_REQUEST, () -> service.advanceTrusted("com.example.counter", "1.0.0", "wrong-hash", 2));
        assertStatus(HttpStatus.BAD_REQUEST, () -> service.advanceTrusted("com.example.counter", "1.0.0", "wrong-image", 2));
        var tested = service.advanceTrusted("com.example.counter", "1.0.0", "tested", 2);
        assertEquals("SELF_TESTED", tested.state());
        assertEquals(tested, service.advanceTrusted("com.example.counter", "1.0.0", "tested", 2));
        assertNull(registry(store()).findPublished("com.example.counter", "1.0.0"));
        var approved = service.approve("com.example.counter", "1.0.0", 3);
        assertEquals("APPROVED", approved.state());
        var publish = registry(store()).publish("com.example.counter", "1.0.0", 4);
        assertEquals(publish, service.publish("com.example.counter", "1.0.0", 4));
        assertEquals(publish, registry(store()).findPublished("com.example.counter", "1.0.0"));
        var revoked = service.revoke("com.example.counter", "1.0.0", 5);
        assertEquals(revoked, service.revoke("com.example.counter", "1.0.0", 5));
        assertNull(registry(store()).findPublished("com.example.counter", "1.0.0"));
        assertStatus(HttpStatus.CONFLICT, () -> service.publish("com.example.counter", "1.0.0", 4));
        var other = new VisionPluginRegistry(store, (VisionPluginRegistry.TrustedIntake) null, null, "other-site");
        assertStatus(HttpStatus.NOT_FOUND, () -> other.read("com.example.counter", "1.0.0"));
        assertTrue(other.list().isEmpty());
    }

    @Test void simultaneousSameRequestOnIndependentRegistryInstancesCreatesOneVersion() throws Exception {
        var firstRegistry = registry(store());
        var secondRegistry = registry(store());
        var start = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> { start.await(); return firstRegistry.register("request-key-1","upload-1",ZIP); });
            var second = pool.submit(() -> { start.await(); return secondRegistry.register("request-key-1","upload-1",ZIP); });
            start.countDown();
            assertEquals(first.get(5,java.util.concurrent.TimeUnit.SECONDS),second.get(5,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1,firstRegistry.list().size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void sameKeyReplayWinsWhenTheFirstLookupRacesVersionCommit() throws Exception {
        var store=store();
        var observedMiss=new java.util.concurrent.CountDownLatch(1);
        var firstCommit=new java.util.concurrent.CountDownLatch(1);
        var delayed=new VisionPluginRegistry(store,(site,ref) -> {
            observedMiss.countDown();
            try {
                if(!firstCommit.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("version did not commit");
            } catch(InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new AssertionError(failure);
            }
            return new VisionPluginRegistry.ImportReceipt(site,"com.example.counter","1.0.0",ZIP,MANIFEST,List.of(CPU,GPU));
        },null,"site-a");
        var other=registry(store);
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var blocked=executor.submit(() -> delayed.register("request-key-1","upload-1",ZIP));
            assertTrue(observedMiss.await(5,java.util.concurrent.TimeUnit.SECONDS));
            var winner=other.register("request-key-1","upload-1",ZIP);
            firstCommit.countDown();
            assertEquals(winner,blocked.get(5,java.util.concurrent.TimeUnit.SECONDS));
            assertStatus(HttpStatus.CONFLICT,() -> delayed.register("request-key-1","another-upload",ZIP));
        } finally {
            firstCommit.countDown();
            executor.shutdownNow();
        }
    }

    @Test void absentTrustProvidersDoNotAcceptDirectPayload() {
        var service = new VisionPluginRegistry(store(), (VisionPluginRegistry.TrustedIntake) null, null, "site-a");
        assertStatus(HttpStatus.SERVICE_UNAVAILABLE, () -> service.register("request-key-1", "upload-1", ZIP));
        assertStatus(HttpStatus.BAD_REQUEST, () -> service.register("request-key-1", "https://some.invalid/bundle.zip", ZIP));
        assertTrue(service.list().isEmpty());
    }

    private VisionPluginStore store() {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + home.resolve("registry.db") + "?busy_timeout=5000");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.25-vision-plugin-registry.sql")).execute(source);
        return new VisionPluginStore(new VisionPluginVersionManager(
            new VisionPluginVersionStore(new JdbcTemplate(source))));
    }

    private VisionPluginRegistry registry(VisionPluginStore store) {
        return new VisionPluginRegistry(store,
            (site,ref) -> new VisionPluginRegistry.ImportReceipt(site, "com.example.counter", "1.0.0",
                ref.equals("upload-2") ? "d".repeat(64) : ZIP, MANIFEST, List.of(CPU, GPU)),
            (site,ref) -> switch (ref) {
                case "verified" -> new VisionPluginRegistry.WorkerReceipt(site, "com.example.counter", "1.0.0",
                    ZIP, MANIFEST, "VERIFIED", "1".repeat(64), Map.of());
                case "built" -> new VisionPluginRegistry.WorkerReceipt(site, "com.example.counter", "1.0.0",
                    ZIP, MANIFEST, "BUILT", "2".repeat(64), Map.of(CPU, "e".repeat(64), GPU, "f".repeat(64)));
                case "missing-profile" -> new VisionPluginRegistry.WorkerReceipt(site, "com.example.counter", "1.0.0",
                    ZIP, MANIFEST, "SELF_TESTED", REPORT, Map.of(CPU, "e".repeat(64)));
                case "wrong-hash" -> new VisionPluginRegistry.WorkerReceipt(site, "com.example.counter", "1.0.0",
                    "0".repeat(64), MANIFEST, "SELF_TESTED", REPORT, Map.of(CPU, "e".repeat(64), GPU, "f".repeat(64)));
                case "wrong-image" -> new VisionPluginRegistry.WorkerReceipt(site, "com.example.counter", "1.0.0",
                    ZIP, MANIFEST, "SELF_TESTED", REPORT, Map.of(CPU, "0".repeat(64), GPU, "f".repeat(64)));
                default -> new VisionPluginRegistry.WorkerReceipt(site, "com.example.counter", "1.0.0",
                    ZIP, MANIFEST, "SELF_TESTED", REPORT, Map.of(CPU, "e".repeat(64), GPU, "f".repeat(64)));
            }, "site-a");
    }

    private static void assertStatus(HttpStatus status, org.junit.jupiter.api.function.Executable action) {
        assertEquals(status, assertThrows(ResponseStatusException.class, action).getStatusCode());
    }
}
