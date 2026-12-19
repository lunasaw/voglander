package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.service.recording.RecordingPlans;
import java.net.URI;
import java.util.List;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Real ONVIF trust and profile checks, with camera, trust storage and SOAP transport replaced in-process. */
public final class PlanCameraFixture {
    private final OnvifRegistry registry = mock(OnvifRegistry.class);
    private final OnvifCredentialBook book = mock(OnvifCredentialBook.class);
    private final OnvifNetwork network = mock(OnvifNetwork.class);
    private final OnvifSoap soap = mock(OnvifSoap.class);
    private final URI endpoint = URI.create("http://192.0.2.5/onvif/device_service");
    private final OnvifSoap.Credentials auth = new OnvifSoap.Credentials("test", "example");
    public final RecordingPlans.OnvifSource source = new OnvifPlanSource(registry, book, network, soap);

    public PlanCameraFixture(String device, String profile) {
        var camera = new OnvifRegistry.Camera(device, "camera", "node", endpoint.toString());
        var trust = new OnvifCredentialBook.Trust(device, "node", camera.address(), "vendor", "original");
        when(registry.get(device)).thenReturn(camera);
        when(network.device(camera.address())).thenReturn(endpoint);
        when(book.trust(camera)).thenReturn(trust);
        when(book.match(trust, endpoint)).thenReturn(Optional.of(new OnvifCredentialBook.RuleView("rule", "", "node", "", "vendor")));
        when(book.credentials("rule", "node", endpoint, "vendor")).thenReturn(auth);
        identify("original", profile);
        when(soap.stream(endpoint, profile, auth)).thenReturn(URI.create("rtsp://192.0.2.5/live"));
    }

    public void identify(String serial, String profile) {
        var item = new OnvifSoap.Profile(profile, "", "", "", "", "");
        when(soap.inspect(endpoint, auth)).thenReturn(new OnvifSoap.Information("Vendor", "", "", serial, List.of(item)));
    }
}
