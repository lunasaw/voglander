package io.github.lunasaw.voglander.web.api.onvif;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.lunasaw.voglander.manager.manager.OnvifCredentialManager;
import io.github.lunasaw.voglander.manager.manager.OnvifCredentialPolicy;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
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

    private final OnvifCredentialManager manager;
    private final OnvifNetwork network;
    private final OnvifCredentialCipher cipher;

    OnvifCredentialBook(OnvifCredentialManager manager, OnvifNetwork network,
                        @Value("${voglander.onvif.credential-key:}") String key) {
        this.manager = manager;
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
        return manager.rules().stream().map(rule -> new RuleView(rule.id(), rule.label(), rule.node(),
            rule.cidr(), rule.vendor())).toList();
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
        var previous = create ? null : stored(id);
        String account = previous == null ? null : previous.account();
        String password = previous == null ? null : previous.password();
        if (in.username() != null && !in.username().isBlank()) {
            account = seal(id, "account", required(in.username(), 256), account);
        }
        if (in.password() != null && !in.password().isEmpty()) {
            password = seal(id, "password", validPassword(in.password()), password);
        }
        if (account == null || password == null) throw bad("请输入设备账号与密码");
        try {
            var rule = new OnvifCredentialManager.Rule(id, label, node, cidr, vendor);
            manager.save(new OnvifCredentialManager.SealedRule(rule, account, password), create);
        } catch (DataIntegrityViolationException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "媒体节点、网段和厂商组合已存在");
        }
        return new RuleView(id, label, node, cidr, vendor);
    }

    void delete(String id) {
        if (!manager.delete(id)) throw missing();
    }

    Trust trust(OnvifRegistry.Camera camera) {
        return manager.trust(camera.id(), camera.node(), camera.address())
            .map(row -> new Trust(row.cameraId(), row.node(), row.endpoint(), row.vendor(), row.serial())).orElse(null);
    }

    void trust(OnvifRegistry.Camera camera, OnvifSoap.Information info) {
        manager.replaceTrust(new OnvifCredentialManager.Trust(camera.id(), camera.node(), camera.address(),
            OnvifCredentialPolicy.vendor(optional(info.manufacturer(), 128)), optional(info.serial(), 256)));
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
        var view = rule.rule();
        if (!view.node().equals(node) || (!view.cidr().isEmpty() && !range(view.cidr()).contains(endpoint.getHost()))
            || (!view.vendor().isEmpty() && !view.vendor().equals(OnvifCredentialPolicy.vendor(declaredVendor)))) {
            throw bad("凭据规则不匹配当前媒体节点、网段或确认的厂商");
        }
        try {
            return new OnvifSoap.Credentials(cipher.decrypt(id + "/account", rule.account()),
                cipher.decrypt(id + "/password", rule.password()));
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw unavailable();
        }
    }

    private OnvifCredentialManager.SealedRule stored(String id) {
        return manager.find(id).orElseThrow(OnvifCredentialBook::missing);
    }

    private String seal(String id, String field, String value, String previous) {
        String context = id + "/" + field;
        if (previous != null) {
            try {
                // A fresh nonce would make the same credential look like a different identity.
                if (value.equals(cipher.decrypt(context, previous))) return previous;
            } catch (GeneralSecurityException | IllegalArgumentException ignored) {
                // An administrator may replace a value that the current deployment key cannot open.
            }
        }
        try { return cipher.encrypt(context, value); }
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
