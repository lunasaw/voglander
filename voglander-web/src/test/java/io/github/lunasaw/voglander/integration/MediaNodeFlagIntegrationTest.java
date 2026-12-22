package io.github.lunasaw.voglander.integration;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.repository.entity.MediaNodeDO;
import io.github.lunasaw.voglander.support.TestDataCleaner;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;
import io.github.lunasaw.voglander.web.api.business.startup.StartupAnalysis;

/** 非 SQLite 环境需通过标准 master 数据源参数指定已建表的独立空库。 */
@DirtiesContext
class MediaNodeFlagIntegrationTest extends BaseAsyncTest {

    @TempDir
    static Path directory;

    @DynamicPropertySource
    static void isolateDefaultDatabase(DynamicPropertyRegistry properties) {
        String url = "spring.datasource.dynamic.datasource.master.url";
        if (System.getProperty(url) == null && System.getenv("SPRING_DATASOURCE_DYNAMIC_DATASOURCE_MASTER_URL") == null) {
            // 探测线程和测试线程共用本类临时文件，允许 CacheTestConfig 启用 WAL，避免共享内存库的 schema 锁。
            properties.add(url, () -> "jdbc:sqlite:" + directory.resolve("media-node-flags.db") + "?busy_timeout=10000");
        }
    }

    @Autowired
    private MediaNodeManager nodes;

    @Autowired
    private StartupAnalysis analysis;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TestDataCleaner cleaner;

    private final List<String> serverIds = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        serverIds.forEach(cleaner::deleteMediaNodeByServerId);
    }

    @Test
    void emptyTableAndBackgroundProbe() {
        assertThat(nodes.getEnabledNodes()).isEmpty();
        assertThat(nodes.getOnlineNodes()).isEmpty();
        assertProbe(0, 0);
    }

    @Test
    void enabledAndDisabledNodes() {
        Long online = createNode(true, 1, 1);
        Long offline = createNode(true, 0, 2);
        Long disabled = createNode(false, 1, 3);

        assertThat(nodes.getEnabledNodes()).extracting(MediaNodeDTO::getId).containsExactly(offline, online);
        assertThat(nodes.getOnlineNodes()).extracting(MediaNodeDTO::getId).containsExactly(online);
        assertThat(nodes.getEnabledAndOnlineNodes()).extracting(MediaNodeDTO::getId).containsExactly(online);

        MediaNodeDO filter = new MediaNodeDO();
        assertThat(nodes.listMediaNodeDTO(filter)).hasSize(3);
        filter.setEnabled(false);
        assertThat(nodes.getMediaNodeDTOByEntity(filter).getId()).isEqualTo(disabled);
        assertThat(nodes.listMediaNodeDTO(filter)).extracting(MediaNodeDTO::getId).containsExactly(disabled);
        filter.setHookEnabled(true);
        assertThat(nodes.pageQuery(1, 10, MediaNodeDTO.convertDTO(filter)).getRecords())
            .extracting(MediaNodeDTO::getId).containsExactly(disabled);
        assertProbe(2, 1);
    }

    @Test
    void updateAndConditionalDelete() {
        Long id = createNode(true, 1, 1);
        MediaNodeDTO update = new MediaNodeDTO();
        update.setId(id);
        update.setEnabled(false);
        update.setHookEnabled(true);
        nodes.updateMediaNode(update);

        MediaNodeDTO saved = nodes.getMediaNodeDTOById(id);
        assertThat(saved.getEnabled()).isFalse();
        assertThat(saved.getHookEnabled()).isTrue();
        assertThat(jdbc.queryForObject("SELECT enabled FROM tb_media_node WHERE id = ?", Integer.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT hook_enabled FROM tb_media_node WHERE id = ?", Integer.class, id)).isOne();
        assertThat(nodes.getEnabledNodes()).isEmpty();

        MediaNodeDO filter = new MediaNodeDO();
        filter.setServerId(saved.getServerId());
        filter.setEnabled(true);
        assertThat(nodes.deleteMediaNodeByCondition(filter)).isZero();
        assertThat(nodes.getMediaNodeDTOById(id)).isNotNull();
        filter.setEnabled(false);
        assertThat(nodes.deleteMediaNodeByCondition(filter)).isOne();
        assertThat(nodes.getMediaNodeDTOById(id)).isNull();
    }

    private Long createNode(boolean enabled, int status, int weight) {
        MediaNodeDTO node = new MediaNodeDTO();
        node.setServerId(UniqueKeyFactory.serverId());
        serverIds.add(node.getServerId());
        node.setHost("127.0.0.1");
        node.setSecret("test-only");
        node.setEnabled(enabled);
        node.setHookEnabled(!enabled);
        node.setStatus(status);
        node.setWeight(weight);
        node.setKeepalive(System.currentTimeMillis());
        return nodes.createMediaNode(node);
    }

    private void assertProbe(int configured, int healthy) {
        Instant start = Instant.now();
        analysis.refresh();
        await().atMost(10, SECONDS).untilAsserted(() -> {
            StartupAnalysis.Item zlm = analysis.snapshot().items().stream()
                .filter(item -> "zlm".equals(item.id())).findFirst().orElseThrow();
            assertThat(zlm.observedAt()).isAfterOrEqualTo(start);
            assertThat(zlm.configuredCount()).isEqualTo(configured);
            assertThat(zlm.healthyCount()).isEqualTo(healthy);
            if (configured == 0) {
                assertThat(zlm.status()).isEqualTo(StartupAnalysis.State.NOT_CONFIGURED);
            }
        });
    }
}
