package io.github.lunasaw.voglander.repository.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@TableName("tb_iptv_language")
public class IptvLanguageDO extends IptvDictionaryDO {
    @TableField("language_code")
    private String code;
}
