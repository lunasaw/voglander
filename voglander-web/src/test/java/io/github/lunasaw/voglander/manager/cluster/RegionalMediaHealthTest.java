package io.github.lunasaw.voglander.manager.cluster;

import static io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Health.READY;
import static io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Health.UNAVAILABLE;
import static io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Health.UNKNOWN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import org.junit.jupiter.api.Test;

class RegionalMediaHealthTest {
    @Test
    void usesAuthenticatedMediaIdentityAndNeverReusesObservationForChangedEndpoint() throws Exception {
        var store=mock(RegionalMediaStore.class);
        var nodes=mock(MediaNodeManager.class);
        var response=new AtomicReference<>("east");
        var http=HttpServer.create(new InetSocketAddress("127.0.0.1",0),1);
        http.createContext("/index/api/getServerConfig", exchange -> {
            boolean authenticated = "POST".equals(exchange.getRequestMethod())
                && exchange.getRequestURI().getRawQuery()==null
                && "secret=lab-token".equals(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));
            byte[] payload=(authenticated
                ? "{\"code\":0,\"data\":[{\"general.mediaServerId\":\"" + response.get() + "\"}]}"
                : "{\"code\":-100}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,payload.length);
            try (var out=exchange.getResponseBody()) { out.write(payload); }
        });
        http.start();
        try {
            var node=new MediaNodeDTO();
            node.setServerId("east");
            node.setHost("http://127.0.0.1:"+http.getAddress().getPort());
            node.setSecret("lab-token");
            node.setEnabled(true);
            when(nodes.getDTOByServerId("east")).thenReturn(node);
            when(store.read()).thenReturn(Optional.of(new RegionalMediaTopology(1,true,Map.of(),Map.of(),
                Map.of("east",new RegionalMediaTopology.NodePolicy("east",1,false,
                    Set.of(RegionalMediaPlanner.Operation.GB_RECEIVE))))));
            var health=new RegionalMediaHealth(store,nodes,new ObjectMapper());
            assertEquals(UNKNOWN,health.health(node));
            health.refresh();
            await(health,node,READY);
            response.set("not-east");
            health.refresh();
            await(health,node,UNAVAILABLE);
            response.set("east");
            node.setSecret("changed");
            assertEquals(UNKNOWN,health.health(node));
            health.refresh();
            await(health,node,UNAVAILABLE);
            when(store.read()).thenReturn(Optional.of(RegionalMediaTopology.empty()));
            health.refresh();
            assertEquals(UNKNOWN,health.health(node));
        } finally {
            http.stop(0);
        }
    }

    private void await(RegionalMediaHealth module,MediaNodeDTO node, RegionalMediaPlanner.Health expected) throws Exception {
        long deadline=System.nanoTime()+Duration.ofSeconds(4).toNanos();
        while (module.health(node)!=expected && System.nanoTime()<deadline) {
            module.refresh();
            Thread.sleep(25);
        }
        assertEquals(expected,module.health(node));
    }
}
