package io.github.lunasaw.voglander.service.event;

import static io.github.lunasaw.voglander.manager.event.EventMaintenance.require;

import java.time.Clock;
import java.util.List;
import java.util.function.Consumer;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.TransactionException;

import io.github.lunasaw.voglander.manager.event.EventMaintenance.Action;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.Change;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.Mode;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.Rejected;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.Result;
import io.github.lunasaw.voglander.manager.event.EventMaintenanceManager;

/** Narrow local orchestration only. No login/session fabrication and no implicit application startup. */
public final class EventMaintenanceService {
    public record Batch(String batch, String site, String database, String requestDigest, String operator,
                        List<Change> changes) {}

    /** Only issued versions, never the output's proposed values, may be used to authorize a write. */
    public record Previous(String batch, String site, String database, String requestDigest, int index, String mode,
                           String status, String beforeVersion, String afterVersion) {}

    public record Receipt(String batch, String site, String database, String requestDigest, String operator,
                          int index, String time, String mode, Change request, String status, String diagnostic,
                          String expectedVersion, String beforeVersion, String afterVersion, Result result) {}

    private final EventMaintenanceManager manager;
    private final Clock clock;

    public EventMaintenanceService(EventMaintenanceManager manager, Clock clock) {
        this.manager = manager;
        this.clock = clock;
    }

    public int run(Batch batch, Mode mode, List<Previous> inputs, Consumer<Receipt> record) {
        if (mode != Mode.PREVIEW) {
            require(inputs.size() == batch.changes().size(), "INCOMPLETE_RECEIPT");
            for (int i = 0; i < inputs.size(); i++) {
                Previous input = inputs.get(i);
                require(input.index() == i + 1 && batch.batch().equals(input.batch()) && batch.site().equals(input.site())
                    && batch.database().equals(input.database()) && batch.requestDigest().equals(input.requestDigest())
                    && (mode == Mode.APPLY ? "PREVIEW" : "APPLY").equals(input.mode()), "RECEIPT_MISMATCH");
            }
        }
        int failures = 0;
        for (int i = 0; i < batch.changes().size(); i++) {
            Change request = batch.changes().get(i);
            Result result = null;
            String diagnostic = null;
            Previous input = mode == Mode.PREVIEW ? null : inputs.get(i);
            String expected = input == null ? null : mode == Mode.VERIFY ? input.afterVersion() : input.beforeVersion();
            try {
                require(input == null || "OK".equals(input.status()), "PREVIOUS_ITEM_FAILED");
                require(input == null || (expected != null && expected.matches("[a-f0-9]{64}")), "MISSING_VERSION");
                result = execute(batch.site(), mode, request, expected);
                if (mode == Mode.VERIFY && !EventMaintenanceManager.version(result.after()).equals(expected)) {
                    diagnostic = "READBACK_CHANGED";
                }
                if (result.before().findings().stream().anyMatch(finding -> finding.startsWith("MISSING_TABLE:"))) {
                    diagnostic = "MIGRATION_REQUIRED";
                }
            } catch (Rejected failure) {
                diagnostic = failure.getMessage();
            } catch (DataAccessException | TransactionException failure) {
                diagnostic = "STORAGE_FAILURE_REINSPECT";
            } catch (RuntimeException failure) {
                diagnostic = "MAINTENANCE_FAILURE_REINSPECT";
            }
            if (diagnostic != null) {
                failures++;
            }
            // A failed receipt write stops the batch immediately, outside the completed transaction.
            record.accept(new Receipt(batch.batch(), batch.site(), batch.database(), batch.requestDigest(),
                batch.operator(), i + 1, clock.instant().toString(), mode.name(), request,
                diagnostic == null ? "OK" : "FAILED", diagnostic, expected,
                result == null ? null : EventMaintenanceManager.version(result.before()),
                result == null || result.after() == null ? null : EventMaintenanceManager.version(result.after()), result));
        }
        return failures;
    }

    private Result execute(String site, Mode mode, Change request, String expected) {
        try {
            return manager.process(site, request, mode, expected);
        } catch (DataIntegrityViolationException conflict) {
            if (mode != Mode.APPLY || request.action() != Action.GRANT || request.expectedRule() != null) {
                throw conflict;
            }
            // PostgreSQL aborts a conflicting insert's transaction. Only a fresh read of the exact
            // key, principal, registration and effect can establish that another writer won.
            Result winner = manager.process(site, request, Mode.PREVIEW, null);
            require(winner.changes().isEmpty() && winner.after() != null && winner.after().rules().size() == 1,
                "RULE_INSERT_CONFLICT");
            return winner;
        }
    }
}
