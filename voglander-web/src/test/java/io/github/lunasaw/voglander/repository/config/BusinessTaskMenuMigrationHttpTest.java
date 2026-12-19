package io.github.lunasaw.voglander.repository.config;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.util.List;
import java.util.UUID;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import io.github.lunasaw.voglander.manager.domaon.dto.MenuDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskStatisticsDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import io.github.lunasaw.voglander.manager.manager.MenuManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.task.BusinessTaskAuthorizationService;
import io.github.lunasaw.voglander.service.tianyan.TianyanActors;
import io.github.lunasaw.voglander.web.api.auth.AuthController;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.auth.vo.LoginReq;
import io.github.lunasaw.voglander.web.api.cascade.CascadePlatformController;
import io.github.lunasaw.voglander.web.api.cascade.assembler.CascadeWebAssembler;
import io.github.lunasaw.voglander.web.api.menu.MenuController;
import io.github.lunasaw.voglander.web.api.task.BusinessTaskController;
import io.github.lunasaw.voglander.web.api.task.assembler.BusinessTaskWebAssembler;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;

@ExtendWith(MockitoExtension.class)
class BusinessTaskMenuMigrationHttpTest {
    private static final String TASK = "/api/v1/business-tasks/statistics";
    private static final String CASCADE = "/api/v1/cascade/platform/getPage";
    @Mock AuthService auth;
    @Mock TianyanActors actors;
    @Spy MenuManager menus;
    @Mock CascadePlatformManager platforms;
    @Spy CascadeWebAssembler cascadeAssembler;
    @InjectMocks MenuController menu;
    @InjectMocks AuthController login;
    @InjectMocks CascadePlatformController cascade;
    private MockMvc mvc;

    @Test
    void repeatedUpgrade_shouldPreserveAuthenticatedAccessAndMenuParents() throws Exception {
        var tasks = mock(BizTaskManager.class);
        when(tasks.getStatistics(any())).thenReturn(new BizTaskStatisticsDTO());
        when(platforms.getPage(any(), eq(1), eq(10))).thenReturn(new Page<>());
        var query = new BusinessTaskController(tasks, null, null, null, new BusinessTaskWebAssembler(), null,
            new AuthenticatedUserResolver(auth), new BusinessTaskAuthorizationService());
        mvc = MockMvcBuilders.standaloneSetup(menu, login, query, cascade)
            .addMappedInterceptors(new String[]{"/api/**"}, new JwtAuthInterceptor(auth))
            .setControllerAdvice(new GlobalExceptionHandler()).build();
        try (var source = new SingleConnectionDataSource("jdbc:sqlite::memory:", true)) {
            new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql")).execute(source);
            var db = new JdbcTemplate(source);
            db.update("INSERT INTO tb_menu(id,parent_id,menu_code,menu_name,menu_type,path,component,permission)"
                + " VALUES(600,0,'Cascade','cascade.title',1,'/cascade','','')");
            db.update("UPDATE tb_menu SET parent_id=600,path=substr(path,8) WHERE id IN (601,602)");
            db.update("INSERT INTO tb_role_menu(role_id,menu_id) VALUES(4511,800),(4511,801),(4512,600),(4512,601)");
            var upgrade = new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/sqlite/1.0.9-durable-business-task-engine.sql"),
                new ClassPathResource("db/migration/sqlite/1.0.10-menu-restructure.sql"));
            for (int round = 0; round <= 2; round++) {
                if (round > 0) upgrade.execute(source);
                check(db, 4511L, "Task:Query", "/task", "/task/center");
                check(db, 4512L, "Cascade:Platform:List", round == 0 ? "/cascade" : "/device",
                    round == 0 ? "/cascade/platform" : "/device/cascade/platform");
                check(db, 4513L, null, null, null);
            }
        }
        call(get(TASK), 401, 401);
        call(post(CASCADE), 401, 401);
    }

    private void check(JdbcTemplate db, long id, String permission, String parent, String child) throws Exception {
        var items = db.query("SELECT m.id,parent_id,menu_code,menu_name,menu_type,path,component,permission,sort_order "
            + "FROM tb_menu m JOIN tb_role_menu r ON r.menu_id=m.id WHERE r.role_id=? AND m.status=1",
            BeanPropertyRowMapper.newInstance(MenuDTO.class), id);
        var user = new UserDTO();
        user.setId(id);
        user.setPermissions(items.stream().map(MenuDTO::getPermission).filter(p -> !p.isBlank()).distinct().toList());
        doReturn(items).when(menus).getUserMenus(id);
        var credentials = new LoginReq("member-" + id, UUID.randomUUID().toString());
        String token = UUID.randomUUID().toString();
        when(auth.login(any())).thenReturn(token);
        when(auth.getUserByToken(token)).thenReturn(user);
        var session = call(post("/auth/login").contentType("application/json").content(JSON.toJSONString(credentials)), 200, 0);
        String bearer = "Bearer " + session.getJSONObject("data").getString("accessToken");
        var codes = call(get("/auth/codes").header("Authorization", bearer), 200, 0).getJSONArray("data");
        assertEquals(permission == null ? List.of() : List.of(permission), codes);
        var roots = call(get("/system/menu/permissions").header("Authorization", bearer), 200, 0).getJSONArray("data");
        assertEquals(parent == null ? 0 : 1, roots.size());
        if (parent != null) {
            assertEquals(parent, roots.getJSONObject(0).getString("path"));
            var children = roots.getJSONObject(0).getJSONArray("children");
            assertEquals(1, children.size());
            assertEquals(child, children.getJSONObject(0).getString("path"));
        }
        boolean allowed = "Task:Query".equals(permission);
        call(get(TASK).header("Authorization", bearer), allowed ? 200 : 403, allowed ? 0 : 720006);
        call(post(CASCADE).header("Authorization", bearer), 200, 0);
    }

    private JSONObject call(MockHttpServletRequestBuilder request, int status, int code) throws Exception {
        var response = mvc.perform(request).andReturn().getResponse();
        assertEquals(status, response.getStatus());
        var json = JSON.parseObject(response.getContentAsByteArray());
        assertEquals(code, json.getInteger("code"));
        if (status == 200) assertNotNull(json.get("data"));
        else assertNull(json.get("data"));
        return json;
    }
}
