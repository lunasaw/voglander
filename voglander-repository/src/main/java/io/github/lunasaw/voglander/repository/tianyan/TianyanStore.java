package io.github.lunasaw.voglander.repository.tianyan;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** SQL facts for the isolated synthetic workspace; tenant key is always explicit. */
@Repository
@ConditionalOnProperty(prefix = "voglander.tianyan", name = "enabled", havingValue = "true")
public class TianyanStore {
    public record Actor(String secret, long head, long seeded, long createdAt) {}
    public record Event(String id, String region, String camera, String kind, String title,
                        long occurred, long received, String evidence, long revision) {}
    public record EventIdentity(String event, String region, String camera, long revision, boolean removed) {}
    public record EventReceipt(String digest, String event, long revision, boolean removed) {}
    public record Task(String owner, String id, String digest, String type, String target, String region, String version,
                       String cameras, String state, String cleanup, long fence, long revision, long step, long window,
                       String child, long created, long updated, String regionPath) {}
    public record Observation(String id, String task, long step, String kind, String camera, long observed, long received,
                              String evidence, long revision) {}
    public record Evidence(String id, String camera, long capture, long expiry) {}
    public record Feed(long seq, String type, String payload) {}
    public record Grant(String owner, String evidence, String kind, long expiry) {}

    private final JdbcTemplate db;

    public TianyanStore(JdbcTemplate db) {
        this.db = db;
    }

    public Actor actor(String owner) {
        return one(db.query("SELECT cursor_secret,feed_head,seeded,created_ms FROM ty_actor WHERE owner_id=?",
            (r,n) -> new Actor(r.getString(1),r.getLong(2),r.getLong(3),r.getLong(4)),owner));
    }

    public void addActor(String owner, String secret, long now) {
        // SQLite takes the writer lock before evaluating this statement, so parallel cold starts
        // see the committed actor without relying on driver-specific constraint error translation.
        db.update("""
            INSERT INTO ty_actor (owner_id,cursor_secret,feed_head,seeded,created_ms)
            SELECT ?,?,0,0,? WHERE NOT EXISTS (SELECT 1 FROM ty_actor WHERE owner_id=?)
            """,owner,secret,now,owner);
    }

    public boolean startSeed(String owner) {
        return db.update("UPDATE ty_actor SET seeded=1 WHERE owner_id=? AND seeded=0",owner)==1;
    }

    /** Takes the actor's write lock as the first statement, including on SQLite. */
    public boolean lockActor(String owner) {
        return db.update("UPDATE ty_actor SET feed_head=feed_head WHERE owner_id=?",owner)==1;
    }

    public boolean saveNeighbor(String owner) {
        return db.update("UPDATE ty_actor SET seeded=2 WHERE owner_id=? AND seeded=1",owner)==1;
    }

    public List<String> dueNeighbors(long at) {
        return db.query("SELECT owner_id FROM ty_actor WHERE seeded=1 AND created_ms<=? ORDER BY created_ms LIMIT 32",
            (r,n)->r.getString(1),at);
    }

    public List<Event> events(String owner, long floor, long ceil) {
        return db.query("""
            SELECT event_id,region_code,camera_id,kind,title,occurred_ms,received_ms,evidence_id,revision
            FROM ty_event WHERE owner_id=? AND occurred_ms>=? AND occurred_ms<=? ORDER BY occurred_ms DESC,event_id DESC
            """,(r,n)->new Event(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getLong(6),
                r.getLong(7),r.getString(8),r.getLong(9)),owner,floor,ceil);
    }

    /** Portable, bounded scan of the event keyset. Geographic labels are matched above this layer. */
    public List<Event> eventBatch(String owner,long floor,long ceil,String kind,long before,String beforeId,int limit) {
        var args=new java.util.ArrayList<Object>();
        args.add(owner);
        args.add(floor);
        args.add(Math.min(ceil,before));
        String sql="""
            SELECT event_id,region_code,camera_id,kind,title,occurred_ms,received_ms,evidence_id,revision
            FROM ty_event WHERE owner_id=? AND occurred_ms>=? AND occurred_ms<=?
            """;
        if(kind!=null) {
            sql+=" AND kind=?";
            args.add(kind);
        }
        if(before<=ceil) {
            sql+=" AND (occurred_ms<? OR (occurred_ms=? AND event_id<?))";
            args.add(before);
            args.add(before);
            args.add(beforeId);
        }
        sql+=" ORDER BY occurred_ms DESC,event_id DESC LIMIT ?";
        args.add(limit);
        return db.query(sql,(r,n)->new Event(r.getString(1),r.getString(2),r.getString(3),r.getString(4),
            r.getString(5),r.getLong(6),r.getLong(7),r.getString(8),r.getLong(9)),args.toArray());
    }

    public boolean eventExists(String owner,String id) {
        return one(db.query("SELECT event_id FROM ty_event WHERE owner_id=? AND event_id=?",
            (r,n)->r.getString(1),owner,id))!=null;
    }

    public void addEvent(String owner, Event e) {
        db.update("""
            INSERT INTO ty_event(owner_id,event_id,region_code,camera_id,kind,title,occurred_ms,received_ms,evidence_id,revision)
            VALUES (?,?,?,?,?,?,?,?,?,?)
            """,owner,e.id,e.region,e.camera,e.kind,e.title,e.occurred,e.received,e.evidence,e.revision);
    }

    public EventIdentity eventIdentity(String owner,String source,String ref) {
        return one(db.query("""
            SELECT event_id,region_code,camera_id,revision,removed FROM ty_event_source_state
            WHERE owner_id=? AND source_code=? AND source_ref=?
            """,(r,n)->new EventIdentity(r.getString(1),r.getString(2),r.getString(3),r.getLong(4),r.getInt(5)!=0),
            owner,source,ref));
    }

    public void addEventIdentity(String owner,String source,String ref,EventIdentity fact) {
        db.update("""
            INSERT INTO ty_event_source_state(owner_id,source_code,source_ref,event_id,region_code,camera_id,revision,removed)
            VALUES (?,?,?,?,?,?,?,?)
            """,owner,source,ref,fact.event(),fact.region(),fact.camera(),fact.revision(),fact.removed()?1:0);
    }

    public boolean advanceEventIdentity(String owner,String source,String ref,long prior,long next,boolean removed) {
        return db.update("""
            UPDATE ty_event_source_state SET revision=?,removed=?
            WHERE owner_id=? AND source_code=? AND source_ref=? AND revision=? AND removed=0
            """,next,removed?1:0,owner,source,ref,prior)==1;
    }

    public boolean correctEvent(String owner,Event e,long prior) {
        return db.update("""
            UPDATE ty_event SET kind=?,title=?,occurred_ms=?,received_ms=?,revision=?
            WHERE owner_id=? AND event_id=? AND revision=?
            """,e.kind(),e.title(),e.occurred(),e.received(),e.revision(),owner,e.id(),prior)==1;
    }

    public boolean retractEvent(String owner,String id,long prior) {
        return db.update("DELETE FROM ty_event WHERE owner_id=? AND event_id=? AND revision=?",owner,id,prior)==1;
    }

    public EventReceipt eventReceipt(String owner,String source,String keyDigest) {
        return one(db.query("""
            SELECT request_digest,event_id,revision,removed FROM ty_event_command_receipt
            WHERE owner_id=? AND source_code=? AND key_digest=?
            """,(r,n)->new EventReceipt(r.getString(1),r.getString(2),r.getLong(3),r.getInt(4)!=0),
            owner,source,keyDigest));
    }

    public void addEventReceipt(String owner,String source,String keyDigest,EventReceipt receipt) {
        db.update("""
            INSERT INTO ty_event_command_receipt(owner_id,source_code,key_digest,request_digest,event_id,revision,removed)
            VALUES (?,?,?,?,?,?,?)
            """,owner,source,keyDigest,receipt.digest(),receipt.event(),receipt.revision(),receipt.removed()?1:0);
    }

    public void addFixtureProfile(String owner,String task,String profile) {
        db.update("INSERT INTO ty_task_fixture_profile(owner_id,task_id,profile) VALUES (?,?,?)",owner,task,profile);
    }

    public String fixtureProfile(String owner,String task) {
        return one(db.query("SELECT profile FROM ty_task_fixture_profile WHERE owner_id=? AND task_id=?",
            (r,n)->r.getString(1),owner,task));
    }

    public Task task(String owner, String id) {
        return one(db.query("SELECT t.*, s.region_path FROM ty_track_task t LEFT JOIN ty_task_region_snapshot s ON s.owner_id=t.owner_id AND s.task_id=t.task_id WHERE t.owner_id=? AND t.task_id=?", TianyanStore::task,owner,id));
    }

    public List<Task> tasks(String owner, String state, long beforeMs, String beforeId, int limit) {
        return db.query("""
            SELECT t.*, s.region_path FROM ty_track_task t LEFT JOIN ty_task_region_snapshot s ON s.owner_id=t.owner_id AND s.task_id=t.task_id WHERE t.owner_id=? AND (state=? OR ?='ALL')
            AND (updated_ms<? OR (updated_ms=? AND t.task_id<?))
            ORDER BY updated_ms DESC,t.task_id DESC LIMIT ?
            """,TianyanStore::task,owner,state,state,beforeMs,beforeMs,beforeId,limit);
    }

    public int activeCount(String owner) {
        return db.queryForObject("SELECT COUNT(*) FROM ty_track_task WHERE owner_id=? AND state IN ('STARTING','RUNNING')",
            Integer.class,owner);
    }

    public List<Task> active() {
        return db.query("SELECT t.*, s.region_path FROM ty_track_task t LEFT JOIN ty_task_region_snapshot s ON s.owner_id=t.owner_id AND s.task_id=t.task_id WHERE state IN ('STARTING','RUNNING','STOPPING') "
            + "ORDER BY updated_ms,t.owner_id,t.task_id LIMIT 64",TianyanStore::task);
    }

    private static Task task(ResultSet r,int n) throws SQLException {
        return new Task(r.getString("owner_id"),r.getString("task_id"),r.getString("request_digest"),r.getString("target_type"),
            r.getString("target_ref"),r.getString("region_code"),r.getString("region_version"),r.getString("camera_ids"),
            r.getString("state"),r.getString("cleanup_state"),r.getLong("fence"),r.getLong("revision"),
            r.getLong("next_step"),r.getLong("window_num"),r.getString("window_id"),r.getLong("created_ms"),r.getLong("updated_ms"),r.getString("region_path"));
    }

    public void addTask(Task t) {
        db.update("""
            INSERT INTO ty_track_task(owner_id,task_id,request_digest,target_type,target_ref,region_code,region_version,camera_ids,
                state,cleanup_state,fence,revision,next_step,window_num,window_id,created_ms,updated_ms)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,t.owner,t.id,t.digest,t.type,t.target,t.region,t.version,t.cameras,t.state,t.cleanup,t.fence,t.revision,t.step,
            t.window,t.child,t.created,t.updated);
        if (t.regionPath()!=null) {
            db.update("INSERT INTO ty_task_region_snapshot(owner_id,task_id,region_path) VALUES(?,?,?)",
                t.owner(),t.id(),t.regionPath());
        }
    }

    public boolean attachWindow(Task t, String child, long now) {
        return db.update("""
            UPDATE ty_track_task SET window_id=?,state='RUNNING',revision=revision+1,updated_ms=?
            WHERE owner_id=? AND task_id=? AND fence=? AND revision=? AND state IN ('STARTING','RUNNING') AND window_id IS NULL
            """,child,now,t.owner,t.id,t.fence,t.revision)==1;
    }

    public boolean advanceWindow(Task t, long now) {
        return db.update("""
            UPDATE ty_track_task SET window_id=NULL,window_num=window_num+1,revision=revision+1,updated_ms=?
            WHERE owner_id=? AND task_id=? AND fence=? AND revision=? AND window_id=? AND state='RUNNING'
            """,now,t.owner,t.id,t.fence,t.revision,t.child)==1;
    }

    public boolean stopTask(Task t, long now) {
        return db.update("""
            UPDATE ty_track_task SET state='STOPPING',cleanup_state='PENDING',fence=fence+1,revision=revision+1,updated_ms=?
            WHERE owner_id=? AND task_id=? AND revision=? AND state IN ('STARTING','RUNNING')
            """,now,t.owner,t.id,t.revision)==1;
    }

    public boolean clean(Task t,String terminal,long now) {
        return db.update("""
            UPDATE ty_track_task SET state=?,cleanup_state='DONE',window_id=NULL,revision=revision+1,updated_ms=?
            WHERE owner_id=? AND task_id=? AND fence=? AND revision=? AND state='STOPPING'
            """,terminal,now,t.owner,t.id,t.fence,t.revision)==1;
    }

    /** Guards admission against stop, late writes, duplicate completions, and previous windows. */
    public boolean admitObservation(Task t, String child, long expectedFence, long now) {
        return db.update("""
            UPDATE ty_track_task SET next_step=next_step+1,revision=revision+1,updated_ms=?
            WHERE owner_id=? AND task_id=? AND window_id=? AND fence=? AND revision=? AND state='RUNNING'
            """,now,t.owner,t.id,child,expectedFence,t.revision)==1;
    }

    public List<Observation> observations(String owner,String task,long from,long to,long beforeMs,String beforeId,int limit) {
        return db.query("""
            SELECT * FROM ty_observation WHERE owner_id=? AND task_id=? AND observed_ms>=? AND observed_ms<=?
            AND (observed_ms<? OR (observed_ms=? AND observation_id<?))
            ORDER BY observed_ms DESC,observation_id DESC LIMIT ?
            """,TianyanStore::observation,owner,task,from,to,beforeMs,beforeMs,beforeId,limit);
    }

    private static Observation observation(ResultSet r,int n) throws SQLException {
        return new Observation(r.getString("observation_id"),r.getString("task_id"),r.getLong("step_no"),r.getString("kind"),
            r.getString("camera_id"),r.getLong("observed_ms"),r.getLong("received_ms"),r.getString("evidence_id"),r.getLong("revision"));
    }

    public Observation observation(String owner,String task,String id) {
        return one(db.query("SELECT * FROM ty_observation WHERE owner_id=? AND task_id=? AND observation_id=?",
            TianyanStore::observation,owner,task,id));
    }

    public Observation latestHit(String owner,String task,String camera) {
        return one(db.query("""
            SELECT * FROM ty_observation WHERE owner_id=? AND task_id=? AND kind='HIT' AND (camera_id=? OR ?='ALL')
            ORDER BY observed_ms DESC,observation_id DESC LIMIT 1
            """,TianyanStore::observation,owner,task,camera,camera));
    }

    public Observation latestEvidence(String owner,String task,String camera,long now) {
        return one(db.query("""
            SELECT o.* FROM ty_observation o JOIN ty_evidence e ON e.owner_id=o.owner_id AND e.evidence_id=o.evidence_id
            WHERE o.owner_id=? AND o.task_id=? AND o.camera_id=? AND e.expire_ms>?
            ORDER BY o.observed_ms DESC,o.observation_id DESC LIMIT 1
            """,TianyanStore::observation,owner,task,camera,now));
    }

    public void addObservation(String owner, Observation o) {
        db.update("""
            INSERT INTO ty_observation(owner_id,task_id,observation_id,step_no,kind,camera_id,observed_ms,received_ms,evidence_id,revision)
            VALUES (?,?,?,?,?,?,?,?,?,?)
            """,owner,o.task,o.id,o.step,o.kind,o.camera,o.observed,o.received,o.evidence,o.revision);
    }

    public void addEvidence(String owner,Evidence e) {
        db.update("INSERT INTO ty_evidence(owner_id,evidence_id,camera_id,capture_ms,expire_ms) VALUES (?,?,?,?,?)",
            owner,e.id,e.camera,e.capture,e.expiry);
    }

    public Evidence evidence(String owner,String id) {
        return one(db.query("SELECT evidence_id,camera_id,capture_ms,expire_ms FROM ty_evidence WHERE owner_id=? AND evidence_id=?",
            (r,n)->new Evidence(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4)),owner,id));
    }

    public void bindFixtureAsset(String owner,String evidence,String code) {
        db.update("INSERT INTO ty_evidence_fixture_asset(owner_id,evidence_id,asset_code) VALUES (?,?,?)",owner,evidence,code);
    }

    public String fixtureAsset(String owner,String evidence) {
        return one(db.query("SELECT asset_code FROM ty_evidence_fixture_asset WHERE owner_id=? AND evidence_id=?",
            (r,n)->r.getString(1),owner,evidence));
    }

    /** Call in the same transaction as the domain write; one locked actor head orders committed publication. */
    public void publish(String owner,String task,String type,String json,long now) {
        db.update("UPDATE ty_actor SET feed_head=feed_head+1 WHERE owner_id=?",owner);
        db.update("""
            INSERT INTO ty_feed(owner_id,seq,task_id,event_type,payload,published_ms)
            SELECT owner_id,feed_head,?,?,?,? FROM ty_actor WHERE owner_id=?
            """,task,type,json,now,owner);
    }

    public long feedFloor(String owner,long fallback) {
        Long current = db.queryForObject("SELECT MIN(seq) FROM ty_feed WHERE owner_id=?",Long.class,owner);
        return current==null?fallback:current;
    }

    public void purgeFeed(long before) {
        // Demo workload is intentionally bounded by the actor/task allowlist; no deletion of domain history.
        db.update("DELETE FROM ty_feed WHERE published_ms<?",before);
    }

    public List<Feed> feed(String owner,String task,long after,long ceiling,int limit) {
        return db.query("""
            SELECT seq,event_type,payload FROM ty_feed WHERE owner_id=? AND seq>? AND seq<=?
            AND (task_id=? OR ?='WORKSPACE') ORDER BY seq LIMIT ?
            """,(r,n)->new Feed(r.getLong(1),r.getString(2),r.getString(3)),owner,after,ceiling,task,task,limit);
    }

    public void addGrant(String ticket,Grant g) {
        db.update("INSERT INTO ty_media_grant(ticket,owner_id,evidence_id,media_kind,expire_ms) VALUES (?,?,?,?,?)",
            ticket,g.owner,g.evidence,g.kind,g.expiry);
    }

    public Grant grant(String ticket) {
        return one(db.query("SELECT owner_id,evidence_id,media_kind,expire_ms FROM ty_media_grant WHERE ticket=?",
            (r,n)->new Grant(r.getString(1),r.getString(2),r.getString(3),r.getLong(4)),ticket));
    }

    public void purgeGrants(long now) {
        db.update("DELETE FROM ty_media_grant WHERE expire_ms<=?",now);
    }

    private static <T> T one(List<T> rows) { return rows.isEmpty()?null:rows.get(0); }
}
