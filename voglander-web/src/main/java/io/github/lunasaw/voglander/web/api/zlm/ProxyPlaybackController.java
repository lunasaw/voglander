package io.github.lunasaw.voglander.web.api.zlm;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.service.stream.ProxyPlaybackService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/proxy-playback")
@RequiredArgsConstructor
public class ProxyPlaybackController {
    private final ProxyPlaybackService playback;

    @GetMapping("/{id}")
    public AjaxResult<ProxyPlaybackService.Capability> capabilities(@PathVariable("id") long id) {
        return AjaxResult.success(playback.capabilities(id));
    }

    @PostMapping("/{id}")
    public AjaxResult<Boolean> dispatch(@PathVariable("id") long id, @RequestBody ProxyPlaybackService.Command command) {
        try {
            return playback.dispatch(id, command) ? AjaxResult.success(true)
                : AjaxResult.error(409, "代理播放控制不可用或节点未接受操作");
        } catch (IllegalArgumentException e) {
            return AjaxResult.error(400, e.getMessage());
        }
    }
}
