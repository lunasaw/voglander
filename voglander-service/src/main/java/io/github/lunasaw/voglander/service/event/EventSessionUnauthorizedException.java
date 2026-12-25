package io.github.lunasaw.voglander.service.event;

/**
 * Thrown when an event query session principal is missing, expired, or revoked at query execution time,
 * allowing HTTP controllers to map the failure to HTTP 401 / 401 rather than 403 / 403.
 */
public final class EventSessionUnauthorizedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public EventSessionUnauthorizedException(String message) {
        super(message);
    }
}
