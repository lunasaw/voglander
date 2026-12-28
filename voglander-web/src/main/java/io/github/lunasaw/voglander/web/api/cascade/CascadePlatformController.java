package io.github.lunasaw.voglander.web.api.cascade;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import io.github.lunasaw.voglander.common.constant.ApiConstant;
import io.github.lunasaw.voglander.common.constant.device.StartupExampleIdentity;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeClientScheduler;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeLocalAddress;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import io.github.lunasaw.voglander.web.api.cascade.assembler.CascadeWebAssembler;
import io.github.lunasaw.voglander.web.api.cascade.req.CascadePlatformCreateReq;
import io.github.lunasaw.voglander.web.api.cascade.req.CascadePlatformPageReq;
import io.github.lunasaw.voglander.web.api.cascade.req.CascadePlatformUpdateReq;
import io.github.lunasaw.voglander.web.api.cascade.resp.CascadePlatformListResp;
import io.github.lunasaw.voglander.web.api.cascade.vo.CascadePlatformVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * 级联上级平台管理 API
 *
 * <p>
 * 遵循 device 模块 Web 范式���分页 POST /getPage + @RequestBody PageReq，返回 VO/ListResp；
 * 时间字段统一 Unix 毫秒；CRUD 入参用 Req + WebAssembler 转 DTO。
 * </p>
 *
 * @author luna
 */
@RestController
@RequestMapping(ApiConstant.API_INDEX_V1 + "/cascade/platform")
@Tag(name = "级联平台管理", description = "级联上级平台 CRUD + 注册调度启停")
public class CascadePlatformController {

    @Autowired
    private CascadePlatformManager    cascadePlatformManager;

    @Autowired
    private CascadeClientScheduler    cascadeClientScheduler;

    @Autowired
    private CascadeWebAssembler       cascadeWebAssembler;

    @Autowired
    private VoglanderSipClientProperties sipClientProperties;

    @PostMapping
    @Operation(summary = "新增上级平台")
    public AjaxResult<Long> add(@RequestBody CascadePlatformCreateReq req) {
        CascadePlatformDTO dto = cascadeWebAssembler.toDTO(req);
        if (StartupExampleIdentity.upstreamPlatform(dto.getPlatformId())) return reservedExample();
        resolveLocalEndpoint(dto);
        synchronized (cascadeClientScheduler) {
            Long id = cascadePlatformManager.add(dto);
            if (id != null) {
                dto.setId(id);
                // 调度器按主键重新读取，只有已启用的记录才会发起注册。
                cascadeClientScheduler.startPlatform(dto);
            }
            return AjaxResult.success(id);
        }
    }

    @PutMapping("/{id}")
    @Operation(summary = "更新上级平台")
    public AjaxResult<Boolean> update(@PathVariable Long id, @RequestBody CascadePlatformUpdateReq req) {
        CascadePlatformDTO dto = cascadeWebAssembler.toDTO(req);
        dto.setId(id);
        synchronized (cascadeClientScheduler) {
            return updateAndSchedule(id, dto);
        }
    }

    private AjaxResult<Boolean> updateAndSchedule(Long id, CascadePlatformDTO dto) {
        CascadePlatformDTO current = cascadePlatformManager.getById(id);
        if (example(current) || StartupExampleIdentity.upstreamPlatform(dto.getPlatformId())) {
            return reservedExample();
        }
        if (current != null && (dto.getPlatformIp() != null || dto.getLocalIp() != null)) {
            String peer = StringUtils.defaultIfBlank(dto.getPlatformIp(), current.getPlatformIp());
            String localIp = dto.getLocalIp() == null ? current.getLocalIp() : dto.getLocalIp();
            dto.setLocalIp(CascadeLocalAddress.resolve(localIp, sipClientProperties.getDomain(), peer));
        }
        boolean ok = cascadePlatformManager.update(dto);
        if (ok && current != null && Integer.valueOf(1).equals(current.getEnabled())) {
            if (registrationChanged(current, dto)) {
                if (dto.getPlatformId() != null && !dto.getPlatformId().equals(current.getPlatformId())) {
                    cascadeClientScheduler.stopPlatform(id);
                }
                cascadeClientScheduler.startPlatform(dto);
            } else if (changed(dto.getKeepaliveInterval(), current.getKeepaliveInterval())
                || changed(dto.getRegisterExpires(), current.getRegisterExpires())) {
                cascadeClientScheduler.refreshRegistrations();
            }
        }
        return AjaxResult.success(ok);
    }

    private static boolean registrationChanged(CascadePlatformDTO current, CascadePlatformDTO patch) {
        return changed(patch.getPlatformId(), current.getPlatformId())
            || changed(patch.getPlatformIp(), current.getPlatformIp())
            || changed(patch.getPlatformPort(), current.getPlatformPort())
            || changed(patch.getPlatformDomain(), current.getPlatformDomain())
            || changed(patch.getLocalClientId(), current.getLocalClientId())
            || changed(patch.getLocalIp(), current.getLocalIp())
            || changed(patch.getLocalPort(), current.getLocalPort())
            || changed(patch.getTransport(), current.getTransport())
            || changed(patch.getUsername(), current.getUsername())
            || changed(patch.getPassword(), current.getPassword());
    }

    private static boolean changed(Object next, Object previous) {
        return next != null && !Objects.equals(previous, next);
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "删除上级平台")
    public AjaxResult<Boolean> delete(@PathVariable Long id) {
        synchronized (cascadeClientScheduler) {
            boolean ok = cascadePlatformManager.delete(id);
            if (ok) cascadeClientScheduler.stopPlatform(id);
            return AjaxResult.success(ok);
        }
    }

    @GetMapping("/{id}")
    @Operation(summary = "查询上级平台详情")
    public AjaxResult<CascadePlatformVO> getById(@PathVariable Long id) {
        CascadePlatformDTO dto = cascadePlatformManager.getById(id);
        return AjaxResult.success(CascadePlatformVO.convertVO(dto));
    }

    @PostMapping("/getPage")
    @Operation(summary = "分页查询上级平台", description = "POST 条件分页，返回 total + items（VO，时间毫秒）")
    public AjaxResult<CascadePlatformListResp> getPage(
        @RequestBody(required = false) CascadePlatformPageReq pageReq,
        @RequestParam(defaultValue = "1") int page,
        @RequestParam(defaultValue = "10") int size) {
        CascadePlatformDTO query = cascadeWebAssembler.pageReqToQueryDto(pageReq);
        Page<CascadePlatformDTO> dtoPage = cascadePlatformManager.getPage(query, page, size);

        List<CascadePlatformVO> items = dtoPage.getRecords().stream()
            .map(CascadePlatformVO::convertVO)
            .collect(Collectors.toList());

        CascadePlatformListResp resp = new CascadePlatformListResp();
        resp.setTotal(dtoPage.getTotal());
        resp.setItems(items);
        return AjaxResult.success(resp);
    }

    @PostMapping("/{id}/enable")
    @Operation(summary = "启用上级平台（enabled=1 + 启动注册保活调度）")
    public AjaxResult<Boolean> enable(@PathVariable Long id) {
        // 旧记录可能已持久化回环地址，启用时一并修正。
        CascadePlatformDTO platform = cascadePlatformManager.getById(id);
        if (example(platform)) return reservedExample();
        if (platform != null) {
            String previousIp = platform.getLocalIp();
            Integer previousPort = platform.getLocalPort();
            resolveLocalEndpoint(platform);
            if (!Objects.equals(previousIp, platform.getLocalIp()) || !Objects.equals(previousPort, platform.getLocalPort())) {
                CascadePlatformDTO patch = new CascadePlatformDTO();
                patch.setId(id);
                patch.setLocalIp(platform.getLocalIp());
                patch.setLocalPort(platform.getLocalPort());
                if (!cascadePlatformManager.update(patch)) return AjaxResult.success(false);
            }
        }
        // 与调度器的刷新共用锁，避免写入后、启动前被重复调度。
        synchronized (cascadeClientScheduler) {
            boolean ok = cascadePlatformManager.enablePlatform(id);
            if (ok && platform != null) {
                cascadeClientScheduler.startPlatform(platform);
            }
            return AjaxResult.success(ok);
        }
    }

    private static boolean example(CascadePlatformDTO platform) {
        return platform != null && StartupExampleIdentity.upstreamPlatform(platform.getPlatformId());
    }

    private static <T> AjaxResult<T> reservedExample() {
        return AjaxResult.error(409, "启动示例平台不可编辑或启用，请添加实际平台");
    }

    private void resolveLocalEndpoint(CascadePlatformDTO dto) {
        dto.setLocalIp(CascadeLocalAddress.resolve(dto.getLocalIp(), sipClientProperties.getDomain(), dto.getPlatformIp()));
        if (dto.getLocalPort() == null) {
            dto.setLocalPort(sipClientProperties.getPort());
        }
    }

    @PostMapping("/{id}/disable")
    @Operation(summary = "停用上级平台（enabled=0 + 停止注册保活调度）")
    public AjaxResult<Boolean> disable(@PathVariable Long id) {
        // 停止与停用写入之间，刷新不能读到旧的启用值并重建任务。
        synchronized (cascadeClientScheduler) {
            cascadeClientScheduler.stopPlatform(id);
            return AjaxResult.success(cascadePlatformManager.disablePlatform(id));
        }
    }

    @PostMapping("/refresh")
    @Operation(summary = "批量刷新注册调度（加载 enabled=1 平台启动任务）")
    public AjaxResult<Void> refresh() {
        cascadeClientScheduler.refreshRegistrations();
        return AjaxResult.success();
    }
}
