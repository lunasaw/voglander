package io.github.lunasaw.voglander.web.api.cascade;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class CascadeOffersBoundaryTest {
    private static final String PREFIX = "voglander.cascade.managed-peer.";

    @Test
    void enabledContextWiresRegistrationWithoutOpeningAConnection() {
        new ApplicationContextRunner().withUserConfiguration(ManagedCascadeAttemptController.class)
            .withBean(DataSource.class, () -> new DriverManagerDataSource())
            .withPropertyValues(PREFIX + "enabled=true", PREFIX + "local-site=local", PREFIX + "peer-site=peer",
                PREFIX + "local-role=UPPER", PREFIX + "peer-cert-sha256=" + "a".repeat(64))
            .run(context -> assertThat(context).hasSingleBean(ManagedCascadeAttemptController.class));
    }

    @Test
    void explicitSiteValidationStillRejectsInvalidConfiguration() {
        new ApplicationContextRunner().withUserConfiguration(ManagedCascadeAttemptController.class)
            .withBean(DataSource.class, () -> new DriverManagerDataSource())
            .withPropertyValues(PREFIX + "enabled=true", PREFIX + "local-site=local", PREFIX + "peer-site=LOCAL",
                PREFIX + "local-role=LOWER", PREFIX + "peer-cert-sha256=" + "a".repeat(64))
            .run(context -> assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasRootCauseMessage("Managed cascade requires explicit distinct sites and a SHA-256 certificate pin"));
    }

    @Test
    void webLayerDoesNotOwnPersistence() {
        var fields = Arrays.stream(ManagedCascadeAttemptController.class.getDeclaredFields()).map(f -> f.getType()).toList();
        assertThat(fields.contains(JdbcTemplate.class)).isFalse();
    }
}
