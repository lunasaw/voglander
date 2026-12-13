package io.github.lunasaw.voglander.web.api.runtime.fields;

import static org.junit.jupiter.api.Assertions.*;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.web.api.image.req.ImageAssetQueryReq;
import io.github.lunasaw.voglander.web.api.image.req.ImageCollectionQueryReq;
import io.github.lunasaw.voglander.web.api.task.req.BusinessTaskExecutionPageReq;
import io.github.lunasaw.voglander.web.api.task.req.BusinessTaskPageReq;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = {"voglander.task.enabled=true", "voglander.task.runtime-enabled=false"})
class TaskFieldsIT extends FieldHttp {
    private static final String IMAGES = "/api/v1/images";
    private static final String COLLECTION = "/api/v1/image-collection-tasks";
    private static final String TASKS = "/api/v1/business-tasks";

    @AfterEach
    void clean() {
        db.update("DELETE FROM tb_image_asset_source");
        db.update("DELETE FROM tb_image_asset");
        db.update("DELETE FROM tb_image_collection_region_scope");
        db.update("DELETE FROM tb_image_collection_config");
        db.update("DELETE FROM tb_biz_task_execution");
        db.update("DELETE FROM tb_biz_task");
    }

    private List<JSONObject> query(String path, Object filter, int total, int count) throws Exception {
        return page(write("POST", path, filter).getJSONObject("data"), total, count);
    }

    @Test
    void collectionConstraints() throws Exception {
        var constraints = get(COLLECTION + "/constraints");
        same(response(17900833).getJSONObject("data"), constraints, "modes");
        assertEquals(30, constraints.get("minIntervalSeconds"));
        assertEquals(10000, constraints.get("maxPlannedCount"));
        assertEquals(List.of("PERMANENT"), constraints.get("retentionPolicies"));
    }

    @Test
    void imageAssets() throws Exception {
        var list = IMAGES + "/getPage";
        query(list, null, 0, 0);
        imageCounts(0, 0, 0, 0);
        for (var item : rows(17900823)) asset(item, item.getString("assetId"), 0);
        imageCounts(2, 2, 2, 0);
        var assets = query(list, null, 2, 2);
        for (var item : rows(17900823)) {
            checkAsset(item, assets.stream().filter(a -> a.get("assetId").equals(item.get("assetId"))).findFirst().orElseThrow());
        }
        var filter = new ImageAssetQueryReq();
        filter.setAssetName("南门");
        checkAsset(rows(17900824).get(0), query(list, filter, 1, 1).get(0));
        db.update("UPDATE tb_image_asset SET status='DELETE_FAILED' WHERE asset_id='A'");
        imageCounts(2, 1, 2, 1);
        db.update("UPDATE tb_image_asset SET create_time='2001-01-01 00:00:00' WHERE asset_id='B'");
        imageCounts(2, 1, 1, 1);

        db.update("DELETE FROM tb_image_asset_source");
        db.update("DELETE FROM tb_image_asset");
        var first = rows(17900827).get(0);
        var last = rows(17900828).get(0);
        for (int i = 1; i <= 25; i++) {
            asset(i == 25 ? last : first, i == 1 ? "P1" : i == 25 ? "P2" : "middle-" + i, i);
        }
        var front = query(list + "?page=1&size=24", null, 25, 24);
        checkAsset(first, front.get(0));
        for (int i = 1; i < front.size(); i++) {
            assertEquals("middle-" + (i + 1), front.get(i).get("assetId"));
            assertEquals(first.get("sourceType"), front.get(i).get("sourceType"));
        }
        checkAsset(last, query(list + "?page=2&size=24", null, 25, 1).get(0));
    }

    private void asset(JSONObject item, String id, int sequence) {
        db.update("""
            INSERT INTO tb_image_asset(asset_id,asset_name,storage_provider,storage_key,content_type,image_format,
              file_size,width,height,checksum,captured_at,ingested_at,owner_type,owner_id,create_time)
            VALUES(?,?,'LOCAL',?,'image/png',?,?,?,?,?,datetime('2025-01-01', ?),CURRENT_TIMESTAMP,'USER','1',?)
            """, id, item.get("assetName"), id, item.get("imageFormat"), item.get("fileSize"), item.get("width"),
            item.get("height"), "a".repeat(64), "-" + sequence + " seconds", LocalDateTime.now());
        db.update("""
            INSERT INTO tb_image_asset_source(asset_id,source_type,source_system,source_entity_type,source_entity_id)
            VALUES(?,?,'LOCAL','UPLOAD',?)
            """, id, item.get("sourceType"), id);
    }

    private void checkAsset(JSONObject expected, JSONObject actual) {
        same(expected, actual, "assetId", "assetName", "width", "height", "fileSize", "imageFormat", "sourceType", "status");
        assertEquals(actual.get("assetId"), actual.get("sourceEntityId"));
    }

    private void imageCounts(int total, int available, int today, int failures) throws Exception {
        var stats = get(IMAGES + "/statistics");
        assertEquals(total, stats.get("total"));
        assertEquals(available, stats.get("available"));
        assertEquals(today, stats.get("today"));
        assertEquals(failures, stats.get("deleteFailed"));
    }

    private void task(String id, String name, String state, int order) {
        db.update("""
            INSERT INTO tb_biz_task(task_id,task_type,task_name,task_mode,state,payload,payload_version,
              owner_type,owner_id,version,create_time)
            VALUES(?,'IMAGE_COLLECTION',?,'ONCE',?,?,1,'USER','1',2,datetime('2025-01-01',?))
            """, id, name, state, JSON.toJSONString(Map.of()), "-" + order + " seconds");
    }

    @Test
    void taskCounts() throws Exception {
        var states = List.of("SCHEDULED", "RUNNING", "RUNNING", "PAUSED", "CANCELLING", "FAILED", "COMPLETED", "PARTIAL_COMPLETED");
        for (int i = 0; i < states.size(); i++) task("count-" + i, states.get(i), states.get(i), i);
        LocalDate today = LocalDate.now();
        db.update("UPDATE tb_biz_task SET completed_time=? WHERE state='COMPLETED'", today.atStartOfDay().minusSeconds(1));
        db.update("UPDATE tb_biz_task SET completed_time=? WHERE state='PARTIAL_COMPLETED'", today.atStartOfDay().plusSeconds(1));
        var before = get(TASKS + "/statistics");
        same(response(17900843).getJSONObject("data"), before, "runningCount");
        for (var field : List.of("scheduledCount", "pausedCount", "cancellingCount", "failedCount", "completedTodayCount")) {
            assertEquals(1, before.get(field), field);
        }
        db.update("UPDATE tb_biz_task SET state='COMPLETED',completed_time=? WHERE state='CANCELLING'", LocalDateTime.now());
        var after = get(TASKS + "/statistics");
        assertEquals(0, after.get("cancellingCount"));
        assertEquals(2, after.get("completedTodayCount"));
        same(before, after, "scheduledCount", "pausedCount", "failedCount", "runningCount");
    }

    @Test
    void taskPages() throws Exception {
        String list = TASKS + "/getPage";
        String history = "/api/v1/business-task-executions/getPage";
        query(list, null, 0, 0);
        query(history, null, 0, 0);
        for (var row : rows(17900844)) {
            task(row.getString("taskId"), row.getString("taskName"), row.getString("state"), 1);
        }
        var south = new BusinessTaskPageReq();
        south.setTaskName("南门");
        same(rows(17900845).get(0), query(list, south, 1, 1).get(0), "taskId", "taskName", "taskType", "version", "state");
        var tasks = query(list, null, 2, 2);
        assertEquals(List.of("B", "A"), tasks.stream().map(row -> row.get("taskId")).toList());
        for (var task : tasks) assertFalse(task.containsKey("capabilities"));
        // Capabilities belong to BusinessTaskDetailVO, not the page item.
        var detail = get(TASKS + "/A");
        assertTrue(detail.getJSONArray("capabilities").containsAll(rows(17900844).get(0).getJSONArray("capabilities")));

        var execution = rows(17900847).get(0);
        db.update("""
            INSERT INTO tb_biz_task_execution(execution_id,task_id,state,planned_at,attempt_count,max_attempts)
            VALUES(?,?,?,datetime(?,'unixepoch'),?,?)
            """, execution.get("executionId"), execution.get("taskId"), execution.get("state"),
            execution.getLongValue("plannedAt") / 1000, execution.get("attemptCount"), execution.get("maxAttempts"));
        var selection = new BusinessTaskExecutionPageReq();
        selection.setTaskId("A");
        same(execution, query(history, selection, 1, 1).get(0),
            "executionId", "taskId", "state", "plannedAt", "attemptCount", "maxAttempts");
        selection.setTaskId("B");
        query(history, selection, 0, 0);
        db.update("DELETE FROM tb_biz_task_execution");
        db.update("DELETE FROM tb_biz_task");
        pages(list, false, 17900850, 17900851);
    }

    @Test
    void collectionPages() throws Exception {
        String list = COLLECTION + "/getPage";
        query(list, null, 0, 0);
        for (var row : rows(17900830)) {
            task(row.getString("taskId"), row.getString("taskName"), row.getString("state"), 1);
            bind(row.getString("taskId"), row);
        }
        var initial = query(list, null, 2, 2);
        for (var expected : rows(17900830)) {
            checkCollection(expected, initial.stream().filter(i -> expected.get("taskId").equals(i.get("taskId"))).findFirst().orElseThrow());
        }
        var added = rows(17900837).get(0);
        task(added.getString("taskId"), added.getString("taskName"), added.getString("state"), 0);
        bind(added.getString("taskId"), added);
        regionPage(17900837);
        bind(added.getString("taskId"), rows(17900840).get(0));
        regionPage(17900831);
        regionPage(17900840);
        clean();
        pages(list, true, 17900838, 17900839);
    }

    private void pages(String list, boolean collection, int firstId, int lastId) throws Exception {
        var first = rows(firstId).get(0);
        var last = rows(lastId).get(0);
        var ids = IntStream.rangeClosed(1, 21).mapToObj(i -> i == 1 ? "P1" : i == 21 ? "P2" : "middle-" + i).toList();
        for (int i = 0; i < ids.size(); i++) {
            var item = i == 20 ? last : first;
            task(ids.get(i), item.getString("taskName"), item.getString("state"), i);
            if (collection) bind(ids.get(i), item);
        }
        var front = query(list + "?page=1&size=20", null, 21, 20);
        assertEquals(ids.subList(0, 20), front.stream().map(i -> i.get("taskId")).toList());
        var end = query(list + "?page=2&size=20", null, 21, 1).get(0);
        for (var row : front) {
            same(first, row, "state", "taskName");
            if (collection) same(first, row, "deviceId", "channelId", "regionVersion", "regionCode");
            else same(first, row, "taskType", "version");
        }
        if (collection) {
            checkCollection(first, front.get(0));
            checkCollection(last, end);
        } else {
            same(first, front.get(0), "taskId", "taskName", "state", "taskType", "version");
            same(last, end, "taskId", "taskName", "state", "taskType", "version");
        }
    }

    private void bind(String task, JSONObject row) {
        db.update("DELETE FROM tb_image_collection_region_scope WHERE task_id=?", task);
        db.update("DELETE FROM tb_image_collection_config WHERE task_id=?", task);
        var region = row.getString("regionCode");
        var version = row.getString("regionVersion");
        String snapshot = JSON.toJSONString(Map.of("regionCode", region, "regionVersion", version));
        db.update("INSERT INTO tb_image_collection_config(task_id,device_id,channel_id,capture_options) VALUES(?,?,?,?)",
            task, row.get("deviceId"), row.get("channelId"), snapshot);
        db.update("INSERT INTO tb_image_collection_region_scope(task_id,region_version,region_code) VALUES(?,?,?)",
            task, version, region);
    }

    private void regionPage(int mock) throws Exception {
        var expected = rows(mock);
        var filter = new ImageCollectionQueryReq();
        filter.setRegionCode(expected.get(0).getString("regionCode"));
        filter.setRegionVersion(expected.get(0).getString("regionVersion"));
        var items = query(COLLECTION + "/getPage", filter, expected.size(), expected.size());
        for (int i = 0; i < items.size(); i++) checkCollection(expected.get(i), items.get(i));
    }

    private void checkCollection(JSONObject expected, JSONObject row) {
        same(expected, row, "taskId", "taskName", "deviceId", "channelId", "regionCode", "regionVersion", "state");
        assertFalse(row.containsKey("collectionMode"));
        assertEquals(expected.get("collectionMode"), row.get("taskMode"));
        assertEquals("PERMANENT", row.get("retentionPolicy"));
    }
}
