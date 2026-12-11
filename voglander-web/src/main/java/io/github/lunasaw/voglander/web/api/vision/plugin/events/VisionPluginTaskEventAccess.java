package io.github.lunasaw.voglander.web.api.vision.plugin.events;

import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventReader;

import java.util.Optional;

/**
 * Implement using the dynamic task service's current site membership, task ownership/sharing and read permissions.
 * No implementation is installed by default. Never copy a site from a request parameter or grant access based on
 * plugin credentials or the existence of an outbox row. Unknown and unauthorized tasks return empty alike.
 */
@FunctionalInterface
public interface VisionPluginTaskEventAccess {
    Optional<AuthorizedTask> authorize(UserDTO authenticatedActor, String requestedTask);

    record AuthorizedTask(String site, String task) {
        public AuthorizedTask {
            if (!VisionPluginEventReader.validId(site) || !VisionPluginEventReader.validId(task)) {
                throw new IllegalArgumentException("Invalid trusted vision task");
            }
        }
    }
}
