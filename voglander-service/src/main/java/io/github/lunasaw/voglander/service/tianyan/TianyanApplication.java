package io.github.lunasaw.voglander.service.tianyan;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.repository.tianyan.TianyanStore;
import io.github.lunasaw.voglander.repository.tianyan.TianyanStore.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnProperty(prefix = "voglander.tianyan", name = "enabled", havingValue = "true")
public class TianyanApplication {
    static final long TWO_SECONDS=2_000L, DAY=86_400_000L;
    private static final SecureRandom CURSOR_NONCE=new SecureRandom();
    private static final Set<String> TASK_STATES=Set.of("ALL","STARTING","RUNNING","STOPPING","STOPPED","FAILED","POLICY_REVOKED");
    private final TianyanStore store;
    private final TransactionTemplate tx;
    private final TianyanActors actors;
    private final boolean fixedFixture;
    private final TianyanRegionCatalog regions;

    @Autowired
    public TianyanApplication(TianyanStore store,TransactionTemplate tx,TianyanActors actors,
        @Value("${voglander.tianyan.fixed-fixture-enabled:false}") boolean fixedFixture,TianyanRegionCatalog regions) {
        this.store=store;
        this.tx=tx;
        this.actors=actors;
        this.fixedFixture=fixedFixture;
        this.regions=regions;
    }

    public TianyanApplication(TianyanStore store,TransactionTemplate tx,TianyanActors actors,boolean fixedFixture) {
        this(store,tx,actors,fixedFixture,TianyanRegionCatalog.builtIn());
    }

    TianyanApplication(TianyanStore store,TransactionTemplate tx,TianyanActors actors) {
        this(store,tx,actors,false);
    }

    public record CreateTask(String targetType,String targetRef,String regionCode,String regionVersion) {}
    public record Page(List<?> items,String nextCursor) {}
    public record ObservationPage(List<?> items,String nextBefore) {}
    public record Filters(String regionCode,String regionVersion,String kind,Instant from,Instant to,String q,String bbox,Integer limit,String cursor) {}
    public record Cursor(long at,String id) {}
    /** Resolver output is a sealed packaged resource identifier, not an external path. */
    public record Media(String assetId,String kind) {}
    private record Asset(String stem,boolean recording) {}
    public static final class Failure extends RuntimeException {
        public final int status;
        public final String code;
        public Failure(int status,String code,String message) { super(message);this.status=status;this.code=code; }
    }

    public void admit(String owner) {
        if (!actors.allows(owner)) throw missing();
    }

    public void prepare(String owner) {
        admit(owner);
        var source=store.actor(owner);
        if (source==null) {
            try {
                tx.executeWithoutResult(s->store.addActor(owner,newId()+newId(),now()));
            } catch (DuplicateKeyException concurrent) { /* same actor enrolled concurrently */ }
        }
        if (source==null||source.seeded()==0) {
            tx.executeWithoutResult(s->{
                if (!store.startSeed(owner)) return;
                long at=now();
                int i=0;
                for (var cam:TianyanCatalog.CAMERAS) {
                    if(!cam.id().equals("D")) seedEvent(owner,cam,at-(i++)*2_000L);
                }
            });
        }
    }

    private void seedEvent(String owner,TianyanCatalog.Camera cam,long at) {
        String id=newId(), evidence=newId();
        store.addEvidence(owner,new Evidence(evidence,cam.id(),at,at+DAY));
        var e=new Event(id,cam.region(),cam.id(),"DEMO_SIGHTING","合成事件 · "+cam.id(),at,now(),evidence,1L);
        store.addEvent(owner,e);
        feed(owner,null,"event.upsert",id,1,eventView(e));
    }

    void publishNeighbors() {
        // One fixture-only neighbor event, delivered after the 60s workspace quiet window.
        for (String owner:store.dueNeighbors(now()-70_000L)) {
            tx.executeWithoutResult(s->{
                if(store.saveNeighbor(owner)&&actors.allows(owner)) seedEvent(owner,TianyanCatalog.camera("D"),now());
            });
        }
    }

    public Page regions(String owner,String parent,String q,String version,Integer limit,String cursor) {
        prepare(owner); version(version);
        if(parent!=null&&regions.region(parent)==null) throw missing();
        String needle=normalized(q);
        String scope="regions:"+parent+":"+needle;
        var after=historyCursor(owner,scope,cursor);
        var result=regions.children(parent).stream()
            .filter(r->r.code().contains(needle)||r.label().toLowerCase(Locale.ROOT).contains(needle))
            .filter(r->cursor==null||r.code().compareTo(after.id())>0)
            .sorted(Comparator.comparing(TianyanCatalog.Region::code)).toList();
        int count=Math.min(limit(limit,50), result.size());
        return new Page(result.subList(0,count),result.size()>count?pageCursor(owner,scope,0,result.get(count-1).code()):null);
    }

    public Page neighbors(String owner,String current,String version) {
        prepare(owner);version(version);
        if(regions.region(current)==null) throw missing();
        return new Page(TianyanCatalog.neighbors(current).stream().map(r->regions.region(r.code())).toList(),null);
    }

    public Page events(String owner,Filters filters) {
        var query=eventQuery(owner,filters);
        int size=limit(filters.limit,50);
        String scope=filterScope("events",filters);
        var cursor=historyCursor(owner,scope,filters.cursor);
        var page=new ArrayList<Event>(size+1);
        // Stop at the extra matching row. Never materialize the full time range for a page.
        scanEvents(owner,query,cursor,e->{page.add(e);return page.size()<=size;});
        int count=Math.min(size,page.size());
        Event tail=count==0?null:page.get(count-1);
        return new Page(page.subList(0,count).stream().map(TianyanApplication::eventView).toList(),
            page.size()>size?pageCursor(owner,scope,tail.occurred(),tail.id()):null);
    }

    public Map<String,Object> aggregates(String owner,Filters filters) {
        var query=eventQuery(owner,filters);
        String parent=filters.regionCode;
        var buckets=new LinkedHashMap<String,Integer>();
        scanEvents(owner,query,new Cursor(Long.MAX_VALUE,"~"),event->{
            String code=regions.bucket(parent,event.region());
            if(code!=null) buckets.merge(code,1,Integer::sum);
            return true;
        });
        return fields("items",buckets.entrySet().stream().map(e->fields("regionCode",e.getKey(),
            "label",regions.region(e.getKey()).label(),"count",e.getValue())).toList(),"asOf",iso(now()));
    }

    public Map<String,Object> recentEvidence(String owner,Filters filters) {
        var query=eventQuery(owner,filters);
        int limit=Math.min(5,limit(filters.limit,5));
        var distinct=new LinkedHashMap<String,Event>();
        scanEvents(owner,query,new Cursor(Long.MAX_VALUE,"~"),e->{
            if(e.evidence().isEmpty()||distinct.containsKey(e.camera())) return true;
            var evidence=store.evidence(owner,e.evidence());
            if(evidence!=null&&evidence.expiry()>now()) distinct.put(e.camera(),e);
            return distinct.size()<limit;
        });
        return fields("items",distinct.values().stream().map(TianyanApplication::eventView).toList());
    }

    private record EventQuery(long floor,long ceil,String kind,String region,String text,double[] bounds) {}

    private EventQuery eventQuery(String owner,Filters f) {
        prepare(owner);version(f.regionVersion);
        if(f.regionCode!=null&&regions.region(f.regionCode)==null) throw missing();
        long to=f.to==null?now():f.to.toEpochMilli(),from=f.from==null?to-900_000L:f.from.toEpochMilli();
        range(from,to);
        return new EventQuery(from,to,f.kind,f.regionCode,normalized(f.q),bbox(f.bbox));
    }

    private void scanEvents(String owner,EventQuery q,Cursor before,java.util.function.Predicate<Event> consume) {
        final int batchSize=256;
        for(Cursor key=before;;) {
            var batch=store.eventBatch(owner,q.floor,q.ceil,q.kind,key.at,key.id,batchSize);
            for(Event e:batch) {
                if(!regions.within(q.region,e.region())||q.kind!=null&&!q.kind.equals(e.kind())) continue;
                var camera=TianyanCatalog.camera(e.camera());
                if(camera==null||!withinBox(camera.position(),q.bounds)) continue;
                if(!q.text.isEmpty()&&!(e.title()+camera.name()+regions.region(e.region()).label()
                    +e.camera()+e.region()).toLowerCase(Locale.ROOT).contains(q.text)) continue;
                if(!consume.test(e)) return;
            }
            if(batch.size()<batchSize) return;
            var tail=batch.get(batch.size()-1);
            key=new Cursor(tail.occurred(),tail.id());
        }
    }

    public Map<String,Object> create(String owner,String idempotency,CreateTask request) {
        prepare(owner);key(idempotency);
        if(!actors.runtime()) throw new Failure(503,"TEMPORARILY_UNAVAILABLE","任务运行时未启用");
        if(request==null||request.regionVersion==null) throw bad("需要区域版本");
        if(!("VEHICLE_DEMO".equals(request.targetType)&&"V-01".equals(request.targetRef)
            || "PERSON_DEMO".equals(request.targetType)&&Set.of("P-01","P-02").contains(Objects.toString(request.targetRef,"")))) {
            throw bad("仅接受登记的合成演练对象");
        }
        var cameras=TianyanCatalog.cameras(request.regionCode);
        if(cameras.isEmpty()) throw bad("所选城市没有获准演练机位");
        String id=digest(owner+"\n"+idempotency).substring(0,32);
        String digest=digest(String.join("\n",request.targetType,request.targetRef,request.regionCode,request.regionVersion));
        return tx.execute(s->{
            store.lockActor(owner);
            var old=store.task(owner,id);
            if(old!=null) {
                if(!old.digest().equals(digest)) throw new Failure(409,"IDEMPOTENCY_MISMATCH","同一请求键对应了不同请求");
                return taskView(old,cursor(owner,id,store.actor(owner).head()),false);
            }
            version(request.regionVersion);
            if(store.activeCount(owner)>=6) throw new Failure(429,"QUOTA_EXCEEDED","演练任务数量已达上限");
            long now=now();
            var task=new Task(owner,id,digest,request.targetType,request.targetRef,request.regionCode,request.regionVersion,
                String.join(",",cameras.stream().map(TianyanCatalog.Camera::id).toList()),"STARTING","PENDING",1,1,0,0,null,now,now,
                JSONObject.toJSONString(regions.administrativePath(request.regionCode)));
            store.addTask(task);
            if(fixedFixture&&TianyanFixedFixture.REGION.equals(task.region())) {
                store.addFixtureProfile(owner,id,TianyanFixedFixture.PROFILE);
            }
            notifyTask(task);
            return taskView(task,cursor(owner,id,store.actor(owner).head()),false);
        });
    }

    public Page tasks(String owner,String state,Integer size,String after) {
        prepare(owner);
        String filter=state==null?"ALL":state;
        if(!TASK_STATES.contains(filter)) throw bad("任务状态无效");
        String scope="tasks:"+filter;
        Cursor before=historyCursor(owner,scope,after);
        int limit=limit(size,50);
        var rows=store.tasks(owner,filter,before.at,before.id,limit+1);
        var displayed=rows.subList(0,Math.min(rows.size(),limit));
        var last=displayed.isEmpty()?null:displayed.get(displayed.size()-1);
        return new Page(displayed.stream().map(t->taskView(t,null,false)).toList(),
            rows.size()>limit?pageCursor(owner,scope,last.updated(),last.id()):null);
    }

    public Map<String,Object> task(String owner,String id) {
        prepare(owner);
        return tx.execute(s->{
            // Read published watermark first; snapshots ahead of the watermark are deduplicated by revision.
            long ceiling=store.actor(owner).head();
            return taskView(requireTask(owner,id),cursor(owner,id,ceiling),true);
        });
    }

    public Map<String,Object> stop(String owner,String id,String idempotency) {
        prepare(owner);key(idempotency);
        return tx.execute(s->{
            store.lockActor(owner);
            Task t=requireTask(owner,id);
            if(store.stopTask(t,now())) { t=requireTask(owner,id);notifyTask(t); }
            return taskView(t,cursor(owner,id,store.actor(owner).head()),true);
        });
    }

    public ObservationPage observations(String owner,String id,Instant from,Instant to,Integer size,String before) {
        prepare(owner);requireTask(owner,id);
        long end=to==null?Long.MAX_VALUE:to.toEpochMilli(),start=from==null?0:from.toEpochMilli();
        if(start<0||end<start||(from!=null&&to!=null&&end-start>DAY)) throw bad("时间范围无效");
        String scope="observations:"+id+":"+start+":"+end;
        Cursor c=historyCursor(owner,scope,before);
        int limit=limit(size,50);
        var rows=store.observations(owner,id,start,end,c.at,c.id,limit+1);
        var displayed=rows.subList(0,Math.min(rows.size(),limit));
        var last=displayed.isEmpty()?null:displayed.get(displayed.size()-1);
        return new ObservationPage(displayed.stream().map(TianyanApplication::observationView).toList(),
            rows.size()>limit?pageCursor(owner,scope,last.observed(),last.id()):null);
    }

    public Map<String,Object> openEvidence(String owner,String id,String kind) {
        prepare(owner);
        if(!Set.of("IMAGE","RECORDING").contains(Objects.toString(kind,""))) throw bad("证据类型无效");
        var e=store.evidence(owner,id);
        if(e==null) throw missing();
        long ts=now(), expiry=Math.min(ts+55_000L,e.expiry());
        if(expiry<=ts) return fields("openStatus","EXPIRED","captureAt",iso(e.capture()));
        Asset asset=asset(owner,e);
        if(kind.equals("RECORDING")&&!asset.recording()) return fields("openStatus","NO_RECORDING","captureAt",iso(e.capture()));
        String ticket=newId()+newId();
        store.addGrant(ticket,new Grant(owner,e.id(),kind,expiry));
        return fields("openStatus","READY","mediaUrl","/api/tianyan/v1/media/"+ticket,"expiresAt",iso(expiry),
            "captureAt",iso(e.capture()),"availableFrom",iso(e.capture()),
            "availableTo",iso(e.capture()+(kind.equals("RECORDING")?TWO_SECONDS:0)),
            "contentType",kind.equals("IMAGE")?"image/png":"video/mp4");
    }

    public Media readMedia(String ticket) {
        if(ticket==null||!ticket.matches("[a-f0-9]{64}")) throw missing();
        var grant=store.grant(ticket);
        if(grant==null||grant.expiry()<=now()||!actors.allows(grant.owner())) throw missing();
        var evidence=store.evidence(grant.owner(),grant.evidence());
        if(evidence==null||evidence.expiry()<=now()||TianyanCatalog.camera(evidence.camera())==null) throw missing();
        Asset asset=asset(grant.owner(),evidence);
        if("RECORDING".equals(grant.kind())&&!asset.recording()) throw missing();
        return new Media(asset.stem(),grant.kind());
    }

    private Asset asset(String owner,Evidence evidence) {
        String fixture=store.fixtureAsset(owner,evidence.id());
        if(fixture==null) {
            if(TianyanCatalog.camera(evidence.camera())==null) throw missing();
            return new Asset(evidence.camera(),!"D".equals(evidence.camera()));
        }
        try {
            TianyanFixedFixture.Asset code=TianyanFixedFixture.Asset.valueOf(fixture);
            return new Asset(code.stem(),code.recording());
        } catch(IllegalArgumentException badAsset) {
            throw missing();
        }
    }

    public Task requireTask(String owner,String id) {
        if(id==null||!id.matches("[a-f0-9]{32}")) throw missing();
        var task=store.task(owner,id);
        if(task==null) throw missing();
        return task;
    }

    public record RouteInput(String mode,String key,double fromLng,double fromLat,double toLng,double toLat) {}
    public RouteInput route(String owner,String id,String from,String to) {
        prepare(owner);var task=requireTask(owner,id);
        var a=store.observation(owner,id,from);
        var b=store.observation(owner,id,to);
        if(a==null||b==null) throw missing();
        if(!"HIT".equals(a.kind())||!"HIT".equals(b.kind())||Objects.equals(a.camera(),b.camera())) {
            throw bad("需要两个不同机位的确认命中");
        }
        var pa=TianyanCatalog.camera(a.camera()).position();
        var pb=TianyanCatalog.camera(b.camera()).position();
        String mode=task.type().equals("PERSON_DEMO")?"WALKING":"DRIVING";
        return new RouteInput(mode,digest(id+":"+mode+":"+from+":"+to).substring(0,32),
            pa.longitude(),pa.latitude(),pb.longitude(),pb.latitude());
    }

    void completeSample(String owner,String id,String child,long fence) {
        if(!actors.allows(owner)) return;
        store.lockActor(owner);
        var t=store.task(owner,id);
        if(t==null) return;
        String profile=store.fixtureProfile(owner,id);
        TianyanFixedFixture.Sample fixture=null;
        if(profile!=null) {
            // Treat an unrecognized profile as no source. Never infer a filename or fall over to live data.
            if(!TianyanFixedFixture.PROFILE.equals(profile)) return;
            fixture=TianyanFixedFixture.at(t.step());
            if(fixture==null) return;
        }
        long received=now();
        if(!store.admitObservation(t,child,fence,received)) return;

        var cameras=List.of(t.cameras().split(","));
        int slot=(int)(t.step()%5L);
        String camera=fixture!=null?fixture.camera():slot==3?null:cameras.get((slot==4?0:slot)%cameras.size());
        String kind=fixture!=null?fixture.kind():camera==null?"NO_MATCH":"HIT";
        long occurred=fixture!=null?fixture.observed():received;
        String observation=String.format(Locale.ROOT,"%s-%016x",id,t.step());
        String evidence=camera==null?null:digest(observation).substring(0,32);
        if(evidence!=null) {
            if(!cameras.contains(camera)) throw new IllegalStateException("Synthetic camera not in frozen scope");
            store.addEvidence(owner,new Evidence(evidence,camera,occurred,received+DAY));
            if(fixture!=null) store.bindFixtureAsset(owner,evidence,fixture.asset().name());
        }
        var o=new Observation(observation,id,t.step(),kind,camera,occurred,received,evidence,1);
        store.addObservation(owner,o);
        feed(owner,id,"observation.upsert",o.id(),1,observationView(o));
        notifyTask(store.task(owner,id));
    }

    void notifyTask(Task t) { feed(t.owner(),t.id(),"task.state",t.id(),t.revision(),taskView(t,null,false)); }

    void feed(String owner,String task,String type,String id,long revision,Map<String,Object> payload) {
        var entry=fields("type",type,"entityId",id,"revision",revision,"payload",payload);
        if(task!=null) entry.put("taskId",task);
        store.publish(owner,task,type,JSONObject.toJSONString(entry),now());
    }

    private Map<String,Object> taskView(Task t,String snapshot,boolean expanded) {
        var view=fields("taskId",t.id(),"targetType",t.type(),"targetRef",t.target(),"regionCode",t.region(),
            "regionVersion",t.version(),"state",t.state(),"revision",t.revision(),"collectionHealth",
            t.state().equals("RUNNING")?"HEALTHY":t.state().equals("STARTING")?"STARTING":"INACTIVE",
            "cleanupState",t.cleanup(),"createdAt",iso(t.created()),"updatedAt",iso(t.updated()));
        if(t.regionPath()!=null) {
            var path=com.alibaba.fastjson2.JSON.parseArray(t.regionPath());
            view.put("regionPath",path);
            if(!path.isEmpty()) view.put("regionLabel",path.getJSONObject(path.size()-1).getString("label"));
        }
        if(snapshot!=null) view.put("snapshotCursor",snapshot);
        if(expanded) {
            var last=store.latestHit(t.owner(),t.id(),"ALL");
            view.put("observedLatest",last==null?null:observationView(last));
            var cards=new LinkedHashMap<String,Object>();
            for(String cam:t.cameras().split(",")) {
                var o=store.latestEvidence(t.owner(),t.id(),cam,now());
                if(o!=null) cards.put(cam,observationView(o));
            }
            view.put("lastEvidenceByCamera",cards);
        }
        return view;
    }

    static Map<String,Object> eventView(Event e) {
        var cam=TianyanCatalog.camera(e.camera());
        return fields("eventId",e.id(),"regionCode",e.region(),"cameraId",e.camera(),"cameraName",cam.name(),
            "kind",e.kind(),"title",e.title(),"occurredAt",iso(e.occurred()),"receivedAt",iso(e.received()),
            "evidenceId",e.evidence().isEmpty()?null:e.evidence(),"position",position(cam.position()),"revision",e.revision());
    }

    private static Map<String,Object> observationView(Observation o) {
        var cam=TianyanCatalog.camera(o.camera());
        return fields("observationId",o.id(),"taskId",o.task(),"revision",o.revision(),"kind",o.kind(),
            "cameraId",o.camera(),"cameraName",cam==null?null:cam.name(),"observedAt",iso(o.observed()),
            "receivedAt",iso(o.received()),"evidenceId",o.evidence(),"position",cam==null?null:position(cam.position()));
    }

    private static Map<String,Object> position(TianyanCatalog.Position p) {
        return fields("longitude",p.longitude(),"latitude",p.latitude(),"crs",p.crs());
    }

    public record FeedStart(String scope,long ceiling,long after,boolean reset) {}
    public FeedStart startFeed(String owner,String task,String region,String after) {
        prepare(owner);
        if(task!=null) requireTask(owner,task);
        if(region!=null&&regions.region(region)==null) throw missing();
        String scope=task!=null?task:region==null?"WORKSPACE":"region:"+region;
        long head=store.actor(owner).head();
        if(after==null) return new FeedStart(scope,head,head,false);
        try {
            String validated=unpack(owner,"f:"+scope,after);
            long seq=Long.parseLong(validated,36);
            long min=store.feedFloor(owner,head+1);
            if(seq<min-1||seq>head||head-seq>50_000L) throw bad("游标超出范围");
            return new FeedStart(scope,head,seq,false);
        } catch(RuntimeException bad) {
            return new FeedStart(scope,head,head,true);
        }
    }

    public long feedHead(String owner) { admit(owner); return store.actor(owner).head(); }
    public List<Feed> feedRows(String owner,String scope,long after,long through) {
        admit(owner);
        return store.feed(owner,scope.startsWith("region:")?"WORKSPACE":scope,after,through,128);
    }

    public boolean allowsFeedRow(String scope,JSONObject data) {
        if(!scope.startsWith("region:")) return true;
        var body=data.getJSONObject("payload");
        return String.valueOf(data.get("type")).startsWith("event.")&&body!=null
            &&regions.within(scope.substring("region:".length()),body.getString("regionCode"));
    }

    public String cursor(String owner,String scope,long seq) { return pack(owner,"f:"+scope,Long.toString(seq,36)); }
    private String pageCursor(String owner,String scope,long ts,String id) {return pack(owner,"p:"+scope,ts+":"+id);}
    private Cursor historyCursor(String owner,String scope,String packed) {
        if(packed==null) return new Cursor(Long.MAX_VALUE,"~");
        try {
            String[] value=unpack(owner,"p:"+scope,packed).split(":",2);
            return new Cursor(Long.parseLong(value[0]),value[1]);
        } catch(RuntimeException ex) { throw bad("历史游标无效，请重新载入"); }
    }
    private String pack(String owner,String scope,String body) {
        byte[] nonce=new byte[12];
        CURSOR_NONCE.nextBytes(nonce);
        try {
            var cipher=cursorCipher(Cipher.ENCRYPT_MODE,owner,scope,nonce);
            byte[] encrypted=cipher.doFinal(body.getBytes(StandardCharsets.UTF_8));
            byte[] token=Arrays.copyOf(nonce,nonce.length+encrypted.length);
            System.arraycopy(encrypted,0,token,nonce.length,encrypted.length);
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(token);
        } catch(java.security.GeneralSecurityException ex) { throw new IllegalStateException("Cursor signing is unavailable",ex); }
    }
    private String unpack(String owner,String scope,String packed) {
        if(packed.length()>128) throw bad("游标无效");
        try {
            byte[] token=java.util.Base64.getUrlDecoder().decode(packed);
            if(token.length<29) throw bad("游标无效");
            var cipher=cursorCipher(Cipher.DECRYPT_MODE,owner,scope,Arrays.copyOf(token,12));
            return new String(cipher.doFinal(token,12,token.length-12),StandardCharsets.UTF_8);
        } catch(java.security.GeneralSecurityException|IllegalArgumentException ex) { throw bad("游标无效"); }
    }
    private Cipher cursorCipher(int mode,String owner,String scope,byte[] nonce) throws java.security.GeneralSecurityException {
        var cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode,new SecretKeySpec(HexFormat.of().parseHex(store.actor(owner).secret()),"AES"),
            new GCMParameterSpec(128,nonce));
        cipher.updateAAD(regions.cursorScope(scope).getBytes(StandardCharsets.UTF_8));
        return cipher;
    }
    private static String filterScope(String base,Filters f) {
        return base+":"+digest(String.valueOf(f.regionCode)+"|"+f.regionVersion+"|"+f.kind+"|"+f.from+"|"+f.to+"|"+normalized(f.q)+"|"+f.bbox);
    }
    private static double[] bbox(String raw) {
        if(raw==null) return null;
        try {
            var parts=raw.split(",",-1);
            if(parts.length!=4) throw bad("地图范围无效");
            var values=java.util.Arrays.stream(parts).mapToDouble(Double::parseDouble).toArray();
            if(java.util.Arrays.stream(values).anyMatch(v->!Double.isFinite(v))||values[0]<-180||values[2]>180
                ||values[1]<-90||values[3]>90||values[0]>values[2]||values[1]>values[3]) throw bad("地图范围无效");
            return values;
        } catch(NumberFormatException ex) { throw bad("地图范围无效"); }
    }
    private static boolean withinBox(TianyanCatalog.Position p,double[] box) {
        return box==null||p.longitude()>=box[0]&&p.longitude()<=box[2]&&p.latitude()>=box[1]&&p.latitude()<=box[3];
    }
    private static String normalized(String q) {
        if(q==null) return "";
        if(q.length()>100) throw bad("搜索文字过长");
        return q.trim().toLowerCase(Locale.ROOT);
    }
    private static void range(long a,long b) { if(a<0||b<a||b-a>DAY) throw bad("查询窗口最多 24 小时"); }
    private void version(String v) {
        if(v!=null&&!regions.version().equals(v)) throw new Failure(409,"REGION_VERSION_CHANGED","行政区版本已更改");
    }
    private static int limit(Integer value,int fallback) {
        if(value==null) return fallback;
        if(value<=0||value>200) throw bad("分页范围无效");
        return value;
    }
    private static void key(String key) {
        if(key==null||!key.matches("[!-~]{1,128}")) throw bad("缺少有效的 Idempotency-Key");
    }
    public static Failure missing() { return new Failure(404,"NOT_FOUND","资源不存在"); }
    static Failure bad(String message) { return new Failure(400,"INVALID_REQUEST",message); }
    static long now() {return System.currentTimeMillis();}
    static String iso(long value) {return Instant.ofEpochMilli(value).toString();}
    static String newId() {return UUID.randomUUID().toString().replace("-","");}
    static String digest(String value) {
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}
        catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    public static Map<String,Object> fields(Object... pairs) {
        var m=new LinkedHashMap<String,Object>();
        for(int i=0;i<pairs.length;i+=2) m.put((String)pairs[i],pairs[i+1]);
        return m;
    }
}
