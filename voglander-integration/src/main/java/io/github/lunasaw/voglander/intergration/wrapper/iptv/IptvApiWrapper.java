package io.github.lunasaw.voglander.intergration.wrapper.iptv;

import com.luna.common.dto.ResultDTO;
import com.luna.common.dto.ResultDTOUtils;
import io.github.lunasaw.voglander.intergration.wrapper.common.WrapperExceptionHandler;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Category;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Channel;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.CodeName;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Feed;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Logo;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.Supplier;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "iptv.api.enable", havingValue = "true")
public class IptvApiWrapper {
    private final IptvApiClient client;

    public ResultDTO<List<Channel>> getChannels() {
        return invoke("channels", client::getChannels);
    }

    public ResultDTO<List<Feed>> getFeeds() {
        return invoke("feeds", client::getFeeds);
    }

    public ResultDTO<List<Logo>> getLogos() {
        return invoke("logos", client::getLogos);
    }

    public ResultDTO<List<Category>> getCategories() {
        return invoke("categories", client::getCategories);
    }

    public ResultDTO<List<CodeName>> getLanguages() {
        return invoke("languages", client::getLanguages);
    }

    public ResultDTO<List<CodeName>> getCountries() {
        return invoke("countries", client::getCountries);
    }

    private <T> ResultDTO<List<T>> invoke(String endpoint, Supplier<List<T>> request) {
        ResultDTO<ResultDTO<List<T>>> call = WrapperExceptionHandler.executeWithExceptionHandling(() -> {
            try {
                return ResultDTOUtils.success(request.get());
            } catch (IptvApiException ex) {
                return ResultDTOUtils.failure(ex.getCode(), ex.getMessage(), null);
            }
        }, "IPTV " + endpoint);
        return call.isSuccess() ? call.getData() : ResultDTOUtils.failure(-5, "请求失败", null);
    }
}
