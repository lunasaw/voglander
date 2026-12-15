package io.github.lunasaw.voglander.web.api.vision.plugin.intake;

import io.github.lunasaw.voglander.web.api.vision.plugin.VisionPluginRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import io.github.lunasaw.voglander.manager.manager.VisionPluginIntakeManager;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Administrative intake only. Neither ZIP contents nor a command are ever executed here. */
@Service
@ConditionalOnProperty(prefix = "voglander.vision-plugins", name={"enabled","intake.enabled"}, havingValue="true")
public class VisionPluginIntake implements VisionPluginRegistry.TrustedIntake {
    private static final long MAX_BYTES=64L*1024*1024;
    private static final long RECEIPT_MAX_MS=600_000;
    private static final Pattern TICKET=Pattern.compile("[a-f0-9]{32}");
    private static final Pattern SHA=Pattern.compile("[a-f0-9]{64}");
    private static final Pattern SITE=Pattern.compile("[a-z0-9_-]{1,96}");
    private static final Pattern MANIFEST_ID=Pattern.compile("[a-z][a-z0-9-]*(?:\\.[a-z][a-z0-9-]*)*");
    private static final Pattern PLUGIN=Pattern.compile("[a-z0-9]+(?:[.-][a-z0-9]+){1,9}");
    private static final Pattern VERSION=Pattern.compile("(?:0|[1-9][0-9]{0,7})(?:\\.(?:0|[1-9][0-9]{0,7})){2}");
    private static final Pattern PROFILE=Pattern.compile("[a-z0-9][a-z0-9.-]{0,47}");
    private static final Set<PosixFilePermission> PRIVATE_DIR=PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> PRIVATE_NEW=PosixFilePermissions.fromString("rw-------");
    private static final Set<PosixFilePermission> PRIVATE_READ=PosixFilePermissions.fromString("r--------");

    private final VisionPluginIntakeManager manager;
    private final Path directory;
    private final String site;
    private final String validatorDigest;
    private final PublicKey validatorKey;
    private final Clock clock;

    @Autowired
    public VisionPluginIntake(VisionPluginIntakeManager manager,
        @Value("${voglander.vision-plugins.intake.private-directory:}") String directory,
        @Value("${voglander.vision-plugins.site-key:single-site}") String site,
        @Value("${voglander.vision-plugins.intake.validator-sha256:}") String validatorDigest,
        @Value("${voglander.vision-plugins.intake.validator-public-key:}") String validatorPublicKey) {
        this(manager,directory.isEmpty() ? null : Path.of(directory),site,validatorDigest,key(validatorPublicKey),Clock.systemUTC());
    }

    VisionPluginIntake(VisionPluginIntakeManager manager,Path root,String site,String validatorDigest,PublicKey validatorKey,Clock clock) {
        if (!matches(SITE,site) || (validatorKey!=null && !matches(SHA,validatorDigest))) throw new IllegalArgumentException("Invalid intake configuration");
        this.manager=manager;
        this.site=site;
        this.directory=root==null ? null : privateDirectory(root,site);
        this.validatorDigest=validatorDigest;
        this.validatorKey=validatorKey;
        this.clock=clock;
    }

    public record Ticket(String ticket,String state,long compressedBytes,String zipSha256,Long acceptedUntilEpochMs) {}

    /**
     * Projected from confirmed offline static validator output. Signature is Ed25519 over these exact ASCII bytes.
     * No credential, arbitrary location, user-supplied artifact locator or unbounded payload.
     */
    public record ValidationReceipt(String site,String ticket,String zipSha256,String manifestSha256,String pluginId,
        String version,List<String> profiles,String validatorSha256,long validUntilEpochMs) {
        public ValidationReceipt {
            profiles=profiles==null ? null : List.copyOf(profiles);
        }

        byte[] signingBytes() {
            return String.join("\n", "voglander.vision.intake.v1", site,ticket,zipSha256,manifestSha256,pluginId,version,
                String.join(",",profiles),validatorSha256,Long.toString(validUntilEpochMs)).concat("\n").getBytes(StandardCharsets.US_ASCII);
        }
    }

    private record Row(Ticket ticket,String manifest,String pluginId,String version,String profiles) {}

    public Ticket stage(long length,InputStream source) {
        if (length<1) throw response(HttpStatus.BAD_REQUEST,"需要合法的 Content-Length");
        if (length>MAX_BYTES) throw response(HttpStatus.PAYLOAD_TOO_LARGE,"ZIP 超过 64 MiB");
        requireDirectory();
        String ticket=UUID.randomUUID().toString().replace("-","");
        reserve(ticket,length);
        Path partial=file(ticket,".upload");
        Path immutable=file(ticket,".zip");
        try {
            MessageDigest digest=digest();
            long remaining=length;
            try (var file=FileChannel.open(partial,Set.of(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE),
                PosixFilePermissions.asFileAttribute(PRIVATE_NEW))) {
                byte[] buffer=new byte[64*1024];
                while (remaining>0) {
                    int count=source.read(buffer,0,(int)Math.min(buffer.length,remaining));
                    if (count<=0) throw invalid("ZIP 字节数与 Content-Length 不匹配");
                    digest.update(buffer,0,count);
                    var bytes=ByteBuffer.wrap(buffer,0,count);
                    while(bytes.hasRemaining()) file.write(bytes);
                    remaining-=count;
                }
                if(source.read()!=-1) throw invalid("ZIP 字节数与 Content-Length 不匹配");
                file.force(true);
            }
            Files.setPosixFilePermissions(partial,PRIVATE_READ);
            Files.move(partial,immutable,StandardCopyOption.ATOMIC_MOVE);
            String sha=HexFormat.of().formatHex(digest.digest());
            if (!manager.quarantine(site, ticket, sha)) throw unavailable();
            return new Ticket(ticket,"QUARANTINED",length,sha,null);
        } catch (RuntimeException | IOException failure) {
            abort(ticket,partial,immutable);
            if (failure instanceof ResponseStatusException status) throw status;
            throw unavailable();
        }
    }

    public Ticket read(String ticket) {
        requireTicket(ticket);
        return require(ticket).ticket();
    }

    /** Internal transport integration only. The caller supplies a validated opaque ticket and matching digest, never a path. */
    InputStream open(String ticket,String sha) {
        requireTicket(ticket);
        if(!matches(SHA,sha)) throw invalid("摘要格式无效");
        var row=require(ticket).ticket();
        if (!"QUARANTINED".equals(row.state()) || !sha.equals(row.zipSha256())) throw invalid("票据与待验证制品不匹配");
        requireDirectory();
        return openBundle(row);
    }

    /** Internal result ingress only; deliberately has no public REST route. */
    Ticket accept(ValidationReceipt proof,byte[] signature) {
        if (validatorKey==null) throw unavailable();
        verifyShape(proof);
        if (signature==null || signature.length!=64 || !verify(proof,signature)) {
            throw response(HttpStatus.FORBIDDEN,"校验证明签名无效");
        }
        var row=require(proof.ticket());
        var ticket=row.ticket();
        if (!proof.zipSha256().equals(ticket.zipSha256())) throw invalid("校验证明摘要与票据不匹配");
        if ("ACCEPTED".equals(ticket.state())) {
            if (same(row,proof)) {
                verifyBundle(ticket);
                return ticket;
            }
            throw conflict();
        }
        if (!"QUARANTINED".equals(ticket.state())) throw conflict();
        verifyBundle(ticket);
        try {
            var acceptance = new VisionPluginIntakeManager.Acceptance(proof.ticket(), proof.zipSha256(),
                proof.manifestSha256(), proof.pluginId(), proof.version(), String.join(",", proof.profiles()),
                proof.validUntilEpochMs());
            if (!manager.accept(site, acceptance) && !same(require(proof.ticket()), proof)) throw conflict();
            return require(proof.ticket()).ticket();
        } catch(DataAccessException failure) { throw unavailable(); }
    }

    @Override public VisionPluginRegistry.ImportReceipt find(String requestedSite,String uploadRef) {
        if (!site.equals(requestedSite) || !matches(TICKET,uploadRef)) return null;
        var row=byTicket(uploadRef);
        if (row==null || !"ACCEPTED".equals(row.ticket().state()) || row.ticket().acceptedUntilEpochMs()<=clock.millis()) return null;
        verifyBundle(row.ticket());
        return new VisionPluginRegistry.ImportReceipt(site,row.pluginId(),row.version(),row.ticket().zipSha256(),
            row.manifest(),List.of(row.profiles().split(",")));
    }

    private void reserve(String ticket,long length) {
        try {
            if (manager.reserve(site, ticket, length, clock)) return;
        } catch (DataAccessException failure) {
            throw unavailable();
        }
        throw response(HttpStatus.TOO_MANY_REQUESTS,"站点隔离制品配额已满，需运维清理");
    }

    private void abort(String ticket,Path partial,Path immutable) {
        // If cleanup is not verified, keep the quota slot occupied rather than accumulating orphan objects.
        try {
            Files.deleteIfExists(partial);
            Files.deleteIfExists(immutable);
            manager.abortReceiving(site, ticket);
        } catch(IOException | DataAccessException failure) { /* fail closed: quota remains reserved */ }
    }

    private Row require(String ticket) {
        var row=byTicket(ticket);
        if(row==null) throw response(HttpStatus.NOT_FOUND,"未找到制品票据");
        return row;
    }

    private Row byTicket(String ticket) {
        try {
            return manager.byTicket(site, ticket)
                .map(value -> new Row(new Ticket(value.ticket(), value.state(), value.compressedBytes(),
                    value.zipSha256(), value.acceptedUntilEpochMs()), value.manifest(), value.pluginId(),
                    value.version(), value.profiles()))
                .orElse(null);
        } catch (DataAccessException failure) {
            throw unavailable();
        }
    }

    private static boolean same(Row row,ValidationReceipt proof) {
        return "ACCEPTED".equals(row.ticket().state()) && proof.zipSha256().equals(row.ticket().zipSha256())
            && Objects.equals(proof.validUntilEpochMs(),row.ticket().acceptedUntilEpochMs()) && proof.pluginId().equals(row.pluginId())
            && proof.version().equals(row.version()) && proof.manifestSha256().equals(row.manifest())
            && String.join(",",proof.profiles()).equals(row.profiles());
    }

    private void verifyShape(ValidationReceipt proof) {
        long now=clock.millis();
        if(proof==null || !site.equals(proof.site()) || !matches(TICKET,proof.ticket()) || !matches(SHA,proof.zipSha256())
            || !matches(SHA,proof.manifestSha256()) || !validatorDigest.equals(proof.validatorSha256())
            || proof.pluginId()==null || proof.pluginId().length()>96 || !matches(PLUGIN,proof.pluginId()) || !matches(MANIFEST_ID,proof.pluginId())
            || !matches(VERSION,proof.version()) || proof.validUntilEpochMs()<=now || proof.validUntilEpochMs()>now+RECEIPT_MAX_MS
            || proof.profiles()==null || proof.profiles().isEmpty() || proof.profiles().size()>8) {
            throw invalid("校验证明不满足首期兼容契约或已过期");
        }
        var sorted=new TreeSet<String>();
        for(var profile:proof.profiles()) if(!matches(PROFILE,profile) || !matches(MANIFEST_ID,profile) || !sorted.add(profile)) throw invalid("运行组合 ID 无效或重复");
        if(!List.copyOf(sorted).equals(proof.profiles())) throw invalid("运行组合必须按 ASCII 排序");
    }

    private boolean verify(ValidationReceipt proof,byte[] signature) {
        try {
            Signature verifier=Signature.getInstance("Ed25519");
            verifier.initVerify(validatorKey);
            verifier.update(proof.signingBytes());
            return verifier.verify(signature);
        } catch(GeneralSecurityException failure) { return false; }
    }

    private void verifyBundle(Ticket ticket) {
        requireDirectory();
        try (var stream=openBundle(ticket)) {
            MessageDigest digest=digest();
            byte[] bytes=new byte[64*1024];
            long seen=0;
            for(int n;(n=stream.read(bytes))!=-1;) {
                seen+=n;
                if(seen>ticket.compressedBytes()) throw unavailable();
                digest.update(bytes,0,n);
            }
            if(seen!=ticket.compressedBytes() || !ticket.zipSha256().equals(HexFormat.of().formatHex(digest.digest()))) throw unavailable();
        } catch(IOException failure) {
            throw unavailable();
        }
    }

    private InputStream openBundle(Ticket ticket) {
        Path bundle=file(ticket.ticket(),".zip");
        try {
            if (!Files.isRegularFile(bundle,LinkOption.NOFOLLOW_LINKS) || Files.size(bundle)!=ticket.compressedBytes()) throw unavailable();
            return Files.newInputStream(bundle,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS);
        } catch(IOException failure) { throw unavailable(); }
    }

    private void requireDirectory() {
        if(directory==null) throw unavailable();
    }

    private Path file(String ticket,String suffix) {
        return directory.resolve(ticket+suffix);
    }

    private static Path privateDirectory(Path root,String site) {
        try {
            if(!root.isAbsolute()) throw new IllegalArgumentException("Intake directory must be absolute");
            var attr=PosixFilePermissions.asFileAttribute(PRIVATE_DIR);
            Files.createDirectories(root,attr);
            checkPrivate(root);
            var selected=root.toRealPath(LinkOption.NOFOLLOW_LINKS).resolve(site);
            Files.createDirectories(selected,attr);
            checkPrivate(selected);
            return selected;
        } catch(IOException | UnsupportedOperationException failure) {
            throw new IllegalArgumentException("Private POSIX storage unavailable");
        }
    }

    private static void checkPrivate(Path path) throws IOException {
        if(!Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS)
            || !Files.getPosixFilePermissions(path,LinkOption.NOFOLLOW_LINKS).equals(PRIVATE_DIR)) {
            throw new IllegalArgumentException("Intake storage directory must be private (0700)");
        }
    }

    private static PublicKey key(String value) {
        if(value.isEmpty()) return null;
        try {
            return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(value)));
        } catch(IllegalArgumentException | GeneralSecurityException failure) {
            throw new IllegalArgumentException("Invalid intake validator public key");
        }
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch(NoSuchAlgorithmException error) { throw new AssertionError(error); }
    }

    private static boolean matches(Pattern pattern,String value) { return value!=null && pattern.matcher(value).matches(); }
    private static void requireTicket(String ticket) { if(!matches(TICKET,ticket)) throw invalid("票据格式无效"); }
    private static ResponseStatusException invalid(String message) { return response(HttpStatus.BAD_REQUEST,message); }
    private static ResponseStatusException conflict() { return response(HttpStatus.CONFLICT,"制品票据状态冲突"); }
    private static ResponseStatusException unavailable() { return response(HttpStatus.SERVICE_UNAVAILABLE,"可信制品接收暂不可用"); }
    private static ResponseStatusException response(HttpStatus status,String message) { return new ResponseStatusException(status,message); }
}
