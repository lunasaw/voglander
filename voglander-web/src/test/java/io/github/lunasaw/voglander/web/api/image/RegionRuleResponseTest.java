package io.github.lunasaw.voglander.web.api.image;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionRuleService;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionRuleService.Capabilities;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionRuleService.CreateCommand;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionRuleService.RulePage;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionRuleService.ExecutionState;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionRuleService.RuleDTO;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionRuleService.RuleState;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog.RegionLabel;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;

class RegionRuleResponseTest {
    private static final String BASE = "/api/v1/image-collection-region-rules";
    private final ImageCollectionRegionRuleService service = mock(ImageCollectionRegionRuleService.class);
    private final ImageActorResolver auth = mock(ImageActorResolver.class);
    private final ImageCollectionRegionRuleController controller = new ImageCollectionRegionRuleController(auth, service);
    private final MappingJackson2HttpMessageConverter json = new MappingJackson2HttpMessageConverter();
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).setMessageConverters(json).build();

    RegionRuleResponseTest() {
        var admin = new UserDTO();
        admin.setId(1L);
        admin.setStatus(1);
        when(auth.resolve("Bearer admin")).thenReturn(admin);
    }

    @Test
    void threeRuleResponsesBelongToWeb() {
        int checked = 0;
        for (var method : ImageCollectionRegionRuleController.class.getDeclaredMethods()) {
            if (List.of("create", "detail", "disable").contains(method.getName())) {
                checked++;
                var type = org.springframework.core.ResolvableType.forMethodReturnType(method).getGeneric(0, 0).resolve();
                assertEquals("io.github.lunasaw.voglander.web.api.image.vo", type.getPackageName(), method.getName());
            }
        }
        assertEquals(3, checked);
    }

    @Test
    void preservesRuleResponseBytesIncludingNullsStatesAndLongValues() throws Exception {
        var input = new CreateCommand(" 采集 🚉 ", "310000", "offline-seed-v1", 30);
        for (var state : ExecutionState.values()) {
            var setting = state == ExecutionState.DISABLED ? RuleState.DISABLED : RuleState.ENABLED;
            var row = new RuleDTO("10000000-0000-0000-0000-000000000001", 1, input.taskName().strip(),
                input.regionCode(), input.regionVersion(), List.of(new RegionLabel("310000", "上海市"),
                new RegionLabel("310101", "黄浦区")), input.intervalSeconds(), setting, Long.MAX_VALUE,
                1760000000123L, 1760000000124L, state, state == ExecutionState.ELIGIBLE ? 1760000000130L : null);
            when(service.create(1L, "key", input)).thenReturn(row);
            when(service.detail(1L, row.ruleId())).thenReturn(row);
            when(service.disable(1L, row.ruleId())).thenReturn(row);

            compare(row, post(BASE).header("Idempotency-Key", "key").contentType(MediaType.APPLICATION_JSON)
                .content(json.getObjectMapper().writeValueAsBytes(input)));
            compare(row, get(BASE + "/" + row.ruleId()));
            compare(row, post(BASE + "/" + row.ruleId() + "/disable"));
        }
    }

    @Test
    void capabilityAndPageResponsesBelongToWeb() throws Exception {
        var type = ImageCollectionRegionRuleController.class;
        var capabilities = type.getMethod("capabilities", String.class);
        var list = type.getMethod("list", String.class, String.class, int.class);
        for (var method : List.of(capabilities, list)) {
            var data = org.springframework.core.ResolvableType.forMethodReturnType(method).getGeneric(0, 0);
            assertEquals("io.github.lunasaw.voglander.web.api.image.vo", data.resolve().getPackageName());
            if (method.equals(list)) {
                var items = data.resolve().getMethod("items");
                assertEquals(io.github.lunasaw.voglander.web.api.image.vo.ImageCollectionRegionRuleVO.class,
                    org.springframework.core.ResolvableType.forMethodReturnType(items).getGeneric(0).resolve());
            }
        }
    }

    @Test
    void preservesCapabilitiesAndRulePagesIncludingNullEntries() throws Exception {
        for (boolean enabled : List.of(true, false)) {
            var capabilities = new Capabilities(enabled);
            when(service.capabilities(1L)).thenReturn(capabilities);
            compare(capabilities, get(BASE + "/capabilities"));
        }
        var row = new RuleDTO("10000000-0000-0000-0000-000000000001", 1, "采集", "310000",
            "offline-seed-v1", List.of(new RegionLabel("310000", "上海市")), 30, RuleState.ENABLED,
            Long.MAX_VALUE, 1760000000123L, 1760000000124L, ExecutionState.WAITING_FOR_DEVICES, null);
        for (var page : java.util.Arrays.asList(new RulePage(List.of(), null),
            new RulePage(java.util.Arrays.asList(null, row), row.ruleId()), new RulePage(null, null), null)) {
            when(service.list(1L, null, 50)).thenReturn(page);
            compare(page, get(BASE));
        }
    }

    @Test
    void missingCreateBodyPreservesTheOriginalMethodDescription() throws Exception {
        var expected = "Required request body is missing: public org.springframework.http.ResponseEntity<"
            + AjaxResult.class.getName() + "<" + RuleDTO.class.getName() + ">> "
            + ImageCollectionRegionRuleController.class.getName() + ".create(java.lang.String,java.lang.String,"
            + CreateCommand.class.getName() + ")";
        MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build()
            .perform(post(BASE).contentType(MediaType.APPLICATION_JSON).header("Authorization", "Bearer admin"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(500))
            .andExpect(jsonPath("$.msg").value(expected)).andExpect(jsonPath("$.data").doesNotHaveJsonPath());
    }

    private void compare(Object original, MockHttpServletRequestBuilder request) throws Exception {
        var response = mvc.perform(request.header("Authorization", "Bearer admin"))
            .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
            .andReturn().getResponse();
        assertArrayEquals(json.getObjectMapper().writeValueAsBytes(AjaxResult.success(original)),
            response.getContentAsByteArray());
    }
}
