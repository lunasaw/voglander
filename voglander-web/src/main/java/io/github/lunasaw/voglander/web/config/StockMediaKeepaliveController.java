package io.github.lunasaw.voglander.web.config;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.zlm.hook.param.OnServerKeepaliveHookParam;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** The stock media bridge is private; inspect its real peer before the servlet request is recycled. */
@RestController
@ConditionalOnProperty(name = "voglander.bootstrap.stock-media-cluster", havingValue = "true")
public class StockMediaKeepaliveController {
    static final String PATH = "/index/hook/on_stock_server_keepalive";
    private static final String BEIJING = "zlm-product";
    private static final String SHANGHAI = "zlm-shanghai";
    private final MediaNodeManager nodes;

    public StockMediaKeepaliveController(MediaNodeManager nodes) {
        this.nodes = nodes;
    }

    @PostMapping(value = PATH, consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Integer>> keepalive(@RequestBody OnServerKeepaliveHookParam event,
        HttpServletRequest request) {
        String id = event.getMediaServerId();
        var registered = matchesStockPeer(id, request.getRemoteAddr()) ? nodes.getDTOByServerId(id) : null;
        if (registered == null || registered.getId() == null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code", -1));
        }
        var update = new MediaNodeDTO();
        update.setId(registered.getId());
        update.setStatus(1);
        update.setKeepalive(System.currentTimeMillis());
        // Do not upsert: deletion concurrent with this callback must not recreate a node.
        nodes.updateMediaNode(update);
        return ResponseEntity.ok(Map.of("code", 0));
    }

    private boolean matchesStockPeer(String id, String address) {
        if (!(BEIJING.equals(id) || SHANGHAI.equals(id)) || address == null || address.isBlank()
            || !(address.indexOf(':') >= 0 || address.matches("[0-9.]+"))) return false;
        try {
            var peer = InetAddress.getByName(address);
            // getRemoteAddr is the socket peer. Never honor forwarding headers here.
            return BEIJING.equals(id) ? peer.isLoopbackAddress() : Arrays.asList(shanghaiPeers()).contains(peer);
        } catch (UnknownHostException ignored) {
            return false; // Do not accept if private DNS has not published this node.
        }
    }

    InetAddress[] shanghaiPeers() throws UnknownHostException {
        return InetAddress.getAllByName("media-shanghai");
    }
}
