package io.github.lunasaw.voglander.web.api.onvif;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.client.domain.image.SnapshotContent;

/** Transient loopback inference. No evidence API, device table or durable task is used by Lab. */
final class OnvifLabPersonWorker {
    private static final int MAX_JPEG_BYTES = 2_097_152;
    private static final int MAX_RESULT_BYTES = 32_768;
    private final URI endpoint;
    private final String token;
    private final HttpClient client = HttpClient.newBuilder()
        .proxy(HttpClient.Builder.NO_PROXY).connectTimeout(Duration.ofSeconds(2)).build();

    record Box(int x, int y, int width, int height) {
        Box {
            if (x < 0 || y < 0 || width < 1 || height < 1 || x + (long)width > 8_847_360
                || y + (long)height > 8_847_360) throw new IllegalArgumentException("invalid person box");
        }
    }

    record Result(String verdict, Instant capturedAt, Box box, Double score) {}

    OnvifLabPersonWorker(URI endpoint, String token) {
        this.endpoint = endpoint;
        this.token = token;
    }

    Result inspect(SnapshotContent snapshot) throws IOException, InterruptedException {
        if (snapshot.contentLength() > MAX_JPEG_BYTES) throw new IOException("snapshot too large");
        byte[] bytes = snapshot.inputStream().readNBytes(MAX_JPEG_BYTES + 1);
        if (bytes.length != snapshot.contentLength() || bytes.length < 4
            || bytes[0] != (byte)0xff || bytes[1] != (byte)0xd8 || bytes[2] != (byte)0xff) {
            throw new IOException("invalid snapshot");
        }
        HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(12))
            .header("X-Vision-Token", token).header("Content-Type", "image/jpeg")
            .header("X-Captured-At", snapshot.capturedAt().toString()).header("X-Vision-Mode", "lab")
            .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var input = response.body()) {
            if (response.statusCode() != 200) throw new IOException("person worker unavailable");
            byte[] body = input.readNBytes(MAX_RESULT_BYTES + 1);
            if (body.length > MAX_RESULT_BYTES) throw new IOException("person worker report too large");
            JSONObject data = JSON.parseObject(body);
            var samples = data.getJSONArray("samples");
            if (samples.size() != 1) throw new IllegalArgumentException("unexpected samples");
            var sample = samples.getJSONObject(0);
            Instant at = Instant.parse(sample.getString("occurredAt"));
            if (!snapshot.capturedAt().equals(at) || sample.get("still") != null || sample.get("clip") != null) {
                throw new IllegalArgumentException("unexpected evidence");
            }
            String verdict = sample.getString("verdict");
            if ("MISS".equals(verdict)) return new Result(verdict, at, null, null);
            if (!"HIT".equals(verdict)) throw new IllegalArgumentException("unexpected verdict");
            var box = sample.getJSONObject("box");
            double score = sample.getDoubleValue("score");
            if (score < .4 || score > 1 || !Double.isFinite(score)) throw new IllegalArgumentException("invalid person score");
            return new Result(verdict, at, new Box(box.getIntValue("x"), box.getIntValue("y"),
                box.getIntValue("width"), box.getIntValue("height")), score);
        } catch (RuntimeException invalid) {
            throw new IOException("invalid person report");
        }
    }
}
