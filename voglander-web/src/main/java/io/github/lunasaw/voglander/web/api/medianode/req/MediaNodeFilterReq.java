package io.github.lunasaw.voglander.web.api.medianode.req;

import java.time.LocalDateTime;

import io.github.lunasaw.voglander.client.domain.media.MediaNodeCriteria;
import lombok.Getter;
import lombok.Setter;

/** 查询使用既有绑定字段。单查和列表只取 MediaNodeCriteria，分页保留全部等值条件。 */
@Getter
@Setter
public class MediaNodeFilterReq implements MediaNodeCriteria {
    private Long id;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
    private String serverId;
    private String name;
    private String host;
    private String secret;
    private Boolean enabled;
    private Boolean hookEnabled;
    private Integer weight;
    private Long keepalive;
    private Integer status;
    private String description;
    private String extend;
}
