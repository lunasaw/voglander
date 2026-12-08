package io.github.lunasaw.voglander.web.api.vision.plugin.intake;

import java.io.*;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPairGenerator;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import static org.junit.jupiter.api.Assertions.*;
import static io.github.lunasaw.voglander.web.api.vision.plugin.intake.VisionPluginIntakeTest.*;

class VisionPluginValidatorTransportTest {
    @TempDir Path home;

    @Test void realUnixSocketStreamsOnlyTicketBoundBytesAndAcceptsSignersReceipt() throws Exception {
        var pair=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var fixture=new VisionPluginIntakeTest();
        fixture.home=home;
        var intake=fixture.make(pair.getPublic(),"site-a");
        var ticket=intake.stage(ZIP.length,new ByteArrayInputStream(ZIP));
        var dir=Files.createDirectory(home.resolve("broker"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        var path=dir.resolve("intake.sock");
        var mapper=new ObjectMapper();
        var client=new VisionPluginValidatorTransport(intake,mapper,path,"site-a",Duration.ofSeconds(3));
        try(var listener=openUnixListener()) {
            listener.bind(UnixDomainSocketAddress.of(path));
            Files.setPosixFilePermissions(path,PosixFilePermissions.fromString("rw-------"));
            var pool=Executors.newSingleThreadExecutor();
            try {
                var serve=pool.submit(() -> {
                    try(var connection=listener.accept()) {
                        var input=new DataInputStream(Channels.newInputStream(connection));
                        var job=mapper.readTree(input.readNBytes(input.readInt()));
                        assertEquals("voglander.vision.intake.transport.v1",job.get("protocol").asText());
                        assertEquals("site-a",job.get("site").asText());
                        assertEquals(ticket.ticket(),job.get("ticket").asText());
                        assertEquals(ticket.zipSha256(),job.get("zipSha256").asText());
                        assertArrayEquals(ZIP,input.readNBytes(job.get("compressedBytes").asInt()));
                        var proof=new VisionPluginIntake.ValidationReceipt("site-a",ticket.ticket(),ticket.zipSha256(),MANIFEST,
                            "com.example.counter","1.0.0",List.of("linux-64-cpu"),VALIDATOR,Instant.now().plusSeconds(60).toEpochMilli());
                        byte[] report=mapper.writeValueAsBytes(Map.of("receipt",proof,"signature",Base64.getEncoder().encodeToString(sign(proof,pair.getPrivate()))));
                        var output=new DataOutputStream(Channels.newOutputStream(connection));
                        output.writeInt(report.length);
                        output.write(report);
                        return true;
                    }
                });
                assertEquals("ACCEPTED",client.validate(ticket.ticket()).state());
                assertTrue(serve.get(3,TimeUnit.SECONDS));
                assertNotNull(intake.find("site-a",ticket.ticket()));
            } finally { pool.shutdownNow(); }
        }
    }

    private static ServerSocketChannel openUnixListener() throws IOException {
        try {
            return ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        } catch (java.net.SocketException denied) {
            // Explicit opt-out for the sandbox that denies all AF_UNIX listener creation. Default CI must exercise it.
            if (Boolean.getBoolean("vision.intake.allow-denied-unix-fixture") && "Operation not permitted".equals(denied.getMessage())) {
                org.junit.jupiter.api.Assumptions.abort("sandbox denies AF_UNIX; run the native fixture separately");
            }
            throw denied;
        }
    }

    @Test void canonicalReceiptBytesMatchThePythonFixture() throws Exception {
        var receipt=new VisionPluginIntake.ValidationReceipt("site-a","f".repeat(32),"a".repeat(64),"b".repeat(64),
            "com.example.counter","1.2.3",List.of("linux-64-cpu","linux-64-cuda"),"c".repeat(64),1796733600000L);
        assertEquals("61a7fc0cdc48af44c68efabe64258639d3ff1bfb64841a9abadca6fbc7211369",hash(receipt.signingBytes()));
    }

    @Test void structuredRejectionCannotLeakBrokerDiagnostics() {
        assertEquals(422,VisionPluginValidatorTransport.brokerFailure("ZIP_STATIC_REJECTED").getStatusCode().value());
        assertEquals(422,VisionPluginValidatorTransport.brokerFailure("BUNDLE_OUTSIDE_CONTRACT").getStatusCode().value());
        assertEquals(400,VisionPluginValidatorTransport.brokerFailure("BUNDLE_DIGEST_MISMATCH").getStatusCode().value());
        var unknown=VisionPluginValidatorTransport.brokerFailure("undisclosed /internal/validator.log");
        assertEquals(503,unknown.getStatusCode().value());
        assertFalse(unknown.getReason().contains("validator.log"));
    }

    @Test void malformedOrMissingBrokerDoesNotPromoteTheTicket() throws Exception {
        var pair=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var fixture=new VisionPluginIntakeTest();
        fixture.home=home;
        var intake=fixture.make(pair.getPublic(),"site-a");
        var ticket=intake.stage(ZIP.length,new ByteArrayInputStream(ZIP));
        var client=new VisionPluginValidatorTransport(intake,new ObjectMapper(),home.resolve("missing.sock"),"site-a",Duration.ofMillis(250));
        assertStatus(HttpStatus.SERVICE_UNAVAILABLE,() -> client.validate(ticket.ticket()));
        assertNull(intake.find("site-a",ticket.ticket()));
        assertEquals("QUARANTINED",intake.read(ticket.ticket()).state());
    }
}
