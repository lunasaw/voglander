package io.github.lunasaw.voglander.manager.domaon.dto.task;

import java.io.Serializable;
import java.util.Set;

import lombok.Data;

/** Trusted visibility scope applied independently from user-supplied query filters. */
@Data
public class BizTaskAccessScopeDTO implements Serializable {
    private static final long serialVersionUID = 1L;
    private Boolean global;
    private String ownerType;
    private String ownerId;
    private String organizationId;
    /** Null means all task types; a non-empty set is a trusted allowlist. */
    private Set<String> allowedTaskTypes;
    private Set<String> excludedTaskTypes;
    /** Null denies the private subject, never the other DATA_EXPORT tasks. */
    private String deviceExportOwnerId;
    /** Scope restriction for the legacy public task center; never accepted from its request DTOs. */
    private boolean excludePrivateVisionPlugin;

    public static BizTaskAccessScopeDTO global() {
        BizTaskAccessScopeDTO scope = new BizTaskAccessScopeDTO();
        scope.setGlobal(true);
        return scope;
    }

    public static BizTaskAccessScopeDTO owner(String ownerType, String ownerId) {
        BizTaskAccessScopeDTO scope = new BizTaskAccessScopeDTO();
        scope.setGlobal(false);
        scope.setOwnerType(ownerType);
        scope.setOwnerId(ownerId);
        return scope;
    }

    public boolean isGlobalScope() {
        return Boolean.TRUE.equals(global);
    }
}
