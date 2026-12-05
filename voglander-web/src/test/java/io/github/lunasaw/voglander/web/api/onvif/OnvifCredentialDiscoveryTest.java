package io.github.lunasaw.voglander.web.api.onvif;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class OnvifCredentialDiscoveryTest {
    private final String address = "http://192.168.1.7/onvif/device_service";
    private final OnvifMedia media = mock(OnvifMedia.class);
    private final OnvifRegistry registry = mock(OnvifRegistry.class);
    private final OnvifCredentialBook book = mock(OnvifCredentialBook.class);
    private final OnvifSoap soap = mock(OnvifSoap.class);
    private final OnvifEnrollment enrollment = mock(OnvifEnrollment.class);
    private final OnvifCredentialDiscovery controller = new OnvifCredentialDiscovery(book, media,
        new OnvifNetwork("192.168.1.0/24"), registry, enrollment, soap);

    @Test
    void cannotUseDiscoveryHintsAsAuthorityForSendingAStoredPassword() {
        when(media.discover("lab")).thenReturn(List.of(new OnvifMedia.Discovery("synthetic", address, "some vendor")));
        assertEquals("pending", controller.scan("1", "lab").getData().get(0).state());
        verifyNoInteractions(book, soap, enrollment);
        assertEquals(403, assertThrows(ResponseStatusException.class,
            () -> controller.scan("2", "lab")).getStatusCode().value());
    }

    @Test
    void neverSendsCredentialsForAConfirmationOutsideTheDiscoveryWindow() {
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> controller.confirm("1",
            new OnvifCredentialDiscovery.Approval("lab", address, "synthetic", "lab", "rule"))).getStatusCode().value());
        verifyNoInteractions(book, soap, enrollment);
    }

    @Test
    void approvedDeviceUsesOnlyOneRuleAndMustMatchItsPreviouslyReadSerial() {
        URI endpoint = URI.create(address);
        var camera = new OnvifRegistry.Camera("camera", "synthetic", "lab", address);
        var trust = new OnvifCredentialBook.Trust("camera", "lab", address, "vendor", "original");
        var rule = new OnvifCredentialBook.RuleView("rule", "rule label", "lab", "192.168.1.0/24", "vendor");
        var auth = new OnvifSoap.Credentials("synthetic", java.util.UUID.randomUUID().toString());
        when(media.discover("lab")).thenReturn(List.of(new OnvifMedia.Discovery("synthetic", address, "untrusted hint")));
        when(registry.find("lab", address)).thenReturn(camera);
        when(book.trust(camera)).thenReturn(trust);
        when(book.match(trust, endpoint)).thenReturn(Optional.of(rule));
        when(book.credentials("rule", "lab", endpoint, "vendor")).thenReturn(auth);
        when(soap.inspect(endpoint, auth)).thenReturn(new OnvifSoap.Information("Vendor", "model", "", "changed", List.of()));
        assertEquals("identity-changed", controller.scan("1", "lab").getData().get(0).state());
        verify(soap).inspect(endpoint, auth);
        verifyNoMoreInteractions(soap);
        verifyNoInteractions(enrollment);
    }
    @Test
    void confirmationEnrollsOnceAndNextScanReadsVerifiedInformation() {
        URI endpoint = URI.create(address);
        var camera = new OnvifRegistry.Camera("camera", "synthetic", "lab", address);
        var trust = new OnvifCredentialBook.Trust("camera", "lab", address, "vendor", "serial");
        var rule = new OnvifCredentialBook.RuleView("rule", "rule label", "lab", "192.168.1.0/24", "vendor");
        var auth = new OnvifSoap.Credentials("synthetic", java.util.UUID.randomUUID().toString());
        var info = new OnvifSoap.Information("Vendor", "model", "", "serial", List.of());
        when(media.discover("lab")).thenReturn(List.of(new OnvifMedia.Discovery("synthetic", address, "broadcast")));
        when(registry.find("lab", address)).thenReturn(null, null, camera);
        when(enrollment.save(null, "synthetic", "lab", address)).thenReturn(camera);
        when(book.trust(camera)).thenReturn(trust);
        when(book.match(trust, endpoint)).thenReturn(Optional.of(rule));
        when(book.credentials("rule", "lab", endpoint, "vendor")).thenReturn(auth);
        when(soap.inspect(endpoint, auth)).thenReturn(info);
        assertEquals("pending", controller.scan("1", "lab").getData().get(0).state());
        verifyNoInteractions(soap);
        assertEquals(camera, controller.confirm("1", new OnvifCredentialDiscovery.Approval("lab", address, "synthetic", "Vendor", "rule"))
            .getData().camera());
        verify(book).trust(camera, info);
        var verified = controller.scan("1", "lab").getData().get(0);
        assertEquals("verified", verified.state());
        assertEquals(info, verified.info());
        verify(soap, times(2)).inspect(endpoint, auth);
        verify(enrollment).save(null, "synthetic", "lab", address);
    }

}
