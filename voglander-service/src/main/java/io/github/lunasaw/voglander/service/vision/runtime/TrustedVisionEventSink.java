package io.github.lunasaw.voglander.service.vision.runtime;

import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineEventOutboxManager.Event;

/**
 * Opt-in platform adapter for committed events. The transactional {@link VisionEventSink} is not a delivery receipt.
 * Deduplicate by transitionKey, honor interruption, and return true only for accepted or already accepted events.
 */
@FunctionalInterface
public interface TrustedVisionEventSink {
    boolean deliver(Event event) throws Exception;
}
