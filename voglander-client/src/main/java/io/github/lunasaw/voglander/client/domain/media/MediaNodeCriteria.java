package io.github.lunasaw.voglander.client.domain.media;

/** 节点单查、列表与条件删除支持的只读条件。只有 null 表示未指定。 */
public interface MediaNodeCriteria {

    String getServerId();

    String getName();

    String getHost();

    Boolean getEnabled();

    Integer getStatus();
}
