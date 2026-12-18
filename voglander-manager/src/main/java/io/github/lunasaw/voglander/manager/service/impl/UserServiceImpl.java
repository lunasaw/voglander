package io.github.lunasaw.voglander.manager.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import io.github.lunasaw.voglander.common.util.PasswordUtils;
import io.github.lunasaw.voglander.manager.assembler.UserAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.RoleDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.service.RoleService;
import io.github.lunasaw.voglander.manager.service.UserService;
import io.github.lunasaw.voglander.repository.entity.UserDO;
import io.github.lunasaw.voglander.repository.mapper.UserMapper;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 用户服务实现类
 *
 * @author luna
 */
@Service
public class UserServiceImpl extends ServiceImpl<UserMapper, UserDO> implements UserService {

    @Autowired
    private UserManager userManager;

    @Autowired
    private RoleService roleService;

    @Override
    public UserDTO getUserByUsername(String username) {
        return userWithRoles(userManager.getUserByUsername(username));
    }

    @Override
    public UserDTO getUserForLogin(String username) {
        if (StringUtils.isBlank(username)) {
            return null;
        }
        LambdaQueryWrapper<UserDO> query = new LambdaQueryWrapper<>();
        query.select(UserDO::getId, UserDO::getUsername, UserDO::getPassword, UserDO::getStatus)
            .eq(UserDO::getUsername, username);
        return UserAssembler.toDTO(getOne(query));
    }

    @Override
    public UserDTO getUserById(Long userId) {
        return userManager.getUserById(userId);
    }

    @Override
    public UserDTO getUserBySession(Long userId, String sessionId) {
        UserDO user = this.getById(userId);
        if (user == null || SessionRevocations.contains(user.getExtend(), sessionId)) return null;
        return userWithRoles(UserAssembler.toDTO(user));
    }

    private UserDTO userWithRoles(UserDTO userDTO) {
        if (userDTO != null) {
            Long userId = userDTO.getId();
            // 查询用户角色信息
            List<Long> roleIds = userManager.getUserRoleIds(userId);
            userDTO.setRoleIds(roleIds);

            // 查询完整角色信息
            List<RoleDTO> roles = roleService.getRolesByUserId(userId);
            userDTO.setRoles(roles);
        }
        return userDTO;
    }

    @Override
    public boolean validatePassword(String rawPassword, String encodedPassword) {
        return PasswordUtils.matches(rawPassword, encodedPassword);
    }

    @Override
    public void updateLastLoginTime(Long userId) {
        LambdaUpdateWrapper<UserDO> updateWrapper = new LambdaUpdateWrapper<>();
        updateWrapper.eq(UserDO::getId, userId)
            .set(UserDO::getLastLogin, LocalDateTime.now());
        this.update(null, updateWrapper);
    }

    // 保留已有 UserService 业务签名，管理端和兼容调用共用同一套校验与事务。
    @Override
    public IPage<UserDTO> getUserList(UserDTO dto) {
        return userManager.getUserList(dto);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Long createUser(UserDTO dto) {
        return userManager.createUser(dto);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean updateUser(Long id, UserDTO dto) {
        return userManager.updateUser(id, dto);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean deleteUser(Long id) {
        return userManager.deleteUser(id);
    }

    @Override
    public boolean isUsernameExists(String username, Long excludeId) {
        return userManager.isUsernameExists(username, excludeId);
    }

    @Override
    public boolean isEmailExists(String email, Long excludeId) {
        return userManager.isEmailExists(email, excludeId);
    }

    @Override
    public boolean isPhoneExists(String phone, Long excludeId) {
        return userManager.isPhoneExists(phone, excludeId);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean updateUserRoles(Long userId, List<Long> roleIds) {
        return userManager.updateUserRoles(userId, roleIds);
    }

    @Override
    public List<Long> getUserRoleIds(Long userId) {
        return userManager.getUserRoleIds(userId);
    }
}