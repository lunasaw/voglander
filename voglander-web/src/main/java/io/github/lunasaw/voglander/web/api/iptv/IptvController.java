package io.github.lunasaw.voglander.web.api.iptv;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Dimension;
import io.github.lunasaw.voglander.manager.manager.iptv.IptvCatalogManager;
import io.github.lunasaw.voglander.web.api.iptv.assembler.IptvWebAssembler;
import io.github.lunasaw.voglander.web.api.iptv.req.IptvChannelReq;
import io.github.lunasaw.voglander.web.api.iptv.vo.IptvVO;
import io.swagger.v3.oas.annotations.Operation;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/iptv")
@RequiredArgsConstructor
@ConditionalOnProperty(name = "iptv.api.enable", havingValue = "true")
public class IptvController extends IptvResponses {
    private final IptvCatalogManager catalog;

    @GetMapping("/channel/page")
    @Operation(summary = "分页查询 IPTV 频道", description = "国家和语言支持逗号分隔，名称按字面子串匹配")
    public AjaxResult<IptvVO.Page<IptvVO.Channel>> page(@ModelAttribute IptvChannelReq request) {
        if (request.getPage() == null || request.getSize() == null) {
            return error("参数错误");
        }
        if (request.getSize() > 1000) {
            return error("单页最大 1000 条");
        }
        var rows = catalog.page(IptvWebAssembler.query(request), request.getPage(), request.getSize());
        return ok(new IptvVO.Page<>(rows.total(), rows.items().stream().map(IptvWebAssembler::channel).toList()));
    }

    @GetMapping("/channel/get")
    @Operation(summary = "按本地主键读取 IPTV 频道")
    public AjaxResult<IptvVO.Channel> channel(@RequestParam("id") Long id) {
        var row = catalog.byId(id);
        return row == null ? error("频道不存在") : ok(IptvWebAssembler.channel(row));
    }

    @GetMapping("/category/list")
    @Operation(summary = "列出 IPTV 分类")
    public AjaxResult<List<IptvVO.Category>> categories() {
        return ok(catalog.list(Dimension.CATEGORY).stream().map(IptvWebAssembler::category).toList());
    }

    @GetMapping("/language/list")
    @Operation(summary = "列出 IPTV 语言")
    public AjaxResult<List<IptvVO.Language>> languages() {
        return ok(catalog.list(Dimension.LANGUAGE).stream().map(IptvWebAssembler::language).toList());
    }

    @GetMapping("/country/list")
    @Operation(summary = "列出 IPTV 国家")
    public AjaxResult<List<IptvVO.Country>> countries() {
        return ok(catalog.list(Dimension.COUNTRY).stream().map(IptvWebAssembler::country).toList());
    }

    @GetMapping({"/statistics", "/channel/statistics"})
    @Operation(summary = "汇总 IPTV 频道和字典数量")
    public AjaxResult<IptvVO.Statistics> statistics() {
        return ok(IptvWebAssembler.statistics(catalog.totals()));
    }

    @GetMapping("/statistics/category")
    @Operation(summary = "按分类统计 IPTV 频道数量")
    public AjaxResult<List<IptvVO.CategoryCount>> byCategory() {
        return ok(catalog.byCategory().stream().map(IptvWebAssembler::categoryCount).toList());
    }

    @GetMapping("/statistics/country")
    @Operation(summary = "按国家统计 IPTV 频道数量")
    public AjaxResult<List<IptvVO.CountryCount>> byCountry() {
        return ok(catalog.byCountry().stream().map(IptvWebAssembler::countryCount).toList());
    }
}
