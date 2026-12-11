package io.github.lunasaw.voglander.service.tianyan;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import io.github.lunasaw.voglander.repository.tianyan.TianyanStore;

class TianyanRegionCatalogTest {
    @TempDir Path dir;
    private static final String V="operator-demo-2026-01";
    private static final String DOC="""
        {"version":"operator-demo-2026-01","asOf":"2025-01-01",
         "publicationUri":"https://example.invalid/regions","reuseReference":"https://example.invalid/reuse",
         "regions":[
           {"code":"440000","parentCode":null,"level":"PROVINCE","label":"广东省"},
           {"code":"440100","parentCode":"440000","level":"CITY","label":"广州市"},
           {"code":"440300","parentCode":"440000","level":"CITY","label":"深圳市"},
           {"code":"440600","parentCode":"440000","level":"CITY","label":"佛山市"},
           {"code":"440106","parentCode":"440100","level":"DISTRICT","label":"天河区"},
           {"code":"110000","parentCode":null,"level":"PROVINCE","label":"示例直辖市","municipality":true},
           {"code":"110101","parentCode":"110000","level":"DISTRICT","label":"演练区"}
         ]}
        """;

    private TianyanRegionCatalog read(String data,String version,String hash) throws Exception {
        var path=Files.writeString(dir.resolve("directory.json"),data);
        return new TianyanRegionCatalog(true,path.toString(),version,hash);
    }

    @Test void explicitlyPinnedCatalogUsesDeclaredParentsAndDerivedChildren() throws Exception {
        String sha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(DOC.getBytes(StandardCharsets.UTF_8)));
        var catalog=read(DOC,V,sha);
        assertEquals(V,catalog.version());
        assertEquals(List.of("110000","440000"),catalog.children(null).stream().map(TianyanCatalog.Region::code).toList());
        assertEquals("DISTRICT",catalog.children("110000").get(0).level());
        assertEquals("440100",catalog.region("440106").parentCode());
        assertTrue(catalog.region("440100").hasChildren());
        assertFalse(catalog.region("440106").hasChildren());
        assertTrue(catalog.within("440000","440106"));
        assertFalse(catalog.within("110000","440106"));
        assertEquals("440100",catalog.bucket("440000","440106"));
        assertEquals("440000",catalog.bucket(null,"440106"));
    }

    @Test void reviewedImportBindsSiteApprovalToExactCatalog() throws Exception {
        var file = Files.writeString(dir.resolve("site.json"), DOC);
        var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        var prefix = "voglander.tianyan.region-catalog-";
        var base = new org.springframework.boot.test.context.runner.ApplicationContextRunner()
            .withUserConfiguration(TianyanRegionCatalog.class)
            .withPropertyValues(prefix + "enabled=true", prefix + "file=" + file, prefix + "version=" + V,
                prefix + "review-required=true", prefix + "reviewed-source=https://example.invalid/regions",
                prefix + "site-use-evidence=https://example.invalid/reuse");
        base.withPropertyValues(prefix + "reviewed-source=", prefix + "site-use-evidence=")
            .run(ctx -> assertNotNull(ctx.getStartupFailure(), "required mode accepted an unreviewed file"));
        base.run(ctx -> assertNotNull(ctx.getStartupFailure()));
        var pinned = base.withPropertyValues(prefix + "sha256=" + digest);
        pinned.run(ctx -> assertEquals("440100", ctx.getBean(TianyanRegionCatalog.class)
            .administrativeRegion("440106").parentCode()));
        pinned.run(ctx -> assertEquals("SITE_EVIDENCE_BOUND", new AdministrativeRegionLookup(
            ctx.getBean(TianyanRegionCatalog.class), "", "", false).lookup("440106", V, null).catalogReviewStatus()));
        base.withPropertyValues(prefix + "review-required=false", prefix + "reviewed-source=", prefix + "site-use-evidence=")
            .run(ctx -> assertEquals("UNREVIEWED_LOCAL", new AdministrativeRegionLookup(
                ctx.getBean(TianyanRegionCatalog.class), "", "", false).lookup("440106", V, null).catalogReviewStatus()));
        for (var mismatch : List.of("enabled=false", "version=", "sha256=", "reviewed-source=https://example.invalid/other",
            "site-use-evidence=https://example.invalid/other", "site-use-evidence=")) {
            pinned.withPropertyValues(prefix + mismatch).run(ctx -> assertNotNull(ctx.getStartupFailure()));
        }
    }

    @Test void allowsExplicitProvinceAdministeredDistrictsWithoutTreatingProvincesAsCities() throws Exception {
        var direct=DOC.replace("\"municipality\":true","\"directDistricts\":true")
            .replace("110000","460000").replace("110101","469001").replace("示例直辖市","海南省").replace("演练区","五指山市");
        var catalog=read(direct,V,"");
        assertEquals("460000",catalog.region("469001").parentCode());
        assertEquals("DISTRICT",catalog.region("469001").level());
        assertEquals("469001",catalog.bucket("460000","469001"));
        assertThrows(IllegalArgumentException.class,
            ()->read(direct.replace("\"directDistricts\":true","\"directDistricts\":false"),V,""));
        assertThrows(IllegalArgumentException.class,()->read(direct.replace("\"label\":\"五指山市\"",
            "\"label\":\"五指山市\",\"directDistricts\":true"),V,""));
    }

    @Test void taskSnapshotSurvivesRenameAndCatalogVersionRotation() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:sqlite:" + dir.resolve("rotation.db"));
        new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/sqlite/1.0.16-tianyan-demo.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.21-tianyan-region-task-snapshot.sql")).execute(ds);
        var store = new TianyanStore(new JdbcTemplate(ds));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        var actors = new TianyanActors(true,true,true,"1");
        var original = new TianyanApplication(store,tx,actors,false,read(DOC,V,""));
        var request = new TianyanApplication.CreateTask("VEHICLE_DEMO","V-01","440100",V);
        var created = original.create("1","stable-key-rotation",request);
        assertEquals("广州市",created.get("regionLabel"));
        var nextVersion = "operator-demo-2026-02";
        var next = read(DOC.replace(V,nextVersion).replace("广州市","改名示例"),nextVersion,"");
        var rotated = new TianyanApplication(store,tx,actors,false,next);
        assertEquals("广州市",rotated.create("1","stable-key-rotation",request).get("regionLabel"));
        assertEquals("广州市",((java.util.Map<?,?>)rotated.tasks("1",null,1,null).items().get(0)).get("regionLabel"));
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="ty.qa.region-catalog-file",matches=".+")
    void completeSnapshotRetainsExplicitProvinceDirectChildren() {
        var catalog=new TianyanRegionCatalog(true,System.getProperty("ty.qa.region-catalog-file"),"areacodes-2025-cc0",
            "cc0426b5055258e73bf0dfe725d4c453b65088e86aa357d326ef5ba6de63ab6c");
        assertEquals(34,catalog.children(null).size());
        int[] counts={0,0};
        for(var root:catalog.children(null)) for(var child:catalog.children(root.code())) {
            if("CITY".equals(child.level())) {
                counts[0]++;
                counts[1]+=catalog.children(child.code()).size();
            } else counts[1]++;
        }
        assertArrayEquals(new int[]{333,2845},counts);
        assertEquals("460000",catalog.region("469001").parentCode());
        assertEquals("650000",catalog.region("659001").parentCode());
        assertEquals("110000",catalog.region("110101").parentCode());
        assertEquals("440100",catalog.region("440106").parentCode());
    }

    @Test void acceptsOnlyVersionsThatFitThePersistedTaskColumn() throws Exception {
        String boundary="v"+"a".repeat(31);
        assertEquals(boundary,read(DOC.replace(V,boundary),boundary,"").version());
        String tooLong=boundary+"a";
        assertThrows(IllegalArgumentException.class,()->read(DOC.replace(V,tooLong),tooLong,""));
    }

    @Test void rejectsMalformedAndUntrustedConfigurationWithoutFallback() throws Exception {
        assertThrows(IllegalArgumentException.class,()->read(DOC,"wrong-version",""));
        assertThrows(IllegalArgumentException.class,()->read(DOC,V,"0".repeat(64)));
        assertThrows(IllegalArgumentException.class,()->read(DOC.replace("\"parentCode\":\"440100\"","\"parentCode\":\"449999\""),V,""));
        assertThrows(IllegalArgumentException.class,()->read(DOC.replace("\"code\":\"440106\"","\"code\":\"440100\""),V,""));
        assertThrows(IllegalArgumentException.class,()->read(DOC.replace("\"code\":\"440106\"","\"code\":\"440106\",\"code\":\"440107\""),V,""));
        assertThrows(IllegalArgumentException.class,()->read(DOC.replace("\"municipality\":true","\"municipality\":false"),V,""));
        assertThrows(IllegalArgumentException.class,()->read(DOC.replace("\"code\":\"440300\"","\"code\":\"440301\""),V,""));
        assertThrows(IllegalArgumentException.class,()->read(DOC.replace("https://example.invalid/reuse","file:///tmp/reuse"),V,""));
        assertThrows(IllegalArgumentException.class,()->read(DOC+" {}",V,""));
        assertThrows(IllegalArgumentException.class,()->read(DOC+" ".repeat(4*1024*1024),V,""));
        assertThrows(IllegalArgumentException.class,()->new TianyanRegionCatalog(true,"/missing/catalogue.json",V,""));
        var disabled=new TianyanRegionCatalog(false,"/missing/catalogue.json","wrong","ignored");
        assertEquals("fixture-v1",disabled.version());
        assertTrue(disabled.children("440100").isEmpty());
    }

    @Test void springConfigurationHonorsExplicitStartupGateAndDoesNotDowngradeMalformedCatalogue() throws Exception {
        var path=Files.writeString(dir.resolve("boot-directory.json"),DOC);
        var context=new org.springframework.boot.test.context.runner.ApplicationContextRunner()
            .withUserConfiguration(TianyanRegionCatalog.class);
        context.withPropertyValues("voglander.tianyan.region-catalog-file=/missing/unused.json")
            .run(ctx->assertEquals("offline-seed-v1",ctx.getBean(TianyanRegionCatalog.class).version()));
        context.withPropertyValues("voglander.tianyan.region-catalog-seed-enabled=false")
            .run(ctx->assertEquals("fixture-v1",ctx.getBean(TianyanRegionCatalog.class).version()));
        context.withPropertyValues("voglander.tianyan.region-catalog-enabled=true",
            "voglander.tianyan.region-catalog-file="+path,"voglander.tianyan.region-catalog-version="+V)
            .run(ctx->assertEquals(V,ctx.getBean(TianyanRegionCatalog.class).version()));
        context.withPropertyValues("voglander.tianyan.region-catalog-enabled=true",
            "voglander.tianyan.region-catalog-file="+path,"voglander.tianyan.region-catalog-version=wrong")
            .run(ctx->assertNotNull(ctx.getStartupFailure()));
    }

    @Test void boundedKeysetScansPastNonMatchesAndDoesNotRepeatSameTimeRows() {
        var ds=new DriverManagerDataSource("jdbc:sqlite:"+dir.resolve("keyset-test.sqlite"));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.16-tianyan-demo.sql"), new ClassPathResource("db/migration/sqlite/1.0.17-tianyan-fixed-fixture.sql"), new ClassPathResource("db/migration/sqlite/1.0.21-tianyan-region-task-snapshot.sql"))
            .execute(ds);
        var store=new TianyanStore(new JdbcTemplate(ds));
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        var app=new TianyanApplication(store,tx,new TianyanActors(true,true,true,"1,2"),false);
        long time=1_200_000L;
        tx.executeWithoutResult(ignored->{
            for(int i=0;i<300;i++)
                store.addEvent("1",new TianyanStore.Event("noise%d".formatted(i),"440100","A","DEMO_SIGHTING",
                    "not matching",time+1,time+1,"",1));
            for(String id:List.of("aa1","aa2","aa3"))
                store.addEvent("1",new TianyanStore.Event(id,"440100","A","DEMO_SIGHTING","example match",time,time,"",1));
            store.addEvent("2",new TianyanStore.Event("peer","440100","A","DEMO_SIGHTING","example match",time,time,"",1));
        });
        var from=java.time.Instant.ofEpochMilli(time-10);
        var to=java.time.Instant.ofEpochMilli(time+10);
        var first=app.events("1",new TianyanApplication.Filters("440100","fixture-v1","DEMO_SIGHTING",
            from,to,"example match",null,2,null));
        assertEquals(2,first.items().size());
        assertTrue(first.items().get(0).toString().contains("eventId=aa3"));
        assertTrue(first.items().get(1).toString().contains("eventId=aa2"));
        assertNotNull(first.nextCursor());
        var second=app.events("1",new TianyanApplication.Filters("440100","fixture-v1","DEMO_SIGHTING",
            from,to,"example match",null,2,first.nextCursor()));
        assertEquals(1,second.items().size());
        assertTrue(second.items().get(0).toString().contains("eventId=aa1"));
        assertNull(second.nextCursor());
    }

    @Test void readEndpointsKeepOwnerAndCameraPolicyAndInvalidateOldCursors() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:sqlite:"+dir.resolve("catalog-test.sqlite")+"?busy_timeout=5000");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.16-tianyan-demo.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.17-tianyan-fixed-fixture.sql"), new ClassPathResource("db/migration/sqlite/1.0.21-tianyan-region-task-snapshot.sql")).execute(ds);
        var store=new TianyanStore(new JdbcTemplate(ds));
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        var actors=new TianyanActors(true,true,true,"1,2");
        var baseline=new TianyanApplication(store,tx,actors,false);
        String oldFeed=baseline.cursor("1","WORKSPACE",baseline.startFeed("1",null,null,null).after());
        var app=new TianyanApplication(store,tx,actors,false,read(DOC,V,""));
        assertTrue(app.startFeed("1",null,null,oldFeed).reset());
        var page=app.regions("1",null,null,V,1,null);
        assertNotNull(page.nextCursor());
        assertEquals(1,app.regions("1",null,null,V,1,page.nextCursor()).items().size());
        assertEquals(400,assertThrows(TianyanApplication.Failure.class,
            ()->app.regions("2",null,null,V,1,page.nextCursor())).status);
        assertEquals("REGION_VERSION_CHANGED",assertThrows(TianyanApplication.Failure.class,
            ()->app.regions("1",null,null,"fixture-v1",1,null)).code);
        var staleBody=new TianyanApplication(store,tx,actors,false,read(DOC.replace("演练区","修订区"),V,""));
        assertEquals(400,assertThrows(TianyanApplication.Failure.class,
            ()->staleBody.regions("1",null,null,V,1,page.nextCursor())).status);
        assertEquals(1,app.neighbors("1","440100",V).items().size());
        assertTrue(app.neighbors("1","440106",V).items().isEmpty());
        assertTrue(app.neighbors("1","110101",V).items().isEmpty());
        assertEquals(404,assertThrows(TianyanApplication.Failure.class,
            ()->app.regions("3",null,null,V,1,null)).status);
        assertEquals(400,assertThrows(TianyanApplication.Failure.class,()->app.create("1","district-denied",
            new TianyanApplication.CreateTask("VEHICLE_DEMO","V-01","440106",V))).status);
        assertNotNull(app.create("1","city-permitted",
            new TianyanApplication.CreateTask("VEHICLE_DEMO","V-01","440100",V)).get("taskId"));
    }
}
