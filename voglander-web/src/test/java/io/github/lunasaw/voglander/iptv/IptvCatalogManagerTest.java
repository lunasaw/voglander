package io.github.lunasaw.voglander.iptv;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Channel;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Dimension;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Entry;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Query;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Totals;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Change;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Claim;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Detail;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Mode;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Trigger;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskExecutionQueryDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskQueryDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskExecutionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.iptv.IptvCatalogManager;
import io.github.lunasaw.voglander.manager.manager.iptv.IptvSyncLogManager;
import io.github.lunasaw.voglander.manager.manager.iptv.IptvSyncManager;
import io.github.lunasaw.voglander.service.task.BusinessTaskAuthorizationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IptvCatalogManagerTest extends BaseTest {
    @TempDir static Path directory;
    @Autowired private JdbcTemplate sql;
    @Autowired private IptvSyncLogManager logs;
    @Autowired private IptvSyncManager writer;
    @Autowired private IptvCatalogManager catalog;
    @Autowired private BusinessTaskAuthorizationService authorization;
    @Autowired private BizTaskManager tasks;
    @Autowired private BizTaskExecutionManager executions;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry registry) {
        if (!Boolean.getBoolean("iptv.test.external-database")) {
            registry.add("spring.datasource.dynamic.datasource.master.url",
                () -> "jdbc:sqlite:" + directory.resolve("catalog.db") + "?busy_timeout=10000");
        }
        registry.add("local.sip.server.enabled", () -> false);
        registry.add("local.sip.client.enabled", () -> false);
    }

    @Test
    void mergesBatchesAndFiltersLiteralsWithoutDuplicateRows() {
        var claim = reserve(Mode.INCREMENTAL);
        writer.dictionary(claim, Dimension.CATEGORY, List.of(new Entry(null, "news", "新闻"),
            new Entry(null, "edu", "教育"), new Entry(null, "spare", "未用")), details("categories"));
        writer.dictionary(claim, Dimension.COUNTRY, List.of(new Entry(null, "CN", "中国"),
            new Entry(null, "US", "美国"), new Entry(null, "GB", "英国")), details("countries"));
        writer.dictionary(claim, Dimension.LANGUAGE, List.of(new Entry(null, "eng", "英语"),
            new Entry(null, "zho", "中文")), details("languages"));
        var snapshot = channels(1000, 0);
        assertThat(writer.channels(claim, snapshot, details("channels"))).isEqualTo(new Change(1000, 0, 0));
        var first = catalog.byChannelId("item1");
        assertThat(catalog.byId(first.id())).isEqualTo(first);
        assertThat(first.categoryIds()).containsExactly("edu", "news");
        assertThat(first.languageCodes()).containsExactly("eng", "zho");
        assertThat(catalog.totals()).isEqualTo(new Totals(1000, 3, 2, 3));
        assertThat(catalog.list(Dimension.CATEGORY)).extracting(Entry::code).containsExactly("edu", "news", "spare");
        assertThat(catalog.list(Dimension.LANGUAGE)).extracting(Entry::code).containsExactly("eng", "zho");
        assertThat(catalog.list(Dimension.COUNTRY)).extracting(Entry::code).containsExactly("CN", "GB", "US");
        assertThat(catalog.byCategory()).allSatisfy(row ->
            assertThat(row.channelCount()).isEqualTo(row.code().equals("spare") ? 0 : 1000));
        assertThat(catalog.byCountry()).allSatisfy(row ->
            assertThat(row.channelCount()).isEqualTo(row.code().equals("GB") ? 0 : 500));
        var query = new Query("%_'", "新闻", List.of("CN", "US"), List.of("zh", "en"));
        var page = catalog.page(query, 3, 50);
        assertThat(page.total()).isEqualTo(1000);
        assertThat(page.items()).hasSize(50);
        assertThat(page.items().get(0).channelId()).isEqualTo("item899");
        assertThat(catalog.page(new Query(null, "news", List.of("US"), List.of("en")), 1, 1000).items()).hasSize(500);
        assertThat(catalog.page(new Query(null, "absent", List.of(), List.of()), 1, 1).total()).isZero();
        assertThat(catalog.page(new Query("' or 1=1", null, List.of(), List.of()), 1, 1).total()).isZero();
        var edited = channels(1000, 200);
        assertThat(writer.channels(claim, edited, details("channels"))).isEqualTo(new Change(0, 200, 800));
        var after = catalog.byChannelId("item1");
        assertThat(after.id()).isEqualTo(first.id());
        assertThat(after.createTime()).isEqualTo(first.createTime());
        assertThat(after.logo()).isNull();
        assertThat(after.languageCodes()).containsExactly("zho");
        assertThat(writer.channels(claim, edited, details("channels"))).isEqualTo(new Change(0, 0, 1000));
        assertThat(catalog.byChannelId("item1")).isEqualTo(after);
        assertThat(writer.channels(claim, edited.subList(0, 1), details("channels"))).isEqualTo(new Change(0, 0, 1));
        assertThat(catalog.totals().channelCount()).isEqualTo(1000);
        assertThat(catalog.page(query, Integer.MAX_VALUE, 1000).items()).isEmpty();
        assertThatThrownBy(() -> catalog.page(query, 0, 10)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> catalog.page(query, 1, 1001)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void updatesOnlySelectedDictionaryKeysAcrossBatchBoundaries() {
        var claim = reserve(Mode.INCREMENTAL);
        var original = IntStream.rangeClosed(0, 1000).mapToObj(i -> new Entry(null, "lang" + i, "Name" + i)).toList();
        var delta = List.of(new Entry(null, "lang0", "Changed"), original.get(500), new Entry(null, "lang1000", "New"));
        assertThat(writer.dictionary(claim, Dimension.LANGUAGE, original, details("languages")))
            .isEqualTo(new Change(1001, 0, 0));
        assertThat(writer.dictionary(claim, Dimension.LANGUAGE, original, details("languages")))
            .isEqualTo(new Change(0, 0, 1001));
        assertThat(writer.dictionary(claim, Dimension.LANGUAGE, delta, details("languages")))
            .isEqualTo(new Change(0, 2, 1));
        assertThat(catalog.list(Dimension.LANGUAGE)).hasSize(1001).extracting(Entry::name)
            .contains("Changed", "New", "Name501").doesNotContain("Name0", "Name1000");
    }

    @Test
    void fullRebuildPreservesCaseSensitiveIdsAndUsesOnlyKnownAliases() {
        var claim = reserve(Mode.FULL);
        writer.channels(claim, channels(5, 0), details("channels"));
        var rows = List.of(
            Channel.input("Case", "first", null, "CN", List.of(), List.of("zh")),
            Channel.input("case", "second", null, "CN", List.of("news"), List.of("zho")),
            Channel.input("cmn", "third", null, "CN", List.of(), List.of("cmn")));
        writer.channels(claim, rows, details("channels"));
        assertThat(catalog.byChannelId("item1")).isNull();
        assertThat(catalog.byChannelId("Case").name()).isEqualTo("first");
        assertThat(catalog.byChannelId("case").name()).isEqualTo("second");
        assertThat(catalog.totals().channelCount()).isEqualTo(3);
        var chinese = new Query(null, null, List.of(), List.of("zh"));
        assertThat(catalog.page(chinese, 1, 20).total()).isEqualTo(1);
        writer.dictionary(claim, Dimension.LANGUAGE, List.of(new Entry(null, "zho", "中文")), details("languages"));
        assertThat(catalog.page(chinese, 1, 20).items()).extracting(Channel::channelId)
            .containsExactlyInAnyOrder("Case", "case");
        assertThat(catalog.page(new Query(null, "news", List.of(), List.of()), 1, 10).items()).isEmpty();
        assertThatThrownBy(() -> writer.channels(claim, List.of(), details("channels")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(catalog.totals().channelCount()).isEqualTo(3);
    }

    @Test
    void unchangedOrFailedGroupsDoNotPublishAnotherCacheVersion() {
        var claim = reserve(Mode.INCREMENTAL);
        var input = channels(2, 0);
        var details = details("channels");
        writer.channels(claim, input, details);
        String revision = "SELECT revision FROM tb_iptv_sync_log WHERE task_id=?";
        int accepted = sql.queryForObject(revision, Integer.class, claim.taskId());
        assertThat(accepted).isPositive();
        assertThat(writer.channels(claim, input, details)).isEqualTo(new Change(0, 0, 2));
        assertThat(sql.queryForObject(revision, Integer.class, claim.taskId())).isEqualTo(accepted);
        logs.fail(claim, details);
        assertThat(sql.queryForObject(revision, Integer.class, claim.taskId())).isEqualTo(accepted);
        assertThat(logs.page("FAILED", 1, 1).items().get(0).skippedCount()).isEqualTo(2);
    }

    @Test
    void rejectsExpiredAndReplacedClaimsAndRepairsAbandonedLogOnce() {
        var claim = reserve(Mode.FULL);
        assertThat(logs.hasActive()).isTrue();
        assertThat(logs.owns(claim)).isTrue();
        assertThat(logs.recover()).isZero();
        sql.update("UPDATE tb_biz_task_execution SET attempt_count=2 WHERE execution_id=?", claim.executionId());
        assertThat(logs.owns(claim)).isFalse();
        assertThatThrownBy(() -> writer.channels(claim, channels(5, 0), details("channels")))
            .isInstanceOf(IllegalStateException.class);
        sql.update("UPDATE tb_biz_task_execution SET attempt_count=1,lease_until=? WHERE execution_id=?",
            LocalDateTime.now().minusMinutes(2), claim.executionId());
        assertThat(logs.owns(claim)).isFalse();
        assertThatThrownBy(() -> writer.channels(claim, channels(2, 0), details("channels")))
            .isInstanceOf(IllegalStateException.class);
        assertThat(catalog.totals().channelCount()).isZero();
        assertThat(logs.recover()).isEqualTo(1);
        assertThat(logs.recover()).isZero();
        assertThat(logs.hasActive()).isFalse();
        var failed = logs.page("FAILED", 1, 20);
        assertThat(failed.total()).isEqualTo(1);
        assertThat(failed.items().get(0).endTime()).isNotNull();
        assertThatThrownBy(() -> logs.complete(claim)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void hidesBothTaskAndExecutionFromGlobalScopes() {
        var claim = reserve(Mode.INCREMENTAL);
        var admin = new UserDTO();
        admin.setId(1L);
        admin.setPermissions(List.of(TaskConstant.PERMISSION_QUERY, TaskConstant.PERMISSION_CONTROL, "iptv:sync"));
        var query = new BizTaskQueryDTO();
        for (String filter : List.of("IPTV_SYNC", "iptv_sync", " Iptv_SyNc ", " IPTV_SYNC ")) {
            query.setTaskType(filter);
            var scope = authorization.queryScope(admin, filter);
            var page = tasks.getPage(query, scope, 1, 10);
            assertThat(page.getTotal()).isZero();
            assertThat(page.getRecords()).isEmpty();
        }
        query.setTaskType(TaskConstant.IPTV_SYNC);
        var executionQuery = new BizTaskExecutionQueryDTO();
        executionQuery.setTaskId(claim.taskId());
        for (var scope : List.of(authorization.queryScope(admin, null), authorization.controlLookupScope(admin))) {
            assertThat(tasks.getByTaskId(claim.taskId(), scope)).isNull();
            assertThat(tasks.getPage(query, scope, 1, 10).getTotal()).isZero();
            assertThat(executions.getByExecutionId(claim.executionId(), scope)).isNull();
            assertThat(executions.getPage(executionQuery, scope, 1, 10).getTotal()).isZero();
        }
    }

    private Claim reserve(Mode mode) {
        var now = LocalDateTime.now();
        var claim = new Claim("task-" + UUID.randomUUID(), "exec-" + UUID.randomUUID(), 1, mode);
        sql.update("INSERT INTO tb_biz_task (task_id,task_type,task_name,task_mode,state,owner_type,owner_id,payload,payload_version)"
            + " VALUES (?,?,?,'ONCE','RUNNING','SYSTEM','iptv',?,1)", claim.taskId(), TaskConstant.IPTV_SYNC, "IPTV",
            JSON.toJSONString(Map.of("mode", mode.name())));
        sql.update("INSERT INTO tb_biz_task_execution (execution_id,task_id,planned_at,state,attempt_count,claim_token,lease_until)"
            + " VALUES (?,?,?,'RUNNING',1,?,?)", claim.executionId(), claim.taskId(), now, UUID.randomUUID().toString(),
            now.plusMinutes(5));
        logs.reserve(claim.taskId(), claim.executionId(), mode, Trigger.MANUAL, null);
        return claim;
    }

    private List<Channel> channels(int count, int changed) {
        return IntStream.range(0, count).mapToObj(i -> Channel.input("item" + i, "Name%_'" + i,
            i < changed ? null : "https://example.invalid/" + i, i % 2 == 0 ? "CN" : "US",
            List.of("edu", "news"), i < changed ? List.of("zho") : List.of("eng", "zho"))).toList();
    }

    private List<Detail> details(String endpoint) {
        return List.of(new Detail(endpoint));
    }
}
