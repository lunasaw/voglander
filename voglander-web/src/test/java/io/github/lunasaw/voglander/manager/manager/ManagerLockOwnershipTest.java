package io.github.lunasaw.voglander.manager.manager;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.function.Executable;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.domaon.dto.DeptDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MenuDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.RoleDTO;
import io.github.lunasaw.voglander.manager.service.DeptService;
import io.github.lunasaw.voglander.manager.service.DeviceChannelService;
import io.github.lunasaw.voglander.manager.service.MenuService;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.entity.DeptDO;
import io.github.lunasaw.voglander.repository.entity.DeviceChannelDO;
import io.github.lunasaw.voglander.repository.entity.MenuDO;
import io.github.lunasaw.voglander.repository.entity.RoleDO;
import io.github.lunasaw.voglander.repository.mapper.RoleMapper;

@ExtendWith(MockitoExtension.class)
class ManagerLockOwnershipTest {

    private static final long RECORD_ID = 42L;
    private static final String DEVICE_ID = "device-42";
    private static final String CHANNEL_ID = "channel-42";
    private static final String ROLE_CREATE_LOCK = "role:lock:new";
    private static final String DEVICE_CHANNEL_LOCK = "device:channel:lock:" + DEVICE_ID + ":" + CHANNEL_ID;

    @Mock private RoleMapper roleMapper;
    @Mock private MenuService menuService;
    @Mock private DeptService deptService;
    @Mock private DeviceChannelService deviceChannelService;
    @Mock private RedisCache redisCache;
    @Spy private RedisLockUtil redisLockUtil;

    @InjectMocks private RoleManager roleManager;
    @InjectMocks private MenuManager menuManager;
    @InjectMocks private DeptManager deptManager;
    @InjectMocks private DeviceChannelManager deviceChannelManager;

    @BeforeEach
    void useSingleAcquisitionAttempt() {
        ReflectionTestUtils.setField(redisLockUtil, "redisCache", redisCache);
        // Check a real lock attempt without waiting for the production retry deadline.
        // The other tryLock overloads must delegate here without triggering strict overload matching.
        lenient().doAnswer(call -> redisLockUtil.lock(call.getArgument(0), call.getArgument(1), call.getArgument(2)))
            .when(redisLockUtil).tryLock(anyString(), anyString(), anyInt(), anyInt());
    }

    @Test
    void createRoleLeavesContendedLockAlone() {
        assertContention(ROLE_CREATE_LOCK, () -> roleManager.createRole(roleRequest()),
            () -> verifyNoInteractions(roleMapper));
    }

    @Test
    void deleteRoleLeavesContendedLockAlone() {
        when(roleMapper.selectById(RECORD_ID)).thenReturn(new RoleDO());

        assertContention("role:lock:" + RECORD_ID, () -> roleManager.deleteRole(RECORD_ID),
            () -> {
                verify(roleMapper).selectById(RECORD_ID);
                verifyNoMoreInteractions(roleMapper);
            });
    }

    @Test
    void createMenuLeavesContendedLockAlone() {
        MenuDTO request = new MenuDTO();
        request.setMenuName("test-menu");
        request.setMenuCode("test-menu-code");

        assertContention("menu_lock:new", () -> menuManager.createMenu(request),
            () -> {
                verify(menuService).count(any(LambdaQueryWrapper.class));
                verifyNoMoreInteractions(menuService);
            });
    }

    @Test
    void deleteMenuLeavesContendedLockAlone() {
        when(menuService.getById(RECORD_ID)).thenReturn(new MenuDO());

        assertContention("menu_lock:" + RECORD_ID, () -> menuManager.deleteMenu(RECORD_ID),
            () -> {
                verify(menuService).getById(RECORD_ID);
                verify(menuService).count(any(LambdaQueryWrapper.class));
                verifyNoMoreInteractions(menuService);
            });
    }

    @Test
    void createDeptLeavesContendedLockAlone() {
        DeptDTO request = new DeptDTO();
        request.setDeptName("test-dept");
        request.setDeptCode("test-dept-code");

        assertContention("dept_lock:new", () -> deptManager.createDept(request),
            () -> {
                verify(deptService).count(any(LambdaQueryWrapper.class));
                verifyNoMoreInteractions(deptService);
            });
    }

    @Test
    void deleteDeptLeavesContendedLockAlone() {
        when(deptService.getById(RECORD_ID)).thenReturn(new DeptDO());

        assertContention("dept_lock:" + RECORD_ID, () -> deptManager.deleteDept(RECORD_ID),
            () -> {
                verify(deptService).getById(RECORD_ID);
                verify(deptService).count(any(LambdaQueryWrapper.class));
                verifyNoMoreInteractions(deptService);
            });
    }

    @Test
    void updateDeviceChannelLeavesContendedLockAlone() {
        DeviceChannelDTO request = new DeviceChannelDTO();
        request.setId(RECORD_ID);
        request.setDeviceId(DEVICE_ID);
        request.setChannelId(CHANNEL_ID);
        when(deviceChannelService.getById(RECORD_ID)).thenReturn(existingChannel());

        assertContention(DEVICE_CHANNEL_LOCK, () -> deviceChannelManager.updateDeviceChannel(request),
            () -> {
                verify(deviceChannelService).getById(RECORD_ID);
                verifyNoMoreInteractions(deviceChannelService);
            });
    }

    @Test
    void deleteDeviceChannelLeavesContendedLockAlone() {
        DeviceChannelDO channel = existingChannel();
        when(deviceChannelService.getOne(any(QueryWrapper.class))).thenReturn(channel);
        when(deviceChannelService.getById(RECORD_ID)).thenReturn(channel);

        assertContention(DEVICE_CHANNEL_LOCK, () -> deviceChannelManager.deleteDeviceChannel(DEVICE_ID, CHANNEL_ID),
            () -> {
                verify(deviceChannelService).getOne(any(QueryWrapper.class));
                verify(deviceChannelService).getById(RECORD_ID);
                verifyNoMoreInteractions(deviceChannelService);
            });
    }

    @Test
    void releasesOwnedLockWhenRoleInsertThrows() {
        var owner = stubRoleLease();
        var writeFailure = new IllegalStateException("insert failed");
        when(roleMapper.insert(any(RoleDO.class))).thenAnswer(call -> {
            assertNotNull(owner.get(), "插入期间应持有锁");
            throw writeFailure;
        });

        assertAll(
            () -> assertSame(writeFailure, assertThrows(IllegalStateException.class,
                () -> roleManager.createRole(roleRequest()))),
            () -> verify(roleMapper).insert(any(RoleDO.class)),
            () -> verify(redisLockUtil, never()).unLock(anyString()),
            () -> assertNull(owner.get(), "写入失败后应释放本次持有的锁"));
    }

    @Test
    void expiredRoleLeaseDoesNotReleaseItsSuccessor() {
        var owner = stubRoleLease();
        String successor = "successor";
        var writeFailure = new IllegalStateException("insert failed after lease expiry");
        when(roleMapper.insert(any(RoleDO.class))).thenAnswer(call -> {
            assertNotNull(owner.get(), "插入期间应持有锁");
            // Redis can expire the original token and grant the key before the old holder exits.
            owner.set(successor);
            throw writeFailure;
        });

        assertAll(
            () -> assertSame(writeFailure, assertThrows(IllegalStateException.class,
                () -> roleManager.createRole(roleRequest()))),
            () -> verify(roleMapper).insert(any(RoleDO.class)),
            () -> verify(redisLockUtil, never()).unLock(anyString()),
            () -> assertEquals(successor, owner.get(), "迟到的释放应保留后继持有者"));
    }

    private void assertContention(String key, Executable invoke, Executable verifyNoBusinessWrite) {
        when(redisCache.setCacheObjectIfAbsent(eq("DCS_LOCK_" + key), anyString(), anyInt(), eq(SECONDS)))
            .thenReturn(false);

        var failure = assertThrows(ServiceException.class, invoke);
        assertAll(
            () -> assertEquals("系统繁忙，请稍后重试", failure.getMessage()),
            () -> verify(redisLockUtil).tryLock(eq(key), anyString(), anyInt(), eq(5)),
            () -> verify(redisLockUtil, never()).unLock(anyString()),
            () -> verify(redisLockUtil, never()).unLock(anyString(), anyString()),
            verifyNoBusinessWrite);
    }

    private AtomicReference<String> stubRoleLease() {
        String redisKey = "DCS_LOCK_" + ROLE_CREATE_LOCK;
        var owner = new AtomicReference<String>();
        when(redisCache.setCacheObjectIfAbsent(eq(redisKey), anyString(), anyInt(), eq(SECONDS)))
            .thenAnswer(call -> owner.compareAndSet(null, call.getArgument(1)));
        lenient().when(redisCache.deleteKey(redisKey)).thenAnswer(call -> owner.getAndSet(null) != null);
        lenient().when(redisCache.executeLuaScript(anyString(), eq(List.of(redisKey)), anyString()))
            .thenAnswer(call -> {
                String current = owner.get();
                return current != null && current.equals(call.getArgument(2)) && owner.compareAndSet(current, null) ? 1L : 0L;
            });
        return owner;
    }

    private static DeviceChannelDO existingChannel() {
        DeviceChannelDO channel = new DeviceChannelDO();
        channel.setId(RECORD_ID);
        channel.setDeviceId(DEVICE_ID);
        channel.setChannelId(CHANNEL_ID);
        return channel;
    }

    private static RoleDTO roleRequest() {
        RoleDTO role = new RoleDTO();
        role.setRoleName("test-role");
        return role;
    }
}
