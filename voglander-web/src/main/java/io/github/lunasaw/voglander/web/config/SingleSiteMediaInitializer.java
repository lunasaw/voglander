package io.github.lunasaw.voglander.web.config;

import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaStore;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaTopology;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaTopology.NodePolicy;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import lombok.RequiredArgsConstructor;

/** Registers stock node metadata; only native ZLM hooks can mark the nodes online. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.bootstrap.local-media", havingValue = "true")
public class SingleSiteMediaInitializer implements ApplicationRunner {
    private static final String SHANGHAI_ID = "zlm-shanghai";
    private static final String SHANGHAI_ENDPOINT = "http://media-shanghai:18082";
    private static final int CAPACITY = 64;
    private static final Set<Operation> OPERATIONS = Set.of(Operation.GB_RECEIVE, Operation.ONVIF_PULL, Operation.GB_SEND);

    private final MediaNodeManager nodes;
    private final RegionalMediaStore regional;
    @Value("${local.zlm.server-id}") private String serverId;
    @Value("${local.zlm.port}") private int port;
    @Value("${local.zlm.secret}") private String secret;
    @Value("${voglander.bootstrap.stock-media-cluster:false}") private boolean stockCluster;

    @Override
    public void run(ApplicationArguments args) {
        register(serverId, "http://127.0.0.1:" + port, stockCluster ? "北京" : "Voglander 本机媒体服务", 1);
        if (!stockCluster) return;
        register(SHANGHAI_ID, SHANGHAI_ENDPOINT, "上海", 0);
        if (regional.read().filter(policy -> policy.revision() == 0).isEmpty()) return;
        var proposal = new RegionalMediaTopology(0, false, Map.of(), Map.of(), Map.of(
            serverId, new NodePolicy("beijing", CAPACITY, false, OPERATIONS),
            SHANGHAI_ID, new NodePolicy("shanghai", CAPACITY, false, OPERATIONS)));
        try {
            regional.replace(proposal, "system-stock-media");
        } catch (IllegalStateException concurrent) {
            // Another initializer or the operator set a policy first. Never overwrite it.
            if (regional.read().filter(policy -> policy.revision() > 0).isEmpty()) throw concurrent;
        }
    }

    private void register(String id, String host, String name, int weight) {
        if (nodes.getDTOByServerId(id) != null) return;
        var node = new MediaNodeDTO();
        node.setServerId(id);
        node.setName(name);
        node.setHost(host);
        node.setSecret(secret);
        node.setEnabled(true);
        node.setHookEnabled(true);
        node.setWeight(weight);
        node.setStatus(0);
        nodes.createMediaNode(node);
    }
}
