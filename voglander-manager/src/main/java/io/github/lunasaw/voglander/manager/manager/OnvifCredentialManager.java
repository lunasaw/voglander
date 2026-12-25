package io.github.lunasaw.voglander.manager.manager;

import io.github.lunasaw.voglander.manager.event.EventRegistrationIdentityManager;
import io.github.lunasaw.voglander.repository.onvif.OnvifCredentialStore;
import io.github.lunasaw.voglander.repository.onvif.OnvifCredentialStore.RuleRow;
import io.github.lunasaw.voglander.repository.onvif.OnvifCredentialStore.SealedRow;
import io.github.lunasaw.voglander.repository.onvif.OnvifCredentialStore.TrustRow;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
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

    @Autowired(required = false)
    private EventRegistrationIdentityManager eventRegistrations;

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
        transaction.executeWithoutResult(status -> {
            Optional<SealedRow> previous = (!create && hasConfiguredSite()) ? store.find(rule.id()) : Optional.empty();
            // Legacy edits already checked existence on read. A no-op update may report zero affected rows.
            int affected = create ? store.insert(row) : store.update(row);
            if (affected != 1 && affected != 0) throw new IllegalStateException("Unexpected ONVIF rule count");
            if (affected == 1 && hasConfiguredSite()
                    && (create || (previous.isPresent() && credentialIdentityChanged(previous.get(), row)))) {
                eventRegistrations.rotateActiveDevicesByProtocolIfConfigured(EventRegistrationIdentityManager.PROTOCOL_ONVIF);
            }
        });
    }

    public boolean delete(String id) {
        return Boolean.TRUE.equals(transaction.execute(status -> {
            boolean deleted = store.delete(id) == 1;
            if (deleted && hasConfiguredSite()) {
                eventRegistrations.rotateActiveDevicesByProtocolIfConfigured(EventRegistrationIdentityManager.PROTOCOL_ONVIF);
            }
            return deleted;
        }));
    }

    public Optional<Trust> trust(String cameraId, String node, String endpoint) {
        return store.trust(cameraId, node, endpoint)
            .map(row -> new Trust(row.cameraId(), row.node(), row.endpoint(), row.vendor(), row.serial()));
    }

    public void replaceTrust(Trust trust) {
        // REQUIRED also joins the transaction that enrolled the camera.
        transaction.executeWithoutResult(status -> {
            Optional<TrustRow> previous = hasConfiguredSite() ? store.findTrustByCameraId(trust.cameraId()) : Optional.empty();
            int deleted = store.deleteTrust(trust.cameraId());
            if (deleted > 1 || store.insertTrust(new TrustRow(trust.cameraId(), trust.node(), trust.endpoint(),
                    trust.vendor(), trust.serial())) != 1) {
                throw new IllegalStateException("ONVIF trust replacement failed");
            }
            if (previous.isPresent() && trustIdentityChanged(previous.get(), trust)) {
                eventRegistrations.rotateDeviceRegistrationIfConfigured(
                    EventRegistrationIdentityManager.PROTOCOL_ONVIF,
                    OnvifDeviceManager.assetDeviceId(trust.cameraId()),
                    null
                );
            }
        });
    }

    private boolean hasConfiguredSite() {
        return eventRegistrations != null && eventRegistrations.currentSiteId().isPresent();
    }

    private static boolean credentialIdentityChanged(SealedRow previous, SealedRow current) {
        RuleRow prevRule = previous.rule();
        RuleRow currRule = current.rule();
        return !Objects.equals(prevRule.node(), currRule.node())
            || !Objects.equals(prevRule.cidr(), currRule.cidr())
            || !Objects.equals(prevRule.vendor(), currRule.vendor())
            || !Objects.equals(previous.account(), current.account())
            || !Objects.equals(previous.password(), current.password());
    }

    private static boolean trustIdentityChanged(TrustRow previous, Trust current) {
        return !Objects.equals(previous.node(), current.node())
            || !Objects.equals(previous.endpoint(), current.endpoint())
            || !Objects.equals(previous.vendor(), current.vendor())
            || !Objects.equals(previous.serial(), current.serial());
    }

    private static Rule rule(RuleRow row) {
        return new Rule(row.id(), row.label(), row.node(), row.cidr(), row.vendor());
    }
}
