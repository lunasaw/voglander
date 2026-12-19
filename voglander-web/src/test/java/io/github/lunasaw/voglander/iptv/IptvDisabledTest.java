package io.github.lunasaw.voglander.iptv;

import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvApiClient;
import io.github.lunasaw.voglander.service.iptv.IptvSyncJob;
import io.github.lunasaw.voglander.service.task.LongTaskHandlerRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import static org.assertj.core.api.Assertions.assertThat;

class IptvDisabledTest extends BaseTest {
    @Autowired private ApplicationContext application;
    @Autowired private LongTaskHandlerRegistry registry;

    @Test
    void defaultConfigurationRegistersNoIptvRoutesJobsOrRemoteClients() {
        var mapping = application.getBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class);
        assertThat(mapping.getHandlerMethods().keySet()).noneMatch(route -> route.getPatternValues().stream()
            .anyMatch(path -> path.startsWith("/iptv/")));
        assertThat(application.getBeansOfType(IptvApiClient.class)).isEmpty();
        assertThat(application.getBeansOfType(IptvSyncJob.class)).isEmpty();
        assertThat(registry.contains("IPTV_SYNC")).isFalse();
    }
}
