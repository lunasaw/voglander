package io.github.lunasaw.voglander.service.task;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Autowired;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.web.ApplicationWeb;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager.Grant;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateTaskManager.Summary;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateService;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateTaskService;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateTaskService.Action;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineEventReadService;
@SpringBootTest(classes={ApplicationWeb.class, VisionMpsFixture.Config.class},
 webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties="server.address=127.0.0.1")
class VisionRestartFixture extends VisionMpsFixture {
 @Autowired VisionTemplateService access;
 @Autowired VisionTemplateTaskService pipeline;
 @Autowired VisionPipelineEventReadService events;
 String release;
 String device;
 String channel;
 String start() { return pipeline.start(ACTOR,release,device,channel,"restart-operation-20261230"); }
 long frames() { return db.queryForObject("SELECT last_frame_seq FROM tb_vision_pipeline_task WHERE task_id=?",Long.class,taskId); }
 Summary task() {
   var page = pipeline.page(ACTOR,1,10);
   assertEquals(1,page.total());
   var t=page.items().get(0);
   assertEquals(taskId,t.identity().taskId());
   assertTrue(t.canReview());
   return t;
 }
 void changeTo(boolean present) throws Exception {
   pipeline.control(ACTOR,taskId,Action.PAUSE);
   assertEquals("PAUSED", task().state());
   long frozen=frames();
   switchMaterial(present);
   assertEquals(frozen,frames());
   pipeline.control(ACTOR,taskId,Action.RESUME);
   await().atMost(Duration.ofSeconds(100)).until(()->Boolean.valueOf(present).equals(task().hasPerson()));
   assertTrue(frames()>frozen);
 }
 void retained(int n) {
   await().atMost(Duration.ofSeconds(55)).until(()->db.queryForObject("""
     SELECT COUNT(*) FROM tb_vision_asset_retention_request r JOIN tb_vision_plugin_event e ON e.event_id=r.event_id
     WHERE e.task_id=? AND r.status='SUCCEEDED'
     """, Integer.class,taskId)==n);
   assertEquals(n,events.page(ACTOR,taskId,1,10).total());
 }
 @Test void continuousAcrossRestarts() throws Exception {
   var previous=RUN.resolve("reopen.json");
   boolean first="1".equals(System.getenv("RESTART_PHASE"));
   var camera=first ? prepareCamera() : JSON.parseObject(Files.readString(RUN.resolve("device/ready.json")));
   device=camera.getString("deviceId"); channel=camera.getString("channelId");
   if (first) {
     release=access.publish(1).releaseId();
     access.assign(1,release,new Grant(ACTOR,device,channel,true,true));
     taskId=start();
     await().atMost(Duration.ofSeconds(100)).until(()->Boolean.TRUE.equals(task().hasPerson()));
     assertTrue(frames()>=1);
     assertEquals(0,events.page(ACTOR,taskId,1,10).total());
     changeTo(false);
     retained(1);
     var change=events.page(ACTOR,taskId,1,10).items().get(0);
     assertTrue(change.before()&&!change.after());
     assertEquals("RUNNING", task().state());
     var sha=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(events.original(ACTOR,taskId,change.eventId())));
     Files.writeString(previous,JSONObject.of("pid",ProcessHandle.current().pid(),"task",taskId,"release",release,
       "frames",frames(),"event",change.eventId(),"sha256",sha).toJSONString());
   } else {
     var prev=JSON.parseObject(Files.readString(previous));
     assertNotEquals(prev.getLongValue("pid"), ProcessHandle.current().pid());
     release=prev.getString("release"); taskId=prev.getString("task");
     assertEquals(1,access.list(ACTOR).items().size());
     assertEquals(release,access.list(ACTOR).items().get(0).releaseId());
     assertEquals("RUNNING", task().state());
     assertEquals(false,task().hasPerson());
     assertEquals(1,events.page(ACTOR,taskId,1,10).total());
     var sha=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(events.original(ACTOR,taskId,prev.getString("event"))));
     assertEquals(prev.getString("sha256"),sha);
     long from=frames();
     assertTrue(from>=prev.getLongValue("frames"));
     await().atMost(Duration.ofSeconds(200)).until(()->frames()>from);
     assertEquals(taskId,start());
     assertEquals(1,events.page(ACTOR,taskId,1,10).total());
     assertFalse(task().hasPerson());
     changeTo(true);
     retained(2);
     var changes=events.page(ACTOR,taskId,1,10).items();
     assertEquals(prev.getString("event"),changes.get(1).eventId());
     assertTrue(!changes.get(0).before()&&changes.get(0).after());
     assertNotEquals(changes.get(0).eventId(),changes.get(1).eventId());
     assertEquals(2,changes.size());
     assertTrue(events.original(ACTOR,taskId,changes.get(0).eventId()).length>0);
     pipeline.control(ACTOR,taskId,Action.STOP);
     await().atMost(Duration.ofSeconds(45)).until(()->"CANCELLED".equals(task().state()));
     assertEquals(taskId,start());
     assertEquals("CANCELLED",task().state());
     Files.writeString(RUN.resolve("reopened.json"),JSONObject.of("pid",ProcessHandle.current().pid(),"unchangedOriginal",true,"oneTask",true,
       "beforeFirstFrame",from,"after",frames(),"events",changes.size(),"stopped",true).toJSONString());
   }
 }
}
