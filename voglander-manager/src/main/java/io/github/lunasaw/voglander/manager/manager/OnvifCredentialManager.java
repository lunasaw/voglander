package io.github.lunasaw.voglander.manager.manager;

import io.github.lunasaw.voglander.repository.onvif.OnvifCredentialStore;
import io.github.lunasaw.voglander.repository.onvif.OnvifCredentialStore.RuleRow;
import io.github.lunasaw.voglander.repository.onvif.OnvifCredentialStore.SealedRow;
import io.github.lunasaw.voglander.repository.onvif.OnvifCredentialStore.TrustRow;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class OnvifCredentialManager {
    public record Rule(String id, String label, String node, String cidr, String vendor) {}
    public record SealedRule(Rule rule, String account, String password) {
        @Override public String toString() { return "ONVIF sealed rule (redacted)"; }
    }
    public record Trust(String cameraId, String node, String endpoint, String vendor, String serial) {}

    private final OnvifCredentialStore store;
    private final TransactionTemplate transaction;

    public OnvifCredentialManager(OnvifCredentialStore store, PlatformTransactionManager transactions) {
        this.store = store;
        this.transaction = new TransactionTemplate(transactions);
    }

    public List<Rule> rules() {
        return store.list().stream().map(OnvifCredentialManager::rule).toList();
    }

    public Optional<SealedRule> find(String id) {
        return store.find(id).map(row -> new SealedRule(rule(row.rule()), row.account(), row.password()));
    }

    public void save(SealedRule sealed, boolean create) {
        var rule = sealed.rule();
        var row = new SealedRow(new RuleRow(rule.id(), rule.label(), rule.node(), rule.cidr(), rule.vendor()),
            sealed.account(), sealed.password());
        // Legacy edits already checked existence on read. A no-op update may report zero affected rows.
        int affected = create ? store.insert(row) : store.update(row);
        if (affected != 1 && affected != 0) throw new IllegalStateException("Unexpected ONVIF rule count");
    }

    public boolean delete(String id) {
        return store.delete(id) == 1;
    }

    public Optional<Trust> trust(String cameraId, String node, String endpoint) {
        return store.trust(cameraId, node, endpoint)
            .map(row -> new Trust(row.cameraId(), row.node(), row.endpoint(), row.vendor(), row.serial()));
    }

    public void replaceTrust(Trust trust) {
        // REQUIRED also joins the transaction that enrolled the camera.
        transaction.executeWithoutResult(status -> {
            int deleted = store.deleteTrust(trust.cameraId());
            if (deleted > 1 || store.insertTrust(new TrustRow(trust.cameraId(), trust.node(), trust.endpoint(),
                    trust.vendor(), trust.serial())) != 1) {
                throw new IllegalStateException("ONVIF trust replacement failed");
            }
        });
    }

    private static Rule rule(RuleRow row) {
        return new Rule(row.id(), row.label(), row.node(), row.cidr(), row.vendor());
    }
}
