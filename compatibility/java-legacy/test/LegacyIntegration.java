import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.compat.LegacyScope;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceConfigManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.web.api.device.DeviceController;
import io.github.lunasaw.voglander.web.api.medianode.MediaNodeController;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestContextManager;
import org.springframework.test.context.TestPropertySource;

/** Run only on a fresh, isolated test database with the project test classpath. */
@TestPropertySource(properties = {
    "local.sip.server.enabled=false", "local.sip.client.enabled=false",
    "sip.server.enabled=false", "sip.client.enabled=false", "server.address=127.0.0.1"
})
public class LegacyIntegration extends BaseTest {
    @Autowired private DeviceManager devices;
    @Autowired private MediaNodeManager nodes;
    @Autowired private DeviceChannelManager channels;
    @Autowired private DeviceConfigManager config;
    @Autowired private UserManager users;
    @Autowired private DeviceController web;
    @Autowired private MediaNodeController media;
    @Autowired private JdbcTemplate jdbc;

    public static void main(String[] args) {
        try {
            Path db = Path.of(args[2]);
            if (!db.isAbsolute() || java.nio.file.Files.exists(db)
                    || !("jdbc:sqlite:" + db).equals(System.getProperty("spring.datasource.dynamic.datasource.master.url"))
                    || !"127.0.0.1".equals(System.getProperty("spring.data.redis.host"))
                    || Integer.getInteger("spring.data.redis.port", 0) <= 0) {
                throw new IllegalArgumentException("new test SQLite path and isolated loopback Redis required");
            }
            TestContextManager manager = new TestContextManager(LegacyIntegration.class);
            LegacyIntegration test = new LegacyIntegration();
            manager.beforeTestClass();
            manager.prepareTestInstance(test);
            var method = LegacyIntegration.class.getMethod("verify", String[].class);
            manager.beforeTestMethod(test, method);
            try {
                test.verify(args);
            } finally {
                manager.afterTestMethod(test, method, null);
                manager.afterTestClass();
            }
            System.out.println("LEGACY_OK");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    public void verify(String[] args) throws Exception {
        String expected = "jdbc:sqlite:" + Path.of(args[2]).toRealPath();
        try (var connection = jdbc.getDataSource().getConnection()) {
            String actual = connection.getMetaData().getURL();
            if (!actual.startsWith("jdbc:sqlite:") ||
                !expected.equals("jdbc:sqlite:" + Path.of(actual.substring("jdbc:sqlite:".length())).toRealPath())) {
                throw new AssertionError("requires the dedicated SQLite fixture");
            }
        }
        jdbc.update("INSERT INTO tb_device(device_id, name, ip, port, server_ip) VALUES (?, ?, ?, ?, ?)",
            "abi-device", "abi-camera", "192.0.2.1", 5060, "192.0.2.2");
        jdbc.update("INSERT INTO tb_device_channel(device_id, channel_id) VALUES (?, ?)", "abi-device", "abi-channel");
        for (String id : new String[] {"abi-node", "abi-other"}) {
            jdbc.update("INSERT INTO tb_media_node(server_id, host, secret, hook_enabled, enabled) VALUES (?, ?, ?, ?, ?)",
                id, "192.0.2.3", "fixture", 1, 0);
        }
        var beans = new LegacyScope.Bindings(devices, nodes, channels, config, users, web, media);
        try (var scope = new LegacyScope(Path.of(args[0]), beans);
             var client = new URLClassLoader(new URL[] {Path.of(args[1]).toUri().toURL()}, scope)) {
            Class<?> previous = client.loadClass("PreviousClient");
            if (previous.getClassLoader() != client || client.loadClass(DeviceManager.class.getName()) == DeviceManager.class) {
                throw new AssertionError("legacy client must be isolated");
            }
            if (args.length == 4) {
                client.loadClass("LegacyClient").getMethod("main", String[].class).invoke(null, (Object) new String[] {"before"});
            }
            previous.getMethod("run", JdbcTemplate.class).invoke(null, jdbc);
        }
        if (!jdbc.queryForList("SELECT server_id FROM tb_media_node WHERE server_id IN ('abi-node','abi-other')",
                String.class).equals(java.util.List.of("abi-other"))) {
            throw new AssertionError("unexpected database state after cleanup");
        }
    }
}
