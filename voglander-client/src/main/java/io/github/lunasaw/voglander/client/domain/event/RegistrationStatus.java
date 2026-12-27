package io.github.lunasaw.voglander.client.domain.event;

/**
 * Lifecycle status of a generational device or channel registration identity.
 * Retired and deleted rows are preserved for historical event readback and ACL evaluation.
 */
public enum RegistrationStatus {
    ACTIVE,
    RETIRED,
    DELETED
}
