package io.github.lunasaw.voglander.web.api.device.map;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class AmapProxyControllerTest {
    private static final String KEY = "fixture_public123";
    private static final String SECRET = "0123456789abcdef0123456789abcdef";

    @Test void fixedRoutePreservesSdkParametersAndAddsOnlyServerCredentials() {
        var uri = AmapProxyController.upstream("v3/direction/walking",
            "key=fixture_public123&origin=116.39%2C39.91&callback=jsonp_1&platform=JS", KEY, SECRET);
        assertEquals("restapi.amap.com", uri.getHost());
        String query=URLDecoder.decode(uri.getRawQuery(),StandardCharsets.UTF_8);
        assertTrue(query.contains("origin=116.39,39.91"));
        assertTrue(query.contains("callback=jsonp_1"));
        assertTrue(query.endsWith("jscode="+SECRET));
    }

    @Test void onlySdkInitMayReturnProviderBinary() {
        assertTrue(AmapProxyController.allowedMedia("v3/log/init", "application/octet-stream"));
        assertFalse(AmapProxyController.allowedMedia("v3/direction/walking", "application/octet-stream"));
        assertFalse(AmapProxyController.allowedMedia("v3/log/init", "text/html"));
    }

    @Test void rejectsWrongKeyPrivateCodeOverrideAndUnrelatedProviderPaths() {
        for(String query : new String[]{"key=not_our_key", "key=fixture_public123&%6ascode=bad",
                                        "key=fixture_public123&key=other", "key=fixture_public123&callback=x%3Balert()",
                                        "key=fixture_public123&%6Bey=other"}) {
            assertThrows(IllegalArgumentException.class,
                () -> AmapProxyController.upstream("v3/direction/walking",query,KEY,SECRET));
        }
        assertThrows(IllegalArgumentException.class,
            () -> AmapProxyController.upstream("v3/config/district","key=fixture_public123",KEY,SECRET));
    }

    @Test void degradedCredentialsNeverReachProvider(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var old = AmapBusinessSettingsTest.settings(dir, "A");
        old.save(KEY, SECRET);
        assertTrue(new AmapProxyController(old).browserKey().isPresent());
        var proxy = new AmapProxyController(AmapBusinessSettingsTest.settings(dir, "B"));
        var request = org.mockito.Mockito.mock(jakarta.servlet.http.HttpServletRequest.class);
        assertAll(() -> assertTrue(proxy.browserKey().isEmpty()),
            () -> assertEquals(503, proxy.get(request).getStatusCode().value()));
        org.mockito.Mockito.verifyNoInteractions(request);
    }
}
