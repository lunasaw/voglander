package io.github.lunasaw.voglander.repository.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.repository.entity.UserRoleDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 用户角色关联Mapper
 *
 * @author luna
 */
@Mapper
public interface UserRoleMapper extends BaseMapper<UserRoleDO> {

    @Select("""
        SELECT m.permission FROM tb_user_role ur
        JOIN tb_role r ON r.id = ur.role_id AND r.status = 1
        JOIN tb_role_menu rm ON rm.role_id = r.id
        JOIN tb_menu m ON m.id = rm.menu_id AND m.status = 1
        WHERE ur.user_id = #{userId} AND m.permission = #{permission}
        """)
    List<String> selectActiveGrants(@Param("userId") Long userId, @Param("permission") String permission);
}