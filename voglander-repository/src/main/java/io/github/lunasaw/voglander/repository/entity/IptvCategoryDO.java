package io.github.lunasaw.voglander.repository.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@TableName("tb_iptv_category")
public class IptvCategoryDO extends IptvDictionaryDO {
    @TableField("category_id")
    private String code;
}
