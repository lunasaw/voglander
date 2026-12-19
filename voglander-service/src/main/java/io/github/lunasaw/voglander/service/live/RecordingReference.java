package io.github.lunasaw.voglander.service.live;

import io.github.lunasaw.voglander.service.live.CaptureReferences.Owner;
import io.github.lunasaw.voglander.service.live.CaptureReferences.Receipt;
import io.github.lunasaw.voglander.service.live.dto.LivePlayDTO;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import java.util.function.Consumer;

/** Long-lived, generation-specific GB reference. Persist identity before the registry increments the count. */
public interface RecordingReference {
    LivePlayDTO acquire(LiveStartDTO dto, Owner owner, Consumer<Receipt> beforeAcquire);
    boolean renew(String streamId, String acquisition, Owner owner);
    void release(String streamId, String acquisition, Owner owner);
}
