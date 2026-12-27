package io.github.lunasaw.voglander.manager.event;

import java.util.List;

import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;

/** Single-read identity snapshot for a separately authenticated transport generation. */
public record EventRegistrationSnapshot(ResolvedEventSource device, List<ResolvedEventSource> channels) {
    public EventRegistrationSnapshot {
        channels = List.copyOf(channels);
    }
}
