package io.github.lunasaw.voglander.service.vision.orchestration;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Reads each graph afresh from the locked, reviewed Apifox detail and validation bindings. */
public final class FlowGraphSamples {
    private FlowGraphSamples() { }

    public static JSONObject data(String name, String route) {
        var response = SharedApifox.response("page:VisionPlugins:flow" + name,
            route.equals("validate") ? "POST" : "GET", "/api/v1/vision/plugin-flows/" + route);
        assertEquals(200, response.status());
        return JSON.parseObject(response.body()).getJSONObject("data");
    }

    public static JSONObject detail(String name) {
        return data("Detail" + name, "tasks/{taskId}");
    }
}
