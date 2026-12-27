package io.github.lunasaw.voglander.manager.manager;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.luna.common.check.Assert;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.common.util.PasswordUtils;
import io.github.lunasaw.voglander.manager.assembler.MenuAssembler;
import io.github.lunasaw.voglander.manager.assembler.RoleAssembler;
import io.github.lunasaw.voglander.manager.assembler.UserAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.MenuDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.entity.MenuDO;
import io.github.lunasaw.voglander.repository.entity.RoleMenuDO;
import io.github.lunasaw.voglander.repository.entity.UserDO;
import io.github.lunasaw.voglander.repository.entity.UserRoleDO;
import io.github.lunasaw.voglander.repository.mapper.MenuMapper;
import io.github.lunasaw.voglander.repository.mapper.RoleMapper;
import io.github.lunasaw.voglander.repository.mapper.RoleMenuMapper;
import io.github.lunasaw.voglander.repository.mapper.UserMapper;
import io.github.lunasaw.voglander.repository.mapper.UserRoleMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 用户Manager
 * 封装用户相关的复杂业务逻辑，特别是多表关联查询
 *
 * @author luna
 */
@Slf4j
@Component
public class UserManager {

    @Autowired
    private UserMapper          userMapper;

    @Autowired
    private UserRoleMapper userRoleMapper;

    @Autowired
    private RoleMapper roleMapper;

    @Autowired
    private RoleMenuMapper roleMenuMapper;

    @Autowired
    private MenuMapper          menuMapper;

    @Autowired
    private RedisCache          redisCache;

    @Autowired
    private RedisLockUtil       redisLockUtil;

    private static final String LEGACY_ADMIN_PASSWORD = "admin123";

    // 每批每条语句 100 个绑定参数及分支，低于 SQLite 复合查询限制，并控制三库的执行计划大小。
    private static final int ROLE_QUERY_BATCH_SIZE = 100;

    // 缓存key常量
    private static final String USER_CACHE_PREFIX            = "user:";
    private static final String USER_ROLE_CACHE_PREFIX       = "user_role:";
    private static final String USER_PERMISSION_CACHE_PREFIX = "user_permission:";
    private static final String USER_MENU_CACHE_PREFIX       = "user_menu:";
    private static final String USER_LOCK_PREFIX             = "user_lock:";

    /** 仅在首次启动或仍使用历史默认值时初始化，配置错误由启动入口决定是否中止。 */
    @Transactional(rollbackFor = Exception.class)
    public void initializeDefaultAdmin(String initialPassword) {
        // 启动时也要保留已停用的历史管理员，不能使用仅查启用用户的登录条件。
        LambdaQueryWrapper<UserDO> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(UserDO::getUsername, "admin");
        UserDO existingAdmin = userMapper.selectOne(queryWrapper);

        boolean configured = initialPassword != null && !initialPassword.isEmpty();
        if (configured && (initialPassword.length() < 16 || LEGACY_ADMIN_PASSWORD.equals(initialPassword))) {
            throw new IllegalStateException("首次部署管理员密码至少 16 个字符");
        }
        if (existingAdmin != null) {
            if (configured && PasswordUtils.matches(LEGACY_ADMIN_PASSWORD, existingAdmin.getPassword())) {
                existingAdmin.setPassword(PasswordUtils.encode(initialPassword));
                if (userMapper.updateById(existingAdmin) != 1) {
                    throw new IllegalStateException("初始化管理员密码失败");
                }
            }
            log.info("管理员账户已存在，无需创建");
            return;
        }

        // 创建默认管理员账户
        UserDO adminUser = new UserDO();
        adminUser.setUsername("admin");
        adminUser.setPassword(configured ? PasswordUtils.encode(initialPassword) : PasswordUtils.getDefaultAdminPassword());
        adminUser.setNickname("系统管理员");
        adminUser.setEmail("admin@voglander.com");
        adminUser.setStatus(1);
        adminUser.setCreateTime(LocalDateTime.now());
        adminUser.setUpdateTime(LocalDateTime.now());

        int result = userMapper.insert(adminUser);
        if (result > 0) {
            log.info("默认管理员账户创建成功 - 用户名: admin");
        } else {
            log.error("默认管理员账户创建失败");
        }
    }

    /**
     * 根据用户名查询用户（启用状态）
     *
     * @param username 用户名
     * @return 用户信息
     */
    public UserDTO getUserByUsername(String username) {
        if (StringUtils.isBlank(username)) {
            return null;
        }

        LambdaQueryWrapper<UserDO> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(UserDO::getUsername, username)
            .eq(UserDO::getStatus, 1);

        return UserAssembler.toDTO(userMapper.selectOne(queryWrapper));
    }

    /** 管理端详情包含停用用户。关联 ID 和有效角色沿用各自独立的单用户查询。 */
    public UserDTO getUserById(Long id) {
        UserDTO user = UserAssembler.toDTO(userMapper.selectById(id));
        if (user != null) {
            user.setRoleIds(getUserRoleIds(user.getId()));
            user.setRoles(RoleAssembler.toDTOList(roleMapper.selectRolesByUserId(user.getId())));
        }
        return user;
    }

    public IPage<UserDTO> getUserList(UserDTO dto) {
        Page<UserDO> page = new Page<>(dto.getPageNum(), dto.getPageSize());

        LambdaQueryWrapper<UserDO> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.like(StringUtils.isNotBlank(dto.getUsername()), UserDO::getUsername, dto.getUsername())
            .like(StringUtils.isNotBlank(dto.getNickname()), UserDO::getNickname, dto.getNickname())
            .like(StringUtils.isNotBlank(dto.getEmail()), UserDO::getEmail, dto.getEmail())
            .like(StringUtils.isNotBlank(dto.getPhone()), UserDO::getPhone, dto.getPhone())
            .eq(dto.getStatus() != null, UserDO::getStatus, dto.getStatus())
            .orderByDesc(UserDO::getCreateTime)
            .orderByAsc(UserDO::getId);

        IPage<UserDO> pageResult = userMapper.selectPage(page, queryWrapper);
        IPage<UserDTO> result = UserAssembler.toDTOPage(pageResult);

        fillPageRoles(result.getRecords());
        return result;
    }

    @Transactional(rollbackFor = Exception.class)
    public Long createUser(UserDTO dto) {
        Assert.notNull(dto, "用户信息不能为空");
        Assert.hasText(dto.getUsername(), "用户名不能为空");
        Assert.hasText(dto.getPassword(), "密码不能为空");

        // 检查用户名是否已存在
        if (isUsernameExists(dto.getUsername(), null)) {
            throw new ServiceException(ServiceExceptionEnum.BUSINESS_EXCEPTION.getCode(), "用户名已存在");
        }

        // 检查邮箱是否已存在
        if (isEmailExists(dto.getEmail(), null)) {
            throw new ServiceException(ServiceExceptionEnum.BUSINESS_EXCEPTION.getCode(), "邮箱已存在");
        }

        // 检查手机号是否已存在
        if (isPhoneExists(dto.getPhone(), null)) {
            throw new ServiceException(ServiceExceptionEnum.BUSINESS_EXCEPTION.getCode(), "手机号已存在");
        }

        UserDO userDO = UserAssembler.toDO(dto);
        userDO.setCreateTime(LocalDateTime.now());
        userDO.setUpdateTime(LocalDateTime.now());

        // 加密密码
        userDO.setPassword(PasswordUtils.encode(dto.getPassword()));

        boolean result = userMapper.insert(userDO) > 0;
        if (result) {
            log.info("创建用户成功，用户名：{}，用户ID：{}", dto.getUsername(), userDO.getId());

            // 处理用户角色关系
            if (!CollectionUtils.isEmpty(dto.getRoleIds())) {
                updateUserRoles(userDO.getId(), dto.getRoleIds());
                log.info("用户角色关系创建成功，用户ID：{}，角色数量：{}", userDO.getId(), dto.getRoleIds().size());
            }

            return userDO.getId();
        }

        throw new ServiceException(ServiceExceptionEnum.BUSINESS_EXCEPTION.getCode(), "创建用户失败");
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean updateUser(Long id, UserDTO dto) {
        Assert.notNull(id, "用户ID不能为空");
        Assert.notNull(dto, "用户信息不能为空");

        UserDO existUser = userMapper.selectById(id);
        if (existUser == null) {
            throw new ServiceException(ServiceExceptionEnum.BUSINESS_EXCEPTION.getCode(), "用户不存在");
        }

        // 检查邮箱是否已存在
        if (isEmailExists(dto.getEmail(), id)) {
            throw new ServiceException(ServiceExceptionEnum.BUSINESS_EXCEPTION.getCode(), "邮箱已存在");
        }

        // 检查手机号是否已存在
        if (isPhoneExists(dto.getPhone(), id)) {
            throw new ServiceException(ServiceExceptionEnum.BUSINESS_EXCEPTION.getCode(), "手机号已存在");
        }

        UserDO userDO = new UserDO();
        userDO.setId(id);
        userDO.setNickname(dto.getNickname());
        userDO.setEmail(dto.getEmail());
        userDO.setPhone(dto.getPhone());
        userDO.setAvatar(dto.getAvatar());
        userDO.setStatus(dto.getStatus());
        userDO.setUpdateTime(LocalDateTime.now());

        // 如果密码不为空，则更新密码
        if (StringUtils.isNotBlank(dto.getPassword())) {
            userDO.setPassword(PasswordUtils.encode(dto.getPassword()));
        }

        boolean result = userMapper.updateById(userDO) > 0;
        if (result) {
            log.info("更新用户成功，用户ID：{}", id);

            // 处理用户角色关系（无论角色列表是否为空都进行更新）
            updateUserRoles(id, dto.getRoleIds());
            log.info("用户角色关系更新成功，用户ID：{}，角色数量：{}",
                id, dto.getRoleIds() != null ? dto.getRoleIds().size() : 0);

            return true;
        }
        return false;
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean deleteUser(Long id) {
        Assert.notNull(id, "用户ID不能为空");

        UserDO userDO = userMapper.selectById(id);
        if (userDO == null) {
            throw new ServiceException(ServiceExceptionEnum.BUSINESS_EXCEPTION.getCode(), "用户不存在");
        }

        // 先删除用户角色关系
        deleteUserRolesByUserId(id);
        log.info("删除用户角色关系成功，用户ID：{}", id);

        // 删除用户
        boolean result = userMapper.deleteById(id) > 0;
        if (result) {
            log.info("删除用户成功，用户ID：{}", id);
            return true;
        }
        return false;
    }

    public boolean isUsernameExists(String username, Long excludeId) {
        return existsBy(UserDO::getUsername, username, excludeId);
    }

    public boolean isEmailExists(String email, Long excludeId) {
        return existsBy(UserDO::getEmail, email, excludeId);
    }

    public boolean isPhoneExists(String phone, Long excludeId) {
        return existsBy(UserDO::getPhone, phone, excludeId);
    }

    private boolean existsBy(SFunction<UserDO, String> field, String value, Long excludeId) {
        if (StringUtils.isBlank(value)) {
            return false;
        }
        LambdaQueryWrapper<UserDO> query = new LambdaQueryWrapper<>();
        query.eq(field, value).ne(excludeId != null, UserDO::getId, excludeId);
        return userMapper.selectCount(query) > 0;
    }

    /**
     * 根据用户ID查询角色ID列表
     *
     * @param userId 用户ID
     * @return 角色ID列表
     */
    public List<Long> getUserRoleIds(Long userId) {
        if (userId == null) {
            return Collections.emptyList();
        }

        LambdaQueryWrapper<UserRoleDO> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(UserRoleDO::getUserId, userId);

        List<UserRoleDO> userRoleList = userRoleMapper.selectList(queryWrapper);
        return userRoleList.stream()
            .map(UserRoleDO::getRoleId)
            .collect(Collectors.toList());
    }

    /**
     * 分页记录按主键唯一。关联 ID 包含停用和孤儿角色，有效角色沿用单查的联表过滤。
     * 两次读取分别保留各自的返回顺序和重复项，不对角色排序或去重。
     */
    public void fillPageRoles(List<UserDTO> users) {
        if (users == null || users.isEmpty()) {
            return;
        }
        for (int start = 0; start < users.size(); start += ROLE_QUERY_BATCH_SIZE) {
            int end = Math.min(start + ROLE_QUERY_BATCH_SIZE, users.size());
            Map<Long, UserDTO> byId = new LinkedHashMap<>();
            for (UserDTO user : users.subList(start, end)) {
                Assert.notNull(user.getId(), "用户ID不能为空");
                user.setRoleIds(new ArrayList<>());
                user.setRoles(new ArrayList<>());
                byId.put(user.getId(), user);
            }

            List<Long> ids = new ArrayList<>(byId.keySet());
            for (UserRoleDO link : userRoleMapper.selectLinksByUserIds(ids)) {
                byId.get(link.getUserId()).getRoleIds().add(link.getRoleId());
            }
            for (var role : roleMapper.selectRolesByUserIds(ids)) {
                byId.get(role.getUserId()).getRoles().add(RoleAssembler.toDTO(role));
            }
        }
    }

    /**
     * 根据用户ID查询用户权限
     *
     * @param userId 用户ID
     * @return 权限码列表
     */
    public List<String> getUserPermissions(Long userId) {
        if (userId == null) {
            return Collections.emptyList();
        }

        // 1. 查询用户的角色ID列表
        List<Long> roleIds = getUserRoleIds(userId);
        if (roleIds.isEmpty()) {
            return Collections.emptyList();
        }

        // 2. 查询角色对应的菜单ID列表
        LambdaQueryWrapper<RoleMenuDO> roleMenuWrapper = new LambdaQueryWrapper<>();
        roleMenuWrapper.in(RoleMenuDO::getRoleId, roleIds);

        List<RoleMenuDO> roleMenuList = roleMenuMapper.selectList(roleMenuWrapper);
        if (roleMenuList.isEmpty()) {
            return Collections.emptyList();
        }

        Set<Long> menuIds = roleMenuList.stream()
            .map(RoleMenuDO::getMenuId)
            .collect(Collectors.toSet());

        // 3. 查询菜单权限标识
        LambdaQueryWrapper<MenuDO> menuWrapper = new LambdaQueryWrapper<>();
        menuWrapper.in(MenuDO::getId, menuIds)
            .eq(MenuDO::getStatus, 1)
            .isNotNull(MenuDO::getPermission)
            .ne(MenuDO::getPermission, "");

        List<MenuDO> menuList = enabledEventMenus(userId, menuMapper.selectList(menuWrapper));
        return menuList.stream()
            .map(MenuDO::getPermission)
            .filter(StringUtils::isNotBlank)
            .distinct()
            .collect(Collectors.toList());
    }

    /** Background jobs do not have the original session to check account status. */
    public boolean hasEnabledUserGrant(Long userId, String permission) {
        return userId != null && userMapper.exists(new LambdaQueryWrapper<UserDO>()
            .eq(UserDO::getId, userId).eq(UserDO::getStatus, 1)) && hasActiveRolePermission(userId, permission);
    }

    /**
     * 角色写入必须由同一条有效角色授权。对大小写不敏感的数据库也要求权限码精确匹配。
     */
    public boolean hasActiveRolePermission(Long userId, String permission) {
        return userId != null && StringUtils.isNotBlank(permission)
            && userRoleMapper.selectActiveGrants(userId, permission).contains(permission);
    }

    /**
     * 根据用户ID查询用户菜单
     *
     * @param userId 用户ID
     * @return 菜单列表
     */
    public List<MenuDTO> getUserMenus(Long userId) {
        return getUserMenuDTOs(userId);
    }

    /** 应用内部使用有明确元素类型的入口。旧 Java 客户端对 getUserMenus 的元素做 MenuDO 强制转换。 */
    public List<MenuDTO> getUserMenuDTOs(Long userId) {
        return MenuAssembler.toDTOList(userMenuRows(userId));
    }

    List<MenuDO> userMenuRows(Long userId) {
        if (userId == null) {
            return Collections.emptyList();
        }

        // 1. 查询用户的角色ID列表
        List<Long> roleIds = getUserRoleIds(userId);
        if (roleIds.isEmpty()) {
            return Collections.emptyList();
        }

        // 2. 查询角色对应的菜单ID列表
        LambdaQueryWrapper<RoleMenuDO> roleMenuWrapper = new LambdaQueryWrapper<>();
        roleMenuWrapper.in(RoleMenuDO::getRoleId, roleIds);

        List<RoleMenuDO> roleMenuList = roleMenuMapper.selectList(roleMenuWrapper);
        if (roleMenuList.isEmpty()) {
            return Collections.emptyList();
        }

        Set<Long> menuIds = roleMenuList.stream()
            .map(RoleMenuDO::getMenuId)
            .collect(Collectors.toSet());

        // 3. 查询菜单信息
        LambdaQueryWrapper<MenuDO> menuWrapper = new LambdaQueryWrapper<>();
        menuWrapper.in(MenuDO::getId, menuIds)
            .eq(MenuDO::getStatus, 1)
            .orderByAsc(MenuDO::getSortOrder);

        return enabledEventMenus(userId, menuMapper.selectList(menuWrapper));
    }

    // Legacy routes retain their link semantics. This new route requires an enabled role that
    // owns the actual page, not merely an enabled sibling with the same Device:Device:Query code.
    private List<MenuDO> enabledEventMenus(Long userId, List<MenuDO> rows) {
        final String eventPage = "DeviceEventList";
        if (rows.stream().noneMatch(row -> eventPage.equals(row.getMenuCode()))) {
            return rows;
        }
        List<Long> granted = userRoleMapper.selectActiveMenuIds(userId, eventPage);
        return rows.stream().filter(row -> !eventPage.equals(row.getMenuCode()) || granted.contains(row.getId()))
            .collect(Collectors.toList());
    }

    /**
     * 删除用户角色关联
     *
     * @param userId 用户ID
     * @return 删除数量
     */
    @Transactional(rollbackFor = Exception.class)
    public int deleteUserRolesByUserId(Long userId) {
        if (userId == null) {
            return 0;
        }

        // 调用统一删除入口方法
        return deleteUserRoleInternal(userId, "删除用户角色关联");
    }

    /**
     * 批量插入用户角色关联
     *
     * @param userId 用户ID
     * @param roleIds 角色ID列表
     * @return 插入数量
     */
    @Transactional(rollbackFor = Exception.class)
    public int batchInsertUserRoles(Long userId, List<Long> roleIds) {
        if (userId == null || roleIds == null || roleIds.isEmpty()) {
            return 0;
        }

        // 调用统一入口方法，批量操作需要逐个处理
        return batchInsertUserRoleInternal(userId, roleIds, "批量插入用户角色关联");
    }

    /**
     * 更新用户角色关系
     *
     * @param userId 用户ID
     * @param roleIds 角色ID列表
     * @return 是否更新成功
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean updateUserRoles(Long userId, List<Long> roleIds) {
        if (userId == null) {
            return false;
        }

        // 调用统一入口方法
        return updateUserRoleInternal(userId, roleIds, "更新用户角色关系");
    }

    /**
     * 用户角色删除统一入口 - 负责统一的缓存清理、日志记录和数据校验
     *
     * @param userId 用户ID
     * @param operationType 操作类型描述
     * @return 删除数量
     */
    private int deleteUserRoleInternal(Long userId, String operationType) {
        Assert.notNull(userId, "用户ID不能为空");
        Assert.hasText(operationType, "操作类型不能为空");

        String lockKey = USER_LOCK_PREFIX + userId;

        try (var write = redisLockUtil.acquireForWrite(lockKey, 5)) {
            // 执行不加锁的删除操作
            int result = deleteUserRoleWithoutLock(userId, operationType);
            write.invalidateAfterCommit(() -> clearUserCache(userId));
            return result;
        } catch (Exception e) {
            log.error("{}失败，用户ID：{}，错误信息：{}", operationType, userId, e.getMessage());
            throw e;
        }
    }

    /**
     * 删除用户角色关系（不加锁版本，供内部调用）
     *
     * @param userId 用户ID
     * @param operationType 操作类型描述
     * @return 删除数量
     */
    private int deleteUserRoleWithoutLock(Long userId, String operationType) {
        Assert.notNull(userId, "用户ID不能为空");
        Assert.hasText(operationType, "操作类型不能为空");

        LambdaQueryWrapper<UserRoleDO> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(UserRoleDO::getUserId, userId);

        int result = userRoleMapper.delete(queryWrapper);

        log.info("{}成功，用户ID：{}，删除数量：{}", operationType, userId, result);
        return result;
    }

    /**
     * 用户角色批量插入统一入口 - 负责统一的缓存清理、日志记录和数据校验
     *
     * @param userId 用户ID
     * @param roleIds 角色ID列表
     * @param operationType 操作类型描述
     * @return 插入数量
     */
    private int batchInsertUserRoleInternal(Long userId, List<Long> roleIds, String operationType) {
        Assert.notNull(userId, "用户ID不能为空");
        Assert.notEmpty(roleIds, "角色ID列表不能为空");
        Assert.hasText(operationType, "操作类型不能为空");

        String lockKey = USER_LOCK_PREFIX + userId;

        try (var write = redisLockUtil.acquireForWrite(lockKey, 5)) {
            // 执行不加锁的插入操作
            int result = batchInsertUserRoleWithoutLock(userId, roleIds, operationType);
            write.invalidateAfterCommit(() -> clearUserCache(userId));
            return result;
        } catch (Exception e) {
            log.error("{}失败，用户ID：{}，错误信息：{}", operationType, userId, e.getMessage());
            throw e;
        }
    }

    /**
     * 批量插入用户角色关系（不加锁版本，供内部调用）
     *
     * @param userId 用户ID
     * @param roleIds 角色ID列表
     * @param operationType 操作类型描述
     * @return 插入数量
     */
    private int batchInsertUserRoleWithoutLock(Long userId, List<Long> roleIds, String operationType) {
        Assert.notNull(userId, "用户ID不能为空");
        Assert.notEmpty(roleIds, "角色ID列表不能为空");
        Assert.hasText(operationType, "操作类型不能为空");

        List<UserRoleDO> userRoleList = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();

        for (Long roleId : roleIds) {
            UserRoleDO userRole = new UserRoleDO();
            userRole.setUserId(userId);
            userRole.setRoleId(roleId);
            userRole.setCreateTime(now);
            userRoleList.add(userRole);
        }

        // 使用批量插入，按照统一入口规范逐个处理
        int insertCount = 0;
        for (UserRoleDO userRole : userRoleList) {
            insertCount += userRoleMapper.insert(userRole);
        }

        log.info("{}成功，用户ID：{}，插入数量：{}", operationType, userId, insertCount);
        return insertCount;
    }

    /**
     * 用户角色更新统一入口 - 负责统一的缓存清理、日志记录和数据校验
     *
     * @param userId 用户ID
     * @param roleIds 角色ID列表
     * @param operationType 操作类型描述
     * @return 是否更新成功
     */
    private boolean updateUserRoleInternal(Long userId, List<Long> roleIds, String operationType) {
        Assert.notNull(userId, "用户ID不能为空");
        Assert.hasText(operationType, "操作类型不能为空");

        String lockKey = USER_LOCK_PREFIX + userId;

        try (var write = redisLockUtil.acquireForWrite(lockKey, 5)) {
            // 先删除现有的用户角色关系（使用不加锁版本）
            deleteUserRoleWithoutLock(userId, "删除用户角色关系");

            // 如果角色列表不为空，则插入新的用户角色关系（使用不加锁版本）
            if (roleIds != null && !roleIds.isEmpty()) {
                batchInsertUserRoleWithoutLock(userId, roleIds, "插入用户角色关系");
            }

            write.invalidateAfterCommit(() -> clearUserCache(userId));

            log.info("{}成功，用户ID：{}，角色数量：{}", operationType, userId,
                roleIds != null ? roleIds.size() : 0);

            return true;
        } catch (Exception e) {
            log.error("{}失败，用户ID：{}，错误信息：{}", operationType, userId, e.getMessage());
            throw e;
        }
    }

    /**
     * 清理用户相关缓存
     *
     * @param userId 用户ID
     */
    private void clearUserCache(Long userId) {
        try {
            if (userId != null) {
                // 清理用户基本信息缓存
                redisCache.deleteKey(USER_CACHE_PREFIX + userId);

                // 清理用户角色缓存
                redisCache.deleteKey(USER_ROLE_CACHE_PREFIX + userId);

                // 清理用户权限缓存
                redisCache.deleteKey(USER_PERMISSION_CACHE_PREFIX + userId);

                // 清理用户菜单缓存
                redisCache.deleteKey(USER_MENU_CACHE_PREFIX + userId);
            }

            log.debug("清理用户缓存成功，用户ID：{}", userId);
        } catch (Exception e) {
            log.error("清理用户缓存失败，用户ID：{}，错误信息：{}", userId, e.getMessage());
        }
    }
}