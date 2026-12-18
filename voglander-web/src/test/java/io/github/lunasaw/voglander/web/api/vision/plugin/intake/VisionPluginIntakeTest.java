package io.github.lunasaw.voglander.web.api.vision.plugin.intake;

import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import io.github.lunasaw.voglander.manager.manager.VisionPluginVersionManager;
import io.github.lunasaw.voglander.repository.vision.VisionPluginVersionStore;
import io.github.lunasaw.voglander.manager.manager.VisionPluginIntakeManager;
import io.github.lunasaw.voglander.repository.vision.VisionPluginIntakeStore;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class VisionPluginIntakeTest {
    @TempDir Path home;
    static final String VALIDATOR = "a".repeat(64);
    static final String MANIFEST = "b".repeat(64);
    static final byte[] ZIP = {80,75,3,4,6,3,8,1};

    @Test void stagedBytesAreNotReceiptsAndAuthenticBoundProofDoesNotModifyThem() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var first = make(pair.getPublic(), "site-a");
        var staged = first.stage(ZIP.length,new ByteArrayInputStream(ZIP));
        assertEquals("QUARANTINED",staged.state());
        assertEquals(hash(ZIP),staged.zipSha256());
        assertNull(first.find("site-a",staged.ticket()));
        assertNull(first.find("site-b",staged.ticket()));
        assertThrows(ResponseStatusException.class, () -> first.open("file:///etc/example",staged.zipSha256()));
        assertThrows(ResponseStatusException.class, () -> first.open(staged.ticket(),"0".repeat(64)));
        try (var stream = first.open(staged.ticket(),staged.zipSha256())) {
            assertArrayEquals(ZIP,stream.readAllBytes());
        }
        var details = new VisionPluginIntake.ValidationReceipt("site-a",staged.ticket(),staged.zipSha256(),MANIFEST,
            "com.example.counter","1.2.3", List.of("linux-64-cpu"),VALIDATOR,Instant.now().plusSeconds(60).toEpochMilli());
        var invalidSignature = sign(details, KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPrivate());
        assertStatus(HttpStatus.FORBIDDEN, () -> first.accept(details,invalidSignature));
        assertNull(first.find("site-a",staged.ticket()));
        var signature = sign(details,pair.getPrivate());
        assertEquals("ACCEPTED",first.accept(details,signature).state());
        assertEquals("ACCEPTED",first.accept(details,signature).state());
        var rehydrated = make(pair.getPublic(),"site-a");
        assertEquals(MANIFEST,rehydrated.find("site-a",staged.ticket()).manifestSha256());
        assertNull(make(pair.getPublic(),"site-b").find("site-b",staged.ticket()));
    }

    @Test void signedButExpiredContractIncompatibleOrTamperedBundleRemainsQuarantined() throws Exception {
        var pair=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var intake=make(pair.getPublic(),"site-a");
        var staged=intake.stage(ZIP.length,new ByteArrayInputStream(ZIP));
        var now=Instant.now();
        for (var receipt : List.of(
            new VisionPluginIntake.ValidationReceipt("site-a",staged.ticket(),staged.zipSha256(),MANIFEST,
                "com.example.counter","1.2.3",List.of("linux-64-cpu"),VALIDATOR,now.minusSeconds(1).toEpochMilli()),
            new VisionPluginIntake.ValidationReceipt("site-a",staged.ticket(),staged.zipSha256(),MANIFEST,
                "counter","1.2.3-rc.1",List.of("linux-64-cpu"),VALIDATOR,now.plusSeconds(60).toEpochMilli()))) {
            assertStatus(HttpStatus.BAD_REQUEST, () -> intake.accept(receipt,sign(receipt,pair.getPrivate())));
        }
        var valid=new VisionPluginIntake.ValidationReceipt("site-a",staged.ticket(),staged.zipSha256(),MANIFEST,
            "com.example.counter","1.2.3",List.of("linux-64-cpu"),VALIDATOR,now.plusSeconds(60).toEpochMilli());
        var path=home.resolve("private/site-a").resolve(staged.ticket()+".zip");
        java.nio.file.Files.setPosixFilePermissions(path,java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        byte[] replacement=ZIP.clone();replacement[4]=11;
        java.nio.file.Files.write(path,replacement);
        assertStatus(HttpStatus.SERVICE_UNAVAILABLE, () -> intake.accept(valid,sign(valid,pair.getPrivate())));
        assertNull(intake.find("site-a",staged.ticket()));
        assertEquals("QUARANTINED",intake.read(staged.ticket()).state());
    }

    @Test void registryWiresOnlyAnAcceptedOpaqueReceiptWithoutPromotingTheVersion() throws Exception {
        var keyPair=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var intake=make(keyPair.getPublic(),"site-a");
        var staged=intake.stage(ZIP.length,new ByteArrayInputStream(ZIP));
        var source=new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:"+home.resolve("intake.db")+"?busy_timeout=5000");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.25-vision-plugin-registry.sql")).execute(source);
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
            .withPropertyValues("voglander.vision-plugins.enabled=true","voglander.vision-plugins.site-key=site-a")
            .withBean(JdbcTemplate.class,() -> new JdbcTemplate(source))
            .withBean(io.github.lunasaw.voglander.web.api.vision.plugin.VisionPluginRegistry.TrustedIntake.class,() -> intake)
            .withUserConfiguration(RegistryBeans.class).run(context -> {
                assertNull(context.getStartupFailure());
                var registry=context.getBean(io.github.lunasaw.voglander.web.api.vision.plugin.VisionPluginRegistry.class);
                assertStatus(HttpStatus.BAD_REQUEST,() -> registry.register("request-1",staged.ticket(),staged.zipSha256()));
                var proof=new VisionPluginIntake.ValidationReceipt("site-a",staged.ticket(),staged.zipSha256(),MANIFEST,
                    "com.example.counter","1.2.3",List.of("linux-64-cpu"),VALIDATOR,Instant.now().plusSeconds(60).toEpochMilli());
                intake.accept(proof,sign(proof,keyPair.getPrivate()));
                var registered=registry.register("request-1",staged.ticket(),staged.zipSha256());
                assertEquals("UPLOADED",registered.state());
                assertEquals(MANIFEST,registered.manifestSha256());
                assertNull(registry.findPublished("com.example.counter","1.2.3"));
            });
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods=false)
    @org.springframework.context.annotation.Import({
        io.github.lunasaw.voglander.web.api.vision.plugin.VisionPluginRegistry.class,
        io.github.lunasaw.voglander.web.api.vision.plugin.VisionPluginStore.class,
        VisionPluginVersionManager.class, VisionPluginVersionStore.class
    })
    static class RegistryBeans {}

    @Test void rejectsOverrunsAndBoundsPersistentQuarantineSlots() throws Exception {
        var service = make(null, "site-a");
        assertStatus(HttpStatus.PAYLOAD_TOO_LARGE,() -> service.stage(67108865,new ByteArrayInputStream(ZIP)));
        assertStatus(HttpStatus.BAD_REQUEST,() -> service.stage(ZIP.length-1,new ByteArrayInputStream(ZIP)));
        assertStatus(HttpStatus.BAD_REQUEST,() -> service.stage(ZIP.length+1,new ByteArrayInputStream(ZIP)));
        for (int i=0;i<8;i++) service.stage(ZIP.length,new ByteArrayInputStream(ZIP));
        assertStatus(HttpStatus.TOO_MANY_REQUESTS,() -> service.stage(ZIP.length,new ByteArrayInputStream(ZIP)));
        assertStatus(HttpStatus.TOO_MANY_REQUESTS,() -> make(null,"site-a").stage(ZIP.length,new ByteArrayInputStream(ZIP)));
    }

    VisionPluginIntake make(java.security.PublicKey key,String site) {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:"+home.resolve("intake.db")+"?busy_timeout=5000");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.26-vision-plugin-intake.sql")).execute(source);
        return new VisionPluginIntake(new VisionPluginIntakeManager(new VisionPluginIntakeStore(new JdbcTemplate(source))),
            home.resolve("private"),site,VALIDATOR,key,java.time.Clock.systemUTC());
    }

    static byte[] sign(VisionPluginIntake.ValidationReceipt receipt,java.security.PrivateKey key) throws Exception {
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(key);
        signer.update(receipt.signingBytes());
        return signer.sign();
    }

    static String hash(byte[] body) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
    }

    static void assertStatus(HttpStatus status,org.junit.jupiter.api.function.Executable work) {
        assertEquals(status,assertThrows(ResponseStatusException.class,work).getStatusCode());
    }
}
