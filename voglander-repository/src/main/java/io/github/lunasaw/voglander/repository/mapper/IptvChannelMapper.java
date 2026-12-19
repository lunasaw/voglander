package io.github.lunasaw.voglander.repository.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.repository.domain.iptv.IptvCount;
import io.github.lunasaw.voglander.repository.domain.iptv.IptvFilter;
import io.github.lunasaw.voglander.repository.domain.iptv.IptvLink;
import io.github.lunasaw.voglander.repository.domain.iptv.IptvTotals;
import io.github.lunasaw.voglander.repository.entity.IptvChannelDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface IptvChannelMapper extends BaseMapper<IptvChannelDO> {
    long countFiltered(@Param("query") IptvFilter query);

    List<IptvChannelDO> selectFiltered(@Param("query") IptvFilter query, @Param("offset") long offset,
        @Param("size") int size);

    List<IptvLink> selectCategories(@Param("keys") List<String> keys);

    List<IptvLink> selectLanguages(@Param("keys") List<String> keys);

    IptvTotals totals();

    List<IptvCount> countByCategory();

    List<IptvCount> countByCountry();

    int deleteCategories(@Param("keys") List<String> keys);

    int deleteLanguages(@Param("keys") List<String> keys);

    int insertCategories(@Param("links") List<IptvLink> links);

    int insertLanguages(@Param("links") List<IptvLink> links);

    int clearCategoryLinks(@Param("executionId") String executionId);

    int clearLanguageLinks(@Param("executionId") String executionId);

    int clearChannels(@Param("executionId") String executionId);

    int clearCategories(@Param("executionId") String executionId);

    int clearLanguages(@Param("executionId") String executionId);

    int clearCountries(@Param("executionId") String executionId);
}
