package io.github.lunasaw.voglander.web.api.onvif;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.web.server.ResponseStatusException;
import org.sqlite.SQLiteDataSource;

import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;

class OnvifRegistryDeleteTest {

    private JdbcTemplate db;
    private OnvifRegistry registry;

    @BeforeEach
    void prepare(@TempDir Path directory) {
        SQLiteDataSource source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + directory.resolve("registry.db"));
        db = new JdbcTemplate(source);
        db.execute("CREATE TABLE tb_onvif_device (id TEXT PRIMARY KEY)");
        db.execute("CREATE TABLE tb_device (device_id TEXT, type INTEGER)");
        db.update("INSERT INTO tb_onvif_device VALUES ('one'),('two')");
        db.update("INSERT INTO tb_device VALUES ('onvif-one',?),('onvif-two',?),('onvif-one',-1)",
            DeviceAgreementEnum.ONVIF_IPC.getType(), DeviceAgreementEnum.ONVIF_IPC.getType());

        TransactionInterceptor interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(new DataSourceTransactionManager(source));
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        ProxyFactory factory = new ProxyFactory(new OnvifRegistry(db));
        factory.addAdvice(interceptor);
        registry = (OnvifRegistry) factory.getProxy();
    }

    @Test
    void deletesOnlyTargetTrustAndPreservesOrphansEvenOnMissingCamera() {
        addTrust();
        registry.delete("one");
        assertEquals(404, assertThrows(ResponseStatusException.class,
            () -> registry.delete("one")).getStatusCode().value());
        assertEquals(404, assertThrows(ResponseStatusException.class,
            () -> registry.delete("orphan")).getStatusCode().value());
        assertOnlySecondCamera();
        assertEquals(List.of("orphan", "two"), trust());
    }

    @Test
    void olderDatabaseWithOnlySimilarTableCanDelete() {
        db.execute("CREATE TABLE tbXonvifXcredentialXtrust (unrelated TEXT)");
        registry.delete("one");
        assertOnlySecondCamera();
    }

    @Test
    void cameraWithoutTrustCanDelete() {
        addTrust();
        db.update("DELETE FROM tb_onvif_credential_trust WHERE camera_id = 'one'");
        registry.delete("one");
        assertOnlySecondCamera();
        assertEquals(List.of("orphan", "two"), trust());
    }

    @Test
    void trustWriteFailureRollsBackCameraAndDevice() {
        addTrust();
        db.execute("CREATE TRIGGER fail BEFORE DELETE ON tb_onvif_credential_trust BEGIN SELECT RAISE(ABORT,'blocked'); END");
        assertThrows(DataAccessException.class, () -> registry.delete("one"));
        assertOriginalCameras();
        assertEquals(List.of("one", "orphan", "two"), trust());
    }

    @Test
    void malformedTrustTableIsNotAnOlderDatabase() {
        db.execute("CREATE TABLE tb_onvif_credential_trust (unrelated TEXT)");
        assertThrows(DataAccessException.class, () -> registry.delete("one"));
        assertOriginalCameras();
    }

    @Test
    void deviceWriteFailureAlsoRestoresTrust() {
        addTrust();
        db.execute("CREATE TRIGGER fail BEFORE DELETE ON tb_device BEGIN SELECT RAISE(ABORT,'blocked'); END");
        assertThrows(DataAccessException.class, () -> registry.delete("one"));
        assertOriginalCameras();
        assertEquals(List.of("one", "orphan", "two"), trust());
    }

    private void addTrust() {
        db.execute("CREATE TABLE tb_onvif_credential_trust (camera_id TEXT PRIMARY KEY)");
        db.update("INSERT INTO tb_onvif_credential_trust VALUES ('one'),('two'),('orphan')");
    }

    private List<String> trust() {
        return db.queryForList("SELECT camera_id FROM tb_onvif_credential_trust ORDER BY camera_id", String.class);
    }

    private void assertOnlySecondCamera() {
        assertEquals(List.of("two"), db.queryForList("SELECT id FROM tb_onvif_device", String.class));
        assertEquals(List.of("onvif-two"), db.queryForList("SELECT device_id FROM tb_device WHERE type = ?",
            String.class, DeviceAgreementEnum.ONVIF_IPC.getType()));
        assertEquals(List.of("onvif-one"), db.queryForList("SELECT device_id FROM tb_device WHERE type = -1", String.class));
    }

    private void assertOriginalCameras() {
        assertEquals(List.of("one", "two"), db.queryForList("SELECT id FROM tb_onvif_device ORDER BY id", String.class));
        assertEquals(3, db.queryForObject("SELECT count(*) FROM tb_device", Integer.class));
    }
}
