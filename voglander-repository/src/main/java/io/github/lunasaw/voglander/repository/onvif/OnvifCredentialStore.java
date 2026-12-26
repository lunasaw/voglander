package io.github.lunasaw.voglander.repository.onvif;

import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Separate public projections from sealed columns. These legacy tables have no single-table mapper. */
@Repository
public class OnvifCredentialStore {
    public record RuleRow(String id, String label, String node, String cidr, String vendor) {}
    public record SealedRow(RuleRow rule, String account, String password) {
        @Override public String toString() { return "ONVIF sealed rule (redacted)"; }
    }
    public record TrustRow(String cameraId, String node, String endpoint, String vendor, String serial) {}

    private final JdbcTemplate jdbc;

    public OnvifCredentialStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<RuleRow> list() {
        return jdbc.query("SELECT id, label, node_id, cidr, vendor FROM tb_onvif_credential_rule ORDER BY label, id",
            (rs, i) -> new RuleRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)));
    }

    public Optional<SealedRow> find(String id) {
        return find(id, false);
    }

    public Optional<SealedRow> find(String id, boolean lock) {
        return jdbc.query("""
            SELECT id, label, node_id, cidr, vendor, sealed_account, sealed_password
            FROM tb_onvif_credential_rule WHERE id = ?
            """ + (lock ? OnvifDeviceStore.writeLock(jdbc) : ""), (rs, i) ->
                new SealedRow(new RuleRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)),
                    rs.getString(6), rs.getString(7)), id).stream().findFirst();
    }

    /** Lock both nodes' selectors in ID order before changing any one rule. */
    public List<RuleRow> lockRulesForChange(String ruleId, String newNode) {
        String lock = OnvifDeviceStore.writeLock(jdbc);
        if (lock.isEmpty()) {
            jdbc.update("UPDATE tb_onvif_credential_rule SET id = id WHERE 1 = 0");
        }
        return jdbc.query("""
            SELECT id, label, node_id, cidr, vendor FROM tb_onvif_credential_rule
            WHERE node_id = ? OR node_id = (SELECT node_id FROM tb_onvif_credential_rule WHERE id = ?)
            ORDER BY id
            """ + lock, (rs, i) -> new RuleRow(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getString(5)), newNode, ruleId);
    }

    public List<TrustRow> lockTrusts(String oldNode, String newNode) {
        if (!OnvifDeviceStore.hasTrustTable(jdbc)) {
            return List.of();
        }
        return jdbc.query("""
            SELECT camera_id, node_id, endpoint, vendor, serial_number FROM tb_onvif_credential_trust
            WHERE node_id IN (?, ?) ORDER BY camera_id
            """ + OnvifDeviceStore.writeLock(jdbc), (rs, i) -> new TrustRow(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getString(5)), oldNode, newNode);
    }

    public int insert(SealedRow row) {
        var rule = row.rule();
        return jdbc.update("""
            INSERT INTO tb_onvif_credential_rule (id, label, node_id, cidr, vendor, sealed_account, sealed_password)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """, rule.id(), rule.label(), rule.node(), rule.cidr(), rule.vendor(), row.account(), row.password());
    }

    public int update(SealedRow row) {
        var rule = row.rule();
        return jdbc.update("""
            UPDATE tb_onvif_credential_rule SET label=?, node_id=?, cidr=?, vendor=?, sealed_account=?, sealed_password=?
            WHERE id=?
            """, rule.label(), rule.node(), rule.cidr(), rule.vendor(), row.account(), row.password(), rule.id());
    }

    public int delete(String id) {
        return jdbc.update("DELETE FROM tb_onvif_credential_rule WHERE id = ?", id);
    }

    public Optional<TrustRow> trust(String cameraId, String node, String endpoint) {
        return jdbc.query("""
            SELECT camera_id, node_id, endpoint, vendor, serial_number FROM tb_onvif_credential_trust
            WHERE camera_id = ? AND node_id = ? AND endpoint = ?
            """, (rs, i) -> new TrustRow(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getString(5)), cameraId, node, endpoint).stream().findFirst();
    }

    public Optional<TrustRow> findTrustByCameraId(String cameraId) {
        return jdbc.query("""
            SELECT camera_id, node_id, endpoint, vendor, serial_number FROM tb_onvif_credential_trust
            WHERE camera_id = ?
            """ + OnvifDeviceStore.writeLock(jdbc), (rs, i) -> new TrustRow(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getString(5)), cameraId).stream().findFirst();
    }

    public int deleteTrust(String cameraId) {
        return jdbc.update("DELETE FROM tb_onvif_credential_trust WHERE camera_id = ?", cameraId);
    }

    public int insertTrust(TrustRow row) {
        return jdbc.update("""
            INSERT INTO tb_onvif_credential_trust (camera_id, node_id, endpoint, vendor, serial_number)
            VALUES (?, ?, ?, ?, ?)
            """, row.cameraId(), row.node(), row.endpoint(), row.vendor(), row.serial());
    }
}
