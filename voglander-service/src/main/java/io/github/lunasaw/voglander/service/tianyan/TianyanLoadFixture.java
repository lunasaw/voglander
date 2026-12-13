package io.github.lunasaw.voglander.service.tianyan;

import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import io.github.lunasaw.voglander.repository.tianyan.TianyanStore;
import io.github.lunasaw.voglander.repository.tianyan.TianyanStore.Event;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import static io.github.lunasaw.voglander.service.tianyan.TianyanApplication.digest;
import static io.github.lunasaw.voglander.service.tianyan.TianyanApplication.eventView;

/** Bounded, opt-in internal event-load publisher; never attaches cameras, tracks targets, or generates media. */
@TechnicalScheduler(category = TechnicalScheduler.Category.LOAD_FIXTURE)
@Component
@ConditionalOnProperty(prefix = "voglander.tianyan", name = {"enabled","load-fixture-enabled"}, havingValue = "true")
final class TianyanLoadFixture {
    private final TianyanStore store;
    private final TianyanApplication app;
    private final TianyanActors actors;
    private final TransactionTemplate tx;
    private final String owner;
    private final String run;
    private final int rounds;
    private int nextRound=1;

    TianyanLoadFixture(TianyanStore store,TianyanApplication app,TianyanActors actors,TransactionTemplate tx,
        @Value("${voglander.tianyan.load-fixture-owner:}") String owner,
        @Value("${voglander.tianyan.load-fixture-run:LOAD-001}") String run,
        @Value("${voglander.tianyan.load-fixture-rounds:1}") int rounds,
        @Value("${voglander.tianyan.load-fixture-period-ms:1000}") int period,
        @Value("${voglander.tianyan.load-fixture-initial-delay-ms:10000}") int delay) {
        if(!owner.matches("[1-9][0-9]{0,18}")||!actors.allows(owner)||!run.matches("LOAD-[0-9]{3}")
            ||rounds<1||rounds>360||(rounds>20&&period<5000)||period<1000||period>60_000||delay<0||delay>120_000)
            throw new IllegalArgumentException("Invalid Tianyan event load fixture configuration");
        this.store=store;this.app=app;this.actors=actors;this.tx=tx;
        this.owner=owner;this.run=run;this.rounds=rounds;
    }

    @Scheduled(fixedDelayString = "${voglander.tianyan.load-fixture-period-ms:1000}",
        initialDelayString = "${voglander.tianyan.load-fixture-initial-delay-ms:10000}")
    void tick() {publishNext();}

    synchronized boolean publishNext() {
        if(nextRound>rounds||!actors.allows(owner)) return false;
        app.prepare(owner);
        // The stable first event proves whole-round commit: all rows plus feed fanout share one transaction.
        Integer committed=tx.execute(status->{
            store.lockActor(owner);
            int round=firstUnpublishedRound();
            if(round>rounds) return null;
            long at=TianyanApplication.now();
            for(var cam:TianyanCatalog.LOAD_CAMERAS) {
                String eventId=id(round,cam);
                var event=new Event(eventId,cam.region(),cam.id(),"LOAD_FIXTURE",
                    "压测合成上报 · "+run+" / "+round+" / "+cam.id(),at,at,"",1);
                store.addEvent(owner,event);
                app.feed(owner,null,"event.upsert",eventId,1,eventView(event));
            }
            return round;
        });
        nextRound=committed==null?rounds+1:committed+1;
        return committed!=null;
    }

    private int firstUnpublishedRound() {
        var first=TianyanCatalog.LOAD_CAMERAS.get(0);
        if(!store.eventExists(owner,id(nextRound,first))) return nextRound;
        int low=nextRound+1,high=rounds+1;
        while(low<high) {
            int middle=low+(high-low)/2;
            if(store.eventExists(owner,id(middle,first))) low=middle+1;
            else high=middle;
        }
        return low;
    }

    private String id(int round,TianyanCatalog.Camera cam) {
        return digest("TIANYAN_LOAD_V1\n"+owner+"\n"+run+"\n"+round+"\n"+cam.id()).substring(0,32);
    }
}
