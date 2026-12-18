package io.github.lunasaw.voglander.web.api.onvif;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lunasaw.voglander.manager.manager.OnvifCredentialManager;
import io.github.lunasaw.voglander.repository.onvif.OnvifCredentialStore;
import java.net.URI;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.web.server.ResponseStatusException;

class OnvifCredentialBookTest {
    @TempDir Path work;

    @Test
    void encryptedRulesAndVerifiedIdentitySurviveRestartWithoutRevealingSecrets() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + work.resolve("camera-rules.db"));
        var migration = new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.13-onvif-credential-rules.sql"));
        migration.execute(source);
        migration.execute(source);
        var jdbc = new JdbcTemplate(source);
        var network = new OnvifNetwork("192.168.1.0/24");
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        String key = Base64.getEncoder().encodeToString(bytes);
        var manager = new OnvifCredentialManager(new OnvifCredentialStore(jdbc), new DataSourceTransactionManager(source));
        var book = new OnvifCredentialBook(manager, network, key);
        String account = UUID.randomUUID().toString(), password = UUID.randomUUID().toString();
        var rule = book.save(null, new OnvifCredentialBook.RuleInput("Synthetic lab", "node-a", "192.168.1.0/24", "fixture",
            account, password));
        assertFalse(jdbc.queryForMap("SELECT * FROM tb_onvif_credential_rule WHERE id = ?", rule.id()).toString().contains(password));
        assertFalse(jdbc.queryForMap("SELECT * FROM tb_onvif_credential_rule WHERE id = ?", rule.id()).toString().contains(account));
        var device = new OnvifRegistry.Camera(UUID.randomUUID().toString(), "Synthetic camera", "node-a",
            "http://192.168.1.9/onvif/device_service");
        var endpoint = URI.create(device.address());
        assertTrue(book.match(book.trust(device), endpoint).isEmpty());
        book.trust(device, new OnvifSoap.Information("Fixture", "model", "", "serial-1", List.of()));
        var restarted = new OnvifCredentialBook(manager, network, key);
        assertEquals(rule, restarted.match(restarted.trust(device), endpoint).orElseThrow());
        assertEquals(new OnvifSoap.Credentials(account, password), restarted.credentials(rule.id(), "node-a", endpoint, "FIXTURE"));
        assertThrows(ResponseStatusException.class, () -> restarted.credentials(rule.id(), "node-b", endpoint, "fixture"));
        assertThrows(ResponseStatusException.class, () -> restarted.credentials(rule.id(), "node-a", endpoint, "other"));
        var moved = new OnvifRegistry.Camera(device.id(), device.name(), device.node(), "http://192.168.1.10/onvif/device_service");
        assertNull(restarted.trust(moved));
        var newKeyMissing = new OnvifCredentialBook(manager, network, "");
        assertTrue(newKeyMissing.match(newKeyMissing.trust(device), endpoint).isEmpty());
        restarted.delete(rule.id());
        assertTrue(restarted.match(restarted.trust(device), endpoint).isEmpty());
    }
}
