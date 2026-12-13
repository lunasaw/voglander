package io.github.lunasaw.voglander.manager.manager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.domaon.dto.DeptDTO;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;

@DirtiesContext
class DeptParentTest extends BaseTest {

    @TempDir static Path directory;
    @Autowired private DeptManager departments;
    @Autowired private JdbcTemplate db;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("dept.db") + "?busy_timeout=10000");
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("local.sip.server.enabled", () -> false);
        properties.add("local.sip.client.enabled", () -> false);
    }

    @Test
    void rejectsSelfParent() {
        long root = create(0);
        long child = create(root);
        assertParent(child, root);
        assertRejected(() -> departments.updateDept(root, department(root)));
        assertParent(root, 0);
        assertParent(child, root);
    }

    @Test
    void rejectsChildAsParent() {
        long root = create(0);
        long child = create(root);
        assertRejected(() -> departments.updateDept(root, department(child)));
        assertParent(root, 0);
        assertParent(child, root);
    }

    @Test
    void rejectsGrandchildAsParent() {
        long root = create(0);
        long child = create(root);
        long grandchild = create(child);
        assertRejected(() -> departments.updateDept(root, department(grandchild)));
        assertParent(root, 0);
        assertParent(child, root);
        assertParent(grandchild, child);
    }

    @Test
    void rejectsCreateAfterParentDeletion() {
        long removed = create(0);
        assertTrue(departments.deleteDept(removed));
        assertNull(departments.getDeptById(removed));
        assertRejected(() -> create(removed));
    }

    @Test
    void rejectsMoveAfterParentDeletion() {
        long root = create(0);
        long child = create(root);
        long removed = create(0);
        assertTrue(departments.deleteDept(removed));
        assertRejected(() -> departments.updateDept(child, department(removed)));
        assertParent(child, root);
    }

    @Test
    void rejectsBrokenAncestorChains() {
        long root = create(0);
        long first = create(0);
        long second = create(first);
        long orphan = create(0);
        // 模拟历史坏数据，既不能沿环无限查找，也不能继续挂接到断链上。
        db.update("UPDATE tb_dept SET parent_id = ? WHERE id = ?", second, first);
        db.update("UPDATE tb_dept SET parent_id = ? WHERE id = ?", Long.MAX_VALUE, orphan);
        assertRejected(() -> create(second));
        assertRejected(() -> departments.updateDept(root, department(orphan)));
        assertParent(root, 0);
    }

    @Test
    void movesSubtreeAndPreservesDeletionRules() {
        long from = create(0);
        long to = create(0);
        long child = create(from);
        long leaf = create(child);
        assertRejected(() -> departments.deleteDept(from));

        assertTrue(departments.updateDept(child, department(to)));
        assertParent(child, to);
        assertParent(leaf, child);
        assertTrue(departments.deleteDept(from));
        assertNull(departments.getDeptById(from));
        assertRejected(() -> departments.deleteDept(to));

        assertTrue(departments.updateDept(child, department(0)));
        assertParent(child, 0);
        assertParent(leaf, child);
        assertTrue(departments.deleteDept(to));
        assertTrue(departments.deleteDept(leaf));
        assertTrue(departments.deleteDept(child));
        assertNull(departments.getDeptById(child));
    }

    private long create(long parentId) {
        return departments.createDept(department(parentId));
    }

    private DeptDTO department(long parentId) {
        DeptDTO dept = new DeptDTO();
        dept.setDeptName(UniqueKeyFactory.app());
        dept.setParentId(parentId);
        dept.setStatus(1);
        return dept;
    }

    private void assertRejected(Executable write) {
        String sql = "SELECT * FROM tb_dept ORDER BY id";
        var before = db.queryForList(sql);
        var tree = treeParents();
        assertThrows(ServiceException.class, write);
        assertEquals(before, db.queryForList(sql));
        assertEquals(tree, treeParents());
    }

    private void assertParent(long id, long expected) {
        assertEquals(expected, departments.getDeptById(id).getParentId());
        assertEquals(expected, treeParents().get(id));
    }

    private Map<Long, Long> treeParents() {
        Map<Long, Long> parents = new HashMap<>();
        collect(departments.buildDeptTree(departments.getAllDepts()), 0L, parents);
        return parents;
    }

    private void collect(List<DeptDTO> nodes, long parent, Map<Long, Long> parents) {
        for (DeptDTO node : nodes) {
            assertEquals(parent, node.getParentId());
            assertNull(parents.put(node.getId(), parent));
            if (node.getChildren() != null) {
                collect(node.getChildren(), node.getId(), parents);
            }
        }
    }
}
