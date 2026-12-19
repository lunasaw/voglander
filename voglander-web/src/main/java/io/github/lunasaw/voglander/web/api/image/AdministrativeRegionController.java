package io.github.lunasaw.voglander.web.api.image;

import java.util.Set;
import java.util.function.Supplier;

import io.github.lunasaw.voglander.common.constant.ApiConstant;
import io.github.lunasaw.voglander.common.constant.image.ImageConstant;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.service.image.AdministrativeRegionCoverage;
import io.github.lunasaw.voglander.service.image.AdministrativeRegionInventory;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping(ApiConstant.API_INDEX_V1 + "/administrative-regions")
@ConditionalOnProperty(name = "voglander.administrative-regions.enabled", havingValue = "true")
public class AdministrativeRegionController {
    private final AuthenticatedUserResolver users;
    private final AdministrativeRegionCoverage coverage;
    private final AdministrativeRegionInventory inventory;

    @GetMapping("/coverage")
    @Operation(summary = "站点管理员核对当前行政区划版本、来源及覆盖清单")
    public ResponseEntity<AjaxResult<AdministrativeRegionCoverage.Report>> coverage(HttpServletRequest request) {
        return read(() -> {
            admin(request, false);
            return coverage.report();
        });
    }

    @GetMapping("/inventory")
    @Operation(summary = "按当前目录和绑定修订查询地图设备及在线机位")
    public ResponseEntity<AjaxResult<AdministrativeRegionInventory.Inventory>> inventory(HttpServletRequest request,
        @RequestParam(required = false) String regionCode, @RequestParam(required = false) String regionVersion,
        @RequestParam(required = false) String catalogIdentity) {
        return read(() -> {
            long actor = admin(request, true);
            var params = request.getParameterMap();
            if (!params.keySet().equals(Set.of("regionCode", "regionVersion", "catalogIdentity"))
                || params.values().stream().anyMatch(values -> values.length != 1)) {
                throw new ServiceException(400, "区划查询参数无效");
            }
            return inventory.read(actor, regionCode, regionVersion, catalogIdentity);
        });
    }

    private long admin(HttpServletRequest request, boolean needsCollection) {
        var actor = users.resolveBearer(request.getHeader("Authorization"));
        if (!Long.valueOf(1).equals(actor.getId()) || !Integer.valueOf(1).equals(actor.getStatus())
            || needsCollection && (actor.getPermissions() == null
            || !actor.getPermissions().contains(ImageConstant.PERMISSION_COLLECTION_CREATE))) {
            throw new ServiceException(403, "无权限执行此操作");
        }
        return actor.getId();
    }

    private static <T> ResponseEntity<AjaxResult<T>> read(Supplier<T> reader) {
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(reader.get()));
        } catch (ServiceException rejected) {
            throw rejected;
        } catch (RuntimeException unavailable) {
            throw new ServiceException(503, "区划查询暂不可用");
        }
    }

    @ExceptionHandler(ServiceException.class)
    public ResponseEntity<AjaxResult<Void>> rejected(ServiceException failure) {
        Integer code = failure.getCode();
        int status = Integer.valueOf(ServiceExceptionEnum.LOGIN_REQUIRED.getCode()).equals(code) ? 401
            : code != null && Set.of(400, 403, 409).contains(code) ? code : 503;
        String message = switch (status) {
            case 401 -> "未登录或 token 已过期";
            case 403 -> "无权限执行此操作";
            case 400 -> "区划查询参数无效";
            case 409 -> "目录或绑定已变化，请重新查询";
            default -> "区划查询暂不可用";
        };
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(AjaxResult.error(status, message));
    }
}
