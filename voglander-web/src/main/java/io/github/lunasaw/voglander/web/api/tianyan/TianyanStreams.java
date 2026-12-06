package io.github.lunasaw.voglander.web.api.tianyan;

import java.io.IOException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
    private final TianyanApplication app;
    private final AuthenticatedUserResolver auth;
    // Bounded demo connections; queueing long-lived streams would exhaust request memory.
    private final ThreadPoolExecutor pool=new ThreadPoolExecutor(0,12,15L,TimeUnit.SECONDS,new SynchronousQueue<>(),run->{
        var t=new Thread(run,"tianyan-synthetic-feed");t.setDaemon(true);return t;
    });
    public TianyanStreams(TianyanApplication app,AuthenticatedUserResolver auth){this.app=app;this.auth=auth;}

    public SseEmitter open(String bearer,String owner,TianyanApplication.FeedStart start) {
        var stream=new SseEmitter(38_000L);
        var gone=new AtomicBoolean();
        stream.onCompletion(()->gone.set(true));stream.onError(e->gone.set(true));stream.onTimeout(()->gone.set(true));
        try {
            pool.execute(()->serve(stream,bearer,owner,start,gone));
        } catch(RejectedExecutionException busy) {
            throw new TianyanApplication.Failure(503,"TEMPORARILY_UNAVAILABLE","演练实时连接已满");
        }
        return stream;
    }

    private void serve(SseEmitter stream,String bearer,String owner,TianyanApplication.FeedStart start,AtomicBoolean gone) {
        try {
            if(start.reset()) { emit(stream,"reset",null,JSONObject.of("type","reset","reason","CURSOR_INVALID"));return; }
            String scope=start.scope();
            long pos=drain(stream,owner,scope,start.after(),start.ceiling(),gone);
            String designation=app.cursor(owner,scope,pos);
            emit(stream,"ready",designation,JSONObject.of("type","ready","resumeCursor",designation));
            long expires=System.nanoTime()+TimeUnit.SECONDS.toNanos(34);
            int polls=0;
            while(!gone.get()&&System.nanoTime()<expires) {
                Thread.sleep(1_000L);
                if(gone.get()) break;
                try {
                    if(!owner.equals(auth.resolveBearer(bearer).getId().toString())) throw TianyanApplication.missing();
                    app.admit(owner);
                } catch(RuntimeException disabled) {
                    emit(stream,"reset",null,JSONObject.of("type","reset","reason","AUTHORIZATION_CHANGED"));break;
                }
                long head=app.feedHead(owner);
                if(head>pos) pos=drain(stream,owner,scope,pos,head,gone);
                if(++polls%15==0&&!gone.get()) stream.send(SseEmitter.event().comment("keepalive"));
            }
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch(IOException|RuntimeException broken) {
            // Never log bearer, cursor, media ticket, or request body.
        } finally {
            stream.complete();
        }
    }

    private long drain(SseEmitter stream,String owner,String scope,long pos,long head,AtomicBoolean gone) throws IOException {
        while(pos<head&&!gone.get()) {
            var rows=app.feedRows(owner,scope,pos,head);
            if(rows.isEmpty()) return head;
            for(var row:rows) {
                if(gone.get()) return pos;
                pos=row.seq();
                var doc=JSONObject.parseObject(row.payload());
                if(app.allowsFeedRow(scope,doc)) {
                    String cursor=app.cursor(owner,scope,pos);
                    doc.put("resumeCursor",cursor);
                    emit(stream,row.type(),cursor,doc);
                }
            }
        }
        return pos;
    }

    private static void emit(SseEmitter stream,String type,String cursor,JSONObject data) throws IOException {
        var event=SseEmitter.event().name(type).data(data,MediaType.APPLICATION_JSON);
        if(cursor!=null) event.id(cursor);
        stream.send(event);
    }

    @PreDestroy void halt(){pool.shutdownNow();}
}
