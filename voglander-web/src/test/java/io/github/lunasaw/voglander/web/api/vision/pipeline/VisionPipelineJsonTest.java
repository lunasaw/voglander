package io.github.lunasaw.voglander.web.api.vision.pipeline;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class VisionPipelineJsonTest {
    @Test
    void rejectsDuplicateKeysAndNonJsonExtensionsBeforeBinding() {
        var response = SharedApifox.response("page:VisionPipeline:saveCanvas", "POST",
            "/api/v1/vision/pipeline-templates/drafts/{draftId}/canvas");
        String input = response.body();
        assertEquals(JSON.parseObject(input), VisionPipelineJson.read(request(input)));
        String key = JSON.toJSONString("confidenceMin");
        int start = input.indexOf(key);
        int end = input.indexOf('}', start);
        assertTrue(start > 0 && end > start);
        String duplicate = input.substring(0, end) + "," + input.substring(start);
        for (String invalid : List.of(duplicate, duplicate.replaceFirst("confidenceMin", "\\\\u0063onfidenceMin"),
            input.replace(key, "'confidenceMin'"), input.substring(0, end) + "," + input.substring(end),
            input + input, input + ",", "/* */" + input, input.replace(key, "confidenceMin"))) {
            assertThrows(ServiceException.class, () -> VisionPipelineJson.read(request(invalid)));
        }
    }

    private static MockHttpServletRequest request(String input) {
        var request = new MockHttpServletRequest();
        request.setContentType("application/json");
        request.setContent(input.getBytes(UTF_8));
        return request;
    }
}
