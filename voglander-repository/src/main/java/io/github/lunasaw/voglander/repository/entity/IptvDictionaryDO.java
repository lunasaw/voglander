package io.github.lunasaw.voglander.repository.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public abstract class IptvDictionaryDO {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String name;

    public abstract String getCode();

    public abstract void setCode(String code);
}
