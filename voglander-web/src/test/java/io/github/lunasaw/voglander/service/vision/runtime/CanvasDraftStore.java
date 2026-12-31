package io.github.lunasaw.voglander.service.vision.runtime;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateDraftManager;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateDraftMapper;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

/** In-memory store at the mapper boundary. Only the owner can read or compare-and-set a draft. */
final class CanvasDraftStore extends AbstractPlatformTransactionManager implements VisionTemplateDraftMapper {
    private final Map<String, Row> rows = new HashMap<>();
    private final Map<String, String> keys = new HashMap<>();

    private final ReentrantLock writer = new ReentrantLock();
    private final ThreadLocal<Map<String, Row>> staged = new ThreadLocal<>();
    private final ThreadLocal<Map<String, String>> requests = new ThreadLocal<>();
    boolean failLayout;

    VisionTemplateDraftManager transactional(VisionTemplateDraftManager manager) {
        var advice = new TransactionInterceptor();
        advice.setTransactionManager(this);
        advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(manager);
        proxy.addAdvice(advice);
        return (VisionTemplateDraftManager) proxy.getProxy();
    }

    @Override protected Object doGetTransaction() { return new Object(); }
    @Override protected void doBegin(Object tx, TransactionDefinition definition) {
        writer.lock();
        staged.set(new HashMap<>(rows));
        requests.set(new HashMap<>(keys));
    }

    @Override protected synchronized void doCommit(DefaultTransactionStatus status) {
        rows.putAll(staged.get());
        keys.putAll(requests.get());
    }

    @Override protected void doRollback(DefaultTransactionStatus status) { }
    @Override protected void doCleanupAfterCompletion(Object tx) {
        staged.remove();
        requests.remove();
        writer.unlock();
    }

    private Map<String, Row> visible() {
        return staged.get() == null ? rows : staged.get();
    }

    @Override public synchronized Row get(long owner, String id) {
        return owner == 1 ? visible().get(id) : null;
    }

    // Simulate a damaged persisted graph without changing the owner's version or layout.
    synchronized void replaceGraph(String id, String graph) {
        Row row = rows.get(id);
        rows.put(id, new Row(id, row.templateId(), row.sourceReleaseId(), row.mode(), row.revision(), row.version(),
            row.state(), graph, row.validationDigest(), row.trialJson(), row.trialDigest(),
            row.publishedReleaseId(), row.layoutJson()));
    }

    @Override public synchronized Row replay(long owner, String digest) {
        return get(owner, requests.get().get(digest));
    }

    @Override public synchronized long count(long owner) {
        return page(owner, 0, Integer.MAX_VALUE).size();
    }

    @Override public synchronized List<Row> page(long owner, long offset, int size) {
        return visible().values().stream().filter(row -> owner == 1 && row.publishedReleaseId() == null)
            .skip(offset).limit(size).toList();
    }

    @Override public synchronized int occupied(String id) {
        return visible().values().stream().anyMatch(row -> id.equals(row.templateId())) ? 1 : 0;
    }

    @Override public synchronized int create(long owner, String id, String digest, String template, String source,
        String mode, int revision, String graph, LocalDateTime now) {
        if (owner != 1 || requests.get().putIfAbsent(digest, id) != null) return 0;
        staged.get().put(id, new Row(id, template, source, mode, revision, 1, "DRAFT", graph, null, null, null, null, null));
        return 1;
    }

    private int update(long owner, String id, int version, String state, String graph, String validation,
        String trial, String digest, String release) {
        Row row = get(owner, id);
        if (row == null || version != row.version() || row.publishedReleaseId() != null) return 0;
        staged.get().put(id, new Row(id, row.templateId(), row.sourceReleaseId(), row.mode(), row.revision(), version + 1,
            state, graph == null ? row.graphJson() : graph, validation, trial, digest, release, row.layoutJson()));
        return 1;
    }

    @Override public synchronized int save(long owner, String id, int version, String graph, LocalDateTime now) {
        return update(owner, id, version, "DRAFT", graph, null, null, null, null);
    }

    @Override public synchronized int validate(long owner, String id, int version, String digest, LocalDateTime now) {
        return update(owner, id, version, "VALIDATED", null, digest, null, null, null);
    }

    @Override public synchronized int trial(long owner, String id, int version, String validation,
        String trial, String digest, String state, LocalDateTime now) {
        Row row = get(owner, id);
        if (!"VALIDATED".equals(row.state()) || !validation.equals(row.validationDigest())) return 0;
        return update(owner, id, version, state, null, validation, trial, digest, null);
    }

    @Override public synchronized int publish(long owner, String id, int version, String validation,
        String trial, String release, LocalDateTime now) {
        Row row = get(owner, id);
        if (!"TESTED".equals(row.state()) || !validation.equals(row.validationDigest()) || !trial.equals(row.trialDigest())) {
            return 0;
        }
        return update(owner, id, version, "PUBLISHED", null, validation, row.trialJson(), trial, release);
    }

    @Override public synchronized String layoutForRelease(String release) {
        return visible().values().stream().filter(row -> release.equals(row.publishedReleaseId())).findFirst()
            .map(Row::layoutJson).orElse(null);
    }

    @Override public synchronized int insertLayout(String id, String layout) {
        return visible().get(id).layoutJson() == null ? writeLayout(id, layout) : 0;
    }

    @Override public synchronized int updateLayout(String id, String layout) {
        return visible().get(id).layoutJson() != null ? writeLayout(id, layout) : 0;
    }

    private int writeLayout(String id, String layout) {
        if (failLayout) throw new IllegalStateException("private storage diagnostic");
        Row row = visible().get(id);
        staged.get().put(id, new Row(id, row.templateId(), row.sourceReleaseId(), row.mode(), row.revision(), row.version(),
            row.state(), row.graphJson(), row.validationDigest(), row.trialJson(), row.trialDigest(),
            row.publishedReleaseId(), layout));
        return 1;
    }
}
