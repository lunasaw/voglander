package io.github.lunasaw.voglander.web.maintenance;

import static io.github.lunasaw.voglander.manager.event.EventMaintenance.require;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.voglander.manager.event.EventMaintenance.Mode;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.Rejected;
import io.github.lunasaw.voglander.manager.event.EventMaintenanceManager;
import io.github.lunasaw.voglander.manager.event.EventPlatformProperties;
import io.github.lunasaw.voglander.service.event.EventMaintenanceService;
import io.github.lunasaw.voglander.service.event.EventMaintenanceService.Batch;
import io.github.lunasaw.voglander.service.event.EventMaintenanceService.Previous;
import io.github.lunasaw.voglander.service.event.EventMaintenanceService.Receipt;

/**
 * Local one-shot operational entry point. Deliberately not a Spring component, ApplicationRunner, or HTTP endpoint.
 * Invoked via PropertiesLauncher without ApplicationWeb, component scanning, migrations or daemon services.
 */
public final class EventMaintenanceCommand {
    private static final String MASTER = "spring.datasource.dynamic.datasource.master.";
    private static final String DIRECT = "spring.datasource.";
    private static final Set<String> OPTIONS = Set.of("--config", "--request", "--receipt", "--apply", "--site", "--verify");

    private EventMaintenanceCommand() {}

    public static void main(String[] args) {
        System.exit(run(args));
    }

    static int run(String... args) {
        try {
            var options = options(args);
            String operator = ProcessHandle.current().info().user().orElseThrow();
            Mode mode = options.containsKey("--apply") ? Mode.APPLY : options.containsKey("--verify") ? Mode.VERIFY : Mode.PREVIEW;
            byte[] bytes = read(options.get("--request"), operator);
            var input = EventMaintenanceInput.parse(bytes);
            var config = EventMaintenanceInput.properties(read(options.get("--config"), operator));
            var properties = new EventPlatformProperties(config.getProperty("voglander.site-id"));
            require(properties.validatedSiteId().filter(input.site()::equals).isPresent(), "SITE_MISMATCH");
            require(mode != Mode.APPLY || input.site().equals(options.get("--site")), "APPLY_SITE_MISMATCH");
            String prefix = dataSourcePrefix(config);
            String configuredUrl = config.getProperty(prefix + "url");
            String url = checkedUrl(configuredUrl, mode == Mode.APPLY);
            var batch = new Batch(input.batch(), input.site(), digest(configuredUrl.getBytes(StandardCharsets.UTF_8)),
                digest(bytes), operator, input.changes());
            List<Previous> previous = mode == Mode.PREVIEW ? List.of()
                : new String(read(options.get(mode == Mode.APPLY ? "--apply" : "--verify"), operator),
                    StandardCharsets.UTF_8).lines().map(line -> JSON.parseObject(line, Previous.class)).toList();
            Clock clock = Clock.systemUTC();
            var manager = new EventMaintenanceManager(url, config.getProperty(prefix + "username"),
                config.getProperty(prefix + "password"), properties, clock, mode == Mode.APPLY);
            Path output = checkedPath(options.get("--receipt"), operator);
            try (FileChannel file = FileChannel.open(output, Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
                int failures = new EventMaintenanceService(manager, clock).run(batch, mode, previous, r -> append(file, r));
                System.out.printf("Event maintenance %s items=%d failed=%d%n", mode, input.changes().size(), failures);
                return failures == 0 ? 0 : 1;
            }
        } catch (Rejected failure) {
            System.err.println("Event maintenance rejected: " + failure.getMessage());
        } catch (UncheckedIOException failure) {
            System.err.println("Receipt write failed. Stop and inspect committed state before retrying.");
        } catch (IOException | RuntimeException failure) {
            // Never include the exception text: it may contain a path, SQL, input fields or driver credentials.
            System.err.println("Event maintenance stopped: " + failure.getClass().getSimpleName());
        }
        return 2;
    }

    private static Map<String, String> options(String[] args) {
        require(args.length % 2 == 0, "INVALID_ARGUMENTS");
        Map<String, String> result = new HashMap<>();
        for (int i = 0; i < args.length; i += 2) {
            require(OPTIONS.contains(args[i]) && result.putIfAbsent(args[i], args[i + 1]) == null, "INVALID_ARGUMENTS");
        }
        require(result.keySet().containsAll(Set.of("--config", "--request", "--receipt"))
            && result.containsKey("--apply") == result.containsKey("--site")
            && !(result.containsKey("--apply") && result.containsKey("--verify")), "INVALID_ARGUMENTS");
        return result;
    }

    private static String dataSourcePrefix(Properties config) {
        boolean dynamic = config.containsKey(MASTER + "url");
        require(dynamic != config.containsKey(DIRECT + "url"), "ONE_DATASOURCE_REQUIRED");
        require(!dynamic || "master".equals(config.getProperty("spring.datasource.dynamic.primary", "master")),
            "UNEXPECTED_DATASOURCE");
        return dynamic ? MASTER : DIRECT;
    }

    private static String checkedUrl(String url, boolean write) throws IOException {
        if (url.startsWith("jdbc:sqlite:")) {
            Path file = Path.of(url.substring("jdbc:sqlite:".length()));
            require(file.isAbsolute() && Files.isRegularFile(file, NOFOLLOW_LINKS) && !url.contains("?")
                && !url.contains("#"), "SQLITE_EXISTING_FILE_REQUIRED");
            // mode=rw forbids silent creation. SQLite read-only opens never acquire a writer transaction.
            return "jdbc:sqlite:" + file.toRealPath().toUri().toASCIIString() + "?foreign_keys=on&busy_timeout=5000"
                + (write ? "&mode=rw&transaction_mode=IMMEDIATE" : "&mode=ro");
        }
        require(url.startsWith("jdbc:mysql://") || url.startsWith("jdbc:postgresql://"), "UNSUPPORTED_DATABASE");
        URI uri = URI.create(url.substring("jdbc:".length()));
        String query = uri.getRawQuery();
        require(uri.getUserInfo() == null && uri.getHost() != null && uri.getRawPath().matches("/[A-Za-z0-9_-]+")
            && uri.getFragment() == null && (query == null || ("mysql".equals(uri.getScheme())
                ? "sslMode=VERIFY_IDENTITY" : "sslmode=verify-full").equals(query)), "INVALID_DATABASE_URL");
        return url;
    }

    private static Path checkedPath(String value, String operator) throws IOException {
        Path path = Path.of(value).toAbsolutePath().normalize();
        PosixFileAttributes parent = Files.readAttributes(path.getParent(), PosixFileAttributes.class, NOFOLLOW_LINKS);
        require(parent.isDirectory() && operator.equals(parent.owner().getName())
            && parent.permissions().equals(PosixFilePermissions.fromString("rwx------")), "PRIVATE_DIRECTORY_REQUIRED");
        return path;
    }

    private static byte[] read(String value, String operator) throws IOException {
        Path path = checkedPath(value, operator);
        var attributes = Files.readAttributes(path, PosixFileAttributes.class, NOFOLLOW_LINKS);
        require(attributes.isRegularFile() && operator.equals(attributes.owner().getName())
            && PosixFilePermissions.fromString("rw-------").containsAll(attributes.permissions()), "PRIVATE_FILE_REQUIRED");
        try (var stream = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            return stream.readAllBytes();
        }
    }

    private static void append(FileChannel file, Receipt receipt) {
        try {
            ByteBuffer record = StandardCharsets.UTF_8.encode(JSON.toJSONString(receipt) + "\n");
            while (record.hasRemaining()) {
                file.write(record);
            }
            file.force(true);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
