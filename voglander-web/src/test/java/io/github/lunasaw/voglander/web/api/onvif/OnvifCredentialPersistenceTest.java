package io.github.lunasaw.voglander.web.api.onvif;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.manager.event.EventPlatformProperties;
import io.github.lunasaw.voglander.manager.event.EventRegistrationIdentityManager;
import io.github.lunasaw.voglander.manager.manager.OnvifCredentialManager;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore;
import io.github.lunasaw.voglander.repository.onvif.OnvifCredentialStore;
import java.net.URI;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

class OnvifCredentialPersistenceTest {
    @TempDir Path work;
    private final OnvifRegistry.Camera camera = new OnvifRegistry.Camera("sample", "sample", "node",
        "http://192.168.1.2/onvif/device_service");
    private final OnvifNetwork network = new OnvifNetwork("192.168.1.0/24");
    private JdbcTemplate jdbc;
    private OnvifCredentialBook book;
    private TransactionTemplate outer;

    @BeforeEach
    void prepare() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + work.resolve("trust.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.13-onvif-credential-rules.sql"))
            .execute(source);
        jdbc = new JdbcTemplate(source);
        var tx = new DataSourceTransactionManager(source);
        outer = new TransactionTemplate(tx);
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        var manager = new OnvifCredentialManager(new OnvifCredentialStore(jdbc), tx);
        book = new OnvifCredentialBook(manager, network, Base64.getEncoder().encodeToString(bytes));
    }

    private void replace(String serial) {
        book.trust(camera, new OnvifSoap.Information("Fixture", "", "", serial, List.of()));
    }

    private void rejectReplacement() {
        jdbc.execute("""
            CREATE TRIGGER reject_trust BEFORE INSERT ON tb_onvif_credential_trust
            BEGIN SELECT RAISE(ABORT, 'synthetic failure'); END
            """);
    }

    @Test
    void secondWriteFailurePreservesOriginalTrust() {
        replace("old");
        var original = book.trust(camera);
        rejectReplacement();
        assertThrows(DataAccessException.class, () -> replace("new"));
        assertEquals(original, book.trust(camera));
    }

    @Test
    void replacementJoinsOuterTransactionAndRollsBackWithCaller() {
        replace("old");
        outer.executeWithoutResult(status -> {
            replace("new");
            assertEquals("new", book.trust(camera).serial());
            status.setRollbackOnly();
        });
        assertEquals("old", book.trust(camera).serial());
        rejectReplacement();
        assertThrows(DataAccessException.class, () -> outer.executeWithoutResult(status -> replace("new")));
        assertEquals("old", book.trust(camera).serial());
    }

    @Test
    void olderDatabaseWithoutTrustTableDoesNotSilentlyAuthorizeOrCreateTables() {
        jdbc.execute("DROP TABLE tb_onvif_credential_trust");
        assertThrows(DataAccessException.class, () -> book.trust(camera));
        assertThrows(DataAccessException.class, () -> replace("new"));
        assertTrue(book.rules().isEmpty());
        assertEquals(0, jdbc.queryForObject(
            "SELECT COUNT(*) FROM sqlite_master WHERE name='tb_onvif_credential_trust'", Integer.class));
    }

    @Test
    void ruleManagementWithoutASiteDoesNotRequireOptionalTrustOrRegistrationTables() {
        var registry = new EventRegistrationIdentityManager(new EventRegistrationIdentityStore(jdbc), new EventPlatformProperties());
        ReflectionTestUtils.setField(ReflectionTestUtils.getField(book, "manager"), "eventRegistrations", registry);
        var input = new OnvifCredentialBook.RuleInput("rule", "node", "", "fixture",
            UUID.randomUUID().toString(), UUID.randomUUID().toString());
        replace("one");
        var rule = book.save(null, input);
        replace("two");
        assertEquals("two", book.trust(camera).serial());
        jdbc.execute("DROP TABLE tb_onvif_credential_trust");
        book.save(rule.id(), new OnvifCredentialBook.RuleInput("edited", "node", "", "fixture",
            null, UUID.randomUUID().toString()));
        book.delete(rule.id());
        assertTrue(book.rules().isEmpty());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM sqlite_master WHERE type='table'", Integer.class));
    }

    @Test
    void administratorEditsPreserveCiphertextAndRejectInvalidOrMissingTargets() throws Exception {
        var controller = new OnvifCredentialDiscovery(book, mock(OnvifMedia.class), network, null, null, null);
        var input = new OnvifCredentialBook.RuleInput("initial", "node", "", "Fixture",
            UUID.randomUUID().toString(), UUID.randomUUID().toString());
        var blank = new OnvifCredentialBook.RuleInput("edited", "node", "", "Fixture", "  ", "");
        denied(403, () -> controller.create("2", input));
        denied(403, () -> controller.rules("2"));
        denied(400, () -> controller.create("1", blank));
        denied(400, () -> controller.create("1",
            new OnvifCredentialBook.RuleInput("outside", "node", "192.168.2.0/24", "", null, null)));
        assertTrue(book.rules().isEmpty());
        var rule = controller.create("1", input).getData();
        var original = sealed(rule.id());
        denied(403, () -> controller.edit("2", rule.id(), blank));
        denied(403, () -> controller.remove("2", rule.id()));
        denied(404, () -> controller.edit("1", "missing", input));
        assertEquals(List.of(rule), book.rules());
        var result = controller.edit("1", rule.id(), blank).getData();
        assertEquals("edited", result.label());
        assertTrue(original.equals(sealed(rule.id())));
        assertEquals(List.of(result), controller.rules("1").getData().items());
        var json = new ObjectMapper();
        for (var value : List.of(json.writeValueAsString(input), input.toString(),
                json.writeValueAsString(controller.rules("1")))) {
            assertFalse(value.contains(input.username()) || value.contains(input.password()));
        }
        assertTrue(new OnvifSoap.Credentials(input.username(), input.password()).equals(
            book.credentials(rule.id(), "node", URI.create(camera.address()), "Fixture")));
        controller.remove("1", rule.id());
        denied(404, () -> controller.remove("1", rule.id()));
        assertTrue(book.rules().isEmpty());
    }

    private List<String> sealed(String id) {
        return jdbc.queryForObject("SELECT sealed_account, sealed_password FROM tb_onvif_credential_rule WHERE id=?",
            (rs, n) -> List.of(rs.getString(1), rs.getString(2)), id);
    }

    private static void denied(int status, Runnable action) {
        assertEquals(status, assertThrows(ResponseStatusException.class, action::run).getStatusCode().value());
    }
}
