package io.github.lunasaw.voglander.manager.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.lunasaw.voglander.client.domain.event.DeviceSignal.NameValuePair;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventModeEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventProtocolEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventStatusEnum;
import io.github.lunasaw.voglander.manager.event.DeviceEventCanonicalCodec.CodecValidationException;
import io.github.lunasaw.voglander.manager.event.DeviceEventCanonicalCodec.EncodedValue;
import io.github.lunasaw.voglander.manager.event.DeviceEventClockValidator.ClockValidationResult;

@DisplayName("PR-4 Codec & Clock — #527 skey1 向量、UTF-8 定长编码、ONVIF 预算与严格时钟校验 (E22/E23/D10/D12/D13)")
class DeviceEventCanonicalCodecTest {

    private static final String LOCKED_SKEY1_SHA256 =
        "3f497f295c1720f7ef33210db5bba8fd8ce1a124ac287a7c04f2c92051ffbb39";
    private static final String REG_ID = "0123456789abcdef0123456789abcdef";
    private static final String CH_REG_ID = "fedcba9876543210fedcba9876543210";

    private final DeviceEventCanonicalCodec codec = new DeviceEventCanonicalCodec();
    private final DeviceEventClockValidator clock = new DeviceEventClockValidator();

    @Test
    @DisplayName("锁定 #527 skey1 SHA-256 向量且对输入 Source 顺序不敏感")
    void locked527Skey1TestVectorMatchesAndIsOrderIndependent() {
        List<NameValuePair> sourcesOrdered = List.of(
            new NameValuePair("Rule", "MyMotionDetectorRule"),
            new NameValuePair("VideoSourceConfigurationToken", "VSC_1")
        );
        List<NameValuePair> sourcesReversed = List.of(
            new NameValuePair("VideoSourceConfigurationToken", "VSC_1"),
            new NameValuePair("Rule", "MyMotionDetectorRule")
        );

        EncodedValue v1 = codec.encodeSkey1(
            DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE,
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION,
            sourcesOrdered,
            List.of(),
            DeviceEventCanonicalCodec.ONVIF_PROP_IS_MOTION
        );
        EncodedValue v2 = codec.encodeSkey1(
            DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE,
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION,
            sourcesReversed,
            List.of(),
            DeviceEventCanonicalCodec.ONVIF_PROP_IS_MOTION
        );

        assertEquals(LOCKED_SKEY1_SHA256, v1.sha256Hex());
        assertEquals(LOCKED_SKEY1_SHA256, v2.sha256Hex());
        assertEquals(v1.canonicalText(), v2.canonicalText());
    }

    @Test
    @DisplayName("src1 / gb1 / id1 / on1-seq / on1-time / move1 / attr1 定长 UTF-8 编码与重复项保留排序")
    void allTaggedCanonicalEncodingsAndDuplicatePreservation() {
        // Multi-byte UTF-8 byte-length framing check
        String encodedUtf8 = codec.encodeValueAsString(java.util.Arrays.asList("测试", null, true, false));
        // "测试" is 6 UTF-8 bytes
        assertEquals("L00000004S00000006测试NS000000011S000000010", encodedUtf8);

        // src1 for GB28181 vs ONVIF (with duplicate Source pairs preserved & sorted by UTF-8 bytes)
        EncodedValue gbSrc = codec.encodeSrc1(
            "site-01", DeviceEventProtocolEnum.GB28181, REG_ID, "dev-1", CH_REG_ID, "ch-1",
            "motion.detected", null, "Notify.Alarm", List.of(), List.of(), null);
        assertEquals(64, gbSrc.sha256Hex().length());
        assertTrue(gbSrc.canonicalText().startsWith("L0000000DS00000004src1"));

        List<NameValuePair> dupSourcesA = List.of(
            new NameValuePair("Rule", "B"),
            new NameValuePair("Rule", "A"),
            new NameValuePair("Rule", "A")
        );
        List<NameValuePair> dupSourcesSingle = List.of(
            new NameValuePair("Rule", "A"),
            new NameValuePair("Rule", "B")
        );
        EncodedValue onvifDup = codec.encodeSrc1(
            "site-01", DeviceEventProtocolEnum.ONVIF, REG_ID, "dev-1", null, null,
            "motion.detected",
            DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE,
            DeviceEventCanonicalCodec.ONVIF_TOPIC_VIDEO_SOURCE_MOTION,
            dupSourcesA, List.of(), DeviceEventCanonicalCodec.ONVIF_PROP_STATE);
        EncodedValue onvifSingle = codec.encodeSrc1(
            "site-01", DeviceEventProtocolEnum.ONVIF, REG_ID, "dev-1", null, null,
            "motion.detected",
            DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE,
            DeviceEventCanonicalCodec.ONVIF_TOPIC_VIDEO_SOURCE_MOTION,
            dupSourcesSingle, List.of(), DeviceEventCanonicalCodec.ONVIF_PROP_STATE);
        // Duplicate entries MUST be preserved, so fingerprints MUST differ!
        assertFalse(onvifDup.sha256Hex().equals(onvifSingle.sha256Hex()));

        // gb1 canonical SN normalization ("00042" == "42", "000" == "0")
        String ts = "2026-12-25T10:00:00.000000000Z";
        EncodedValue gb1a = codec.encodeGb1("34020000001320000001", "00042", "5", "2", ts);
        EncodedValue gb1b = codec.encodeGb1("34020000001320000001", "42", "5", "2", ts);
        assertEquals(gb1a.sha256Hex(), gb1b.sha256Hex());

        // id1, on1-seq, on1-time, move1
        EncodedValue id1 = codec.encodeId1("gw-scope-1", "notif-001");
        assertEquals(64, id1.sha256Hex().length());
        EncodedValue onSeqA = codec.encodeOn1Seq("Changed", true, "sub-1", "0009");
        EncodedValue onSeqB = codec.encodeOn1Seq("Changed", true, "sub-1", "9");
        assertEquals(onSeqA.sha256Hex(), onSeqB.sha256Hex());
        EncodedValue onTime = codec.encodeOn1Time("Changed", false, ts);
        assertEquals(64, onTime.sha256Hex().length());
        EncodedValue move1 = codec.encodeMove1("onvif-motion-scope", "evt-77");
        assertEquals(64, move1.sha256Hex().length());

        // attr1 preserves duplicates, encodes null value as N, and sorts by UTF-8 bytes
        String attrText = codec.encodeAttr1(List.of(
            new NameValuePair("Zone", "Z2"),
            new NameValuePair("Zone", "Z1"),
            new NameValuePair("Zone", "Z1"),
            new NameValuePair("Extra", null)
        ));
        String expectedAttr = codec.encodeValueAsString(List.of(
            "attr1",
            List.of(
                java.util.Arrays.asList("Extra", null),
                List.of("Zone", "Z1"),
                List.of("Zone", "Z1"),
                List.of("Zone", "Z2")
            )
        ));
        assertEquals(expectedAttr, attrText);
    }

    @Test
    @DisplayName("E22/D12 — ONVIF PropertyOperation、XML Schema whiteSpace=collapse 布尔值、多值与命名空间/主题门禁")
    void onvifBooleanCollapsePropertyOperationAndTopicValidation() {
        assertTrue(codec.parseOnvifBoolean("true"));
        assertTrue(codec.parseOnvifBoolean("1"));
        assertFalse(codec.parseOnvifBoolean("false"));
        assertFalse(codec.parseOnvifBoolean("0"));
        assertTrue(codec.parseOnvifBoolean("\t \r\n true \n\t "));
        assertFalse(codec.parseOnvifBoolean("  \r\n0\t "));

        // Reject uppercase, mixed case, whitespace-separated tokens, blank, non-boolean
        for (String bad : List.of("TRUE", "True", "FALSE", "False", "yes", "no", "", "   ", "true false", "01")) {
            CodecValidationException ex = assertThrows(CodecValidationException.class,
                () -> codec.parseOnvifBoolean(bad), "Expected rejection for: " + bad);
            assertEquals(DeviceEventDiagnosticCode.INVALID_BOOLEAN, ex.diagnosticCode());
        }

        // Multi-value property & Deleted with boolean -> MULTI_VALUE_PROPERTY
        CodecValidationException multi = assertThrows(CodecValidationException.class,
            () -> codec.parseOnvifPropertyValues("Changed", List.of("true", "false")));
        assertEquals(DeviceEventDiagnosticCode.MULTI_VALUE_PROPERTY, multi.diagnosticCode());

        CodecValidationException deletedWithVal = assertThrows(CodecValidationException.class,
            () -> codec.parseOnvifPropertyValues("Deleted", List.of("false")));
        assertEquals(DeviceEventDiagnosticCode.MULTI_VALUE_PROPERTY, deletedWithVal.diagnosticCode());
        assertNull(codec.parseOnvifPropertyValues("Deleted", List.of()));

        // Case-sensitive PropertyOperation
        CodecValidationException badOp = assertThrows(CodecValidationException.class,
            () -> codec.validateOnvifPropertyOperation("changed"));
        assertEquals(DeviceEventDiagnosticCode.INVALID_PROPERTY_OPERATION, badOp.diagnosticCode());

        // Unknown namespace & unknown topic & wrong property name
        CodecValidationException badNs = assertThrows(CodecValidationException.class,
            () -> codec.validateOnvifTopicAndProperty("http://example.com/topics",
                DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, DeviceEventCanonicalCodec.ONVIF_PROP_IS_MOTION));
        assertEquals(DeviceEventDiagnosticCode.UNKNOWN_NAMESPACE, badNs.diagnosticCode());

        CodecValidationException badTopic = assertThrows(CodecValidationException.class,
            () -> codec.validateOnvifTopicAndProperty(DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE,
                "RuleEngine/TamperDetector/Tamper", "IsTamper"));
        assertEquals(DeviceEventDiagnosticCode.UNKNOWN_TOPIC, badTopic.diagnosticCode());

        CodecValidationException wrongProp = assertThrows(CodecValidationException.class,
            () -> codec.validateOnvifTopicAndProperty(DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE,
                DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "State"));
        assertEquals(DeviceEventDiagnosticCode.UNKNOWN_TOPIC, wrongProp.diagnosticCode());
    }

    @Test
    @DisplayName("E23/D10/D12 — ONVIF 预算超限 OVERSIZE、凭据/URL userinfo/NUL/空串/非法序号拒收")
    void budgetsCredentialsNulAndSequenceNormalization() {
        // > 64 Sources -> OVERSIZE
        List<NameValuePair> tooManySources = new ArrayList<>();
        for (int i = 0; i < 65; i++) {
            tooManySources.add(new NameValuePair("K" + i, "V" + i));
        }
        CodecValidationException overSources = assertThrows(CodecValidationException.class,
            () -> codec.encodeSkey1(DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE,
                DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, tooManySources, List.of(), "IsMotion"));
        assertEquals(DeviceEventDiagnosticCode.OVERSIZE, overSources.diagnosticCode());

        // > 256 char value -> OVERSIZE
        String over256 = "a".repeat(257);
        CodecValidationException overVal = assertThrows(CodecValidationException.class,
            () -> codec.encodeSkey1(DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE,
                DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION,
                List.of(new NameValuePair("Rule", over256)), List.of(), "IsMotion"));
        assertEquals(DeviceEventDiagnosticCode.OVERSIZE, overVal.diagnosticCode());

        // > 8 topic segments -> OVERSIZE
        CodecValidationException overSegs = assertThrows(CodecValidationException.class,
            () -> codec.validateOnvifTopicAndProperty(DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE,
                "a/b/c/d/e/f/g/h/i", "IsMotion"));
        assertEquals(DeviceEventDiagnosticCode.OVERSIZE, overSegs.diagnosticCode());

        // Full topic (namespaceUri + "/" + localPath) > 512 chars where localPath alone is <= 512 -> OVERSIZE (not UNKNOWN_TOPIC)
        String local490 = "RuleEngine/" + "x".repeat(479);
        assertTrue(local490.length() <= 512);
        assertTrue((DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE + "/" + local490).length() > 512);
        CodecValidationException overFullTopic = assertThrows(CodecValidationException.class,
            () -> codec.validateOnvifTopicAndProperty(DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE,
                local490, "IsMotion"));
        assertEquals(DeviceEventDiagnosticCode.OVERSIZE, overFullTopic.diagnosticCode());

        // > 128 diagnostic attributes -> OVERSIZE
        List<NameValuePair> tooManyAttrs = new ArrayList<>();
        for (int i = 0; i < 129; i++) {
            tooManyAttrs.add(new NameValuePair("Attr" + i, "V" + i));
        }
        CodecValidationException overAttrs = assertThrows(CodecValidationException.class,
            () -> codec.encodeAttr1(tooManyAttrs));
        assertEquals(DeviceEventDiagnosticCode.OVERSIZE, overAttrs.diagnosticCode());

        // Credential URL / userinfo / raw XML / raw path / NUL / credential key rejected
        for (NameValuePair badPair : List.of(
            new NameValuePair("Rule", "rtsp://admin:secret@10.0.0.1/stream"),
            new NameValuePair("Rule", "http://10.0.0.1/onvif"),
            new NameValuePair("Rule", "admin:pass@camera"),
            new NameValuePair("Rule", "<SimpleItem Name=\"x\"/>"),
            new NameValuePair("Rule", "/etc/passwd"),
            new NameValuePair("Rule", "abc\0def"),
            new NameValuePair("password", "123456"),
            new NameValuePair("token", "eyJhbGciOiJIUzI1NiJ9"),
            new NameValuePair("   ", "val")
        )) {
            CodecValidationException ex = assertThrows(CodecValidationException.class,
                () -> codec.encodeSkey1(DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE,
                    DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION,
                    List.of(badPair), List.of(), "IsMotion"),
                "Expected rejection for pair: " + badPair);
            assertEquals(DeviceEventDiagnosticCode.SOURCE_DRIFT, ex.diagnosticCode());
        }

        // Sequence normalization & arbitrary-length numeric comparison
        assertEquals("0", codec.normalizeSequence("0"));
        assertEquals("0", codec.normalizeSequence("0000"));
        assertEquals("123456789012345678901234567890", codec.normalizeSequence("00123456789012345678901234567890"));
        assertTrue(codec.compareCanonicalSequences("10", "2") > 0);
        assertThrows(CodecValidationException.class, () -> codec.normalizeSequence("-1"));
        assertThrows(CodecValidationException.class, () -> codec.normalizeSequence("12a"));
        assertThrows(CodecValidationException.class, () -> codec.normalizeSequence(" 12"));
        assertThrows(CodecValidationException.class, () -> codec.normalizeSequence("1".repeat(65)));
    }

    @Test
    @DisplayName("D06/D10/D13 — 30字符 UTC 纳秒、闰秒/非法日历/±24h漂移、冻结时区 DST 间隙/重叠与 durationMs 精确截断公式")
    void strictClockValidationTimezoneDstAndDurationMs() {
        Instant received = Instant.parse("2026-12-25T10:00:00Z");

        // Equivalent offsets normalize to identical 30-char UTC text
        ClockValidationResult z = clock.validateDeviceTime("2026-12-25T10:00:00Z", received, null);
        ClockValidationResult plus8 = clock.validateDeviceTime("2026-12-25T18:00:00.000+08:00", received, null);
        assertTrue(z.isValid());
        assertTrue(plus8.isValid());
        assertEquals("2026-12-25T10:00:00.000000000Z", z.utc30());
        assertEquals(z.utc30(), plus8.utc30());

        // Offset-less local time with frozen Asia/Shanghai vs missing ZoneId
        ClockValidationResult localOk = clock.validateDeviceTime(
            "2026-12-25T18:00:00", received, ZoneId.of("Asia/Shanghai"));
        assertTrue(localOk.isValid());
        assertEquals("2026-12-25T10:00:00.000000000Z", localOk.utc30());

        ClockValidationResult localNoZone = clock.validateDeviceTime("2026-12-25T18:00:00", received, null);
        assertTrue(localNoZone.isUntrusted());

        // DST spring-forward gap & fall-back overlap in America/New_York -> UNTRUSTED
        ZoneId ny = ZoneId.of("America/New_York");
        ClockValidationResult dstGap = clock.validateDeviceTime(
            "2026-03-08T02:30:00", Instant.parse("2026-03-08T07:00:00Z"), ny);
        assertTrue(dstGap.isUntrusted());

        ClockValidationResult dstOverlap = clock.validateDeviceTime(
            "2026-11-01T01:30:00", Instant.parse("2026-11-01T06:00:00Z"), ny);
        assertTrue(dstOverlap.isUntrusted());

        // +-24h drift boundary: exact 24h allowed, 24h + 1ns rejected
        assertTrue(clock.validateDeviceTime("2026-12-26T10:00:00.000000000Z", received, null).isValid());
        assertTrue(clock.validateDeviceTime("2026-12-26T10:00:00.000000001Z", received, null).isUntrusted());
        assertTrue(clock.validateDeviceTime("2026-12-24T09:59:59.999999999Z", received, null).isUntrusted());

        // Leap seconds, >9 fractional digits, invalid calendar, year 0000, NUL -> UNTRUSTED
        for (String bad : List.of(
            "2026-12-25T23:59:60Z",
            "2026-12-25T10:00:00.1234567890Z",
            "2025-02-29T10:00:00Z",
            "2026-04-31T10:00:00Z",
            "0000-01-01T00:00:00Z",
            "2026-12-25T10:00:00Z\0"
        )) {
            assertTrue(clock.validateDeviceTime(bad, received, ZoneId.of("UTC")).isUntrusted(),
                "Expected UNTRUSTED for: " + bad);
        }

        // D13: sub-millisecond boundary truncation & exact durationMs = endedTime - occurredTime
        long startMs = clock.toUnixMillisTruncated("2026-12-25T10:00:00.999900000Z");
        long endMs = clock.toUnixMillisTruncated("2026-12-25T10:00:01.000100000Z");
        Long durationMs = clock.computeDurationMs(
            DeviceEventModeEnum.DURATION, DeviceEventStatusEnum.ENDED, startMs, endMs);
        assertEquals(1L, durationMs);
        assertEquals(endMs, startMs + durationMs);
        assertNull(clock.computeDurationMs(DeviceEventModeEnum.DURATION, DeviceEventStatusEnum.ACTIVE, startMs, endMs));
        assertNull(clock.computeDurationMs(DeviceEventModeEnum.INSTANT, DeviceEventStatusEnum.OCCURRED, startMs, endMs));
        assertEquals(DeviceEventClockValidator.MIN_WIRE_MILLIS,
            clock.toUnixMillisTruncated("0001-01-01T00:00:00.000000000Z"));
        assertEquals(DeviceEventClockValidator.MAX_WIRE_MILLIS,
            clock.toUnixMillisTruncated("9999-12-31T23:59:59.999999999Z"));
    }
}
