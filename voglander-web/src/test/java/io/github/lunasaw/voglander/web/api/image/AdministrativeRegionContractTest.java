package io.github.lunasaw.voglander.web.api.image;

import static io.github.lunasaw.voglander.web.api.image.RegionExamples.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.common.constant.image.ImageConstant;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.DevicePositionQueryManager;
import io.github.lunasaw.voglander.manager.manager.DevicePositionQueryManager.MapPosition;
import io.github.lunasaw.voglander.manager.manager.ImageCollectionRegionBindingManager;
import io.github.lunasaw.voglander.manager.manager.ImageCollectionRegionBindingManager.Revision;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.image.AdministrativeRegionCoverage;
import io.github.lunasaw.voglander.service.image.AdministrativeRegionInventory;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService.Binding;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog.AdministrativeRegion;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AdministrativeRegionContractTest {
    private static final String GRANT = ImageConstant.PERMISSION_COLLECTION_CREATE;
    private static final String DEVICE = "34020000001320000011";
    private static final String CHANNEL = "34020000001320000001";
    private static final String SITE = "https://example.org/regions";
    private final AuthService auth = mock(AuthService.class);
    private final UserManager users = mock(UserManager.class);
    private final DevicePositionQueryManager positions = mock(DevicePositionQueryManager.class);
    private final ImageCollectionRegionBindingManager store = mock(ImageCollectionRegionBindingManager.class);
    private final TianyanRegionCatalog seed = new TianyanRegionCatalog(false, "", "", "", true);
    private final DeviceManager devices = mock(DeviceManager.class);
    private final DeviceChannelManager channels = mock(DeviceChannelManager.class);
    private final ImageCollectionRegionService bindings = new ImageCollectionRegionService(seed, devices, channels, store, "", "");
    private final AdministrativeRegionCoverage coverage = new AdministrativeRegionCoverage(seed, "", "", "", "", "");
    private final UserDTO admin = new UserDTO();
    private final MapPosition gb = new MapPosition(DEVICE, "", 1, null, null, null, null, false, null);
    private String version = seed.version();
    private String identity = seed.bindingIdentity();

    @BeforeEach
    void setup() {
        admin.setId(1L);
        admin.setStatus(1);
        admin.setPermissions(List.of(GRANT));
        var other = new UserDTO();
        other.setId(2L);
        other.setStatus(1);
        other.setPermissions(List.of(GRANT));
        when(auth.getUserByToken(STEPS[1][1])).thenReturn(other);
        when(auth.getUserByToken(STEPS[2][1])).thenReturn(admin);
        when(users.hasEnabledUserGrant(1L, GRANT)).thenReturn(true);
        when(store.current()).thenReturn(row(1, identity, new Binding(DEVICE, CHANNEL, STEPS[7][2]),
            new Binding("guest01", "profile", STEPS[7][2])));
        when(positions.overview(any())).thenReturn(List.of(gb,
            new MapPosition("onvif-guest01", "", 0, null, null, null, null, false, "guest01"),
            new MapPosition("unbound", "天河区", 1, null, null, null, null, false, null)));
        var device = new DeviceDTO();
        device.setDeviceId(DEVICE);
        device.setType(1);
        device.setStatus(1);
        var channel = new DeviceChannelDTO();
        channel.setDeviceId(DEVICE);
        channel.setChannelId(CHANNEL);
        channel.setStatus(1);
        when(devices.getDtoByDeviceId(DEVICE)).thenReturn(device);
        when(channels.getDtoByDeviceId(DEVICE, CHANNEL)).thenReturn(channel);
    }

    private static Revision row(long revision, String catalog, Binding... items) {
        return new Revision(revision, "@identity-v1", JSON.toJSONString(Map.of("identity", catalog, "bindings", items)));
    }

    private MockMvc mvc(AdministrativeRegionCoverage report, boolean map, boolean image) {
        var inventory = new AdministrativeRegionInventory(seed, bindings, positions, users, map, image);
        var controller = new AdministrativeRegionController(new AuthenticatedUserResolver(auth), report, inventory);
        var proxy = new AspectJProxyFactory(controller);
        proxy.addAspect(new ControllerExceptionLogAspect());
        return MockMvcBuilders.standaloneSetup((Object) proxy.getProxy()).addInterceptors(new JwtAuthInterceptor(auth))
            .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private MockHttpServletRequestBuilder step(int index) {
        var values = STEPS[index];
        var request = get(values[0]).servletPath(values[0]);
        if (!values[1].isEmpty()) request.header("Authorization", "Bearer " + values[1]);
        if (values.length > 2) {
            request.param("regionCode", values[2])
                .param("regionVersion", values[3].replace("{{regionVersion}}", version))
                .param("catalogIdentity", values[4].replace("{{catalogIdentity}}", identity));
        }
        return request;
    }

    private static String check(MockMvc mvc, MockHttpServletRequestBuilder request, String expected) throws Exception {
        int code = JSON.parseObject(expected).getIntValue("code");
        return mvc.perform(request).andExpect(status().is(code == 0 ? 200 : code))
            .andExpect(content().json(expected, JsonCompareMode.STRICT)).andReturn().getResponse()
            .getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void approvedCoverage() throws Exception {
        var mvc = mvc(coverage, true, true);
        var responses = List.of(COVERAGE_401, COVERAGE_403, COVERAGE_SEED, INVENTORY_401, INVENTORY_403, INVENTORY_EMPTY,
            INVENTORY_MUNICIPALITY, INVENTORY_EXPLICIT, INVENTORY_400, INVENTORY_409, INVENTORY_409, INVENTORY_EXPLICIT);
        assertThat(STEPS.length).isEqualTo(responses.size());
        for (int i = 0; i < STEPS.length; i++) {
            String actual = check(mvc, step(i), responses.get(i));
            if (i == 2) {
                var data = JSON.parseObject(actual).getJSONObject("data");
                version = data.getString("regionVersion");
                identity = data.getString("catalogIdentity");
            }
        }
        verify(store, never()).replace(anyLong(), anyString(), anyString());
    }

    @Test
    void bindsReviewedManifestToAllFourPins() throws Exception {
        var catalog = mock(TianyanRegionCatalog.class);
        var expected = JSON.parseObject(COVERAGE_MATCHED).getJSONObject("data");
        var versionPin = expected.getString("regionVersion");
        var identityPin = expected.getString("catalogIdentity");
        when(catalog.bindingIdentity()).thenReturn(identityPin);
        when(catalog.version()).thenReturn(versionPin);
        // Tiny synthetic topology with municipalities, a direct county and root-only regions.
        var children = new HashMap<String, List<AdministrativeRegion>>();
        children.put(null, seed.administrativeChildren(null));
        for (var root : children.get(null)) {
            var parent = root.code();
            if (Set.of("710000", "810000", "820000").contains(parent)) continue;
            String prefix = parent.substring(0, 2);
            if (!Set.of("110000", "120000", "310000", "500000", "460000").contains(parent)) {
                String city = prefix + "0100";
                children.put(parent, List.of(new AdministrativeRegion(city, parent, "CITY", "市", true)));
                parent = city;
            }
            children.put(parent, List.of(new AdministrativeRegion(prefix + "0101", parent, "DISTRICT", "县", false)));
        }
        when(catalog.administrativeChildren(nullable(String.class))).thenAnswer(call ->
            children.getOrDefault((String) call.getArgument(0), List.of()));
        String[] pins = {versionPin, expected.getString("sourceSha256"), identityPin.split(":")[2],
            expected.getString("hierarchySha256")};
        compare(catalog, pins, COVERAGE_MATCHED);
        when(catalog.bindingIdentity()).thenReturn(identityPin.replace("SITE_EVIDENCE_BOUND", "UNREVIEWED_LOCAL"));
        compare(catalog, pins, COVERAGE_UNREVIEWED);
        when(catalog.bindingIdentity()).thenReturn(identityPin);
        for (int i = 0; i < pins.length; i++) {
            String[] different = pins.clone();
            different[i] = "0".repeat(64);
            compare(catalog, different, COVERAGE_MISMATCH);
            different[i] = "";
            compare(catalog, different, COVERAGE_UNPINNED);
        }
        children.remove("110000");
        children.put(null, children.get(null).stream().filter(root -> !root.code().equals("120000")).toList());
        var incomplete = new AdministrativeRegionCoverage(catalog, SITE, pins[0], pins[1], pins[2], pins[3]);
        var repinned = new AdministrativeRegionCoverage(catalog, SITE, pins[0], pins[1], pins[2], incomplete.report().hierarchySha256());
        mvc(repinned, true, true).perform(step(2)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.review").value("MISMATCH"))
            .andExpect(jsonPath("$.data.mainlandWithoutDistricts[0]").value("110000"))
            .andExpect(jsonPath("$.data.missingProvinceCodes[0]").value("120000"));
    }

    private void compare(TianyanRegionCatalog catalog, String[] pins, String expected) throws Exception {
        var report = new AdministrativeRegionCoverage(catalog, SITE, pins[0], pins[1], pins[2], pins[3]);
        check(mvc(report, true, true), step(2), expected);
    }

    @Test
    void deniesWithdrawnGrantsAndQueryToken() throws Exception {
        var mvc = mvc(coverage, true, true);
        check(mvc, step(0).param("token", STEPS[2][1]), COVERAGE_401);
        check(mvc, step(3).param("token", STEPS[2][1]), INVENTORY_401);
        when(users.hasEnabledUserGrant(1L, GRANT)).thenReturn(false);
        check(mvc, step(7), INVENTORY_403);
        when(users.hasEnabledUserGrant(1L, GRANT)).thenReturn(true);
        admin.setPermissions(List.of());
        check(mvc, step(7), INVENTORY_403);
        admin.setStatus(0);
        check(mvc, step(2), COVERAGE_403);
        verifyNoInteractions(positions, store);
    }

    @Test
    void rejectsMalformedRequestsAndUnavailableDependencies() throws Exception {
        check(mvc(coverage, false, true), step(7), INVENTORY_503);
        check(mvc(coverage, true, false), step(7), INVENTORY_503);
        var mvc = mvc(coverage, true, true);
        check(mvc, step(7).param("regionCode", STEPS[5][2]), INVENTORY_400);
        check(mvc, get(STEPS[7][0]).header("Authorization", "Bearer " + STEPS[7][1]), INVENTORY_400);
        verifyNoInteractions(positions, store);
        when(positions.overview(any())).thenThrow(new IllegalStateException("internal map details"));
        check(mvc, step(7), INVENTORY_503);
        var failed = mock(AdministrativeRegionCoverage.class);
        when(failed.report()).thenThrow(new IllegalStateException("internal approval evidence"));
        check(mvc(failed, true, true), step(2), COVERAGE_503);
    }

    @Test
    void preservesHistoricalBindingsAndRejectsMixedRevisions() throws Exception {
        var mvc = mvc(coverage, true, true);
        var assigned = new Binding(DEVICE, CHANNEL, STEPS[5][2]);
        var previous = row(7, STEPS[9][4], assigned);
        when(store.current()).thenReturn(previous);
        check(mvc, step(5), INVENTORY_PREVIOUS);
        when(store.current()).thenReturn(previous, previous, row(8, identity, assigned));
        check(mvc, step(5), INVENTORY_409);
        verify(store, never()).replace(anyLong(), anyString(), anyString());
    }

    @Test
    void parentRegionIncludesExplicitDescendants() throws Exception {
        var expected = JSON.parseObject(INVENTORY_EXPLICIT).getJSONObject("data");
        String province = expected.getJSONArray("path").getJSONObject(0).getString("code");
        var request = get(STEPS[7][0]).header("Authorization", "Bearer " + STEPS[7][1])
            .param("regionCode", province).param("regionVersion", version).param("catalogIdentity", identity);
        mvc(coverage, true, true).perform(request).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.data.path.length()").value(1))
            .andExpect(jsonPath("$.data.path[0].code").value(province))
            .andExpect(jsonPath("$.data.mapDeviceIds.length()").value(2))
            .andExpect(jsonPath("$.data.cameras[0].regionCode").value(STEPS[7][2]));
    }

    @Test
    void flagsMapWindowAndSeparatesAmbiguousDevicesFromBoundCameras() throws Exception {
        when(positions.overview(any())).thenReturn(Collections.nCopies(500, gb));
        when(store.current()).thenReturn(row(1, identity,
            new Binding(DEVICE, CHANNEL, STEPS[7][2]), new Binding(DEVICE, "second", STEPS[5][2])));
        mvc(coverage, true, true).perform(step(7)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.mapWindowFull").value(true))
            .andExpect(jsonPath("$.data.mapDeviceIds").isEmpty())
            .andExpect(jsonPath("$.data.cameras[0].channelId").value(CHANNEL));
    }

    @Test
    void disabledByDefault() {
        var runner = new ApplicationContextRunner().withUserConfiguration(AdministrativeRegionController.class,
            AdministrativeRegionInventory.class, AdministrativeRegionCoverage.class);
        runner.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(AdministrativeRegionController.class));
        runner.withPropertyValues("voglander.administrative-regions.enabled=false")
            .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(AdministrativeRegionController.class));
        runner.withPropertyValues("voglander.administrative-regions.enabled=true")
            .withBean(TianyanRegionCatalog.class, () -> seed)
            .withBean(ImageCollectionRegionService.class, () -> bindings)
            .withBean(DevicePositionQueryManager.class, () -> positions)
            .withInitializer(context -> context.getBeanFactory().registerSingleton("userManager", users))
            .withBean(AuthenticatedUserResolver.class, () -> new AuthenticatedUserResolver(auth))
            .run(context -> {
                assertThat(context).hasNotFailed().hasSingleBean(AdministrativeRegionController.class);
                var mvc = MockMvcBuilders.standaloneSetup(context.getBean(AdministrativeRegionController.class))
                    .addInterceptors(new JwtAuthInterceptor(auth)).setControllerAdvice(new GlobalExceptionHandler()).build();
                check(mvc, step(2), COVERAGE_SEED);
                check(mvc, step(5), INVENTORY_503);
            });
    }
}
