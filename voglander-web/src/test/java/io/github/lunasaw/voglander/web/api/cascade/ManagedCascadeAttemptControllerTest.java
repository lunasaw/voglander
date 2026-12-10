package io.github.lunasaw.voglander.web.api.cascade;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.cert.CertificateExpiredException;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.sqlite.SQLiteDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ManagedCascadeAttemptControllerTest {
    private static final String PATH = "/internal/cascade/v1/attempts/";
    private static final String CERT = "jakarta.servlet.request.X509Certificate";
    @TempDir Path root;

    @Test
    void defaultOffAndExplicitInvalidPairFailsToStart() {
        new ApplicationContextRunner().withUserConfiguration(ManagedCascadeAttemptController.class)
            .withBean(DataSource.class, () -> db("inactive"))
            .run(context -> assertThat(context).doesNotHaveBean(ManagedCascadeAttemptController.class));
        new ApplicationContextRunner().withUserConfiguration(ManagedCascadeAttemptController.class)
            .withBean(DataSource.class, () -> db("invalid"))
            .withPropertyValues("voglander.cascade.managed-peer.enabled=true")
            .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void isolatedOppositeRolesPersistOnlyOffersAndRejectOwnerReplay() throws Exception {
        MockMvc lower = mvc("lower", "site-lower", "site-upper", "LOWER", "cert-upper");
        MockMvc upper = mvc("upper", "site-upper", "site-lower", "UPPER", "cert-lower");
        var upperCert = certificate("cert-upper");
        var lowerCert = certificate("cert-lower");
        UUID attempt = UUID.randomUUID(), owner = UUID.randomUUID();

        lower.perform(secure(get(PATH + attempt), upperCert)).andExpect(status().isOk())
            .andExpect(content().json("{\"registration\":\"UNKNOWN\"}", true));
        lower.perform(secure(offer(attempt, owner, "site-upper", "UPPER"), upperCert)).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(content().json("{\"registration\":\"REGISTERED\"}", true));
        lower.perform(secure(offer(attempt, owner, "site-upper", "UPPER"), upperCert)).andExpect(status().isOk());
        lower.perform(secure(offer(attempt, UUID.randomUUID(), "site-upper", "UPPER"), upperCert))
            .andExpect(status().isConflict());
        lower.perform(secure(offer(attempt, owner, "wrong-site", "UPPER"), upperCert)).andExpect(status().isBadRequest());
        lower.perform(secure(offer(attempt, owner, "site-upper", "LOWER"), upperCert)).andExpect(status().isBadRequest());

        upper.perform(secure(get(PATH + attempt), lowerCert))
            .andExpect(content().json("{\"registration\":\"UNKNOWN\"}", true));
        upper.perform(secure(offer(attempt, UUID.randomUUID(), "site-lower", "LOWER"), lowerCert))
            .andExpect(content().json("{\"registration\":\"REGISTERED\"}", true));
        MockMvc restarted = mvc("lower", "site-lower", "site-upper", "LOWER", "cert-upper");
        restarted.perform(secure(get(PATH + attempt), upperCert))
            .andExpect(content().json("{\"registration\":\"REGISTERED\"}", true));
        for (String site : new String[] {"lower", "upper"}) {
            var jdbc = new JdbcTemplate(db(site));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tb_cascade_peer_offer", Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tb_cascade_attempt_fence", Integer.class)).isZero();
        }
    }

    @Test
    void wrongMissingExpiredOrInsecureCertificatesFailClosed() throws Exception {
        var lower = mvc("lower", "site-lower", "site-upper", "LOWER", "cert-upper");
        var attempt = UUID.randomUUID();
        lower.perform(secure(get(PATH + attempt), certificate("wrong"))).andExpect(status().isForbidden());
        lower.perform(get(PATH + attempt).secure(true)
            .header("X-Forwarded-Client-Cert", "cert-upper").header("X-Internal-Sig", "not-a-certificate"))
            .andExpect(status().isForbidden());
        var expired = certificate("cert-upper");
        doThrow(new CertificateExpiredException()).when(expired).checkValidity();
        lower.perform(secure(get(PATH + attempt), expired)).andExpect(status().isForbidden());
        lower.perform(get(PATH + attempt).requestAttr(CERT, new X509Certificate[] {certificate("cert-upper")}))
            .andExpect(status().isForbidden());
        assertThat(new JdbcTemplate(db("lower")).queryForObject("SELECT COUNT(*) FROM tb_cascade_peer_offer",
            Integer.class)).isZero();
    }

    private MockMvc mvc(String name, String local, String peer, String role, String cert) throws Exception {
        var dataSource = db(name);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.28-cascade-attempt-fence.sql"))
            .execute(dataSource);
        String pin = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes(cert)));
        return MockMvcBuilders.standaloneSetup(new ManagedCascadeAttemptController(
            dataSource, local, peer, role, pin)).build();
    }

    private SQLiteDataSource db(String name) {
        var ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + root.resolve(name + ".db"));
        return ds;
    }

    private static MockHttpServletRequestBuilder offer(UUID attempt, UUID owner, String site, String role) {
        return post(PATH + attempt).contentType("application/json").content(
            "{\"site\":\"%s\",\"role\":\"%s\",\"peerOwnerEpoch\":\"%s\"}".formatted(site, role, owner));
    }

    private static MockHttpServletRequestBuilder secure(MockHttpServletRequestBuilder request, X509Certificate cert) {
        return request.secure(true).requestAttr(CERT, new X509Certificate[] {cert});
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
