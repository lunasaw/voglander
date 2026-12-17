package io.github.lunasaw.voglander.manager.manager;

import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionBindingStore;

@Component
public class ImageCollectionRegionBindingManager {
    private final ImageCollectionRegionBindingStore store;

    public ImageCollectionRegionBindingManager(ImageCollectionRegionBindingStore store) {
        this.store = store;
    }

    public record Revision(long revision, String regionVersion, String contents) {}

    public Revision current() {
        var row = store.current();
        return new Revision(row.revision(), row.regionVersion(), row.contents());
    }

    public boolean replace(long expectedRevision, String regionVersion, String contents) {
        return store.replace(expectedRevision, regionVersion, contents);
    }
}
