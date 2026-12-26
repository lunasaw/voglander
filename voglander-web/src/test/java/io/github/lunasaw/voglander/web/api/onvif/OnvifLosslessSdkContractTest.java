package io.github.lunasaw.voglander.web.api.onvif;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.List;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Element;
import org.springframework.core.io.ClassPathResource;
import org.junit.jupiter.api.Test;

import io.github.lunasaw.onvif.client.EventClient;
import io.github.lunasaw.onvif.client.OnvifClient;

class OnvifLosslessSdkContractTest {
    private static final String URI = "http://www.onvif.org/ver10/topics";
    private static final String VIDEO = "VideoSource/MotionAlarm";

    static Element response(String filename) throws Exception {
        var factory = DocumentBuilderFactory.newNSInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        try (var input = new ClassPathResource("protocol/device-event/v1/onvif/" + filename).getInputStream()) {
            var document = factory.newDocumentBuilder().parse(input);
            var body = document.getElementsByTagNameNS("http://www.w3.org/2003/05/soap-envelope", "Body").item(0);
            for (var node = body.getFirstChild(); node != null; node = node.getNextSibling()) {
                if (node instanceof Element element) return element;
            }
            throw new IllegalStateException("Missing SOAP response");
        }
    }

    @Test
    void losslessInputPreservesTwoTopicsAndEveryRepeatedPair() throws Exception {
        var capabilities = EventClient.decodeEventProperties(response("properties.xml"));
        var result = EventClient.decodePullMessagesV1(response("pull.xml"), 10);
        assertTrue(result.rejections().isEmpty());
        assertEquals(2, result.notifications().size());
        var first = result.notifications().get(0);
        assertEquals(URI, first.topic().namespaceUri());
        assertTrue(capabilities.supports(URI, first.topic().localPath()));
        assertEquals("RuleEngine/CellMotionDetector/Motion", first.topic().localPath());
        assertEquals("2026-12-26T00:00:01.000000007Z", first.utc());
        assertEquals(List.of("main", "north", "east"), first.source().stream().map(EventClient.SimpleItem::value).toList());
        assertEquals(List.of("first", "first"), first.key().stream().map(EventClient.SimpleItem::value).toList());
        assertEquals(List.of("\t true\n ", "zone-b", "zone-a"),
            first.data().stream().limit(3).map(EventClient.SimpleItem::value).toList());
        assertEquals("000021", first.sourceSequence());
        assertEquals("counter-1", first.sequenceScope());
        assertEquals("movement-8", first.sourceEventId());
        assertEquals("notices-1", first.sourceNotificationScope());
        var second = result.notifications().get(1);
        assertEquals(VIDEO, second.topic().localPath());
        assertTrue(capabilities.supports(URI, VIDEO));
        assertEquals(URI, second.topic().namespaceUri());
        assertNull(second.sourceNotificationId());
        assertNull(second.sourceSequence());
        assertTrue(EventClient.decodePullMessagesV1(response("pull-empty.xml"), 10).notifications().isEmpty());
        assertEquals("OVERSIZE", assertThrows(EventClient.InputException.class, () ->
            EventClient.decodePullMessagesV1(response("pull.xml"), 1)).code());
    }

    @Test
    void anUnboundAliasRequiresEvidenceForThisSubscriptionAndThisFullPath() throws Exception {
        var properties = EventClient.decodeEventProperties(response("properties.xml"));
        var shadow = EventClient.decodeEventProperties(response("properties-shadow.xml"));
        var batch = EventClient.decodePullMessagesV1(response("pull-boundaries.xml"), 16);
        var rows = batch.notifications();
        var alias = rows.get(0).topic();
        assertNull(alias.namespaceUri());
        assertEquals(URI, properties.resolve(alias).namespaceUri());
        assertNull(shadow.resolve(alias).namespaceUri());
        assertNotEquals(URI, properties.resolve(rows.get(1).topic()).namespaceUri());
        assertNotEquals(URI, properties.resolve(rows.get(2).topic()).namespaceUri());
        assertNull(rows.get(3).propertyOperation());
        assertEquals("Deleted", rows.get(5).propertyOperation());
        assertEquals(7, rows.size());
        assertTrue(batch.rejections().isEmpty());
        assertEquals("TRUE", rows.get(6).data().get(0).value());
        assertTrue(rows.get(6).hasAmbiguousMetadata());
        assertNull(rows.get(6).sourceSequence());
    }

    @Test
    void effectiveClientExposesBothCapabilityAndOrderedLosslessMethods() throws Exception {
        assertNotNull(EventClient.class.getMethod("getEventProperties", OnvifClient.Credentials.class));
        assertNotNull(EventClient.class.getMethod("pullLosslessV1", EventClient.Subscription.class,
            Duration.class, int.class, OnvifClient.Credentials.class));
        assertNotNull(EventClient.class.getMethod("pull", EventClient.Subscription.class,
            Duration.class, int.class, OnvifClient.Credentials.class));
    }
}
