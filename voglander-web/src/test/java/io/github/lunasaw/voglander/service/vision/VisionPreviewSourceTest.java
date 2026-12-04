package io.github.lunasaw.voglander.service.vision;

import static org.junit.jupiter.api.Assertions.*;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;

class VisionPreviewSourceTest {
    @Test void usesOnlyTheEventChannelFromItsActualLiveHitBatch() {
        var event = JSONObject.of("deviceId","d","channelId","chan");
        var hit = JSONObject.of("deviceId","d","channelId","chan","verdict","HIT","unitId","task_fixture_"+"a".repeat(32));
        var batch = JSONObject.of("summary",JSONObject.of("template","SINGLE_LIVE"),
            "results",JSONArray.of(JSONObject.of("deviceId","d","channelId","other","unitId","direct-input"),hit));
        assertEquals(hit.getString("unitId"), VisionPreviewSource.match(event,batch));
        event.put("channelId","other");
        assertNull(VisionPreviewSource.match(event,batch));
        batch.getJSONObject("summary").put("template","ARCHIVE");
        event.put("channelId","chan");
        assertNull(VisionPreviewSource.match(event,batch));
    }
}
