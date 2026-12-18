package io.github.lunasaw.voglander.service.stream;

import io.github.lunasaw.voglander.manager.domaon.dto.StreamProxyDTO;

/** 拉流删除的远端确认与本地回收。业务删除保留原来的未命中布尔值。 */
public interface StreamProxyRemoval {
    enum Result {
        DELETED, ABSENT, UNCONFIRMED
    }

    Result removeOne(StreamProxyDTO selector);

    boolean removeBatch(StreamProxyDTO filter);
}
