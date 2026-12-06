package io.github.lunasaw.voglander.service.tianyan;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

import io.github.lunasaw.voglander.repository.tianyan.TianyanStore;
import io.github.lunasaw.voglander.repository.tianyan.TianyanStore.Event;
import io.github.lunasaw.voglander.repository.tianyan.TianyanStore.EventIdentity;
import io.github.lunasaw.voglander.repository.tianyan.TianyanStore.EventReceipt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import static io.github.lunasaw.voglander.service.tianyan.TianyanApplication.*;

/** Internal rehearsal boundary. Source bindings are trusted server configuration, never in a payload. */
@Component
@ConditionalOnProperty(prefix = "voglander.tianyan", name = {"enabled","synthetic-event-mutations-enabled"}, havingValue = "true")
class TianyanSyntheticEvents {
    enum Source { FIXTURE_ALPHA, FIXTURE_BETA }
    enum Label { REPORTED, CONFIRMED }
    record Mutation(String sourceRef,long expectedRevision,String camera,Instant occurredAt,Label label) {}
    record Result(String eventId,long revision,boolean removed) {}
    private final TianyanStore store;
    private final TianyanApplication app;
    private final TransactionTemplate tx;
    private final Map<Source,String> owners;

    TianyanSyntheticEvents(TianyanStore store,TianyanApplication app,TransactionTemplate tx,
        @Value("${voglander.tianyan.fixture-alpha-owner:}") String alphaOwner,
        @Value("${voglander.tianyan.fixture-beta-owner:}") String betaOwner) {
        this.store=store;
        this.app=app;
        this.tx=tx;
        owners=Map.of(Source.FIXTURE_ALPHA,ownerBinding(alphaOwner),Source.FIXTURE_BETA,ownerBinding(betaOwner));
    }

    Result upsert(Source source,String requestKey,Mutation body) {
        if(body==null||body.label()==null||body.occurredAt()==null||TianyanCatalog.baseCamera(body.camera())==null)
            throw bad("仅支持已登记的演练机位和事件标签");
        long at;
        try {at=body.occurredAt().toEpochMilli();}
        catch(ArithmeticException invalid) {throw bad("演练事件时间超出范围");}
        return mutate(source,requestKey,body.sourceRef(),body.expectedRevision(),body.camera(),at,body.label());
    }

    Result remove(Source source,String requestKey,String sourceRef,long expectedRevision) {
        return mutate(source,requestKey,sourceRef,expectedRevision,null,0,null);
    }

    private Result mutate(Source source,String requestKey,String ref,long expected,String camera,long at,Label label) {
        String owner=source==null?"":owners.get(source);
        if(owner.isEmpty()) throw missing();
        app.admit(owner);
        if(ref==null||!ref.matches("E-[0-9]{8}")||requestKey==null||!requestKey.matches("EVT-[A-Za-z0-9_-]{8,64}")
            ||expected<0||expected==Long.MAX_VALUE) throw bad("演练事件请求无效");

        boolean remove=label==null;
        String keyDigest=digest(requestKey);
        String requestDigest=digest((remove?"REMOVE":"UPSERT")+"\n"+ref+"\n"+expected+"\n"+camera+"\n"+at+"\n"+label);
        app.prepare(owner);
        return tx.execute(status->{
            store.lockActor(owner);
            String code=source.name();
            EventReceipt receipt=store.eventReceipt(owner,code,keyDigest);
            if(receipt!=null) {
                if(!receipt.digest().equals(requestDigest))
                    throw conflict("IDEMPOTENCY_MISMATCH");
                return new Result(receipt.event(),receipt.revision(),receipt.removed());
            }

            EventIdentity before=store.eventIdentity(owner,code,ref);
            long now=now();
            if(!remove&&(at<now-DAY||at>now)) throw bad("演练事件必须在最近 24 小时内");
            String event,region;
            long revision=expected+1;
            if(before==null) {
                if(remove||expected!=0) throw missing();
                event=newId();
                region=TianyanCatalog.baseCamera(camera).region();
                store.addEventIdentity(owner,code,ref,new EventIdentity(event,region,camera,revision,false));
            } else {
                if(before.removed()||before.revision()!=expected) throw conflict("EVENT_REVISION_CONFLICT");
                if(!remove&&!Objects.equals(camera,before.camera())) throw bad("更正不能更换原始演练机位");
                event=before.event();
                region=before.region();
                if(!store.advanceEventIdentity(owner,code,ref,expected,revision,remove))
                    throw conflict("EVENT_REVISION_CONFLICT");
            }
            if(remove) {
                if(!store.retractEvent(owner,event,expected)) throw conflict("EVENT_REVISION_CONFLICT");
                app.feed(owner,null,"event.remove",event,revision,fields("eventId",event,"regionCode",region));
            } else {
                String title=label==Label.REPORTED?"合成演练 · 机位上报":"合成演练 · 已复核";
                Event entry=new Event(event,region,camera,"DEMO_SIGHTING",title,at,now,"",revision);
                if(before==null) store.addEvent(owner,entry);
                else if(!store.correctEvent(owner,entry,expected)) throw conflict("EVENT_REVISION_CONFLICT");
                app.feed(owner,null,"event.upsert",event,revision,eventView(entry));
            }
            store.addEventReceipt(owner,code,keyDigest,new EventReceipt(requestDigest,event,revision,remove));
            return new Result(event,revision,remove);
        });
    }

    private static String ownerBinding(String owner) {
        if(!owner.isEmpty()&&!owner.matches("[1-9][0-9]{0,18}"))
            throw new IllegalArgumentException("Invalid Tianyan synthetic source binding");
        return owner;
    }

    private static Failure conflict(String code) {
        return new Failure(409,code,"演练事件请求冲突");
    }
}
