package io.github.lunasaw.voglander.manager.service;

import io.github.lunasaw.voglander.manager.domaon.dto.LoginDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;

import java.util.List;

/**
 * 认证服务接口
 *
 * @author luna
 */
public interface AuthService {

    /**
     * 用户登录
     *
     * @param loginDTO 登录信息
     * @return 登录结果
     */
    String login(LoginDTO loginDTO);

    /**
     * 用户登出
     *
     * @param token 当前会话的访问令牌
     */
    void logout(String token);

    /**
     * 刷新token
     *
     * @param token 当前会话的访问令牌
     * @return 新的token，无效或已退出时返回 null
     */
    String refreshToken(String token);

    /**
     * 获取用户权限码
     *
     * @param userId 用户ID
     * @return 权限码列表
     */
    List<String> getUserPermissions(Long userId);

    /**
     * 校验授权来源。无法确认启用角色与菜单关联的认证实现默认拒绝。
     */
    default boolean hasActiveRolePermission(Long userId, String permission) {
        return false;
    }

    /**
     * 根据token获取用户信息
     *
     * @param token 访问令牌
     * @return 用户信息
     */
    UserDTO getUserByToken(String token);
}