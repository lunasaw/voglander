package io.github.lunasaw.voglander.web.api.cascade;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.sqlite.SQLiteDataSource;

import io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The registration endpoint is a federation boundary: a peer decides whether to send an INVITE
 * from the HTTP status alone, so every rejection and every unverifiable production dependency
 * must surface as a non-2xx status instead of a success body.
 */
class ManagedCascadeAttemptHttpBoundaryTest {
    private static final String PATH = "/internal/cascade/v1/attempts/";
    private static final String CERT = "jakarta.servlet.request.X509Certificate";
    private static final String MIGRATION = "db/migration/sqlite/1.0.28-cascade-attempt-fence.sql";
    @TempDir Path root;

    @Test
    void untrustedPeerIsRejectedWithForbidden() throws Exception {
        MockMvc mvc = mvc(db("untrusted"));
        UUID attempt = UUID.randomUUID();

        mvc.perform(secure(get(PATH + attempt), certificate("wrong"))).andExpect(status().isForbidden());
        mvc.perform(get(PATH + attempt)).andExpect(status().isForbidden());
    }

    @Test
    void absentMigrationAnswersUnavailableAndLeavesNoRows() throws Exception {
        DataSource dataSource = db("unmigrated");
        MockMvc mvc = mvc(dataSource);
        UUID attempt = UUID.randomUUID(), owner = UUID.randomUUID();

        mvc.perform(secure(offer(attempt, owner), certificate())).andExpect(status().is5xxServerError());
        mvc.perform(secure(get(PATH + attempt), certificate())).andExpect(status().is5xxServerError());

        assertThat(tables(dataSource)).isEmpty();
    }

    @Test
    void invalidAndReplayedOffersNeverAnswerSuccess() throws Exception {
        DataSource dataSource = db("boundary");
        migrate(dataSource);
        MockMvc mvc = mvc(dataSource);
        UUID attempt = UUID.randomUUID(), owner = UUID.randomUUID();

        mvc.perform(secure(offer(attempt, owner), certificate())).andExpect(status().isOk())
            .andExpect(content().json("{\"registration\":\"REGISTERED\"}", true));
        mvc.perform(secure(offer(attempt, UUID.randomUUID()), certificate())).andExpect(status().isConflict());
        mvc.perform(secure(post(PATH + attempt).contentType("application/json")
            .content("{\"site\":\"site-upper\",\"role\":\"UPPER\"}"), certificate())).andExpect(status().isBadRequest());
        mvc.perform(secure(post(PATH + attempt).contentType("application/json")
            .content("{\"site\":\"site-elsewhere\",\"role\":\"UPPER\",\"peerOwnerEpoch\":\"" + owner + "\"}"),
            certificate())).andExpect(status().isBadRequest());

        assertThat(count(dataSource, "tb_cascade_peer_offer")).isEqualTo(1);
        assertThat(count(dataSource, "tb_cascade_attempt_fence")).isZero();
    }

    @Test
    void storedOfferNeverReadsAsALocalBinding() throws Exception {
        DataSource dataSource = db("offer-only");
        migrate(dataSource);
        UUID attempt = UUID.randomUUID(), owner = UUID.randomUUID();

        mvc(dataSource).perform(secure(offer(attempt, owner), certificate())).andExpect(status().isOk());

        CascadeAttemptStore store = new CascadeAttemptStore(dataSource);
        assertThat(store.find(attempt, CascadeAttemptStore.Leg.UPPER)).isEmpty();
        assertThat(store.find(attempt, CascadeAttemptStore.Leg.LOWER)).isEmpty();
    }

    private MockMvc mvc(DataSource dataSource) throws Exception {
        String pin = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes("cert-upper")));
        return MockMvcBuilders
            .standaloneSetup(new ManagedCascadeAttemptController(dataSource, "site-lower", "site-upper", "LOWER", pin))
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();
    }

    private void migrate(DataSource dataSource) {
        new ResourceDatabasePopulator(new ClassPathResource(MIGRATION)).execute(dataSource);
    }

    private java.util.List<String> tables(DataSource dataSource) {
        return new JdbcTemplate(dataSource).queryForList(
            "SELECT name FROM sqlite_master WHERE type='table' ORDER BY name", String.class);
    }

    private int count(DataSource dataSource, String table) {
        return new JdbcTemplate(dataSource).queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private SQLiteDataSource db(String name) {
        var dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + root.resolve(name + ".db"));
        return dataSource;
    }

    private static MockHttpServletRequestBuilder offer(UUID attempt, UUID owner) {
        return post(PATH + attempt).contentType("application/json").content(
            "{\"site\":\"site-upper\",\"role\":\"UPPER\",\"peerOwnerEpoch\":\"%s\"}".formatted(owner));
    }

    private static MockHttpServletRequestBuilder secure(MockHttpServletRequestBuilder request, X509Certificate cert) {
        return request.secure(true).requestAttr(CERT, new X509Certificate[] {cert});
    }

    private static X509Certificate certificate() throws Exception {
        return certificate("cert-upper");
    }

    private static X509Certificate certificate(String name) throws Exception {
        var cert = mock(X509Certificate.class);
        when(cert.getEncoded()).thenReturn(bytes(name));
        return cert;
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
