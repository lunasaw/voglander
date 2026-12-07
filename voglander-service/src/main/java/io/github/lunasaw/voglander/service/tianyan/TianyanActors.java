package io.github.lunasaw.voglander.service.tianyan;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Explicit synthetic workspace enrollment, separate from generic site administration. */
@Component
public class TianyanActors {
    private final boolean enabled;
    private final boolean runtime;
    private final Set<String> allowed;

    public TianyanActors(@Value("${voglander.tianyan.enabled:false}") boolean enabled,
                         @Value("${voglander.task.enabled:false}") boolean taskEnabled,
                         @Value("${voglander.task.runtime-enabled:false}") boolean runtimeEnabled,
                         @Value("${voglander.tianyan.actor-ids:}") String actors) {
        this.enabled=enabled;
        this.runtime=taskEnabled&&runtimeEnabled;
        this.allowed=Arrays.stream(actors.split(",")).map(String::trim).filter(id->!id.isEmpty()).collect(Collectors.toUnmodifiableSet());
        if (allowed.stream().anyMatch(id->!id.matches("[1-9][0-9]{0,18}"))) {
            throw new IllegalArgumentException("Invalid Tianyan actor configuration");
        }
    }

    public boolean enabled() { return enabled; }
    public boolean runtime() { return runtime; }
    public boolean allows(String owner) { return enabled && allowed.contains(owner); }
}
