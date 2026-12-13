package io.github.lunasaw.voglander.web.api.lab.controller;

import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import com.luna.common.dto.ResultDTO;
import io.github.lunasaw.voglander.client.domain.device.qo.DevicePtzReq;
import io.github.lunasaw.voglander.client.domain.device.qo.DeviceRecordQueryReq;
import io.github.lunasaw.voglander.client.service.device.Gb28181DeviceCommandService;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.common.event.SseRelayEvent;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabChannelHolder;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabMediaPushService;
import io.github.lunasaw.voglander.service.live.MediaPlayService;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/** Sidecar only. Caller cannot choose target, SIP body, upstream URL, command or filesystem paths. */
@TechnicalScheduler(category = TechnicalScheduler.Category.MAINTENANCE)
@RestController
@RequestMapping("/api/v1/lab/client/platform")
@ConditionalOnProperty(prefix="voglander.protocol-lab",name={"enabled","managed-local"},havingValue="true")
public class ManagedGbPlatformController {
    private static final int RETAIN=256, PAGE=128;
    private static final Set<String> PLATFORM=Set.of("device.register","device.online","device.offline","device.keepalive",
        "device.catalog","device.info","device.status","device.recordinfo","device.config_download","device.mobileposition",
        "device.preset","session.invite_ok","session.bye");
    private static final Set<String> DEVICE=Set.of("clientcmd.register.ok","clientcmd.register.fail","clientcmd.register.challenge",
        "clientcmd.ptz","clientcmd.query.catalog","clientcmd.query.deviceinfo","clientcmd.query.devicestatus",
        "clientcmd.invite","clientcmd.bye","clientcmd.reboot","clientcmd.record","clientcmd.query.recordinfo",
        "clientcmd.query.preset","clientcmd.preset","clientcmd.guard","clientcmd.query.configdownload","clientcmd.query.mobileposition");
    private static final Set<String> PTZ=Set.of("UP","DOWN","LEFT","RIGHT","UP_LEFT","UP_RIGHT","DOWN_LEFT","DOWN_RIGHT",
        "ZOOM_IN","ZOOM_OUT","STOP");
    private final Gb28181DeviceCommandService commands;
    private final MediaPlayService media;
    private final LabMediaPushService push;
    private final String device, channel, streamId;
    private final URI loopbackFlv;
    private final AtomicBoolean writing=new AtomicBoolean();
    private volatile boolean playing;
    private volatile long generation,activeUntil;
    private final ArrayDeque<Row> ring=new ArrayDeque<>(RETAIN);
    private long sequence;

    public ManagedGbPlatformController(Gb28181DeviceCommandService commands,MediaPlayService media,
        VoglanderSipClientProperties client,LabChannelHolder channels,LabMediaPushService push) {
        this.commands=commands;
        this.media=media;
        this.push=push;
        device=client.getClientId();
        if(device==null||!device.matches("[0-9]{20}")) throw new IllegalArgumentException("Invalid managed GB lab identity");
        channel=channels.channelIdOf(device,1);
        streamId="gb_live_"+device+"_"+channel;
        loopbackFlv=URI.create("http://127.0.0.1:18082/rtp/"+streamId+".live.flv");
    }

    public record Accepted(boolean accepted) {}
    public record Row(long seq,long at,String topic,String direction,Map<String,Object> fields) {}
    public record Page(List<Row> items,long nextAfter,boolean reset) {}

    @PostMapping("/command")
    public synchronized ResponseEntity<AjaxResult<Accepted>> command(@RequestBody Map<String,Object> body) {
        if(body==null||body.size()!=1||!(body.get("action") instanceof String action)||action.length()>32)
            throw reject(HttpStatus.BAD_REQUEST,"只允许提交一个内置协议指令");
        boolean accepted=switch(action) {
            case "CATALOG" -> sent(commands.queryCatalog(device));
            case "INFO" -> sent(commands.queryDeviceInfo(device));
            case "STATUS" -> sent(commands.queryDeviceStatus(device));
            case "REBOOT" -> sent(commands.reboot(device));
            case "RECORD_START" -> sent(commands.controlRecord(device,true));
            case "RECORD_STOP" -> sent(commands.controlRecord(device,false));
            case "RECORD_QUERY" -> records();
            case "PRESET_QUERY" -> sent(commands.queryPreset(device));
            case "PRESET_SET_1" -> sent(commands.controlPreset(device,channel,"SET",1));
            case "PRESET_CALL_1" -> sent(commands.controlPreset(device,channel,"GOTO",1));
            case "PRESET_DELETE_1" -> sent(commands.controlPreset(device,channel,"DEL",1));
            case "GUARD_ARM" -> sent(commands.controlGuard(device,true));
            case "GUARD_DISARM" -> sent(commands.controlGuard(device,false));
            case "CONFIG_BASIC_QUERY" -> sent(commands.downloadConfig(device,"BASIC"));
            case "POSITION_QUERY" -> sent(commands.queryMobilePosition(device,"5"));
            case "PLAY" -> play();
            case "STOP" -> stop();
            default -> {
                if(!action.startsWith("PTZ_")||!PTZ.contains(action.substring(4)))
                    throw reject(HttpStatus.BAD_REQUEST,"不支持此验证台指令");
                var dto=new DevicePtzReq();
                dto.setDeviceId(device);
                dto.setChannelId(channel);
                String direction=action.substring(4);
                dto.setControl(direction);
                dto.setSpeed("STOP".equals(direction)?0:64);
                yield sent(commands.ptzControl(dto));
            }
        };
        return ResponseEntity.status(HttpStatus.ACCEPTED).cacheControl(CacheControl.noStore())
            .body(AjaxResult.success(new Accepted(accepted)));
    }
    private boolean records() {
        long end=System.currentTimeMillis();
        var query=new DeviceRecordQueryReq();
        query.setDeviceId(device);
        query.setStartTime(end-TimeUnit.MINUTES.toMillis(10));
        query.setEndTime(end);
        return sent(commands.queryRecord(query));
    }
    private boolean play() {
        if(playing) {touch();return true;}
        var dto=new LiveStartDTO();
        dto.setDeviceId(device);
        dto.setChannelId(channel);
        var live=media.startLive(dto);
        if(live==null||!streamId.equals(live.getStreamId()))
            throw reject(HttpStatus.SERVICE_UNAVAILABLE,"内置媒体会话未就绪");
        generation++;
        touch();
        playing=true;
        return true;
    }
    private boolean stop() {
        generation++;
        if(!playing) return true;
        playing=false;
        try {media.closeStream(streamId);}
        finally {push.stop();}
        return true;
    }
    private void touch() {activeUntil=System.nanoTime()+TimeUnit.SECONDS.toNanos(60);}
    @Scheduled(fixedDelay=5000)
    synchronized void reap() {if(playing&&System.nanoTime()>=activeUntil) stop();}
    public synchronized void disable() {
        if(playing) stop();
        synchronized(ring) {ring.clear();}
    }

    @GetMapping("/timeline")
    public ResponseEntity<AjaxResult<Page>> timeline(@RequestParam(defaultValue="0") long after) {
        if(after<0) throw reject(HttpStatus.BAD_REQUEST,"无效的时间线位置");
        Page result;
        synchronized(ring) {
            long floor=ring.isEmpty()?sequence+1:ring.getFirst().seq();
            boolean reset=after>sequence||(after!=0&&after<floor-1);
            long cursor=reset?floor-1:after;
            var rows=ring.stream().filter(e->e.seq()>cursor).limit(PAGE).toList();
            result=new Page(rows,rows.isEmpty()?cursor:rows.get(rows.size()-1).seq(),reset);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(result));
    }
    @EventListener
    void observed(SseRelayEvent event) {
        String topic=event.getTopic();
        boolean platform=PLATFORM.contains(topic);
        if(!platform&&!DEVICE.contains(topic)) return;
        var source=event.getData();
        if(source==null) return;
        Object id=source.get("deviceId");
        if(id!=null&&!device.equals(id)&&!channel.equals(id)) return;
        if(topic.startsWith("device.")&&id==null) return;
        var fields=new LinkedHashMap<String,Object>();
        for(String k:List.of("sn","status","code","expires","expire","count","channelCount","moving")) {
            Object value=source.get(k);
            if(value instanceof Number||value instanceof Boolean) fields.put(k,value);
        }
        Object p=source.get("parsed");
        if(p instanceof Map<?,?> parsed&&parsed.get("direction") instanceof String direction&&PTZ.contains(direction))
            fields.put("direction",direction);
        synchronized(ring) {
            if(ring.size()==RETAIN) ring.removeFirst();
            ring.addLast(new Row(++sequence,System.currentTimeMillis(),topic,
                platform?"DEVICE_TO_PLATFORM":"PLATFORM_TO_DEVICE",Map.copyOf(fields)));
        }
    }

    @GetMapping(value="/media.flv",produces="video/x-flv")
    public ResponseEntity<StreamingResponseBody> flv() {
        if(!playing) throw reject(HttpStatus.NOT_FOUND,"尚未启动验证台内置点播");
        long expected=generation;
        if(writing.get()) throw reject(HttpStatus.TOO_MANY_REQUESTS,"已有播放连接");
        StreamingResponseBody body=out->{
            if(!writing.compareAndSet(false,true)) return;
            HttpURLConnection connection=null;
            try {
                if(!playing||expected!=generation) return;
                touch();
                media.keepAlive(streamId);
                connection=(HttpURLConnection)loopbackFlv.toURL().openConnection(Proxy.NO_PROXY);
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(1500);
                connection.setReadTimeout(3000);
                if(connection.getResponseCode()!=200) return;
                byte[] buffer=new byte[8192];
                int count,total=0;
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
                try(var input=connection.getInputStream()) {
                    while(playing&&expected==generation&&System.nanoTime()<deadline&&total<32*1024*1024
                        &&(count=input.read(buffer))>=0) {
                        out.write(buffer,0,count);out.flush();total+=count;
                    }
                }
            } finally {
                if(connection!=null) connection.disconnect();
                writing.set(false);
            }
        };
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("video/x-flv")).cacheControl(CacheControl.noStore())
            .header("X-Accel-Buffering","no").header("X-Content-Type-Options","nosniff").body(body);
    }
    private static boolean sent(ResultDTO<?> result) {
        if(result==null||!result.isSuccess()) throw reject(HttpStatus.CONFLICT,"内置验证设备未就绪或指令未发送");
        return true;
    }
    private static ResponseStatusException reject(HttpStatus status,String message) {
        return new ResponseStatusException(status,message);
    }
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> failure(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(error.getStatusCode().value(),error.getReason()));
    }
}
