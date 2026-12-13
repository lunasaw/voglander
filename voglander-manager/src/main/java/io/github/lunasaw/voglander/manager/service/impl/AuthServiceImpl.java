package io.github.lunasaw.voglander.manager.service.impl;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.manager.domaon.dto.LoginDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.manager.service.UserService;
import io.github.lunasaw.voglander.repository.entity.UserDO;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

/**
 * 认证服务实现类
 *
 * @author luna
 */
@Slf4j
@Service
public class AuthServiceImpl implements AuthService {

    @Autowired
    private UserService userService;

    @Autowired
    private UserManager userManager;

    @Override
    public String login(LoginDTO loginDTO) {
        // 参数校验
        if (loginDTO == null || StringUtils.isBlank(loginDTO.getUsername()) || StringUtils.isBlank(loginDTO.getPassword())) {
            throw new ServiceException(ServiceExceptionEnum.PARAM_ERROR.getCode(), "用户名和密码不能为空");
        }

        // 查询用户
        UserDTO user = userService.getUserForLogin(loginDTO.getUsername());
        if (user == null) {
            throw new ServiceException(ServiceExceptionEnum.USER_NOT_FOUND.getCode(), "用户不存在");
        }

        // 验证密码
        if (!userService.validatePassword(loginDTO.getPassword(), user.getPassword())) {
            throw new ServiceException(ServiceExceptionEnum.PASSWORD_ERROR.getCode(), "密码错误");
        }

        // 检查用户状态
        if (!Integer.valueOf(1).equals(user.getStatus())) {
            throw new ServiceException(ServiceExceptionEnum.USER_DISABLED);
        }

        // 生成token
        String accessToken = JwtUtils.generateAccessToken(user.getId(), user.getUsername());

        // 更新最后登录时间
        userService.updateLastLoginTime(user.getId());

        log.info("用户登录成功: {}", user.getUsername());

        return accessToken;
    }

    @Override
    public void logout(String token) {
        var session = JwtUtils.parseSession(token);
        if (session == null) return;
        Instant now = Instant.now();
        // Even an older sibling must revoke a later refresh. Refresh timestamps are
        // taken before checking the DB, so any concurrent issuance also expires by this horizon.
        // Retain a small allowance for clock differences between nodes using the same user store.
        long until = Math.max(session.expiration().getEpochSecond(), now.plus(JwtUtils.ACCESS_LIFETIME).getEpochSecond()) + 300;
        for (int attempt = 0; attempt < 5; attempt++) {
            UserDO user = userService.getById(session.userId());
            if (user == null) return;
            String previous = user.getExtend();
            String next = SessionRevocations.add(previous, session.id(), now.getEpochSecond(), until);
            if (next.equals(previous)) return;
            var change = new LambdaUpdateWrapper<UserDO>().eq(UserDO::getId, session.userId())
                .isNull(previous == null, UserDO::getExtend)
                .eq(previous != null, UserDO::getExtend, previous)
                .set(UserDO::getExtend, next);
            if (userService.update(null, change)) return;
        }
        throw new ServiceException(ServiceExceptionEnum.FREQUENT_ERROR);
    }

    @Override
    public String refreshToken(String token) {
        Instant now = Instant.now();
        var session = JwtUtils.parseSession(token);
        if (session == null) return null;
        // Keep the original account errors for live credentials. A revoked session
        // must never expose the account status or receive another access token.
        UserDO user = userService.getById(session.userId());
        if (user == null) {
            throw new ServiceException(ServiceExceptionEnum.USER_NOT_FOUND.getCode(), "用户不存在");
        }
        if (SessionRevocations.contains(user.getExtend(), session.id())) return null;
        if (!Integer.valueOf(1).equals(user.getStatus())) {
            throw new ServiceException(ServiceExceptionEnum.USER_DISABLED.getCode(), "用户已被禁用");
        }
        return JwtUtils.generateAccessToken(user.getId(), user.getUsername(), session.id(), now);
    }

    @Override
    public List<String> getUserPermissions(Long userId) {
        return userManager.getUserPermissions(userId);
    }

    @Override
    public boolean hasActiveRolePermission(Long userId, String permission) {
        return userManager.hasActiveRolePermission(userId, permission);
    }

    @Override
    public UserDTO getUserByToken(String token) {
        var session = JwtUtils.parseSession(token);
        if (session == null) return null;
        UserDTO user = userService.getUserBySession(session.userId(), session.id());
        if (user == null || !Integer.valueOf(1).equals(user.getStatus())) return null;
        List<String> permissions = getUserPermissions(user.getId());
        user.setPermissions(permissions);

        return user;
    }
}