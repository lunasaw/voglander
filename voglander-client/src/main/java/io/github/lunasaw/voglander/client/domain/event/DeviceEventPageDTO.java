package io.github.lunasaw.voglander.client.domain.event;

import java.util.List;

/**
 * Immutable page result for Device Perception Events V1.0 queries.
 */
public record DeviceEventPageDTO(
    List<DeviceEventDTO> items,
    long total,
    int page,
    int size
) {
    public DeviceEventPageDTO {
        items = items == null ? List.of() : List.copyOf(items);
        if (total < 0) {
            throw new IllegalArgumentException("total must be >= 0");
        }
        if (page < 1) {
            throw new IllegalArgumentException("page must be >= 1");
        }
        if (size < 1) {
            throw new IllegalArgumentException("size must be >= 1");
        }
    }
}
