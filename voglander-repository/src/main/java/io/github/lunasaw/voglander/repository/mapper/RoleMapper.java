package io.github.lunasaw.voglander.repository.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.repository.entity.RoleDO;
import lombok.Getter;
import lombok.Setter;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 角色Mapper
 *
 * @author luna
 */
@Mapper
public interface RoleMapper extends BaseMapper<RoleDO> {

    /**
     * 根据用户ID查询角色列表
     *
     * @param userId 用户ID
     * @return 角色列表
     */
    @Select("SELECT r.* FROM tb_role r " +
        "INNER JOIN tb_user_role ur ON r.id = ur.role_id " +
        "WHERE ur.user_id = #{userId} AND r.status = 1")
    List<RoleDO> selectRolesByUserId(@Param("userId") Long userId);

    /** 仅用于联表查询的归属键，不进入角色 DTO。 */
    @Getter
    @Setter
    class UserRoleRow extends RoleDO {
        private Long userId;
    }

    // 保留原等值联表和重复项。PostgreSQL 的大批量 IN 会改变角色的返回次序。
    @Select("""
        <script>
        <foreach collection="userIds" item="userId" separator=" UNION ALL ">
            SELECT ur.user_id, r.* FROM tb_role r
            INNER JOIN tb_user_role ur ON r.id = ur.role_id
            WHERE ur.user_id = #{userId} AND r.status = 1
        </foreach>
        </script>
        """)
    List<UserRoleRow> selectRolesByUserIds(@Param("userIds") List<Long> userIds);

    /**
     * 删除角色权限关联
     *
     * @param roleId 角色ID
     * @return 删除数量
     */
    @Delete("DELETE FROM tb_role_menu WHERE role_id = #{roleId}")
    int deleteRoleMenuByRoleId(@Param("roleId") Long roleId);

    /**
     * 批量插入角色权限关联
     *
     * @param roleId 角色ID
     * @param menuIds 菜单ID列表
     * @return 插入数量
     */
    @Insert("<script>" +
        "INSERT INTO tb_role_menu (role_id, menu_id) VALUES " +
        "<foreach collection='menuIds' item='menuId' separator=','>" +
        "(#{roleId}, #{menuId})" +
        "</foreach>" +
        "</script>")
    int batchInsertRoleMenu(@Param("roleId") Long roleId, @Param("menuIds") List<Long> menuIds);
}