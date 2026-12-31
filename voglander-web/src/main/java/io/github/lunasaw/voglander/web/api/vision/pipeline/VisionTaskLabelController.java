package io.github.lunasaw.voglander.web.api.vision.pipeline;

import java.util.LinkedHashSet;
import java.util.List;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTaskLabelManager;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTaskLabelService;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/vision/pipeline-tasks")
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionTaskLabelController extends VisionTemplateHttp {
    private static final int MAX_GROUP = 32;
    private static final int MAX_TAG = 20;
    private static final int MAX_TAGS = 8;
    private final VisionTaskLabelService labels;

    public VisionTaskLabelController(AuthenticatedUserResolver authentication, Validator validator,
                                     VisionTaskLabelService labels) {
        super(authentication, validator);
        this.labels = labels;
    }

    public record LabelsReq(@Min(0) @Max(Integer.MAX_VALUE - 1) int expectedVersion, String groupName,
                            List<String> tags) { }
    public record LabelsVO(String taskId, String groupName, List<String> tags, int labelVersion) { }
    public record OrganizedListVO(List<JSONObject> items, long total) { }

    @GetMapping("/organized")
    @Operation(summary = "按组、标签、任务及模板版本精确筛选可见任务",
        description = "按创建时间、任务号倒序。默认第 1 页，每页 20 条，允许 1–100 条。空组名仅匹配未分组任务，省略组名不限。")
    public ResponseEntity<AjaxResult<OrganizedListVO>> organized(
        @RequestHeader(value = "Authorization", required = false) String bearer,
        @RequestParam(value = "pageNum", defaultValue = "1") int page,
        @RequestParam(value = "pageSize", defaultValue = "20") int size,
        @RequestParam(value = "taskId", required = false) String taskId,
        @RequestParam(value = "releaseId", required = false) String releaseId,
        @RequestParam(value = "groupName", required = false) String groupName,
        @RequestParam(value = "tag", required = false) String tag, HttpServletRequest request) {
        long actor = actor(bearer);
        if (page < 1 || size < 1 || size > 100) throw invalid();
        for (String name : List.of("pageNum", "pageSize", "taskId", "releaseId", "groupName", "tag")) {
            String[] values = request.getParameterValues(name);
            if (values != null && values.length != 1) throw invalid();
        }
        if (taskId != null) identifier(taskId);
        if (releaseId != null) identifier(releaseId);
        if (groupName != null) validateText(groupName, MAX_GROUP, true);
        if (tag != null) validateText(tag, MAX_TAG, false);
        var result = labels.page(actor, new VisionTaskLabelManager.Query(page, size, taskId, releaseId, groupName, tag));
        return ok(new OrganizedListVO(result.items().stream().map(VisionTaskLabelController::item).toList(), result.total()));
    }

    private static JSONObject item(VisionTaskLabelManager.Item entry) {
        var item = VisionTemplateTaskAssembler.item(entry.task());
        item.put("groupName", entry.labels().groupName());
        item.put("tags", entry.labels().tags());
        item.put("labelVersion", entry.labels().labelVersion());
        item.put("canEditLabels", entry.canEditLabels());
        return item;
    }

    @PostMapping("/{taskId}/labels")
    @Operation(summary = "按版本整体替换人员检测任务的分组及标签",
        description = "管理员或具备任务控制资格的本人可整理终态任务。首次版本为 0，清空也递增版本。无权或不存在返回 403，过期返回 409。")
    public ResponseEntity<AjaxResult<LabelsVO>> replace(
        @RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("taskId") String taskId, HttpServletRequest request) {
        long actor = actor(bearer);
        identifier(taskId);
        var input = parse(VisionPipelineJson.read(request));
        var saved = labels.replace(actor, taskId, input.expectedVersion(), input.groupName(), input.tags());
        return ok(new LabelsVO(saved.taskId(), saved.groupName(), saved.tags(), saved.labelVersion()));
    }

    private LabelsReq parse(JSONObject body) {
        if (body.size() != 3 || !(body.get("expectedVersion") instanceof Integer version)
            || !(body.get("groupName") instanceof String group) || !(body.get("tags") instanceof JSONArray values)
            || values.size() > MAX_TAGS) throw invalid();
        validateText(group, MAX_GROUP, true);
        var tags = new LinkedHashSet<String>();
        for (Object value : values) {
            if (!(value instanceof String tag) || !tags.add(tag)) throw invalid();
            validateText(tag, MAX_TAG, false);
        }
        var result = new LabelsReq(version, group, List.copyOf(tags));
        if (!validator.validate(result).isEmpty()) throw invalid();
        return result;
    }

    private static void validateText(String value, int max, boolean allowEmpty) {
        if (allowEmpty && value.isEmpty()) return;
        if (value.isEmpty() || value.codePointCount(0, value.length()) > max
            || space(value.codePointAt(0)) || space(value.codePointBefore(value.length()))
            || value.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.SURROGATE)) {
            throw invalid();
        }
    }

    private static boolean space(int codePoint) {
        return Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint) || codePoint == 0xfeff;
    }
}
