package io.github.lunasaw.voglander.service.tianyan;

import static io.github.lunasaw.voglander.service.tianyan.TianyanApplication.fields;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(prefix = "voglander.tianyan", name = "enabled", havingValue = "true")
public class TianyanReferenceRoutes {
    // Route resolution is bounded separately from ordinary API calls. Keep browser timeout above this.
    private static final Duration CONNECT_TIMEOUT=Duration.ofSeconds(8);
    private static final Duration REQUEST_TIMEOUT=Duration.ofSeconds(12);
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT)
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private final String deploymentKey;
    private final RuntimeCredential runtimeCredential;
    private final Semaphore slots=new Semaphore(4);
    private final ConcurrentHashMap<String,Cached> cache=new ConcurrentHashMap<>();
    private record Cached(long until,String credentialTag,Map<String,Object> value) {}

    public interface RuntimeCredential {
        String routeServiceKey();
    }

    @Autowired
    public TianyanReferenceRoutes(
        @Value("${voglander.tianyan.amap-web-service-key:}") String key,
        @Value("${voglander.tianyan.amap-web-service-key-file:${VOG_TY_AMAP_SERVICE_KEY_FILE:}}") String keyFile,
        ObjectProvider<RuntimeCredential> credentials) {
        this(loadServiceKey(key,keyFile),credentials.getIfAvailable());
    }

    TianyanReferenceRoutes(String key) { this(loadServiceKey(key,""),(RuntimeCredential) null); }

    TianyanReferenceRoutes(String deploymentKey, RuntimeCredential runtimeCredential) {
        this.deploymentKey=deploymentKey;
        this.runtimeCredential=runtimeCredential;
    }

    String effectiveKey() {
        return !deploymentKey.isEmpty() ? deploymentKey :
            runtimeCredential == null ? "" : runtimeCredential.routeServiceKey();
    }

    private static String credentialTag(String credential) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(credential.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 not available");
        }
    }

    static String loadServiceKey(String inline,String secretFile) {
        String key=inline.trim();
        if(!secretFile.isBlank()) {
            if(!key.isEmpty()) throw new IllegalArgumentException("Configure exactly one AMap Web service key source");
            try {
                var path=Path.of(secretFile);
                if(!path.isAbsolute()||!Files.isRegularFile(path)) throw new IOException();
                try(var input=Files.newInputStream(path)) {
                    var bytes=input.readNBytes(129);
                    if(bytes.length>128) throw new IOException();
                    key=new String(bytes,java.nio.charset.StandardCharsets.US_ASCII).trim();
                }
            } catch(IOException|RuntimeException invalid) {
                // Do not place a filesystem origin, key, or nested failure message in startup logs.
                throw new IllegalArgumentException("Cannot read the configured AMap Web service secret file");
            }
            if(key.isEmpty()) throw new IllegalArgumentException("AMap Web service secret file is empty");
        }
        if(!key.isEmpty()&&!key.matches("[a-fA-F0-9]{32}")) {
            throw new IllegalArgumentException("Invalid AMap Web service key format");
        }
        return key;
    }

    public Map<String,Object> resolve(TianyanApplication.RouteInput route) {
        final String key;
        try {
            key=effectiveKey();
        } catch (RuntimeException invalidSettings) {
            return unavailable(route,"PROVIDER_UNAVAILABLE");
        }
        if(key.isEmpty()) return unavailable(route,"PROVIDER_DISABLED");
        String credentialTag=credentialTag(key);
        var cached=cache.get(route.key());
        if(cached!=null&&cached.until()>TianyanApplication.now()&&cached.credentialTag().equals(credentialTag)) return cached.value();
        if(!slots.tryAcquire()) return unavailable(route,"PROVIDER_BUSY");
        try {
            String style=route.mode().equals("WALKING")?"walking":"driving";
            // Fixed provider and allow-listed synthetic camera endpoints only; no actor, target or caller URL.
            var target=URI.create("https://restapi.amap.com/v5/direction/"+style+"?origin="+route.fromLng()+","+route.fromLat()
                +"&destination="+route.toLng()+","+route.toLat()+"&show_fields=polyline&key="+key);
            var req=HttpRequest.newBuilder(target).GET().timeout(REQUEST_TIMEOUT).build();
            var response=client.send(req,HttpResponse.BodyHandlers.ofInputStream());
            try(var body=response.body()) {
                byte[] bytes=body.readNBytes(262145);
                if(response.statusCode()!=200||bytes.length>262144) return unavailable(route,"PROVIDER_UNAVAILABLE");
                var doc=JSONObject.parseObject(new String(bytes,java.nio.charset.StandardCharsets.UTF_8));
                if(!"1".equals(doc.getString("status"))) return unavailable(route,"PROVIDER_UNAVAILABLE");
                var journey=doc.getJSONObject("route");
                var paths=journey==null?null:journey.getJSONArray("paths");
                var first=paths==null||paths.isEmpty()?null:paths.getJSONObject(0);
                var geometry=decode(first==null?null:first.getJSONArray("steps"));
                if(geometry.size()<3) return unavailable(route,"NO_REFERENCE_ROUTE");
                var ready=fields("routeKey",route.key(),"mode",route.mode(),"status","READY","referenceOnly",true,"path",geometry);
                if(cache.size()>=128) cache.clear();
                cache.put(route.key(),new Cached(TianyanApplication.now()+60_000L,credentialTag,ready));
                return ready;
            }
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return unavailable(route,"PROVIDER_UNAVAILABLE");
        } catch(HttpTimeoutException timedOut) {
            return unavailable(route,"PROVIDER_TIMEOUT");
        } catch(IOException|RuntimeException invalid) {
            return unavailable(route,"PROVIDER_UNAVAILABLE");
        } finally {slots.release();}
    }

    static java.util.List<Map<String,Object>> decode(JSONArray steps) {
        var result=new ArrayList<Map<String,Object>>();
        if(steps==null) return result;
        for(var item:steps) {
            var step=(JSONObject)item;
            String line=step.getString("polyline");
            if(line==null) continue;
            for(String segment:line.split(";")) {
                String[] pair=segment.split(",",-1);
                if(pair.length!=2) throw new IllegalArgumentException("Invalid provider coordinate");
                double x=Double.parseDouble(pair[0]),y=Double.parseDouble(pair[1]);
                if(!Double.isFinite(x)||!Double.isFinite(y)||Math.abs(x)>180||Math.abs(y)>90) {
                    throw new IllegalArgumentException("Invalid provider coordinate");
                }
                var point=fields("longitude",x,"latitude",y,"crs","GCJ02");
                if(result.isEmpty()||!point.equals(result.get(result.size()-1))) result.add(point);
                if(result.size()>4096) throw new IllegalArgumentException("Provider route exceeds limits");
            }
        }
        return result;
    }

    private static Map<String,Object> unavailable(TianyanApplication.RouteInput r,String reason) {
        return fields("routeKey",r.key(),"mode",r.mode(),"status","UNAVAILABLE","referenceOnly",true,"reason",reason);
    }
}
