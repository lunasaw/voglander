package io.github.lunasaw.voglander.web.api.business.sip;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;

class SipBusinessSettingsTest {
    @TempDir Path folder;
    private static final String SERVER = "34020000002000000001";
    private static final String DEVICE = "34020000001320000321";
    private static final String NEXT = "34020000001320000322";
    private static final String KEY = "fixture encryption only, not a credential";
    private static final String CONFIGURED = "fixture server credential";
    private static final String REPLACEMENT = "changed fixture credential";

    private SipBusinessSettings settings(String password) {
        return new SipBusinessSettings(folder.resolve("sip-settings").toString(), KEY,
            "127.0.0.1", 5060, SERVER, DEVICE, password);
    }

    @Test void serverDefaultsAreEffectiveWithoutMintingAnExternalCredential() {
        var configured = settings(CONFIGURED);
        assertThat(configured.read()).isEqualTo(new SipBusinessSettings.Metadata("127.0.0.1", 5060,
            SERVER, DEVICE, true, "0", "active"));
        assertThat(configured.reveal()).isEqualTo(CONFIGURED);
        var unconfigured = settings(null);
        assertThat(unconfigured.read().passwordConfigured()).isFalse();
        assertThatThrownBy(unconfigured::reveal).isInstanceOf(ResponseStatusException.class);
    }

    @Test void aPendingWriteKeepsExistingPasswordAndRejectsAStalePage() {
        var s = settings(CONFIGURED);
        var result = s.write(new SipBusinessSettings.Update("127.0.0.1", 5060, SERVER, NEXT, "0", null));
        assertThat(result.state()).isEqualTo("pending");
        assertThat(result.revision()).isEqualTo("1");
        assertThat(s.reveal()).isEqualTo(CONFIGURED);
        assertThatThrownBy(() -> s.write(new SipBusinessSettings.Update("127.0.0.1", 5060, SERVER, NEXT, "0", null)))
            .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test void encryptsOnlyTheOneServerPasswordAndCanReadItAfterReopen() throws Exception {
        var s = settings(CONFIGURED);
        s.write(new SipBusinessSettings.Update("127.0.0.1", 5060, SERVER, NEXT, "0", REPLACEMENT));
        assertThat(Files.readString(folder.resolve("sip-settings"))).doesNotContain(REPLACEMENT, CONFIGURED);
        var reopened = settings(CONFIGURED);
        assertThat(reopened.read().deviceId()).isEqualTo(NEXT);
        assertThat(reopened.reveal()).isEqualTo(REPLACEMENT);
    }

    @Test void restartAppliesOnlyTheSavedFieldsAndPublishesTheSameServerSecret() throws Exception {
        var s = settings(CONFIGURED);
        s.write(new SipBusinessSettings.Update("voglander", 5090, SERVER, NEXT, "0", REPLACEMENT));
        var env = new org.springframework.mock.env.MockEnvironment()
            .withProperty("voglander.business-settings.sip-file", folder.resolve("sip-settings").toString())
            .withProperty("sip.server.listen-ip", "127.0.0.1")
            .withProperty("VOG_JWT_SECRET", KEY);
        new SipBusinessSettingsBootstrap().postProcessEnvironment(env, null);
        assertThat(env.getProperty("sip.server.password")).isEqualTo(REPLACEMENT);
        assertThat(env.getProperty("sip.server.listen-ip")).isEqualTo("127.0.0.1");
        assertThat(env.getProperty("sip.server.port", Integer.class)).isEqualTo(5090);
        assertThat(env.getProperty("voglander.external-simulator.server-host")).isEqualTo("voglander");
        var restarted = new SipBusinessSettings(folder.resolve("sip-settings").toString(), KEY, "voglander",
            5090, SERVER, NEXT, REPLACEMENT, env.getProperty("voglander.business-settings.effective-sip-revision"), 5061);
        assertThat(restarted.read().state()).isEqualTo("active");
        var output = folder.resolve("simulator-bundle");
        new SipSimulatorBundlePublisher(output.toString(), "voglander", 5090, 5061, SERVER, NEXT,
            env.getProperty("sip.server.password"), "1").publish();
        assertThat(Files.getPosixFilePermissions(output)).isEqualTo(
            java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        var contents = new java.util.Properties();
        try (var in = Files.newInputStream(output)) { contents.load(in); }
        assertThat(contents.getProperty("password")).isEqualTo(REPLACEMENT);
        assertThat(contents.getProperty("commandPort")).isEqualTo("5061");
        new SipSimulatorBundlePublisher(output.toString(), "voglander", 5090, 5061, SERVER, NEXT, "", "1").publish();
        assertThat(output).doesNotExist();
    }

    @Test void optedInFirstBootCreatesOneStrongServerDefaultAndReusesIt() throws Exception {
        var file=folder.resolve("first-boot");
        var first=environment(file).withProperty("voglander.business-settings.bootstrap-sip-password","true");
        new SipBusinessSettingsBootstrap().postProcessEnvironment(first,null);
        String password=first.getRequiredProperty("sip.server.password");
        assertThat(password).hasSizeGreaterThanOrEqualTo(32).matches("[A-Za-z0-9_-]+");
        assertThat(Files.readString(file)).doesNotContain(password);
        var second=environment(file).withProperty("voglander.business-settings.bootstrap-sip-password","true");
        new SipBusinessSettingsBootstrap().postProcessEnvironment(second,null);
        assertThat(second.getProperty("sip.server.password")).isEqualTo(password);
        assertThat(second.getProperty("voglander.business-settings.effective-sip-revision")).isEqualTo("1");
    }

    @Test void leavesStoredOrDeploymentManagedCredentialsAndOptedOutHostsAlone() {
        var untouched=folder.resolve("not-opted-in");
        new SipBusinessSettingsBootstrap().postProcessEnvironment(environment(untouched),null);
        assertThat(untouched).doesNotExist();
        var env=environment(untouched).withProperty("voglander.business-settings.bootstrap-sip-password","true")
            .withProperty("sip.server.password",CONFIGURED);
        new SipBusinessSettingsBootstrap().postProcessEnvironment(env,null);
        assertThat(env.getProperty("sip.server.password")).isEqualTo(CONFIGURED);
        assertThat(untouched).doesNotExist();
        var stored=settings(CONFIGURED);
        stored.write(new SipBusinessSettings.Update("127.0.0.1",5060,SERVER,NEXT,"0",REPLACEMENT));
        var fromFile=environment(folder.resolve("sip-settings"))
            .withProperty("voglander.business-settings.bootstrap-sip-password","true");
        new SipBusinessSettingsBootstrap().postProcessEnvironment(fromFile,null);
        assertThat(fromFile.getProperty("sip.server.password")).isEqualTo(REPLACEMENT);
        assertThat(fromFile.getProperty("voglander.external-simulator.device-id")).isEqualTo(NEXT);
    }

    @Test
    void wrongKeyCannotResetOrRewriteAnExistingCredential() throws Exception {
        var file = folder.resolve("sip-settings");
        settings(CONFIGURED).write(new SipBusinessSettings.Update("127.0.0.1", 5060, SERVER, NEXT, "0", REPLACEMENT));
        byte[] before = Files.readAllBytes(file);
        String wrongKey = KEY + "-rotated";
        var env = environment(file)
            .withProperty("VOG_JWT_SECRET", wrongKey)
            .withProperty("voglander.business-settings.bootstrap-sip-password", "true");
        assertThatThrownBy(() -> new SipBusinessSettingsBootstrap().postProcessEnvironment(env, null))
            .isInstanceOf(ResponseStatusException.class);
        assertThat(env.getProperty("sip.server.password")).isNull();
        var migrated = new SipBusinessSettings(file.toString(), wrongKey, "127.0.0.1", 5060, SERVER, NEXT, "");
        assertThatThrownBy(migrated::read).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> migrated.write(new SipBusinessSettings.Update(
            "127.0.0.1", 5060, SERVER, DEVICE, "1", CONFIGURED)))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        assertThat(Files.readAllBytes(file)).isEqualTo(before);
        assertThat(settings(CONFIGURED).reveal()).isEqualTo(REPLACEMENT);
    }

    @Test
    void refusesPasswordTemplatesBeforeSavingOrApplyingMigratedFiles() throws Exception {
        var file = folder.resolve("sip-settings");
        var service = settings(CONFIGURED);
        for (String unsafe : java.util.List.of("fixture-${sample}", "fixture-#{sample}")) {
            assertThatThrownBy(() -> service.write(new SipBusinessSettings.Update(
                "127.0.0.1", 5060, SERVER, NEXT, "0", unsafe)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                    e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
            assertThat(file).doesNotExist();
            Files.write(file, java.util.List.of("1", "127.0.0.1", "5060", SERVER, NEXT,
                SipBusinessSettings.crypt(unsafe, KEY, true)));
            byte[] before = Files.readAllBytes(file);
            var env = environment(file);
            assertThatThrownBy(() -> new SipBusinessSettingsBootstrap().postProcessEnvironment(env, null))
                .isInstanceOf(ResponseStatusException.class);
            assertThat(env.getProperty("sip.server.password")).isNull();
            assertThatThrownBy(service::read).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(service::reveal).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> service.write(new SipBusinessSettings.Update(
                "127.0.0.1", 5060, SERVER, DEVICE, "1", REPLACEMENT)))
                .isInstanceOf(ResponseStatusException.class);
            assertThat(Files.readAllBytes(file)).isEqualTo(before);
            Files.delete(file);
        }
    }

    @Test
    void rejectsAnOverlappingCommandPortOnWriteAndOnRestart() throws Exception {
        var file = folder.resolve("sip-settings");
        var service = settings(CONFIGURED);
        assertThatThrownBy(() -> service.write(new SipBusinessSettings.Update(
            "127.0.0.1", 5061, SERVER, NEXT, "0", REPLACEMENT)))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThat(file).doesNotExist();
        service.write(new SipBusinessSettings.Update("127.0.0.1", 5091, SERVER, NEXT, "0", REPLACEMENT));
        byte[] before = Files.readAllBytes(file);
        var env = environment(file).withProperty("sip.client.port", "5091");
        assertThatThrownBy(() -> new SipBusinessSettingsBootstrap().postProcessEnvironment(env, null))
            .isInstanceOf(ResponseStatusException.class);
        assertThat(env.getProperty("sip.server.port")).isNull();
        assertThat(Files.readAllBytes(file)).isEqualTo(before);
    }

    private org.springframework.mock.env.MockEnvironment environment(Path file) {
        return new org.springframework.mock.env.MockEnvironment()
            .withProperty("voglander.business-settings.sip-file",file.toString())
            .withProperty("VOG_JWT_SECRET",KEY);
    }

    @Test void rejectsMalformedAuthorityAndCollidingIdsWithoutSaving() {
        var s = settings(CONFIGURED);
        assertThatThrownBy(() -> s.write(new SipBusinessSettings.Update("http://127.0.0.1", 5060, SERVER, NEXT, "0", null)))
            .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> s.write(new SipBusinessSettings.Update("127.0.0.1", 5060, DEVICE, DEVICE, "0", null)))
            .isInstanceOf(ResponseStatusException.class);
        assertThat(s.read().revision()).isEqualTo("0");
    }
}
