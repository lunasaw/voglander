package io.github.lunasaw.voglander.manager.manager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;

import java.nio.file.Path;
import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.manager.domaon.dto.RoleDTO;
import io.github.lunasaw.voglander.repository.entity.RoleDO;
import io.github.lunasaw.voglander.repository.mapper.RoleMapper;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;

@DirtiesContext
class RoleCreationTimeTest extends BaseTest {

    private static final LocalDateTime CREATED = LocalDateTime.of(2026, 1, 1, 0, 0, 0, 999_000_000);

    @TempDir static Path directory;
    @Autowired private RoleManager roleManager;
    @MockitoSpyBean private RoleMapper roleMapper;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("roles.db") + "?busy_timeout=10000");
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("local.sip.server.enabled", () -> false);
        properties.add("local.sip.client.enabled", () -> false);
    }

    @Test
    void createRolePersistsOneInstantAndPreservesItOnUpdate() {
        RoleDTO role = newRole();
        try (var clock = mockStatic(LocalDateTime.class, CALLS_REAL_METHODS)) {
            crossMillisecondBoundary(clock);
            assertTrue(roleManager.createRole(role));
        }
        Long id = assertCreated();
        LocalDateTime updated = CREATED.plusMinutes(1);
        role.setRoleName(role.getRoleName() + "-updated");
        try (var clock = mockStatic(LocalDateTime.class, CALLS_REAL_METHODS)) {
            clock.when(LocalDateTime::now).thenReturn(updated);
            assertTrue(roleManager.updateRole(id, role));
        }
        RoleDO stored = roleMapper.selectById(id);
        assertEquals(role.getRoleName(), stored.getRoleName());
        assertEquals(CREATED, stored.getCreateTime());
        assertEquals(updated, stored.getUpdateTime());
    }

    @Test
    void addPersistsOneInstant() {
        RoleDTO role = newRole();
        Long id;
        try (var clock = mockStatic(LocalDateTime.class, CALLS_REAL_METHODS)) {
            crossMillisecondBoundary(clock);
            id = roleManager.add(role);
        }
        assertEquals(id, assertCreated());
    }

    private static RoleDTO newRole() {
        RoleDTO role = new RoleDTO();
        role.setRoleName("role-" + UniqueKeyFactory.app());
        role.setStatus(1);
        return role;
    }

    private static void crossMillisecondBoundary(MockedStatic<LocalDateTime> clock) {
        // 每次取时跨过一毫秒，旧实现会把最后一次取到的值只写回创建时间。
        clock.when(LocalDateTime::now).thenReturn(CREATED, CREATED.plusNanos(1_000_000), CREATED.plusNanos(2_000_000));
    }

    private Long assertCreated() {
        var insert = ArgumentCaptor.forClass(RoleDO.class);
        verify(roleMapper).insert(insert.capture());
        RoleDO saved = insert.getValue();
        RoleDO stored = roleMapper.selectById(saved.getId());
        assertEquals(CREATED, saved.getCreateTime());
        assertEquals(CREATED, saved.getUpdateTime());
        assertEquals(saved.getCreateTime(), stored.getCreateTime());
        assertEquals(saved.getUpdateTime(), stored.getUpdateTime());
        return saved.getId();
    }
}
