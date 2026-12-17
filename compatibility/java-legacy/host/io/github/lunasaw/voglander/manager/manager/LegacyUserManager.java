package io.github.lunasaw.voglander.manager.manager;

import io.github.lunasaw.voglander.compat.LegacyScope;
import io.github.lunasaw.voglander.manager.assembler.MenuAssembler;
import io.github.lunasaw.voglander.manager.assembler.UserAssembler;
import io.github.lunasaw.voglander.repository.entity.MenuDO;
import io.github.lunasaw.voglander.repository.entity.UserDO;
import java.util.List;

/** Explicit client API. The host supplies the current application bean. */
public abstract class LegacyUserManager {
    private final UserManager target;

    protected LegacyUserManager(Class<?> owner) {
        target = LegacyScope.bindings(owner).users();
    }

    public int batchInsertUserRoles(Long id, List<Long> list) {
        return target.batchInsertUserRoles(id, list);
    }

    public int deleteUserRolesByUserId(Long id) {
        return target.deleteUserRolesByUserId(id);
    }

    public UserDO getUserByUsername(String username) {
        return UserAssembler.toDO(target.getUserByUsername(username));
    }

    public List<MenuDO> getUserMenus(Long id) {
        return target.getUserMenus(id).stream().map(MenuAssembler::toDO).collect(java.util.stream.Collectors.toList());
    }

    public List<String> getUserPermissions(Long id) {
        return target.getUserPermissions(id);
    }

    public List<Long> getUserRoleIds(Long id) {
        return target.getUserRoleIds(id);
    }

    public boolean hasActiveRolePermission(Long id, String key) {
        return target.hasActiveRolePermission(id, key);
    }

    public boolean updateUserRoles(Long id, List<Long> list) {
        return target.updateUserRoles(id, list);
    }
}
