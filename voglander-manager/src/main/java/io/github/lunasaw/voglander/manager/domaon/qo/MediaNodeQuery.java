package io.github.lunasaw.voglander.manager.domaon.qo;

import io.github.lunasaw.voglander.client.domain.media.MediaNodeCriteria;
import lombok.Value;

/** 节点筛选快照，不包含分页专用的主键、时间和扩展字段等条件。 */
@Value
public class MediaNodeQuery implements MediaNodeCriteria {
    String serverId;
    String name;
    String host;
    Boolean enabled;
    Integer status;

    public static MediaNodeQuery all() {
        return new MediaNodeQuery(null, null, null, null, null);
    }

    public static MediaNodeQuery from(MediaNodeCriteria source) {
        return new MediaNodeQuery(source.getServerId(), source.getName(), source.getHost(),
            source.getEnabled(), source.getStatus());
    }
}
