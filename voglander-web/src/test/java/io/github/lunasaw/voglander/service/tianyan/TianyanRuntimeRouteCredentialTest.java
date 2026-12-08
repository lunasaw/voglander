package io.github.lunasaw.voglander.service.tianyan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class TianyanRuntimeRouteCredentialTest {
    @Test
    void changesInRuntimeCredentialAreVisibleWithoutRestartAndDeploymentTakesPrecedence() {
        var stored = new AtomicReference<>("");
        var fromSettings = new TianyanReferenceRoutes("", stored::get);
        assertEquals("", fromSettings.effectiveKey());
        stored.set("a".repeat(32));
        assertEquals(stored.get(), fromSettings.effectiveKey());
        var explicitlyDeployed = new TianyanReferenceRoutes("b".repeat(32), stored::get);
        assertEquals("b".repeat(32), explicitlyDeployed.effectiveKey());
        stored.set("");
        assertEquals("", fromSettings.effectiveKey());
    }
}
