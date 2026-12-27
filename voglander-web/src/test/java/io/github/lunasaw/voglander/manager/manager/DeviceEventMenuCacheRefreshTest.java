package io.github.lunasaw.voglander.manager.manager;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import io.github.lunasaw.voglander.repository.entity.MenuDO;
import io.github.lunasaw.voglander.repository.entity.RoleMenuDO;
import io.github.lunasaw.voglander.repository.mapper.MenuMapper;
import io.github.lunasaw.voglander.repository.mapper.RoleMenuMapper;

class DeviceEventMenuCacheRefreshTest {
    @Test
    void refreshesOnlyAfterCommitOrAnExplicitExternalMigration() {
        var sqlite = mock(SqliteSchemaInitializer.class);
        var menuRows = mock(MenuMapper.class);
        var grants = mock(RoleMenuMapper.class);
        var menus = mock(MenuManager.class);
        var roles = mock(RoleManager.class);
        var refresh = new DeviceEventMenuCacheRefresh(Optional.of(sqlite), false, menuRows, grants, menus, roles);
        refresh.run(null);
        verifyNoInteractions(menuRows, grants, menus, roles);

        var page = new MenuDO();
        page.setId(9999L);
        page.setParentId(812L);
        var grant = new RoleMenuDO();
        grant.setRoleId(62L);
        when(sqlite.isEventMenuMigrated()).thenReturn(true);
        when(menuRows.selectList(any())).thenReturn(List.of(page));
        when(grants.selectList(any())).thenReturn(List.of(grant));
        refresh.run(null);
        verify(menus).clearMenuCache(9999L);
        verify(menus).clearMenuCache(812L);
        verify(roles).clearRoleCache(62L);

        var external = mock(MenuManager.class);
        new DeviceEventMenuCacheRefresh(Optional.empty(), true, menuRows, grants, external, roles).run(null);
        verify(external).clearMenuCache(9999L);
    }
}
