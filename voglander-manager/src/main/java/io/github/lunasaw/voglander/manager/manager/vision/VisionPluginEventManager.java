package io.github.lunasaw.voglander.manager.manager.vision;

import io.github.lunasaw.voglander.repository.vision.VisionPluginEventStore;
import io.github.lunasaw.voglander.repository.vision.VisionPluginEventStore.Locked;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.function.SingletonSupplier;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** Serializes plugin decisions before any task, execution, idempotency or cursor lookup. */
public final class VisionPluginEventManager {
    private static final long MAX_LEASE_MS = 300_000;
    private final VisionPluginEventStore store;
    private final SingletonSupplier<TransactionTemplate> writes;

    public VisionPluginEventManager(DataSource source) {
        this(source, null);
    }

    @Autowired
    public VisionPluginEventManager(DataSource source, ObjectProvider<PlatformTransactionManager> transactions) {
        store = new VisionPluginEventStore(source);
        // Standalone readers never need a transaction manager.
        writes = SingletonSupplier.of(() -> writes(source, transactions == null ? null : transactions.getIfUnique()));
    }

    private static TransactionTemplate writes(DataSource source, PlatformTransactionManager shared) {
        // A failed commit must roll back before restoring auto-commit. Never change global transaction settings.
        DataSourceTransactionManager manager;
        if (shared instanceof DataSourceTransactionManager jdbc && jdbc.getDataSource() == source
            && jdbc.isRollbackOnCommitFailure()) {
            manager = jdbc;
        } else {
            manager = new DataSourceTransactionManager(source);
            manager.setRollbackOnCommitFailure(true);
        }
        var transaction = new TransactionTemplate(manager);
        // The original coordinator committed on a fresh connection even when its caller rolled back.
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return transaction;
    }

    VisionPluginEventStore store() {
        return store;
    }

    private static final class WriteFailure extends RuntimeException {
        private WriteFailure(SQLException failure) { super(failure); }
    }

    <T> T write(VisionPluginEventStore.LockedWork<T> operation) throws SQLException {
        try {
            return writes.obtain().execute(status -> {
                try {
                    return store.withSequenceLock(operation);
                } catch (SQLException failure) {
                    throw new WriteFailure(failure);
                }
            });
        } catch (WriteFailure failure) {
            throw (SQLException) failure.getCause();
        } catch (TransactionException | DataAccessException failure) {
            if (failure instanceof TransactionSystemException system && system.getApplicationException() != null) {
                var primary = system.getApplicationException();
                if (primary instanceof WriteFailure) primary = primary.getCause();
                primary.addSuppressed(system.getCause() == null ? system : system.getCause());
                if (primary instanceof SQLException sql) throw sql;
                if (primary instanceof RuntimeException runtime) throw runtime;
            }
            if (failure.getCause() instanceof SQLException sql) throw sql;
            throw failure;
        }
    }

    public record Scope(String site, String task, String execution, String detector, long attempt) {}
    public record Event(String id, String canonical, String digest) {}
    public record Receipt(long cursor, String id, String digest, long at) {}
    public record Delivery(long cursor, String task, String execution, String detector, String id) {}
    public record Summary(String cursor, String eventId, String execution, String detector, long at) {}
    public record Window(List<Summary> items, String next, boolean more) {}
    public record Evidence(String execution, String id, String payload) {}

    public static final class Rejection extends RuntimeException {
        private final int status;
        private Rejection(String code, int status) { super(code); this.status = status; }
        public int status() { return status; }
    }

    public void open(Scope scope, long lease, Clock clock) throws SQLException {
        write(rows -> {
            open(rows, scope, lease, clock.millis());
            return null;
        });
    }

    private static void open(Locked rows, Scope scope, long lease, long now) throws SQLException {
        if (lease <= now || lease - now > MAX_LEASE_MS) throw new Rejection("INVALID_LEASE", 400);
        var current = rows.state(scope.site, scope.execution);
        if (current == null) {
            rows.start(scope.site, scope.execution, scope.task, scope.detector, scope.attempt, lease);
            return;
        }
        sameScope(scope, current);
        if (!current.active() || scope.attempt < current.attempt() || (scope.attempt == current.attempt()
            && (current.expires() <= now || lease < current.expires()))) throw new Rejection("STALE_EXECUTION", 409);
        rows.renew(scope.site, scope.execution, scope.attempt, lease);
    }

    private static void sameScope(Scope scope, VisionPluginEventStore.State current) {
        if (!current.task().equals(scope.task) || !current.detector().equals(scope.detector)) {
            throw new Rejection("BINDING_MISMATCH", 403);
        }
    }

    public void stop(Scope scope) throws SQLException {
        write(rows -> {
            var state = rows.state(scope.site, scope.execution);
            if (state == null || state.attempt() != scope.attempt) throw new Rejection("STALE_EXECUTION", 409);
            sameScope(scope, state);
            rows.stop(scope.site, scope.execution);
            return null;
        });
    }

    public Receipt append(Scope scope, Event event, Clock clock) throws SQLException {
        return write(rows -> append(rows, scope, event, clock.millis()));
    }

    private static Receipt append(Locked rows, Scope scope, Event event, long now) throws SQLException {
        var state = rows.state(scope.site, scope.execution);
        if (state == null || !state.active() || state.attempt() != scope.attempt || state.expires() <= now) {
            throw new Rejection("STALE_EXECUTION", 409);
        }
        sameScope(scope, state);
        var prior = rows.accepted(scope.site, scope.execution, event.id);
        if (prior != null) {
            if (!event.digest.equals(prior.digest())) throw new Rejection("EVENT_CONFLICT", 409);
            return new Receipt(prior.cursor(), event.id, event.digest, prior.at());
        }
        long cursor = rows.nextCursor();
        rows.insertEvent(cursor, scope.site, scope.execution, scope.task, scope.detector, event.id, scope.attempt,
            now, event.digest, event.canonical);
        rows.enqueue(cursor, scope.site);
        return new Receipt(cursor, event.id, event.digest, now);
    }

    public List<Delivery> outbox(String site, long after, int limit) throws SQLException {
        return store.outbox(site, after, limit).stream()
            .map(r -> new Delivery(r.cursor(), r.task(), r.execution(), r.detector(), r.eventId())).toList();
    }

    public Window window(String site, String task, long after, int limit) throws SQLException {
        var page = store.window(site, task, after, limit);
        var items = page.items().stream().map(r -> new Summary(Long.toString(r.cursor()), r.eventId(),
            r.execution(), r.detector(), r.at())).toList();
        return new Window(items, items.isEmpty() ? Long.toString(after) : items.get(items.size() - 1).cursor(), page.more());
    }

    public Evidence evidence(String site, String task, long cursor) throws SQLException {
        var r = store.evidence(site, task, cursor);
        return r == null ? null : new Evidence(r.execution(), r.id(), r.payload());
    }

    public record Profile(String plugin, String version, String bundle, String profile, String detector) {}

    private static Profile profile(VisionPluginEventStore.Pin pin) {
        return new Profile(pin.plugin(), pin.version(), pin.bundle(), pin.profile(), pin.detector());
    }

    private static boolean matches(VisionPluginEventStore.NativeTask task, String type, String site, long owner) {
        return type.equals(task.type()) && "USER".equals(task.ownerType())
            && Long.toString(owner).equals(task.owner()) && site.equals(task.site());
    }

    public boolean mayRead(String type, String site, long owner, String task) throws SQLException {
        return store.owned(site, owner, task, type);
    }

    public void bind(String type, String site, long owner, String task, Profile approved,
                     Consumer<Profile> validate, Supplier<? extends RuntimeException> denied) throws SQLException {
        write(rows -> {
            var current = rows.nativeTask(task);
            if (current == null || !matches(current, type, site, owner)
                || !("SCHEDULED".equals(current.state()) || "RUNNING".equals(current.state()))) throw denied.get();
            var pin = rows.pin(site, task);
            if (pin == null) {
                rows.bind(site, task, new VisionPluginEventStore.Pin(owner, approved.plugin, approved.version,
                    approved.bundle, approved.profile, approved.detector));
            } else {
                var pinned = profile(pin);
                validate.accept(pinned);
                if (pin.owner() != owner || !pinned.equals(approved)) throw denied.get();
            }
            return null;
        });
    }

    public Receipt submit(String type, String site, String task, String execution, long attempt, String token, Clock clock,
                          Consumer<Profile> validate, Function<String, Event> parse,
                          Supplier<? extends RuntimeException> denied) throws SQLException {
        return write(rows -> {
            var current = rows.nativeTask(task);
            var pin = rows.pin(site, task);
            if (pin == null) throw denied.get();
            validate.accept(profile(pin));
            if (current == null || !matches(current, type, site, pin.owner()) || !"RUNNING".equals(current.state())) throw denied.get();
            Locked.ClaimCheck claim = (schedule, state, generation, saved) -> schedule == current.schedule()
                && "RUNNING".equals(state) && generation == attempt && saved != null
                && MessageDigest.isEqual(saved.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8));
            long lease = currentLease(rows, execution, task, claim, clock, denied);
            long now = clock.millis();
            if (lease <= now || lease - now > MAX_LEASE_MS) throw denied.get();
            var scope = new Scope(site, task, execution, pin.detector(), attempt);
            var event = parse.apply(pin.detector());
            open(rows, scope, lease, now);
            var receipt = append(rows, scope, event, now);
            // Expiry while processing invalidates both the execution renewal and event/outbox writes.
            long expiry = currentLease(rows, execution, task, claim, clock, denied);
            if (expiry != lease || expiry <= clock.millis()) throw denied.get();
            return receipt;
        });
    }

    private static long currentLease(Locked rows, String execution, String task, Locked.ClaimCheck claim, Clock clock,
                                     Supplier<? extends RuntimeException> denied) throws SQLException {
        var lease = rows.lease(execution, task, claim);
        if (lease == null) throw denied.get();
        var offsets = clock.getZone().getRules().getValidOffsets(lease);
        if (offsets.size() != 1) throw denied.get();
        return lease.toInstant(offsets.get(0)).toEpochMilli();
    }
}
