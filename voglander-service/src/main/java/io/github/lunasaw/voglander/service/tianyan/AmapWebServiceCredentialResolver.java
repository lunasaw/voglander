package io.github.lunasaw.voglander.service.tianyan;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.service.tianyan.TianyanReferenceRoutes.RuntimeCredential;

/** Deployment keys have priority; managed credentials are read only for an explicit provider use. */
@Component
public final class AmapWebServiceCredentialResolver {
    private static final String VALID = "[A-Fa-f0-9]{32}";
    private final String deploymentKey;
    private final boolean invalidDeployment;
    private final RuntimeCredential managed;

    @Autowired
    public AmapWebServiceCredentialResolver(
        @Value("${voglander.tianyan.amap-web-service-key:}") String key,
        @Value("${voglander.tianyan.amap-web-service-key-file:${VOG_TY_AMAP_SERVICE_KEY_FILE:}}") String keyFile,
        ObjectProvider<RuntimeCredential> managed) {
        this(key, keyFile, () -> {
            var credential = managed.getIfAvailable();
            return credential == null ? "" : credential.routeServiceKey();
        });
    }

    AmapWebServiceCredentialResolver(String key, String keyFile, RuntimeCredential managed) {
        String deployed;
        boolean invalid;
        try {
            deployed = TianyanReferenceRoutes.loadServiceKey(key, keyFile);
            invalid = false;
        } catch (IllegalArgumentException invalidConfig) {
            deployed = "";
            invalid = true;
        }
        deploymentKey = deployed;
        invalidDeployment = invalid;
        this.managed = managed;
    }

    String effectiveKey() {
        if (invalidDeployment) return "";
        if (!deploymentKey.isEmpty()) return deploymentKey;
        String value = managed == null ? "" : managed.routeServiceKey();
        return value != null && value.matches(VALID) ? value : "";
    }
}
