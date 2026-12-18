package io.github.lunasaw.voglander.service.tianyan;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.io.TempDir;
import io.github.lunasaw.voglander.manager.manager.ImageCollectionRegionBindingManager;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionBindingStore;
import io.github.lunasaw.voglander.web.api.device.map.AmapBusinessSettings;

import org.junit.jupiter.api.Test;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.service.tianyan.AdministrativeRegionLookup.VerifiedCode;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog.AdministrativeRegion;

class AdministrativeRegionLookupTest {
    private static AmapWebServiceCredentialResolver deployment() {
        return new AmapWebServiceCredentialResolver("a".repeat(32), "", (TianyanReferenceRoutes.RuntimeCredential) null);
    }

    @TempDir java.nio.file.Path settingsPath;

    @Test
    void businessSettingsRotationAndClearApplyWithoutRestart() throws Exception {
        var settings = new AmapBusinessSettings("", "", settingsPath.resolve("amap").toString(),
            "test-only-amap-encryption-fixture".repeat(2));
        var resolver = new AmapWebServiceCredentialResolver("", "", settings);
        var routes = new TianyanReferenceRoutes(resolver);
        var time = new AtomicLong(0);
        var observed = new java.util.ArrayList<String>();
        var lookup = new AdministrativeRegionLookup(TianyanRegionCatalog.builtIn(), resolver, (code,key) -> {
            observed.add(key);
            assertEquals("440100", code);
            return Set.of(new VerifiedCode(code, null, "CITY"));
        }, time::get);
        assertEquals("NOT_REQUESTED", lookup.lookup("440100", null, null).providerStatus());
        assertEquals("DISABLED", lookup.lookup("440100", null, "amap").providerStatus());
        assertTrue(observed.isEmpty());
        assertTrue(routes.effectiveKey().isEmpty());
        var first = "b".repeat(32);
        var second = "c".repeat(32);
        settings.saveRouteServiceKey(first);
        assertEquals(first, routes.effectiveKey());
        assertEquals("MATCHED", lookup.lookup("440100", null, "amap").providerStatus());
        assertFalse(java.nio.file.Files.readString(settingsPath.resolve("amap.route")).contains(first));
        settings.saveRouteServiceKey(second);
        time.addAndGet(java.util.concurrent.TimeUnit.SECONDS.toNanos(3));
        assertEquals(second, routes.effectiveKey());
        assertEquals("MATCHED", lookup.lookup("440100", null, "amap").providerStatus());
        settings.clearRouteServiceKey();
        assertEquals("DISABLED", lookup.lookup("440100", null, "amap").providerStatus());
        assertTrue(routes.effectiveKey().isEmpty());
        assertEquals(List.of(first,second), observed);
    }

    @Test
    void invalidManagedOrDeployedConfigurationNeverCallsProvider() {
        var d = new AmapWebServiceCredentialResolver("", "", () -> "wrong");
        var badDeployed = new AmapWebServiceCredentialResolver("wrong", "", () -> "a".repeat(32));
        for (var resolver : List.of(d,badDeployed)) {
            var lookup = new AdministrativeRegionLookup(TianyanRegionCatalog.builtIn(), resolver,
                (code,key) -> { fail("provider must not be called"); return Set.of(); }, System::nanoTime);
            assertEquals("DISABLED", lookup.lookup("440100", null, "amap").providerStatus());
        }
        var readFailure = new AmapWebServiceCredentialResolver("", "", () -> { throw new IllegalStateException("storage unavailable"); });
        assertEquals("UNAVAILABLE", new AdministrativeRegionLookup(TianyanRegionCatalog.builtIn(), readFailure,
            (code,key) -> { fail("provider must not be called"); return Set.of(); },System::nanoTime)
            .lookup("440100", null, "amap").providerStatus());
    }

    @Test
    void embeddedSeedWorksWithoutKeyAndDistinguishesSpecialParents() {
        var catalog = new TianyanRegionCatalog(false, "", "", "", true);
        var service = new AdministrativeRegionLookup(catalog, "", "", false);
        assertEquals("offline-seed-v1", catalog.version());
        var beijing = service.lookup("东城", catalog.version(), null);
        assertEquals("offline", beijing.source());
        assertEquals("NOT_REQUESTED", beijing.providerStatus());
        assertTrue(beijing.items().stream().anyMatch(row -> row.code().equals("110101") && row.parentCode().equals("110000")));
        var hainan = catalog.administrativeRegion("469001");
        assertEquals("460000", hainan.parentCode());
        assertEquals("DISTRICT", hainan.level());
        assertEquals("PROVINCE", catalog.administrativeRegion(hainan.parentCode()).level());
        assertEquals(List.of("460000", "469001"), catalog.administrativePath("469001").stream()
            .map(TianyanRegionCatalog.RegionLabel::code).toList());
        var disabled = service.lookup("110000", catalog.version(), "amap");
        assertEquals("DISABLED", disabled.providerStatus());
        assertTrue(disabled.items().stream().anyMatch(row -> row.code().equals("110101")));
        assertEquals(409, assertThrows(ServiceException.class, () -> service.lookup("东城", "fixture-v1", null)).getCode());
    }

    @Test
    void offlineCoverageAddsProvincesAndChongqingWithoutBreakingPriorBindings() {
        var catalog = new TianyanRegionCatalog(false, "", "", "", true);
        var service = new AdministrativeRegionLookup(catalog, "", "", false);
        assertEquals("offline-seed-v1", catalog.version());
        assertEquals(34, catalog.administrativeChildren(null).size());
        assertEquals(37, catalog.administrativeChildren("500000").size());
        assertEquals("澳门特别行政区", catalog.administrativeRegion("820000").label());
        assertEquals("渝中区", catalog.administrativeRegion("500103").label());
        assertEquals("两江新区", catalog.administrativeRegion("500157").label());
        assertNull(catalog.administrativeRegion("500105"));
        assertNull(catalog.administrativeRegion("500112"));
        assertNull(catalog.administrativeRegion("500100")); // No statistical grouping masquerading as a city.
        assertEquals(List.of("500000", "500157"), catalog.administrativePath("500157").stream()
            .map(TianyanRegionCatalog.RegionLabel::code).toList());

        for (String keyword : List.of("重庆", "500000")) {
            var result = service.lookup(keyword, "offline-seed-v1", "offline");
            assertEquals("offline", result.source());
            assertEquals("NOT_REQUESTED", result.providerStatus());
            assertEquals("500000", result.items().get(0).code());
        }

        assertEquals("DISABLED", service.lookup("500000", "offline-seed-v1", "amap").providerStatus());
        assertEquals(List.of("440305", "440300", "440000"), catalog.administrativeLineage("440305"));
        assertEquals(List.of("469001", "460000"), catalog.administrativeLineage("469001"));
        assertEquals("region-catalog:offline-seed-v1:64a36cf2dda9771a8fe30a0812f0b5ae0c3319274cf7a7983afed9a85d4d8d8f:legacy",
            catalog.cursorScope("legacy"));
    }

    @Test
    void unqualifiedStoredSeedBindingsRequireReconfirmation() {
        var database = new org.springframework.jdbc.datasource.SingleConnectionDataSource("jdbc:sqlite::memory:", true);
        try (database) {
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/migration/sqlite/1.0.20-image-collection-region-settings.sql"))
                .execute(database);
            var store = new ImageCollectionRegionBindingStore(
                new org.springframework.jdbc.core.JdbcTemplate(database));
            assertTrue(store.replace(0, "offline-seed-v1", """
                [{"deviceId":"legacy-device","channelId":"legacy-channel","regionCode":"440305"}]
                """));
            var catalog = new TianyanRegionCatalog(false, "", "", "", true);
            var collection = new io.github.lunasaw.voglander.service.image.ImageCollectionRegionService(
                catalog, null, null, new ImageCollectionRegionBindingManager(store), "", "");
            assertThrows(ServiceException.class, () -> collection.snapshot("legacy-device", "legacy-channel", "440000", "offline-seed-v1"));
            assertEquals(1, collection.settings().revision());
            assertTrue(collection.settings().bindings().isEmpty());
            assertEquals(37, collection.directory("500000", "offline-seed-v1").items().size());
            assertTrue(collection.candidates("500000", "offline-seed-v1").items().isEmpty());
        }
    }

    @Test
    void onlineOnlyReceivesSelectedAdcodeAndVerifiesExactChildren() throws Exception {
        var catalog = TianyanRegionCatalog.builtIn();
        var calls = new AtomicInteger();
        var source = """
            {"status":"1","districts":[{"adcode":"440000","level":"province","name":"ignore",
              "districts":[{"adcode":"440100","level":"city","name":"ignore"},
                {"adcode":"440300","level":"street"},{"adcode":"440600","level":"district"},
                {"adcode":"999999","level":"city"}]},
              {"adcode":"440600","level":"city"}]}
            """;
        var codes = AdministrativeRegionLookup.canonicalCodes(source.getBytes(StandardCharsets.UTF_8));
        assertFalse(codes.contains(new VerifiedCode("440300", "440000", "STREET")));
        var service = new AdministrativeRegionLookup(catalog, deployment(), (code, key) -> {
            assertEquals("440000", code);
            calls.incrementAndGet();
            return codes;
        }, System::nanoTime);
        assertEquals("NOT_REQUESTED", service.lookup("广东", null, null).providerStatus());
        assertEquals("NO_MATCH", service.lookup("广东", null, "amap").providerStatus());
        assertEquals("NO_MATCH", service.lookup("999999", null, "amap").providerStatus());
        assertEquals(0, calls.get());
        var actual = service.lookup("440000", null, "amap");
        assertEquals("MATCHED", actual.providerStatus());
        assertEquals(List.of("440000","440100"), actual.items().stream().map(AdministrativeRegion::code).toList());
        assertEquals(catalog.administrativeRegion("440100").label(), actual.items().get(1).label());
        assertEquals(1, calls.get());
    }

    @Test
    void missingChildOrProviderFailureReturnsCanonicalFallback() {
        var catalog = TianyanRegionCatalog.builtIn();
        var onlyParent = new AdministrativeRegionLookup(catalog, deployment(), (code,key) -> Set.of(new VerifiedCode(code, null, "PROVINCE")), System::nanoTime);
        var unverified = onlyParent.lookup("440000", null, "amap");
        assertEquals("NO_MATCH", unverified.providerStatus());
        assertEquals("offline", unverified.source());
        assertEquals(1 + catalog.administrativeChildren("440000").size(), unverified.items().size());
        var unavailable = new AdministrativeRegionLookup(catalog, deployment(), (code, key) -> { throw new java.io.IOException("provider body"); }, System::nanoTime);
        var fallback = unavailable.lookup("440000", null, "amap");
        assertEquals("UNAVAILABLE", fallback.providerStatus());
        assertEquals(unverified.items(), fallback.items());
    }
}
