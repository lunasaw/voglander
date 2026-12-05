package io.github.lunasaw.voglander.service.vision;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.common.constant.device.DeviceConstant;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;

/** Translates independently generated fixture media aliases into registered platform channels. */
final class LoopbackVisionTaskInput implements VisionTaskInput {
    private static final URI WORKER = URI.create("http://127.0.0.1:18889/task-fixture/");
    private final HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
        .connectTimeout(Duration.ofSeconds(2)).build();
    private final String internalToken;
    private final URI worker;
    private final DeviceManager devices;
    private final DeviceChannelManager channels;
    private final JdbcTemplate jdbc;
    private final FixtureBindings bindings;
    private final boolean gcj02;
    private final OnvifPersonSource onvif;

    LoopbackVisionTaskInput(String internalToken, DeviceManager devices, DeviceChannelManager channels,
        JdbcTemplate jdbc, FixtureBindings bindings, String coordinateSystem, OnvifPersonSource onvif) {
        this(internalToken, devices, channels, jdbc, bindings, coordinateSystem, onvif, WORKER);
    }

    LoopbackVisionTaskInput(String internalToken, DeviceManager devices, DeviceChannelManager channels,
        JdbcTemplate jdbc, FixtureBindings bindings, String coordinateSystem, OnvifPersonSource onvif, URI worker) {
        if (internalToken.length() < 32) throw new IllegalArgumentException("Missing vision task worker token");
        this.internalToken = internalToken;
        this.worker = worker;
        this.devices = devices;
        this.channels = channels;
        this.jdbc = jdbc;
        this.bindings = bindings;
        this.onvif = onvif;
        gcj02 = "GCJ02".equalsIgnoreCase(coordinateSystem);
    }

    List<JSONObject> options() {
        var result = new ArrayList<JSONObject>();
        for (var binding : bindings.cameras()) {
            var device = devices.getDtoByDeviceId(binding.device());
            var channel = channels.getDtoByDeviceId(binding.device(), binding.channel());
            if (device == null || channel == null) continue;
            result.add(JSONObject.of("deviceId", binding.device(), "channelId", binding.channel(), "name", channel.getName()));
        }
        return List.copyOf(result);
    }

    JSONObject provision() throws IOException, InterruptedException {
        return request("provision", new JSONObject(), Duration.ofSeconds(5));
    }

    JSONObject preview(String unit, String sdp) throws IOException, InterruptedException {
        return request("preview", JSONObject.of("unitId", unit, "sdp", sdp), Duration.ofSeconds(9));
    }

    @Override public List<Work> plan(VisionTaskTemplate.Plan plan) throws IOException, InterruptedException {
        if (plan.onvifDeviceId() != null) {
            validateOnvif(plan.onvifDeviceId());
            return List.of(new Work(plan.onvifDeviceId(), "onvif-" + plan.onvifDeviceId(), "default"));
        }
        var response = request("plan", window(plan), Duration.ofSeconds(10));
        var sources = new ArrayList<FixtureBindings.Source>();
        for (Object value : response.getJSONArray("units")) {
            JSONObject row = (JSONObject) value;
            sources.add(new FixtureBindings.Source(row.getString("camera"), row.getString("unitId")));
        }
        return bindings.allowed(sources, (device, channel) -> {
            var d = devices.getDtoByDeviceId(device);
            var c = channels.getDtoByDeviceId(device, channel);
            if (d == null || c == null) return false;
            return plan.template() == VisionTaskTemplate.ARCHIVE || Integer.valueOf(DeviceConstant.Status.ONLINE).equals(d.getStatus())
                && Integer.valueOf(DeviceConstant.Status.ONLINE).equals(c.getStatus());
        });
    }

    @Override public List<VisionObservation.Sample> inspect(VisionTaskTemplate.Plan plan, Work work)
        throws IOException, InterruptedException {
        if (plan.onvifDeviceId() != null) {
            try (var image = onvif.capture(plan.onvifDeviceId())) {
                int max = 2_097_152;
                if (image.contentLength() > max) throw new IOException("ONVIF frame too large");
                byte[] frame = image.inputStream().readNBytes(max + 1);
                if (frame.length != image.contentLength()) throw new IOException("Invalid ONVIF frame length");
                var req = HttpRequest.newBuilder(worker.resolve("onvif-person")).timeout(Duration.ofSeconds(12))
                    .header("X-Vision-Token", internalToken).header("Content-Type", "image/jpeg")
                    .header("X-Captured-At", image.capturedAt().toString())
                    .POST(HttpRequest.BodyPublishers.ofByteArray(frame)).build();
                return response(req).getJSONArray("samples").toJavaList(VisionObservation.Sample.class);
            } catch (RuntimeException failed) {
                throw new IOException("ONVIF frame analysis unavailable");
            }
        }
        JSONObject req = window(plan);
        req.put("unitId", work.unitId());
        req.put("detector", plan.detector().name());
        if (plan.subject() != null) req.put("subject", plan.subject());
        var response = request("inspect", req,
            plan.template() == VisionTaskTemplate.ARCHIVE ? Duration.ofSeconds(45) : Duration.ofSeconds(10));
        try {
            return response.getJSONArray("samples").toJavaList(VisionObservation.Sample.class);
        } catch (RuntimeException malformed) {
            throw new IOException("Fixture plugin returned malformed observations");
        }
    }

    boolean supportsOnvif() { return onvif != null; }

    void validateOnvif(String id) {
        if (onvif == null) throw new IllegalStateException("ONVIF person source disabled");
        onvif.validate(id);
    }

    @Override public VisionObservation.Position positionAt(Work work, Instant at) {
        if (!gcj02) return null;
        var limit = LocalDateTime.ofInstant(at, ZoneId.systemDefault());
        return jdbc.query("""
            SELECT longitude,latitude FROM tb_device_position
            WHERE device_id=? AND create_time<=? AND position_time<=?
            ORDER BY position_time DESC,id DESC LIMIT 1
            """, bind -> {
            bind.setString(1, work.deviceId());
            bind.setObject(2, limit);
            bind.setObject(3, limit);
        }, (row, idx) -> {
            try {
                double lng = Double.parseDouble(row.getString(1));
                double lat = Double.parseDouble(row.getString(2));
                return lng == 0.0 && lat == 0.0 ? null : new VisionObservation.Position(lng, lat);
            } catch (NullPointerException | IllegalArgumentException invalid) {
                return null;
            }
        }).stream().filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    private static JSONObject window(VisionTaskTemplate.Plan plan) {
        if (plan.begin() == null) return new JSONObject();
        return JSONObject.of("begin", plan.begin().toEpochMilli()/1000.0, "end", plan.end().toEpochMilli()/1000.0);
    }

    private JSONObject request(String operation, JSONObject payload, Duration timeout) throws IOException, InterruptedException {
        var req = HttpRequest.newBuilder(worker.resolve(operation)).timeout(timeout)
            .header("X-Vision-Token", internalToken).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload.toJSONString())).build();
        return response(req);
    }

    private JSONObject response(HttpRequest req) throws IOException, InterruptedException {
        var res = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() < 200 || res.statusCode() >= 300 || res.body().length() > 1_048_576) {
            throw new IOException("Fixture plugin request failed");
        }
        try {
            return JSON.parseObject(res.body());
        } catch (RuntimeException malformed) {
            throw new IOException("Fixture plugin returned invalid response");
        }
    }
}
