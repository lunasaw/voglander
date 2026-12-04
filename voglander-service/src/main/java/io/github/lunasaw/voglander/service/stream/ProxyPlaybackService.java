package io.github.lunasaw.voglander.service.stream;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.StreamProxyManager;
import io.github.lunasaw.zlm.api.ZlmRestService;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class ProxyPlaybackService {
    private static final Set<Double> SPEEDS = Set.of(0.5, 1.0, 1.5, 2.0, 4.0);
    public static final int MAX_SEEK_SECONDS = 604800;

    private final StreamProxyManager proxies;
    private final MediaNodeManager nodes;

    public enum Action {
        PAUSE("pauseStream"), RESUME("pauseStream"), SEEK("seekStream"), SPEED("setStreamSpeed");

        private final String path;

        Action(String method) {
            this.path = "/index/api/" + method;
        }
    }

    public record Capability(Set<Action> actions, String reason) {
        static Capability unavailable(String reason) {
            return new Capability(Set.of(), reason);
        }
    }

    public record Command(Action action, Double positionSeconds, Double speed) {}

    private record Target(MediaNodeDTO node, String vhost, String app, String stream) {}

    public Capability capabilities(long id) {
        var target = target(id);
        return target == null ? Capability.unavailable("SOURCE_UNAVAILABLE") : capabilities(target);
    }

    public boolean dispatch(long id, Command command) {
        var fields = validate(command);
        var target = target(id);
        if (target == null || !capabilities(target).actions().contains(command.action())) {
            return false;
        }
        fields.put("vhost", target.vhost());
        fields.put("app", target.app());
        fields.put("stream", target.stream());
        try {
            var raw = ZlmRestService.doApiJson(target.node().getHost(), target.node().getSecret(),
                command.action().path, JSON.toJSONString(fields));
            var reply = JSON.parseObject(raw);
            return reply != null && Integer.valueOf(0).equals(reply.getInteger("code"));
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private Capability capabilities(Target target) {
        try {
            var apis = ZlmRestService.getApiList(target.node().getHost(), target.node().getSecret());
            if (apis == null || !Integer.valueOf(0).equals(apis.getCode()) || apis.getData() == null) {
                return Capability.unavailable("NODE_UNAVAILABLE");
            }
            Set<Action> actions = EnumSet.noneOf(Action.class);
            for (var action : Action.values()) {
                if (apis.getData().contains(action.path)) {
                    actions.add(action);
                }
            }
            return actions.isEmpty() ? Capability.unavailable("UNSUPPORTED_NODE") : new Capability(actions, null);
        } catch (RuntimeException ignored) {
            return Capability.unavailable("NODE_UNAVAILABLE");
        }
    }

    private Target target(long id) {
        var proxy = proxies.getById(id);
        if (proxy == null || !Integer.valueOf(1).equals(proxy.getStatus()) || proxy.getServerId() == null
            || proxy.getUrl() == null || proxy.getProxyKey() == null) {
            return null;
        }
        var source = proxy.getUrl().toLowerCase(Locale.ROOT);
        if (!(source.startsWith("rtsp://") || source.startsWith("rtsps://"))) {
            return null;
        }
        // The node issued this key when it created the proxy. It includes the effective vhost.
        var key = proxy.getProxyKey().split("/", -1);
        if (key.length != 3 || key[0].isBlank() || !key[1].equals(proxy.getApp()) || !key[2].equals(proxy.getStream())) {
            return null;
        }
        var node = nodes.getDTOByServerId(proxy.getServerId());
        return node == null || !Boolean.TRUE.equals(node.getEnabled()) ? null : new Target(node, key[0], key[1], key[2]);
    }

    private Map<String, Object> validate(Command command) {
        if (command == null || command.action() == null) {
            throw new IllegalArgumentException("请选择播放操作");
        }
        Map<String, Object> fields = new HashMap<>();
        switch (command.action()) {
            case PAUSE, RESUME -> {
                if (command.positionSeconds() != null || command.speed() != null) {
                    throw new IllegalArgumentException("暂停与恢复无需参数");
                }
                fields.put("pause", command.action() == Action.PAUSE);
            }
            case SEEK -> {
                var position = command.positionSeconds();
                if (position == null || position < 0 || position > MAX_SEEK_SECONDS
                    || position != Math.rint(position) || command.speed() != null) {
                    throw new IllegalArgumentException("跳转位置应为 0 到 604800 的整数秒");
                }
                fields.put("position", position.intValue());
            }
            case SPEED -> {
                if (command.speed() == null || !SPEEDS.contains(command.speed()) || command.positionSeconds() != null) {
                    throw new IllegalArgumentException("请选择支持的播放倍速");
                }
                fields.put("speed", command.speed());
            }
        }
        return fields;
    }
}
