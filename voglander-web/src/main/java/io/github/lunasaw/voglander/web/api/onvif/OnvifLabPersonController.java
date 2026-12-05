package io.github.lunasaw.voglander.web.api.onvif;

import java.io.IOException;
import java.net.URI;
import java.util.concurrent.Semaphore;

import io.github.lunasaw.voglander.client.domain.image.MediaSnapshotCommand;
import io.github.lunasaw.voglander.client.service.image.MediaSnapshotAdapter;
import io.github.lunasaw.voglander.common.domain.AjaxResult;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/onvif/lab/person")
public class OnvifLabPersonController {
    private static final URI WORKER = URI.create("http://127.0.0.1:18889/task-fixture/onvif-lab-person");
    private final Semaphore slot = new Semaphore(1);
    private final OnvifLab lab;
    private final OnvifMedia media;
    private final MediaSnapshotAdapter snapshots;
    private final OnvifLabPersonWorker worker;
    private final String node;
    private final boolean enabled;

    record State(boolean enabled, boolean owned) {}

    OnvifLabPersonController(OnvifLab lab, OnvifMedia media, MediaSnapshotAdapter snapshots,
        @Value("${voglander.onvif.lab-person-node:${voglander.onvif.lab-media-node:${local.zlm.server-id:}}}") String node,
        @Value("${voglander.vision.onvif-person-enabled:false}") boolean feature,
        @Value("${voglander.vision.internal-token:}") String token) {
        this.lab = lab;
        this.media = media;
        this.snapshots = snapshots;
        this.node = node;
        this.enabled = feature && token.length() >= 32 && !node.isBlank();
        this.worker = new OnvifLabPersonWorker(WORKER, token);
    }

    @GetMapping
    public ResponseEntity<AjaxResult<State>> state(@RequestAttribute("onvifActor") String actor) {
        return success(new State(enabled, lab.state(actor).owned()));
    }

    @PostMapping
    public ResponseEntity<AjaxResult<OnvifLabPersonWorker.Result>> detect(
        @RequestAttribute("onvifActor") String actor,
        @RequestParam(name = "substream", defaultValue = "false") boolean substream) {
        if (!enabled) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "尚未配置 ONVIF Lab 人形检测");
        if (!slot.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "已有一次 Lab 画面检测在运行");
        try {
            String session = lab.ownedFixtureSession(actor);
            URI stream = lab.ownedFixtureStream(actor, substream);
            media.node(node);
            try (var snapshot = snapshots.capture(new MediaSnapshotCommand(node, stream.toASCIIString(), 5))) {
                var result = worker.inspect(snapshot);
                // Fail closed if the owner stopped their fixture while ZLM/YOLO were running.
                if (!session.equals(lab.ownedFixtureSession(actor))) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "模拟 Server 会话已变化，请重新验证");
                }
                return success(result);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Lab 人形检测已中断");
        } catch (IOException unavailable) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "未获取到模拟相机有效画面，或人形模型暂不可用");
        } finally {
            slot.release();
        }
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> rejected(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(error.getStatusCode().value(), error.getReason()));
    }

    private static <T> ResponseEntity<AjaxResult<T>> success(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(value));
    }
}
