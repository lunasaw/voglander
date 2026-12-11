package io.github.lunasaw.voglander.web.api.vision.plugin.intake;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.nio.file.*;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.time.*;
import java.util.HexFormat;
import org.sqlite.SQLiteDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

public final class BrokerageWireE2E {
    public static void main(String[] args) throws Exception {
        var root=Path.of("/tmp/fixture");
        Files.createDirectories(root);
        var wire=Path.of("/wire");
        var db=new SQLiteDataSource();
        db.setUrl("jdbc:sqlite:"+root.resolve("intake.db"));
        var jdbc=new JdbcTemplate(db);
        jdbc.execute(Files.readString(Path.of("/src/intake.sql")));
        var key=KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(Files.readAllBytes(wire.resolve("signer.pub"))));
        var intake=new VisionPluginIntake(jdbc,root.resolve("store"),"site-a",System.getenv("VALIDATOR_FIXTURE_DIGEST"),key,Clock.systemUTC());
        var transport=new VisionPluginValidatorTransport(intake,new ObjectMapper(),wire.resolve("intake.sock"),"site-a",Duration.ofSeconds(10));
        byte[] zip=Files.readAllBytes(Path.of("/src/good.zip"));
        var staged=intake.stage(zip.length,new ByteArrayInputStream(zip));
        check(staged.state().equals("QUARANTINED"),"upload status");
        check(intake.find("site-a",staged.ticket())==null,"unverified import");
        String actual=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(zip));
        check(actual.equals(staged.zipSha256()),"ZIP digest");
        var receipt=transport.validate(staged.ticket());
        check(receipt.state().equals("ACCEPTED"),"signed proof not accepted");
        var approved=intake.find("site-a",staged.ticket());
        check(approved!=null && approved.pluginId().equals("com.example.test"),"trusted projection missing");
        check(approved.manifestSha256().equals(Files.readString(Path.of("/src/manifest-sha.txt")).trim()),"manifest raw SHA mismatch");
        System.out.println("JAVA_VALIDATED signed receipt + raw manifest SHA; positive.zip="+actual);
        byte[] bad=Files.readAllBytes(Path.of("/src/bad.zip"));
        var denied=intake.stage(bad.length,new ByteArrayInputStream(bad));
        try {
            transport.validate(denied.ticket());
            throw new AssertionError("bad archive unexpectedly accepted");
        } catch(ResponseStatusException response) {
            check(response.getStatusCode().value()==422,"wrong reject status "+response.getStatusCode());
        }
        check(intake.read(denied.ticket()).state().equals("QUARANTINED"),"bad archive changed state");
        check(intake.find("site-a",denied.ticket())==null,"bad archive has import receipt");
        System.out.println("JAVA_REJECTED tampered member with HTTP 422, still QUARANTINED, no registration receipt");
    }
    private static void check(boolean value,String description) {
        if(!value) throw new AssertionError(description);
    }
}
