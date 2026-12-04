package io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.lunasaw.gb28181.common.entity.mansrtsp.ManSrtspRequest;
import io.github.lunasaw.gbproxy.client.eventbus.event.ClientInfoEvent;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import org.junit.jupiter.api.Test;

class LabPlaybackControlListenerTest {
    @Test
    void recordsOnlyParsedPlaybackInfoAddressedToTheSimulatedDevice() {
        String device = "34020000001320000011";
        VoglanderSipClientProperties props = new VoglanderSipClientProperties();
        props.setClientId(device);
        LabCommandState state = new LabCommandState();
        LabPlaybackControlListener listener = new LabPlaybackControlListener(state, props, new LabChannelHolder());
        ManSrtspRequest pause = ManSrtspRequest.builder().method("PAUSE").cSeq(1).pauseTime("now").build();

        listener.onInfo(new ClientInfoEvent(this, "other-device", "", "Application/MANSRTSP", pause));
        listener.onInfo(new ClientInfoEvent(this, device, ""));
        assertThat(state.snapshot()).isEmpty();

        listener.onInfo(new ClientInfoEvent(this, device, "", "Application/MANSRTSP", pause));
        assertThat(state.snapshot().get("playback"))
            .containsEntry("method", "PAUSE").containsEntry("cSeq", 1).containsEntry("pauseTime", "now");
    }
}
