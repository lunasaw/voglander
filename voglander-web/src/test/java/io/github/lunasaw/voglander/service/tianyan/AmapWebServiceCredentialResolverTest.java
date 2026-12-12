package io.github.lunasaw.voglander.service.tianyan;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AmapWebServiceCredentialResolverTest {
    @Test void onlyAbsentDeploymentConsultsManagedRoute() {
        String key = "d".repeat(32);
        TianyanReferenceRoutes.RuntimeCredential forbidden = () -> fail("Unexpected managed lookup");
        assertTrue(key.equals(new AmapWebServiceCredentialResolver(key, "", forbidden).effectiveKey()));
        assertTrue(new AmapWebServiceCredentialResolver("bad", "", forbidden).effectiveKey().isEmpty());
        assertTrue(key.equals(new AmapWebServiceCredentialResolver("", "", () -> key).effectiveKey()));
        assertTrue(new AmapWebServiceCredentialResolver("", "", () -> "").effectiveKey().isEmpty());
    }
}
