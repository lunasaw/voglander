package io.github.lunasaw.voglander.service.tianyan;

import java.time.Instant;
import java.util.List;

/** Deterministic, explicitly enabled integration fixture. No identity or live-device inputs exist here. */
final class TianyanFixedFixture {
    static final String PROFILE="UTC_REPLAY_V1";
    static final String REGION="440100";
    static final long BASE=Instant.parse("2026-12-06T12:00:00Z").toEpochMilli();

    /** A DB code maps to one packaged asset, never to a caller-supplied filename or URL. */
    enum Asset {
        A00("fixture-a00",true), B20("fixture-b20",true), C40("fixture-c40",true),
        C50("fixture-c50",false), A60("fixture-a60",true), B15("fixture-b15",true);

        private final String stem;
        private final boolean recording;
        Asset(String stem,boolean recording) { this.stem=stem;this.recording=recording; }
        String stem() { return stem; }
        boolean recording() { return recording; }
    }

    record Sample(String camera,String kind,long observed,Asset asset) {}

    // The last delivered sample deliberately has an earlier source UTC timestamp.
    private static final List<Sample> STEPS=List.of(
        hit("A",0,Asset.A00),
        hit("B",20,Asset.B20),
        new Sample(null,"SOURCE_GAP",BASE+30_000L,null),
        hit("C",40,Asset.C40),
        hit("C",50,Asset.C50),
        hit("A",60,Asset.A60),
        hit("B",15,Asset.B15));

    static Sample at(long index) {
        return index<0||index>=STEPS.size()?null:STEPS.get((int)index);
    }

    private static Sample hit(String camera,long seconds,Asset asset) {
        return new Sample(camera,"HIT",BASE+seconds*1_000L,asset);
    }

    private TianyanFixedFixture() {}
}
