package io.github.lunasaw.voglander.web.api.role.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

import java.io.Serializable;
import java.util.List;

/**
 * 角色列表响应VO
 *
 * @author luna
 */
@Getter
@Setter
@ToString
@AllArgsConstructor
@NoArgsConstructor
public class RoleListResp implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 角色列表
     */
    private List<RoleVO>      items;

    @Schema(description = "当前查询条件匹配的总记录数", minimum = "0", requiredMode = Schema.RequiredMode.REQUIRED)
    private long              total;
}