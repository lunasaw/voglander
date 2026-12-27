package io.github.lunasaw.voglander.manager.manager;

import java.util.Optional;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import io.github.lunasaw.voglander.repository.entity.MenuDO;
import io.github.lunasaw.voglander.repository.entity.RoleMenuDO;
import io.github.lunasaw.voglander.repository.mapper.MenuMapper;
import io.github.lunasaw.voglander.repository.mapper.RoleMenuMapper;

/** Invalidate the role and menu caches only after the navigation migration has committed. */
@Component
public class DeviceEventMenuCacheRefresh implements ApplicationRunner {

    private final Optional<SqliteSchemaInitializer> sqlite;
    private final boolean refreshRequested;
    private final MenuMapper menuRows;
    private final RoleMenuMapper grants;
    private final MenuManager menus;
    private final RoleManager roles;

    public DeviceEventMenuCacheRefresh(Optional<SqliteSchemaInitializer> sqlite,
                                       @Value("${voglander.event.refresh-menu-cache:false}") boolean refreshRequested,
                                       MenuMapper menuRows, RoleMenuMapper grants, MenuManager menus, RoleManager roles) {
        this.sqlite = sqlite;
        this.refreshRequested = refreshRequested;
        this.menuRows = menuRows;
        this.grants = grants;
        this.menus = menus;
        this.roles = roles;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!refreshRequested && !sqlite.map(SqliteSchemaInitializer::isEventMenuMigrated).orElse(false)) {
            return;
        }
        for (MenuDO page : menuRows.selectList(new LambdaQueryWrapper<MenuDO>()
                .eq(MenuDO::getMenuCode, "DeviceEventList").eq(MenuDO::getPath, "/device/events"))) {
            menus.clearMenuCache(page.getId());
            menus.clearMenuCache(page.getParentId());
            grants.selectList(new LambdaQueryWrapper<RoleMenuDO>().eq(RoleMenuDO::getMenuId, page.getId()))
                .stream().map(RoleMenuDO::getRoleId).distinct().forEach(roles::clearRoleCache);
        }
    }
}
