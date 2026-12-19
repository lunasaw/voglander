package io.github.lunasaw.voglander.web.api.iptv.req;

import lombok.Data;

@Data
public class IptvChannelReq {
    private Integer page = 1;
    private Integer size = 20;
    private String category;
    private String country;
    private String language;
    private String name;
}
