package io.github.lunasaw.voglander.web.api.onvif;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
class OnvifCredentialBook {
    record RuleView(String id, String label, String node, String cidr, String manufacturer) {}
    record RuleInput(String label, String node, String cidr, String manufacturer,
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String username,
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String password) {
        @Override public String toString() { return "ONVIF credential rule input (redacted)"; }
    }
    record Trust(String cameraId, String node, String endpoint, String manufacturer, String serial) {}
    private record Stored(RuleView view, String account, String secret) {}

    private final JdbcTemplate jdbc;
    private final OnvifNetwork network;
    private final OnvifCredentialCipher cipher;

    OnvifCredentialBook(JdbcTemplate jdbc, OnvifNetwork network,
                        @Value("${voglander.onvif.credential-key:}") String key) {
        this.jdbc = jdbc;
        this.network = network;
        if (key == null || key.isBlank()) {
            cipher = null;
        } else {
            try { cipher = new OnvifCredentialCipher(key); }
            catch (IllegalArgumentException ex) { throw new IllegalStateException("Invalid ONVIF credential key configuration"); }
        }
    }

    boolean available() { return cipher != null; }

    List<RuleView> rules() {
        return jdbc.query("SELECT id, label, node_id, cidr, vendor FROM tb_onvif_credential_rule ORDER BY label, id",
            (rs, i) -> new RuleView(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)));
    }

    RuleView save(String id, RuleInput in) {
        requireAvailable();
        String label = required(in.label(), 80);
        String node = required(in.node(), 96);
        String cidr = optional(in.cidr(), 32);
        String vendor = OnvifCredentialPolicy.vendor(optional(in.manufacturer(), 128));
        if (cidr.isEmpty() && vendor.isEmpty()) throw bad("至少指定网段或厂商");
        if (!cidr.isEmpty()) {
            var range = range(cidr);
            if (!network.permitsCredentialRange(range)) throw bad("规则网段必须完全位于 ONVIF 允许网段内");
        }
        boolean create = id == null;
        if (create) id = UUID.randomUUID().toString().replace("-", "");
        Stored previous = create ? null : stored(id);
        String account = in.username() == null || in.username().isBlank() ?
            previous == null ? null : previous.account : seal(id, "account", required(in.username(), 256));
        String password = in.password() == null || in.password().isEmpty() ?
            previous == null ? null : previous.secret : seal(id, "password", validPassword(in.password()));
        if (account == null || password == null) throw bad("请输入设备账号与密码");
        try {
            if (create) jdbc.update("INSERT INTO tb_onvif_credential_rule (id,label,node_id,cidr,vendor,sealed_account,sealed_password) VALUES (?,?,?,?,?,?,?)",
                id, label, node, cidr, vendor, account, password);
            else jdbc.update("UPDATE tb_onvif_credential_rule SET label=?, node_id=?, cidr=?, vendor=?, sealed_account=?, sealed_password=? WHERE id=?",
                label, node, cidr, vendor, account, password, id);
        } catch (DataIntegrityViolationException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "媒体节点、网段和厂商组合已存在");
        }
        return new RuleView(id, label, node, cidr, vendor);
    }

    void delete(String id) {
        if (jdbc.update("DELETE FROM tb_onvif_credential_rule WHERE id = ?", id) != 1) throw missing();
    }

    Trust trust(OnvifRegistry.Camera camera) {
        return jdbc.query("SELECT camera_id, node_id, endpoint, vendor, serial_number FROM tb_onvif_credential_trust WHERE camera_id = ? AND node_id = ? AND endpoint = ?",
            (rs, i) -> new Trust(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)),
            camera.id(), camera.node(), camera.address()).stream().findFirst().orElse(null);
    }

    void trust(OnvifRegistry.Camera camera, OnvifSoap.Information info) {
        jdbc.update("DELETE FROM tb_onvif_credential_trust WHERE camera_id = ?", camera.id());
        jdbc.update("INSERT INTO tb_onvif_credential_trust (camera_id,node_id,endpoint,vendor,serial_number) VALUES (?,?,?,?,?)",
            camera.id(), camera.node(), camera.address(), OnvifCredentialPolicy.vendor(optional(info.manufacturer(), 128)),
            optional(info.serial(), 256));
    }

    Optional<RuleView> match(Trust trust, URI endpoint) {
        if (!available() || trust == null) return Optional.empty();
        var eligible = rules().stream().filter(rule -> rule.node.equals(trust.node)).toList();
        var selectors = eligible.stream().map(rule -> new OnvifCredentialPolicy.Rule(rule.id,
            rule.cidr.isEmpty() ? null : range(rule.cidr), rule.manufacturer)).toList();
        return OnvifCredentialPolicy.select(selectors, endpoint.getHost(), trust.manufacturer)
            .flatMap(rule -> eligible.stream().filter(view -> view.id.equals(rule.id())).findFirst());
    }

    OnvifSoap.Credentials credentials(String id, String node, URI endpoint, String declaredVendor) {
        requireAvailable();
        var rule = stored(id);
        var view = rule.view;
        if (!view.node.equals(node) || (!view.cidr.isEmpty() && !range(view.cidr).contains(endpoint.getHost()))
            || (!view.manufacturer.isEmpty() && !view.manufacturer.equals(OnvifCredentialPolicy.vendor(declaredVendor)))) {
            throw bad("凭据规则不匹配当前媒体节点、网段或确认的厂商");
        }
        try {
            return new OnvifSoap.Credentials(cipher.decrypt(id + "/account", rule.account),
                cipher.decrypt(id + "/password", rule.secret));
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw unavailable();
        }
    }

    private Stored stored(String id) {
        return jdbc.query("SELECT id,label,node_id,cidr,vendor,sealed_account,sealed_password FROM tb_onvif_credential_rule WHERE id = ?",
            (rs, i) -> new Stored(new RuleView(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)),
                rs.getString(6), rs.getString(7)), id).stream().findFirst().orElseThrow(OnvifCredentialBook::missing);
    }

    private String seal(String id, String field, String value) {
        try { return cipher.encrypt(id + "/" + field, value); }
        catch (GeneralSecurityException ex) { throw unavailable(); }
    }

    private void requireAvailable() { if (!available()) throw unavailable(); }

    private static OnvifCredentialPolicy.Range range(String cidr) {
        try { return OnvifCredentialPolicy.Range.parse(cidr); }
        catch (IllegalArgumentException ex) { throw bad("请填写有效的 IPv4 网段，如 192.168.1.0/24"); }
    }

    private static String validPassword(String value) {
        if (value.length() > 512) throw bad("设备密码过长");
        return value;
    }

    private static String required(String value, int limit) {
        String result = optional(value, limit);
        if (result.isEmpty()) throw bad("请填写必填项");
        return result;
    }

    private static String optional(String value, int limit) {
        if (value == null) return "";
        String result = value.strip();
        if (result.length() > limit || result.chars().anyMatch(Character::isISOControl)) throw bad("字段格式不正确");
        return result;
    }

    static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ONVIF 凭据存储不可用，请检查部署密钥");
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "凭据规则不存在");
    }
}
