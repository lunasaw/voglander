package io.github.lunasaw.voglander.web.api.menu;

import java.util.ArrayList;
import java.util.List;

import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.tianyan.TianyanActors;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineMenuAccess;
import org.springframework.beans.factory.annotation.Value;

import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.domaon.dto.MenuDTO;
import io.github.lunasaw.voglander.manager.manager.MenuManager;
import io.github.lunasaw.voglander.web.api.menu.req.MenuReq;
import io.github.lunasaw.voglander.web.api.menu.vo.MenuResp;
import io.github.lunasaw.voglander.web.api.menu.vo.MenuVO;
import io.github.lunasaw.voglander.web.assembler.MenuWebAssembler;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;

/**
 * 菜单控制器
 *
 * @author luna
 */
@Slf4j
@RestController
@RequestMapping("/system/menu")
@Tag(name = "系统菜单管理", description = "系统菜单管理相关接口")
public class MenuController {
    @Autowired
    private MenuManager      menuManager;

    @Autowired
    private MenuWebAssembler menuWebAssembler;

    @Autowired private AuthService visionAuth;
    @Autowired(required = false)
    private io.github.lunasaw.voglander.manager.cluster.RegionalMediaStore regionalMediaStore;

    @Autowired private TianyanActors tianyanActors;
    @Autowired(required = false) private VisionPipelineMenuAccess pipelineMenu;

    @Value("${voglander.vision.enabled:false}")
    private boolean visionEnabled;

    @Value("${voglander.device-map.enabled:false}")
    private boolean deviceMapEnabled;

    @Value("${voglander.vision.fixture-tasks-enabled:false}")
    private boolean visionTasksEnabled;

    @Value("${voglander.vision.face-route.enabled:false}")
    private boolean faceRouteEnabled;

    /**
     * 获取用户所有菜单
     * 复杂业务场景：需要多表查询和树形构建，调用Manager层
     */
    @GetMapping("/all")
    @Operation(summary = "获取用户菜单", description = "获取当前登录用户的所有可访问菜单，返回树形结构")
    @ApiResponse(responseCode = "200", description = "获取成功",
        content = @Content(schema = @Schema(implementation = MenuResp[].class)))
    public AjaxResult<List<MenuResp>>
        getAllMenus(@Parameter(description = "访问令牌") @RequestHeader(value = "Authorization", required = false) String token) {
        if (StringUtils.isBlank(token) || !token.startsWith("Bearer ")) {
            return AjaxResult.error("请先登录");
        }

        var caller = visionAuth.getUserByToken(token.substring(7));
        if (caller == null || caller.getId() == null) {
            return AjaxResult.error("无效的token");
        }
        Long userId = caller.getId();

        // 复杂业务：获取用户菜单并构建树形结构，调用Manager
        List<MenuDTO> userMenus = menuManager.getUserMenus(userId);
        List<MenuDTO> menuTree = menuManager.buildMenuTree(userMenus);

        // 转换为响应格式
        List<MenuResp> menuRespList = menuWebAssembler.toRespList(menuTree);

        return AjaxResult.success(menuRespList);
    }

    /**
     * 获取用户权限菜单（前端路由格式）
     * 复杂业务场景：需要多表查询和树形构建，调用Manager层
     */
    @GetMapping("/permissions")
    @Operation(summary = "获取用户权限菜单", description = "获取当前登录用户的权限菜单，返回前端路由格式")
    @ApiResponse(responseCode = "200", description = "获取成功",
        content = @Content(schema = @Schema(implementation = MenuVO[].class)))
    public AjaxResult<List<MenuVO>>
        getUserPermissions(@Parameter(description = "访问令牌") @RequestHeader(value = "Authorization", required = false) String token) {
        if (StringUtils.isBlank(token) || !token.startsWith("Bearer ")) {
            return AjaxResult.error("请先登录");
        }

        var caller = visionAuth.getUserByToken(token.substring(7));
        if (caller == null || caller.getId() == null) {
            return AjaxResult.error("无效的token");
        }
        Long userId = caller.getId();

        // 复杂业务：获取用户菜单并构建树形结构，调用Manager
        List<MenuDTO> userMenus = menuManager.getUserMenus(userId);
        List<MenuDTO> menuTree = menuManager.buildMenuTree(userMenus);

        // 转换为前端路由格式
        List<MenuVO> menuVOList = MenuWebAssembler.toVOList(menuTree);
        boolean siteAdmin = Long.valueOf(1).equals(userId) && Integer.valueOf(1).equals(caller.getStatus());
        boolean tianyanEnrolled = tianyanActors.allows(userId.toString());
        if (siteAdmin || tianyanEnrolled) {
            menuVOList = new ArrayList<>(menuVOList);
            menuVOList.add(adminModule("TianyanWorkbench", "/tianyan", "天眼工作台",
                "mdi:map-search-outline", "/tianyan/index", 9989, tianyanEnrolled));
        }
        if (siteAdmin) {
            menuVOList = new ArrayList<>(menuVOList);
            menuVOList.add(adminModule("BusinessSettings", "/business-settings", "业务设置",
                "mdi:cog-outline", "/system/business-settings/index", 9988, true));
            // Navigation is available to the default site admin even before optional services are configured.
            // These badges are informational; the feature switches and service authorization stay unchanged.
            var visionPages = new ArrayList<>(List.of(
                adminModule("VisionTasks", "/synthetic-vision/tasks", "视觉任务",
                    "mdi:clipboard-play-outline", "/vision/synthetic/tasks", 9990, visionEnabled && visionTasksEnabled),
                adminModule("SyntheticFaceRoute", "/synthetic-vision/face-route", "天眼演练",
                    "mdi:crosshairs-gps", "/vision/synthetic/face-route", 9991, visionEnabled && faceRouteEnabled),
                adminModule("VisionOffline", "/synthetic-vision/offline", "离线检索",
                    "mdi:folder-search-outline", "/vision/synthetic/offline", 9992, visionEnabled),
                adminModule("NationalDeviceMap", "/device-map", "设备地图",
                    "mdi:map-outline", "/device/map/index", 9993, deviceMapEnabled),
                adminModule("VisionOnline", "/synthetic-vision/online", "在线检索",
                    "mdi:map-marker-radius-outline", "/vision/synthetic/online", 9994, visionEnabled)));
            if (pipelineMenu != null) {
                visionPages.add(pipelinePage());
            }
            menuVOList.add(visionGroup(visionPages));
            // Registration and the optional demo report their own state inside the admin page.
            menuVOList.add(adminModule("VisionPlugins", "/synthetic-vision/plugins", "插件管理",
                "mdi:puzzle-outline", "/vision/synthetic/plugins", 9993, true));
            addMediaOperations(menuVOList, adminModule("RegionalMediaWorkbench", "/media-orchestration", "集群编排",
                "mdi:lan-connect", "/media/orchestration/index", 9989, regionalPreviewEnabled
                    || (regionalMediaStore != null && regionalMediaStore.read().isPresent())));
        } else if (Integer.valueOf(1).equals(caller.getStatus()) && canOpenPipeline(userId)) {
            menuVOList = new ArrayList<>(menuVOList);
            menuVOList.add(visionGroup(List.of(pipelinePage())));
        }
        return AjaxResult.success(menuVOList);
    }

    private boolean canOpenPipeline(long userId) {
        if (pipelineMenu == null) {
            return false;
        }
        try {
            return pipelineMenu.canEnter(userId);
        } catch (RuntimeException failure) {
            // A missing optional grant store must not make every other navigation entry unavailable.
            log.warn("Cannot verify vision pipeline menu access ({})", failure.getClass().getSimpleName());
            return false;
        }
    }

    private MenuVO visionGroup(List<MenuVO> pages) {
        return menuGroup("VisionOperations", "/vision-operations", "视觉与地图", "mdi:map-search-outline", 9990, pages);
    }

    private MenuVO pipelinePage() {
        return adminModule("VisionPipeline", "/vision/pipeline", "人员检测",
            "mdi:account-search-outline", "/vision/pipeline/index", 9995, true);
    }

    @Value("${voglander.media-orchestration.preview-enabled:false}")
    private boolean regionalPreviewEnabled;

    private void addMediaOperations(List<MenuVO> menus, MenuVO orchestration) {
        // Move only the node list already authorized by the menu manager; never synthesize access to it.
        for (MenuVO media : menus) {
            if (!"Media".equals(media.getName()) || !"/media".equals(media.getPath())) continue;
            var original = media.getChildren() == null ? List.<MenuVO>of() : media.getChildren();
            var siblings = new ArrayList<MenuVO>();
            var children = new ArrayList<MenuVO>();
            int insertAt = -1;
            for (MenuVO entry : original) {
                if ("MediaNode".equals(entry.getName()) && "/media/node".equals(entry.getPath())) {
                    if (insertAt < 0) insertAt = siblings.size();
                    children.add(entry);
                } else {
                    siblings.add(entry);
                }
            }
            children.add(orchestration);
            siblings.add(Math.max(0, insertAt), mediaGroup(children));
            media.setChildren(siblings);
            return;
        }
        // Existing admin orchestration remains discoverable on sites without a seeded Media section.
        var fallback = mediaGroup(List.of(orchestration));
        fallback.getMeta().setOrder(orchestration.getMeta().getOrder());
        menus.add(fallback);
    }

    private MenuVO mediaGroup(List<MenuVO> children) {
        return menuGroup("MediaNodeOperations", "/media/node-operations", "节点与编排",
            "mdi:lan-connect", 1, children);
    }

    private MenuVO menuGroup(String name, String route, String title, String icon, int order, List<MenuVO> children) {
        var parent = adminModule(name, route, title, icon, null, order, true);
        parent.setChildren(children);
        parent.setRedirect(children.get(0).getPath());
        return parent;
    }

    private MenuVO adminModule(String name, String route, String title, String icon, String component, int order, boolean enabled) {
        var meta = new MenuVO.Meta();
        meta.setTitle(title);
        meta.setIcon(icon);
        meta.setOrder(order);
        if (!enabled) {
            meta.setBadge("未启用");
            meta.setBadgeType("normal");
            meta.setBadgeVariants("warning");
        }
        return new MenuVO(route, name, component, null, meta, null);
    }

    /**
     * 获取菜单数据列表
     * 复杂业务场景：需要查询和树形构建，调用Manager层
     */
    @GetMapping("/list")
    @Operation(summary = "获取菜单列表", description = "获取所有菜单数据，返回树形结构")
    @ApiResponse(responseCode = "200", description = "获取成功",
        content = @Content(schema = @Schema(implementation = MenuResp[].class)))
    public AjaxResult<List<MenuResp>> getMenuList() {
        try {
            // 复杂业务：获取所有菜单并构建树形结构，调用Manager
            List<MenuDTO> menuList = menuManager.getAllMenus();
            List<MenuDTO> menuTree = menuManager.buildMenuTree(menuList);

            // 转换为响应格式
            List<MenuResp> menuRespList = menuWebAssembler.toRespList(menuTree);

            return AjaxResult.success(menuRespList);
        } catch (Exception e) {
            log.error("获取菜单列表失败", e);
            return AjaxResult.error("获取菜单列表失败：" + e.getMessage());
        }
    }

    /**
     * 检查菜单名称是否存在
     * 复杂业务场景：需要业务逻辑验证，调用Manager层
     */
    @GetMapping("/name-exists")
    @Operation(summary = "检查菜单名称", description = "检查菜单名称是否已存在")
    @ApiResponse(responseCode = "200", description = "检查成功")
    public AjaxResult isMenuNameExists(
        @Parameter(description = "菜单名称") @RequestParam String name,
        @Parameter(description = "排除的菜单ID") @RequestParam(required = false) String id) {
        try {
            Long excludeId = StringUtils.isNotBlank(id) ? Long.valueOf(id) : null;
            boolean exists = menuManager.isMenuNameExists(name, excludeId);
            return AjaxResult.success(exists);
        } catch (Exception e) {
            log.error("检查菜单名称失败", e);
            return AjaxResult.error("检查失败：" + e.getMessage());
        }
    }

    /**
     * 检查菜单路径是否存在
     * 复杂业务场景：需要业务逻辑验证，调用Manager层
     */
    @GetMapping("/path-exists")
    @Operation(summary = "检查菜单路径", description = "检查菜单路径是否已存在")
    @ApiResponse(responseCode = "200", description = "检查成功")
    public AjaxResult isMenuPathExists(
        @Parameter(description = "菜单路径") @RequestParam String path,
        @Parameter(description = "排除的菜单ID") @RequestParam(required = false) String id) {
        try {
            Long excludeId = StringUtils.isNotBlank(id) ? Long.valueOf(id) : null;
            boolean exists = menuManager.isMenuPathExists(path, excludeId);
            return AjaxResult.success(exists);
        } catch (Exception e) {
            log.error("检查菜单路径失败", e);
            return AjaxResult.error("检查失败：" + e.getMessage());
        }
    }

    /**
     * 创建菜单
     * 复杂业务场景：需要业务逻辑验证和事务处理，调用Manager层
     */
    @PostMapping
    @Operation(summary = "创建菜单", description = "创建新的菜单")
    @ApiResponse(responseCode = "200", description = "创建成功")
    public AjaxResult createMenu(@Parameter(description = "菜单信息") @Valid @RequestBody MenuReq menuReq) {
        try {
            // 转换为DTO
            MenuDTO menuDTO = menuWebAssembler.toDTO(menuReq);

            // 复杂业务：创建菜单（包含验证和事务），调用Manager
            Long menuId = menuManager.createMenu(menuDTO);

            return AjaxResult.success("创建成功", menuId);
        } catch (Exception e) {
            log.error("创建菜单失败", e);
            return AjaxResult.error("创建失败：" + e.getMessage());
        }
    }

    /**
     * 更新菜单
     * 复杂业务场景：需要业务逻辑验证和事务处理，调用Manager层
     */
    @PutMapping("/{id}")
    @Operation(summary = "更新菜单", description = "更新指定ID的菜单")
    @ApiResponse(responseCode = "200", description = "更新成功")
    public AjaxResult updateMenu(
        @Parameter(description = "菜单ID") @PathVariable String id,
        @Parameter(description = "菜单信息") @Valid @RequestBody MenuReq menuReq) {
        try {
            Long menuId = Long.valueOf(id);

            // 转换为DTO
            MenuDTO menuDTO = menuWebAssembler.toDTO(menuReq);

            // 复杂业务：更新菜单（包含验证和事务），调用Manager
            boolean success = menuManager.updateMenu(menuId, menuDTO);

            if (success) {
                return AjaxResult.success("更新成功");
            } else {
                return AjaxResult.error("更新失败");
            }
        } catch (Exception e) {
            log.error("更新菜单失败", e);
            return AjaxResult.error("更新失败：" + e.getMessage());
        }
    }

    /**
     * 删除菜单
     * 复杂业务场景：需要业务逻辑验证和事务处理，调用Manager层
     */
    @DeleteMapping("/{id}")
    @Operation(summary = "删除菜单", description = "删除指定ID的菜单")
    @ApiResponse(responseCode = "200", description = "删除成功")
    public AjaxResult deleteMenu(@Parameter(description = "菜单ID") @PathVariable String id) {
        try {
            Long menuId = Long.valueOf(id);

            // 复杂业务：删除菜单（包含验证和事务），调用Manager
            boolean success = menuManager.deleteMenu(menuId);

            if (success) {
                return AjaxResult.success("删除成功");
            } else {
                return AjaxResult.error("删除失败");
            }
        } catch (Exception e) {
            log.error("删除菜单失败", e);
            return AjaxResult.error("删除失败：" + e.getMessage());
        }
    }

    /**
     * 根据ID获取菜单详情
     * 简单业务场景：单表查询，直接调用Service层
     */
    @GetMapping("/{id}")
    @Operation(summary = "获取菜单详情", description = "根据ID获取菜单详细信息")
    @ApiResponse(responseCode = "200", description = "获取成功")
    public AjaxResult getMenuById(@Parameter(description = "菜单ID") @PathVariable String id) {
        try {
            Long menuId = Long.valueOf(id);

            // 简单业务：单表查询，直接调用Service
            MenuDTO menuDTO = menuManager.getMenuById(menuId);

            if (menuDTO == null) {
                return AjaxResult.error("菜单不存在");
            }

            return AjaxResult.success(menuDTO);
        } catch (Exception e) {
            log.error("获取菜单详情失败", e);
            return AjaxResult.error("获取失败：" + e.getMessage());
        }
    }
}
