package io.github.lunasaw.voglander.web.api.image;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import io.github.lunasaw.voglander.common.constant.ApiConstant;
import io.github.lunasaw.voglander.common.constant.image.ImageConstant;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskCommandDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageCollectionEnrichedDTO;
import io.github.lunasaw.voglander.service.image.ImageCollectionApplicationService;
import io.github.lunasaw.voglander.service.image.ImageCollectionCreateCommand;
import io.github.lunasaw.voglander.service.task.BusinessTaskAuthorizationService;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.web.api.image.assembler.ImageCollectionWebAssembler;
import io.github.lunasaw.voglander.web.api.image.req.ImageCollectionCreateReq;
import io.github.lunasaw.voglander.web.api.image.req.ImageCollectionQueryReq;
import io.github.lunasaw.voglander.web.api.image.req.ImageCollectionRescheduleReq;
import io.github.lunasaw.voglander.web.api.image.vo.ImageAssetConstraintsVO;
import io.github.lunasaw.voglander.web.api.image.vo.ImageCollectionCreateVO;
import io.github.lunasaw.voglander.web.api.image.vo.ImageCollectionVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;

/** Image-specific task creation and enriched query facade. Generic controls stay in BusinessTaskController. */
@RestController
@ConditionalOnProperty(prefix = "voglander.image", name = "enabled", havingValue = "true", matchIfMissing = true)
@RequestMapping(ApiConstant.API_INDEX_V1 + "/image-collection-tasks")
@Tag(name = "图像采集")
public class ImageCollectionController {
    private final ImageActorResolver actorResolver;
    private final ImageCollectionApplicationService applicationService;
    private final ImageCollectionWebAssembler assembler;
    private final ImageProperties properties;
    private final BusinessTaskAuthorizationService taskAuthorizationService;

    public ImageCollectionController(ImageActorResolver actorResolver,
        ImageCollectionApplicationService applicationService, ImageCollectionWebAssembler assembler,
        ImageProperties properties, BusinessTaskAuthorizationService taskAuthorizationService) {
        this.actorResolver = actorResolver;
        this.applicationService = applicationService;
        this.assembler = assembler;
        this.properties = properties;
        this.taskAuthorizationService = taskAuthorizationService;
    }

    @GetMapping("/constraints")
    @Operation(summary = "图像采集约束")
    public AjaxResult<Map<String, Object>> constraints(@RequestHeader("Authorization") String authorization) {
        UserDTO actor = actorResolver.resolve(authorization); actorResolver.require(actor, ImageConstant.PERMISSION_COLLECTION_QUERY);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("minIntervalSeconds", properties.getCollection().getMinIntervalSeconds());
        result.put("maxPlannedCount", properties.getCollection().getMaxPlannedCount());
        result.put("modes", new String[] {"ONCE", "SCHEDULED"});
        result.put("retentionPolicies", new String[] {ImageConstant.RETENTION_PERMANENT});
        return AjaxResult.success(result);
    }

    @PostMapping
    @Operation(summary = "创建图像采集任务")
    public AjaxResult<ImageCollectionCreateVO> create(@RequestHeader("Authorization") String authorization,
        @Parameter(required = false, description = "可选兼容幂等键，1-128 个可见 ASCII 字符；图像 UI 调用必须提供")
        @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
        @RequestBody ImageCollectionCreateReq request) {
        UserDTO actor = actorResolver.resolve(authorization); actorResolver.require(actor, ImageConstant.PERMISSION_COLLECTION_CREATE);
        if (request == null || actor.getId() == null) throw new ServiceException(ServiceExceptionEnum.PARAM_ERROR);
        ImageCollectionCreateCommand command = new ImageCollectionCreateCommand(request.getTaskName(), request.getCollectionMode(),
            request.getDeviceId(), request.getChannelId(), request.scheduleStart(), request.scheduleEnd(), request.getIntervalSeconds(),
            request.getRetentionPolicy(), "USER", actor.getId().toString(), null, idempotencyKey,
            request.getRegionCode(), request.getRegionVersion());
        return AjaxResult.success(assembler.toCreateVO(applicationService.create(command)));
    }

    @PostMapping("/getPage")
    @Operation(summary = "图像采集任务分页")
    public AjaxResult<Map<String, Object>> page(@RequestHeader("Authorization") String authorization,
        @RequestBody(required = false) ImageCollectionQueryReq request,
        @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        UserDTO actor = actorResolver.resolve(authorization); actorResolver.require(actor, ImageConstant.PERMISSION_COLLECTION_QUERY);
        if (request == null) request = new ImageCollectionQueryReq();
        var scope = taskAuthorizationService.imageCollectionQueryScope(actor);
        Page<ImageCollectionEnrichedDTO> source = request.getRegionCode() == null && request.getRegionVersion() == null
            ? applicationService.getEnrichedPage(request.getTaskName(), request.getCollectionMode(), request.getState(),
                request.getDeviceId(), request.getChannelId(), scope, page, size)
            : applicationService.getEnrichedPage(request.getTaskName(), request.getCollectionMode(), request.getState(),
                request.getDeviceId(), request.getChannelId(), scope, page, size,
                request.getRegionCode(), request.getRegionVersion());
        List<ImageCollectionVO> items = new ArrayList<>(); for (ImageCollectionEnrichedDTO item : source.getRecords()) items.add(assembler.toVO(item));
        Map<String, Object> response = new LinkedHashMap<>(); response.put("total", source.getTotal()); response.put("items", items);
        return AjaxResult.success(response);
    }

    @GetMapping("/{taskId}")
    @Operation(summary = "图像采集任务详情")
    public AjaxResult<ImageCollectionVO> detail(@RequestHeader("Authorization") String authorization, @PathVariable String taskId) {
        UserDTO actor = actorResolver.resolve(authorization); actorResolver.require(actor, ImageConstant.PERMISSION_COLLECTION_QUERY);
        ImageCollectionVO result = assembler.toVO(applicationService.getEnrichedDetail(taskId,
            taskAuthorizationService.imageCollectionQueryScope(actor)));
        if (result == null) throw new ServiceException(ServiceExceptionEnum.TASK_NOT_FOUND);
        return AjaxResult.success(result);
    }

    @PostMapping("/{taskId}:reschedule")
    @Operation(summary = "重排程图像采集任务")
    public AjaxResult<ImageCollectionVO> reschedule(@RequestHeader("Authorization") String authorization,
        @PathVariable String taskId, @RequestBody ImageCollectionRescheduleReq request) {
        UserDTO actor = actorResolver.resolve(authorization);
        taskAuthorizationService.requireControl(actor, ImageConstant.TASK_TYPE_IMAGE_COLLECTION);
        if (request == null || request.getExpectedVersion() == null || request.getExpectedVersion() < 0) {
            throw new ServiceException(ServiceExceptionEnum.PARAM_ERROR)
                .setDetailMessage("expectedVersion is required and must be non-negative");
        }
        BizTaskCommandDTO command = new BizTaskCommandDTO();
        command.setTaskId(taskId); command.setExpectedVersion(request.getExpectedVersion());
        command.setScheduleStartTime(request.scheduleStart()); command.setScheduleEndTime(request.scheduleEnd());
        command.setIntervalSeconds(request.getIntervalSeconds()); command.setReason(request.getReason());
        command.setActorType("USER"); command.setActorId(actor.getId() == null ? null : actor.getId().toString());
        command.setRequestedAt(java.time.LocalDateTime.now());
        BizTaskDTO updated = applicationService.reschedule(command);
        ImageCollectionVO vo = assembler.toVO(applicationService.getEnrichedDetail(updated.getTaskId(),
            taskAuthorizationService.controlLookupScope(actor)));
        return AjaxResult.success(vo);
    }
}
