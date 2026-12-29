package io.github.lunasaw.voglander.service.vision.python;

import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import java.util.Optional;

/** Read-only projection of the trusted publication record used by the runtime.
 * Implementations must resolve records from the publication registry. They must
 * not accept paths, URLs, commands, or credentials from a task request.
 */
@FunctionalInterface
public interface TrustedPythonPluginCatalog {
    Optional<TrustedPlugin> findByInstanceId(String pluginInstanceId);

    record TrustedPlugin(PythonWorkerTransport.PluginPin pin, String manifestSha256) {
        public TrustedPlugin {
            if (pin == null || manifestSha256 == null || !manifestSha256.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid trusted Python plugin record");
            }
        }
    }

    static TrustedPythonPluginCatalog empty() { return ignored -> Optional.empty(); }
}
