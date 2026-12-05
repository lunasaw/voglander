package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import java.time.Instant;
import java.util.List;

/** Protocol-specific device archive adapter. Absence must never fall back to the live stream. */
public interface CascadeArchiveSource {
    boolean supports(Integer deviceType);
    List<Window> catalog(CascadeChannelDTO channel, Instant from, Instant to);
    CascadeLiveSource.Stream acquire(CascadeChannelDTO channel, Instant from, Instant to);

    record Window(Instant from, Instant to) {}
}
