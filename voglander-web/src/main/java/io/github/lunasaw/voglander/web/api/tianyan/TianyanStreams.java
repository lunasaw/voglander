package io.github.lunasaw.voglander.web.api.tianyan;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import com.alibaba.fastjson2.JSONObject;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import io.github.lunasaw.voglander.service.tianyan.TianyanApplication;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;

@Component
@ConditionalOnProperty(prefix = "voglander.tianyan", name = "enabled", havingValue = "true")
public class TianyanStreams {
    private static final int MAX_STREAMS=24, MAX_PER_OWNER=20;
    private record Key(String owner,String scope,String consumer,boolean named) {}
    private static final class Generation {
        final SseEmitter stream=new SseEmitter(38_000L);
        final String bearer;
        final TianyanApplication.FeedStart start;
        volatile boolean gone;
        Generation(String bearer,TianyanApplication.FeedStart start) {this.bearer=bearer;this.start=start;}
    }
    private static final class Slot {
        Generation latest;
        Generation active;
        Slot(Generation latest) {this.latest=latest;}
    }

    private final TianyanApplication app;
    private final AuthenticatedUserResolver auth;
    private final Map<Key,Slot> slots=new HashMap<>();
    private boolean closing;
    // Explicit admission caps long-lived streams. The bounded queue only absorbs worker exit/start handoffs.
    private final ThreadPoolExecutor pool=new ThreadPoolExecutor(MAX_STREAMS,MAX_STREAMS,15L,
        TimeUnit.SECONDS,new ArrayBlockingQueue<>(MAX_STREAMS),run->{
            var t=new Thread(run,"tianyan-synthetic-feed");t.setDaemon(true);return t;
        });

    public TianyanStreams(TianyanApplication app,AuthenticatedUserResolver auth) {
        this.app=app; this.auth=auth;
        pool.allowCoreThreadTimeOut(true);
    }

    public SseEmitter open(String bearer,String owner,TianyanApplication.FeedStart start,String consumer) {
        boolean named=consumer!=null;
        if(named&&(consumer.length()!=36||!consumer.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")))
            throw new TianyanApplication.Failure(400,"INVALID_REQUEST","实时连接标识无效");
        Key key=new Key(owner,start.scope(),named?consumer:UUID.randomUUID().toString(),named);
        Generation generation=new Generation(bearer,start);
        generation.stream.onCompletion(()->retire(generation));
        generation.stream.onError(e->retire(generation));
        generation.stream.onTimeout(()->retire(generation));
        Generation pending=null;
        synchronized(slots) {
            if(closing) throw busy();
            Slot slot=slots.get(key);
            if(slot!=null) {
                // Keep the worker for this logical subscriber. Never enqueue a worker per reconnect.
                slot.latest.gone=true;
                if(slot.latest!=slot.active) pending=slot.latest;
                slot.latest=generation;
                slots.notifyAll();
            } else {
                if(slots.size()>=MAX_STREAMS||slots.keySet().stream().filter(k->k.owner().equals(owner)).count()>=MAX_PER_OWNER)
                    throw busy();
                Slot added=new Slot(generation);
                slots.put(key,added);
                try {pool.execute(()->run(key,added));}
                catch(RejectedExecutionException rejected) {slots.remove(key,added);throw busy();}
            }
        }
        if(pending!=null) complete(pending);
        return generation.stream;
    }

    private static TianyanApplication.Failure busy() {
        return new TianyanApplication.Failure(503,"TEMPORARILY_UNAVAILABLE","演练实时连接已满");
    }

    private void retire(Generation generation) {
        synchronized(slots) {
            generation.gone=true;
            slots.notifyAll();
        }
    }

    private void run(Key key,Slot slot) {
        while(true) {
            Generation generation;
            synchronized(slots) {
                if(closing) {slots.remove(key,slot);return;}
                generation=slot.latest;
                slot.active=generation;
            }
            try {
                if(!generation.gone) serve(key.owner(),generation);
            } finally {
                complete(generation);
            }
            synchronized(slots) {
                if(slot.latest==generation) {
                    slots.remove(key,slot);
                    return;
                }
            }
        }
    }

    private static void complete(Generation generation) {
        try {generation.stream.complete();}
        catch(RuntimeException ignored) {
            // A container may already have completed or closed this response.
        }
    }

    private boolean waitUntilPoll(Generation generation) throws InterruptedException {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(1);
        synchronized(slots) {
            while(!generation.gone&&!closing) {
                long remaining=deadline-System.nanoTime();
                if(remaining<=0) return true;
                TimeUnit.NANOSECONDS.timedWait(slots,remaining);
            }
            return false;
        }
    }

    private void serve(String owner,Generation g) {
        try {
            var start=g.start;
            if(start.reset()) {emit(g,"reset",null,JSONObject.of("type","reset","reason","CURSOR_INVALID"));return;}
            String scope=start.scope();
            long pos=drain(g,owner,scope,start.after(),start.ceiling());
            if(g.gone) return;
            String designation=app.cursor(owner,scope,pos);
            emit(g,"ready",designation,JSONObject.of("type","ready","resumeCursor",designation));
            long expires=System.nanoTime()+TimeUnit.SECONDS.toNanos(34);
            int polls=0;
            while(System.nanoTime()<expires&&waitUntilPoll(g)) {
                try {
                    if(!owner.equals(auth.resolveBearer(g.bearer).getId().toString())) throw TianyanApplication.missing();
                    app.admit(owner);
                } catch(RuntimeException disabled) {
                    emit(g,"reset",null,JSONObject.of("type","reset","reason","AUTHORIZATION_CHANGED"));break;
                }
                long head=app.feedHead(owner);
                if(head>pos) pos=drain(g,owner,scope,pos,head);
                if(++polls%15==0&&!g.gone) g.stream.send(SseEmitter.event().comment("keepalive"));
            }
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch(IOException|RuntimeException broken) {
            // Never log bearer, cursor, media ticket, or request body.
        }
    }

    private long drain(Generation g,String owner,String scope,long pos,long head) throws IOException {
        while(pos<head&&!g.gone) {
            var rows=app.feedRows(owner,scope,pos,head);
            if(rows.isEmpty()) return head;
            for(var row:rows) {
                if(g.gone) return pos;
                pos=row.seq();
                var doc=JSONObject.parseObject(row.payload());
                if(app.allowsFeedRow(scope,doc)) {
                    String cursor=app.cursor(owner,scope,pos);
                    doc.put("resumeCursor",cursor);
                    emit(g,row.type(),cursor,doc);
                }
            }
        }
        return pos;
    }

    private static void emit(Generation g,String type,String cursor,JSONObject data) throws IOException {
        if(g.gone) return;
        var event=SseEmitter.event().name(type).data(data,MediaType.APPLICATION_JSON);
        if(cursor!=null) event.id(cursor);
        g.stream.send(event);
    }

    @PreDestroy void halt() {
        List<Generation> generations;
        synchronized(slots) {
            closing=true;
            generations=slots.values().stream().flatMap(s->s.active==null||s.active==s.latest
                ?java.util.stream.Stream.of(s.latest):java.util.stream.Stream.of(s.latest,s.active)).toList();
            generations.forEach(g->g.gone=true);
            slots.clear();
            slots.notifyAll();
        }
        pool.shutdownNow();
        generations.forEach(TianyanStreams::complete);
    }
}
