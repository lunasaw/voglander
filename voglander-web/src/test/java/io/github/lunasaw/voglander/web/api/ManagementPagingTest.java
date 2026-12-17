package io.github.lunasaw.voglander.web.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import java.util.List;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.RoleDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.RoleManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.web.api.medianode.MediaNodeController;
import io.github.lunasaw.voglander.web.api.medianode.req.MediaNodeFilterReq;
import io.github.lunasaw.voglander.web.api.role.RoleController;
import io.github.lunasaw.voglander.web.api.role.req.RoleQueryReq;
import io.github.lunasaw.voglander.web.api.user.UserController;
import io.github.lunasaw.voglander.web.api.user.req.UserQueryReq;

@ExtendWith(MockitoExtension.class)
class ManagementPagingTest {

    @Mock RoleManager roleManager;
    @Mock UserManager userManager;
    @Mock MediaNodeManager mediaNodeManager;
    @InjectMocks RoleController roles;
    @InjectMocks UserController users;
    @InjectMocks MediaNodeController nodes;

    @Test
    void roleLastPagePreservesFilteredTotal() {
        RoleQueryReq query = new RoleQueryReq();
        query.setPageNum(2);
        query.setPageSize(20);
        when(roleManager.getRoleList(any())).thenReturn(lastPage(new RoleDTO()));

        assertPage(roles.getRoleList(query), 21, 1);
    }

    @Test
    void userLastPagePreservesFilteredTotal() {
        UserQueryReq query = new UserQueryReq();
        query.setPageNum(2);
        query.setPageSize(20);
        when(userManager.getUserList(any())).thenReturn(lastPage(new UserDTO()));

        assertPage(users.getUserList(query), 21, 1);
    }

    @Test
    void mediaNodeLastPagePreservesFilteredTotal() {
        when(mediaNodeManager.pageQuery(eq(2), eq(20), any())).thenReturn(lastPage(new MediaNodeDTO()));

        assertPage(nodes.listPageByEntity(2, 20, new MediaNodeFilterReq()), 21, 1);
    }

    @Test
    void simpleNodePageIncludesZeroTotalForEmptyResult() {
        when(mediaNodeManager.pageQuerySimple(1, 20)).thenReturn(new Page<>(1, 20, 0));

        assertPage(nodes.listPage(1, 20), 0, 0);
    }

    private static <T> Page<T> lastPage(T row) {
        Page<T> page = new Page<>(2, 20, 21);
        page.setRecords(List.of(row));
        return page;
    }

    private static void assertPage(AjaxResult<?> response, long total, int rows) {
        JSONObject data = JSON.parseObject(JSON.toJSONBytes(response)).getJSONObject("data");
        assertEquals(rows, data.getJSONArray("items").size());
        assertEquals(total, assertInstanceOf(Number.class, data.get("total")).longValue());
    }
}
