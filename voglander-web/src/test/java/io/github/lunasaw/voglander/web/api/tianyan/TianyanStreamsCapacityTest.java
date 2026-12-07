package io.github.lunasaw.voglander.web.api.tianyan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import io.github.lunasaw.voglander.service.tianyan.TianyanApplication;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.service.tianyan.TianyanApplication.FeedStart;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import org.junit.jupiter.api.Test;

class TianyanStreamsCapacityTest {
    private static final FeedStart WORKSPACE=new FeedStart("WORKSPACE",0,0,false);
    private static final FeedStart TASK=new FeedStart("synthetic-task",0,0,false);

    @Test
    void fullBrowserCohortReplacesTenSimultaneouslyWithoutConsumingOtherScopeOrOwnerSlots() throws Exception {
        var app=mock(TianyanApplication.class);
        when(app.cursor(anyString(),anyString(),anyLong())).thenReturn("test-cursor");
        var auth=mock(AuthenticatedUserResolver.class);
        var first=new UserDTO(); first.setId(1L);
        var second=new UserDTO(); second.setId(2L);
        when(auth.resolveBearer("owner1")).thenReturn(first);
        when(auth.resolveBearer("owner2")).thenReturn(second);
        var streams=new TianyanStreams(app,auth);
        var pool=Executors.newFixedThreadPool(10);
        try {
            String[] consumers=new String[10];
            for(int i=0;i<consumers.length;i++) {
                consumers[i]=UUID.randomUUID().toString();
                streams.open("owner1","1",WORKSPACE,consumers[i]);
                streams.open("owner1","1",TASK,consumers[i]);
            }
            assertEquals(503,assertThrows(TianyanApplication.Failure.class,
                ()->streams.open("owner1","1",WORKSPACE,null)).status);
            for(int i=0;i<4;i++) streams.open("owner2","2",WORKSPACE,i==0?consumers[0]:UUID.randomUUID().toString());
            assertEquals(503,assertThrows(TianyanApplication.Failure.class,
                ()->streams.open("opaque","3",WORKSPACE,consumers[0])).status);

            var jobs=new java.util.ArrayList<java.util.concurrent.Callable<Void>>();
            for(String consumer:consumers) jobs.add(()->{
                for(int generation=0;generation<5;generation++) {
                    streams.open("owner1","1",WORKSPACE,consumer);
                    streams.open("owner1","1",TASK,consumer);
                }
                return null;
            });
            for(var future:pool.invokeAll(jobs)) future.get(5,TimeUnit.SECONDS);
            assertEquals(503,assertThrows(TianyanApplication.Failure.class,
                ()->streams.open("opaque","3",WORKSPACE,null)).status);
            streams.open("owner2","2",WORKSPACE,consumers[0]);
        } finally {
            pool.shutdownNow();
            streams.halt();
        }
    }

    @Test
    void rejectsMalformedConsumerHeaderWithoutKeepingAnEntry() {
        var streams=new TianyanStreams(mock(TianyanApplication.class),mock(AuthenticatedUserResolver.class));
        try {
            assertEquals(400,assertThrows(TianyanApplication.Failure.class,
                ()->streams.open("owner1","1",WORKSPACE,"bad")).status);
        } finally {streams.halt();}
    }
}
