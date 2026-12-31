package io.github.lunasaw.voglander.web.api.vision.pipeline;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateCanvas;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateCanvas.Edge;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateCanvas.Node;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateDraftService;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/vision/pipeline-templates")
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionTemplateCanvasController extends VisionTemplateHttp {
    private final VisionTemplateDraftService drafts;

    public VisionTemplateCanvasController(AuthenticatedUserResolver authentication, Validator validator,
        VisionTemplateDraftService drafts) {
        super(authentication, validator);
        this.drafts = drafts;
    }

    private record SaveReq(@Positive int expectedVersion, String templateName, List<Node> nodes, List<Edge> edges) { }
    public record NodeVO(String id, String kind, int x, int y, Map<String, BigDecimal> config) { }
    public record EdgeVO(String from, String fromPort, String to, String toPort) { }
    public record DraftVO(String draftId, String templateName, int version, String state,
                          List<NodeVO> nodes, List<EdgeVO> edges, boolean complete) { }
    public record ReleaseVO(String releaseId, String templateName, int revision,
                            List<NodeVO> nodes, List<EdgeVO> edges, boolean complete) { }

    @GetMapping("/drafts/{draftId}/canvas")
    @Operation(summary = "管理员读取草稿画布及完整性，已发布草稿只读")
    public ResponseEntity<AjaxResult<DraftVO>> draft(@RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("draftId") String id) {
        return ok(view(drafts.canvas(actor(bearer), identifier(id))));
    }

    @GetMapping("/{releaseId}/canvas")
    @Operation(summary = "管理员查看当前或历史发布版本的只读画布")
    public ResponseEntity<AjaxResult<ReleaseVO>> release(@RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("releaseId") String id) {
        var value = drafts.releaseCanvas(actor(bearer), identifier(id));
        return ok(new ReleaseVO(value.releaseId(), value.templateName(), value.revision(), nodes(value.canvas()),
            edges(value.canvas()), value.canvas().complete()));
    }

    @PostMapping("/drafts/{draftId}/canvas")
    @Operation(summary = "管理员按版本保存受信任节点和连线，允许暂存未连接的草稿")
    public ResponseEntity<AjaxResult<DraftVO>> save(@RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("draftId") String id, HttpServletRequest request) {
        long actor = actor(bearer);
        var input = read(request);
        if (!validator.validate(input).isEmpty()) throw invalid();
        var canvas = new VisionTemplateCanvas(input.nodes(), input.edges());
        return ok(view(drafts.saveCanvas(actor, identifier(id), input.expectedVersion(), input.templateName(), canvas)));
    }

    private static SaveReq read(HttpServletRequest request) {
        var body = object(VisionPipelineJson.read(request), "expectedVersion", "templateName", "nodes", "edges");
        if (!(body.get("expectedVersion") instanceof Integer version)
            || !(body.get("nodes") instanceof JSONArray steps) || steps.size() > 5
            || !(body.get("edges") instanceof JSONArray links) || links.size() > 4) throw invalid();
        String name = VisionDraftRequest.templateName(text(body, "templateName"));
        var nodes = new ArrayList<Node>();
        var edges = new ArrayList<Edge>();
        for (Object raw : steps) {
            var step = object(raw, "id", "kind", "x", "y", "config");
            if (!(step.get("x") instanceof Integer x) || !(step.get("y") instanceof Integer y)
                || !(step.get("config") instanceof JSONObject config)) throw invalid();
            BigDecimal threshold = null;
            if (!config.isEmpty()) {
                if (config.size() != 1 || !(config.get("confidenceMin") instanceof Number number)) throw invalid();
                threshold = number instanceof BigDecimal decimal ? decimal : new BigDecimal(number.toString());
            }
            nodes.add(new Node(text(step, "id"), text(step, "kind"), x, y, threshold));
        }
        for (Object raw : links) {
            var link = object(raw, "from", "fromPort", "to", "toPort");
            edges.add(new Edge(text(link, "from"), text(link, "fromPort"), text(link, "to"), text(link, "toPort")));
        }
        return new SaveReq(version, name, nodes, edges);
    }

    private static JSONObject object(Object value, String... keys) {
        if (!(value instanceof JSONObject object) || !object.keySet().equals(Set.of(keys))) throw invalid();
        return object;
    }

    private static String text(JSONObject object, String key) {
        if (!(object.get(key) instanceof String text)) throw invalid();
        return text;
    }

    private static DraftVO view(VisionTemplateDraftService.DraftCanvas value) {
        return new DraftVO(value.draftId(), value.templateName(), value.version(), value.state(),
            nodes(value.canvas()), edges(value.canvas()), value.canvas().complete());
    }

    private static List<NodeVO> nodes(VisionTemplateCanvas canvas) {
        return canvas.nodes().stream().map(n -> new NodeVO(n.id(), n.kind(), n.x(), n.y(),
            n.confidenceMin() == null ? Map.of() : Map.of("confidenceMin", n.confidenceMin()))).toList();
    }

    private static List<EdgeVO> edges(VisionTemplateCanvas canvas) {
        return canvas.edges().stream().map(e -> new EdgeVO(e.from(), e.fromPort(), e.to(), e.toPort())).toList();
    }
}
