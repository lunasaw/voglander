package io.github.lunasaw.voglander.web.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import lombok.RequiredArgsConstructor;

/** Register the media service in the new single-site install; leave other installations alone. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.bootstrap.local-media", havingValue = "true")
public class SingleSiteMediaInitializer implements ApplicationRunner {
    private final MediaNodeManager nodes;
    @Value("${local.zlm.server-id}") private String serverId;
    @Value("${local.zlm.port}") private int port;
    @Value("${local.zlm.secret}") private String secret;

    @Override
    public void run(ApplicationArguments args) {
        MediaNodeDTO node = nodes.getDTOByServerId(serverId);
        if (node != null) return;
        node = new MediaNodeDTO();
        node.setServerId(serverId);
        node.setName("Voglander 本机媒体服务");
        node.setHost("http://127.0.0.1:" + port);
        node.setSecret(secret);
        node.setEnabled(true);
        node.setHookEnabled(true);
        node.setWeight(1);
        nodes.createMediaNode(node);
    }
}
