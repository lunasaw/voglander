package io.github.lunasaw.voglander.web.api.menu;

import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.manager.domaon.dto.MenuDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MenuMeta;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.MenuManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.tianyan.TianyanActors;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineMenuAccess;
import io.github.lunasaw.voglander.web.api.menu.vo.MenuVO;
import java.lang.reflect.Proxy;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;

class MenuControllerTopologyTest {
    @Test
    void adminSeesTwoGroupsWithoutReplacingExistingLeafAuthOrUrls() {
        var fixture = setup(1L, mediaWithNodes(true));
        var groups = fixture.controller.getUserPermissions(fixture.token).getData();
        var media = route(groups, "Media").getChildren();
        assertEquals(List.of("MediaNodeOperations", "MediaNodeDetail", "MediaList"), names(media));
        var detail = route(media, "MediaNodeDetail");
        assertTrue(detail.getMeta().getHideInMenu());
        assertEquals("/media/node/detail/:nodeKey", detail.getPath());
        var operations = route(media, "MediaNodeOperations");
        assertEquals("/media/node", operations.getRedirect());
        assertEquals(List.of("MediaNode", "RegionalMediaWorkbench"), names(operations.getChildren()));
        var node = route(operations.getChildren(), "MediaNode");
        assertEquals("/media/node/list", node.getComponent());
        assertEquals("/media/node", node.getPath());
        assertEquals(List.of("Media:Node:List"), node.getMeta().getAuthority());
        var cluster = route(operations.getChildren(), "RegionalMediaWorkbench");
        assertEquals("/media-orchestration", cluster.getPath());
        assertEquals("/media/orchestration/index", cluster.getComponent());
        assertEquals("未启用", cluster.getMeta().getBadge());

        var vision = route(groups, "VisionOperations").getChildren();
        assertEquals(List.of("VisionTasks", "SyntheticFaceRoute", "VisionOffline", "NationalDeviceMap", "VisionOnline"), names(vision));
        assertEquals(List.of("/synthetic-vision/tasks", "/synthetic-vision/face-route", "/synthetic-vision/offline", "/device-map", "/synthetic-vision/online"),
            vision.stream().map(MenuVO::getPath).toList());
        assertEquals(List.of("/vision/synthetic/tasks", "/vision/synthetic/face-route", "/vision/synthetic/offline", "/device/map/index", "/vision/synthetic/online"),
            vision.stream().map(MenuVO::getComponent).toList());
        assertTrue(vision.stream().allMatch(v -> "未启用".equals(v.getMeta().getBadge())));
        assertTrue(names(groups).containsAll(List.of("BusinessSettings", "VisionPlugins", "TianyanWorkbench")));
        assertFalse(names(groups).contains("StartupSamples"));
        assertNull(route(groups, "VisionPlugins").getMeta().getBadge());
        assertFalse(names(groups).stream().anyMatch(names(vision)::contains));
        assertFalse(names(groups).contains("RegionalMediaWorkbench"));

        ReflectionTestUtils.setField(fixture.controller, "regionalPreviewEnabled", true);
        ReflectionTestUtils.setField(fixture.controller, "deviceMapEnabled", true);
        ReflectionTestUtils.setField(fixture.controller, "visionEnabled", true);
        var enabled = fixture.controller.getUserPermissions(fixture.token).getData();
        assertNull(route(route(route(enabled, "Media").getChildren(), "MediaNodeOperations").getChildren(),
            "RegionalMediaWorkbench").getMeta().getBadge());
        assertNull(route(route(enabled, "VisionOperations").getChildren(), "NationalDeviceMap").getMeta().getBadge());
        assertNull(route(route(enabled, "VisionOperations").getChildren(), "VisionOnline").getMeta().getBadge());
    }

    @Test
    void normalUserKeepsPermittedMediaAndOnlyEnrolledTianyanAccess() {
        var fixture = setup(2L, mediaWithNodes(true));
        var normal = fixture.controller.getUserPermissions(fixture.token).getData();
        assertEquals(List.of("Media"), names(normal));
        assertEquals(List.of("MediaNode", "MediaNodeDetail", "MediaList"), names(route(normal, "Media").getChildren()));
        ReflectionTestUtils.setField(fixture.controller, "tianyanActors", new TianyanActors(true, true, true, "2"));
        var menus = fixture.controller.getUserPermissions(fixture.token).getData();
        assertEquals(List.of("Media", "TianyanWorkbench"), names(menus));
        assertEquals(List.of("MediaNode", "MediaNodeDetail", "MediaList"), names(route(menus, "Media").getChildren()));
    }

    @Test
    void missingNodeGrantIsNotInventedEvenForAdminAndMissingMediaDoesNotHideOrchestration() {
        var noGrant = setup(1L, mediaWithNodes(false));
        var menus = noGrant.controller.getUserPermissions(noGrant.token).getData();
        var group = route(route(menus, "Media").getChildren(), "MediaNodeOperations");
        assertEquals("/media-orchestration", group.getRedirect());
        assertEquals(List.of("RegionalMediaWorkbench"), names(group.getChildren()));

        var noMedia = setup(1L, List.of());
        var fallback = route(noMedia.controller.getUserPermissions(noMedia.token).getData(), "MediaNodeOperations");
        assertEquals(List.of("RegionalMediaWorkbench"), names(fallback.getChildren()));
    }

    @Test
    void pipelineNavigationReflectsCurrentGrantsAndDoesNotExposeAdminPages() {
        var fixture = setup(2L, mediaWithNodes(false));
        var granted = new java.util.concurrent.atomic.AtomicBoolean(true);
        VisionPipelineMenuAccess access = actor -> actor == 2 && granted.get();
        ReflectionTestUtils.setField(fixture.controller, "pipelineMenu", access);
        var menus = fixture.controller.getUserPermissions(fixture.token).getData();
        assertEquals(List.of("Media", "VisionOperations"), names(menus));
        var group = route(menus, "VisionOperations");
        assertEquals("/vision/pipeline", group.getRedirect());
        assertEquals(List.of("VisionPipeline"), names(group.getChildren()));
        assertEquals("/vision/pipeline/index", group.getChildren().get(0).getComponent());
        granted.set(false);
        assertEquals(List.of("Media"), names(fixture.controller.getUserPermissions(fixture.token).getData()));
    }

    @Test
    void unavailableGrantsHideOnlyTheOptionalEntry() {
        var fixture = setup(2L, mediaWithNodes(false));
        VisionPipelineMenuAccess unavailable = actor -> {
            throw new IllegalStateException("grant store unavailable");
        };
        ReflectionTestUtils.setField(fixture.controller, "pipelineMenu", unavailable);
        var menus = fixture.controller.getUserPermissions(fixture.token).getData();
        assertEquals(List.of("Media"), names(menus));
    }

    @Test
    void adminCanPublishBeforeTheFirstGrantWithoutDuplicatingTheGroup() {
        var fixture = setup(1L, mediaWithNodes(true));
        VisionPipelineMenuAccess access = actor -> false;
        ReflectionTestUtils.setField(fixture.controller, "pipelineMenu", access);
        var menus = fixture.controller.getUserPermissions(fixture.token).getData();
        assertEquals(1, names(menus).stream().filter("VisionOperations"::equals).count());
        var vision = route(menus, "VisionOperations");
        assertEquals("/synthetic-vision/tasks", vision.getRedirect());
        assertEquals("/vision/pipeline", route(vision.getChildren(), "VisionPipeline").getPath());
    }

    private static Fixture setup(long userId, List<MenuDTO> permissionTree) {
        var menu = new MenuManager() {
            @Override public List<MenuDTO> getUserMenus(Long id) {
                assertEquals(userId, id);
                return permissionTree;
            }
            @Override public List<MenuDTO> buildMenuTree(List<MenuDTO> items) { return items; }
        };
        String token = JwtUtils.generateAccessToken(userId, "menu-fixture");
        var account = new UserDTO();
        account.setId(userId);
        account.setStatus(1);
        var auth = (AuthService) Proxy.newProxyInstance(MenuControllerTopologyTest.class.getClassLoader(),
            new Class<?>[]{AuthService.class}, (object, method, args) -> {
                if (!method.getName().equals("getUserByToken")) throw new UnsupportedOperationException(method.getName());
                return token.equals(args[0]) ? account : null;
            });
        var actors = new TianyanActors(true, true, true, "");
        var controller = new MenuController();
        ReflectionTestUtils.setField(controller, "menuManager", menu);
        ReflectionTestUtils.setField(controller, "visionAuth", auth);
        ReflectionTestUtils.setField(controller, "tianyanActors", actors);
        return new Fixture(controller, "Bearer " + token);
    }

    private static List<MenuDTO> mediaWithNodes(boolean nodeGrant) {
        var structural = menu("Media", "/media", "");
        var detail = menu("MediaNodeDetail", "/media/node/detail/:nodeKey", "/media/node/detail");
        var hidden = new MenuMeta();
        hidden.setHideInMenu(true);
        detail.setMeta(hidden);
        var streams = menu("MediaList", "/media/list", "/media/list/list");
        var nodes = menu("MediaNode", "/media/node", "/media/node/list");
        nodes.setPermission("Media:Node:List");
        structural.setChildren(nodeGrant ? List.of(nodes, detail, streams) : List.of(streams));
        return List.of(structural);
    }

    private static MenuDTO menu(String code, String path, String component) {
        var item = new MenuDTO();
        item.setMenuCode(code);
        item.setPath(path);
        item.setComponent(component);
        return item;
    }

    private static MenuVO route(List<MenuVO> nodes, String name) {
        return nodes.stream().filter(n -> name.equals(n.getName())).findFirst().orElseThrow();
    }

    private static List<String> names(List<MenuVO> nodes) {
        return nodes.stream().map(MenuVO::getName).toList();
    }

    private record Fixture(MenuController controller, String token) {}
}
