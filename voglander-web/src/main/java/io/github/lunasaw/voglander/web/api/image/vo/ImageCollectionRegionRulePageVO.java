package io.github.lunasaw.voglander.web.api.image.vo;

import java.util.List;

public record ImageCollectionRegionRulePageVO(List<ImageCollectionRegionRuleVO> items, String nextCursor) {}
