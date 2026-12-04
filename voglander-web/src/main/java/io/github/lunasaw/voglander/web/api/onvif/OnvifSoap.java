package io.github.lunasaw.voglander.web.api.onvif;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;

@Component
public class OnvifSoap {
    private static final String DEVICE = "http://www.onvif.org/ver10/device/wsdl";
    private static final String MEDIA = "http://www.onvif.org/ver10/media/wsdl";
    private static final String SOAP = "http://www.w3.org/2003/05/soap-envelope";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_BODY = 256 * 1024;

    record Credentials(String username, String password) {
        @Override public String toString() { return "ONVIF credentials (redacted)"; }
    }
    record Profile(String token, String name, String codec, String width, String height, String fps) {}
    record Information(String manufacturer, String model, String firmware, String serial, List<Profile> profiles) {}

    private final OnvifNetwork network;
    OnvifSoap(OnvifNetwork network) { this.network = network; }

    Information inspect(URI device, Credentials credentials) {
        var info = call(device, DEVICE, "GetDeviceInformation", "", credentials);
        var profiles = call(media(device, credentials), MEDIA, "GetProfiles", "", credentials);
        List<Profile> result = new ArrayList<>();
        var list = profiles.getElementsByTagNameNS("*", "Profiles");
        for (int i=0; i<Math.min(64,list.getLength()); i++) {
            Element item = (Element) list.item(i);
            String token = item.getAttribute("token");
            if (token.isBlank() || token.length() > 128) continue;
            Element e = first(item, "VideoEncoderConfiguration");
            result.add(new Profile(token, text(item, "Name"), text(e, "Encoding"), text(e, "Width"), text(e, "Height"),
                text(e, "FrameRateLimit")));
        }
        return new Information(text(info,"Manufacturer"), text(info,"Model"), text(info,"FirmwareVersion"),
            text(info,"SerialNumber"), List.copyOf(result));
    }

    URI stream(URI device, String token, Credentials credentials) {
        if (token == null || token.isBlank() || token.length() > 128) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择媒体配置");
        var response = call(media(device, credentials), MEDIA, "GetStreamUri",
            "<m:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream><tt:Transport><tt:Protocol>RTSP</tt:Protocol>"
                + "</tt:Transport></m:StreamSetup><m:ProfileToken>" + xml(token) + "</m:ProfileToken>", credentials);
        return network.rtsp(device, text(response, "Uri"));
    }

    private URI media(URI device, Credentials credentials) {
        var result = call(device, DEVICE, "GetServices", "<m:IncludeCapability>false</m:IncludeCapability>", credentials);
        var list = result.getElementsByTagNameNS("*", "Service");
        for (int i = 0; i < list.getLength(); i++) {
            Element service = (Element) list.item(i);
            if (MEDIA.equals(text(service, "Namespace"))) return network.media(device, text(service, "XAddr"));
        }
        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "设备未提供 ONVIF Media1 服务");
    }

    private Element call(URI endpoint, String ns, String operation, String args, Credentials credentials) {
        HttpURLConnection connection = null;
        String body = "<s:Envelope xmlns:s=\"" + SOAP + "\" xmlns:m=\"" + ns
            + "\" xmlns:tt=\"http://www.onvif.org/ver10/schema\">" + security(credentials)
            + "<s:Body><m:" + operation + ">" + args + "</m:" + operation + "></s:Body></s:Envelope>";
        try {
            connection = (HttpURLConnection) endpoint.toURL().openConnection(Proxy.NO_PROXY);
            connection.setConnectTimeout(2500);
            connection.setReadTimeout(3500);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/soap+xml; charset=utf-8; action=\"" + ns + "/" + operation + "\"");
            connection.setDoOutput(true);
            byte[] request = body.getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(request.length);
            try (var out = connection.getOutputStream()) { out.write(request); }
            int status = connection.getResponseCode();
            if (status == 401 || status == 403) throw authentication();
            if (status != 200) {
                if (status == 400 || status == 500) {
                    try (var err = connection.getErrorStream()) {
                        if (err != null && isAuthFault(parse(err.readNBytes(MAX_BODY + 1)))) throw authentication();
                    }
                }
                throw unavailable();
            }
            try (var in = connection.getInputStream()) {
                Element root = parse(in.readNBytes(MAX_BODY + 1));
                if (isAuthFault(root)) throw authentication();
                Element result = first(root, operation + "Response");
                if (result == null) throw unavailable();
                return result;
            }
        } catch (java.net.SocketTimeoutException ex) {
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "等待 ONVIF 设备响应超时");
        } catch (IOException | SAXException ex) {
            throw unavailable();
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static Element parse(byte[] bytes) throws IOException, SAXException {
        if (bytes.length > MAX_BODY) throw unavailable();
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            return factory.newDocumentBuilder().parse(new ByteArrayInputStream(bytes)).getDocumentElement();
        } catch (javax.xml.parsers.ParserConfigurationException ex) {
            throw new IllegalStateException("XML parser security configuration unavailable", ex);
        }
    }

    private static Element first(Element element, String name) {
        if (element == null) return null;
        return (Element) element.getElementsByTagNameNS("*", name).item(0);
    }
    private static String text(Element element, String name) {
        Element match = first(element, name);
        return match == null ? "" : match.getTextContent().strip().substring(0, Math.min(512, match.getTextContent().strip().length()));
    }
    private static boolean isAuthFault(Element element) {
        Element fault = first(element,"Fault");
        return fault != null && (fault.getTextContent().contains("NotAuthorized") || fault.getTextContent().contains("FailedAuthentication"));
    }
    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "ONVIF 设备未返回有效响应");
    }
    private static ResponseStatusException authentication() {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "设备拒绝认证，请检查账号、密码和设备时钟");
    }
    private static String xml(String text) {
        return text.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;").replace("'","&apos;");
    }
    private static String security(Credentials auth) {
        if (auth == null || auth.username() == null || auth.username().isBlank()) return "";
        if (auth.username().length() > 128 || (auth.password() != null && auth.password().length() > 256)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "设备账号或密码长度超限");
        }
        byte[] nonce = new byte[20];
        RANDOM.nextBytes(nonce);
        String created = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString();
        try {
            var sha = MessageDigest.getInstance("SHA-1"); // ONVIF WS-Security UsernameToken PasswordDigest.
            sha.update(nonce);
            sha.update(created.getBytes(StandardCharsets.UTF_8));
            byte[] digest = sha.digest((auth.password() == null ? "" : auth.password()).getBytes(StandardCharsets.UTF_8));
            String base = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-";
            return "<s:Header><wsse:Security xmlns:wsse=\"" + base + "wssecurity-secext-1.0.xsd\""
                + " xmlns:wsu=\"" + base + "wssecurity-utility-1.0.xsd\"><wsse:UsernameToken><wsse:Username>"
                + xml(auth.username()) + "</wsse:Username><wsse:Password Type=\"" + base
                + "username-token-profile-1.0#PasswordDigest\">" + Base64.getEncoder().encodeToString(digest)
                + "</wsse:Password><wsse:Nonce EncodingType=\"" + base + "soap-message-security-1.0#Base64Binary\">"
                + Base64.getEncoder().encodeToString(nonce) + "</wsse:Nonce><wsu:Created>" + created
                + "</wsu:Created></wsse:UsernameToken></wsse:Security></s:Header>";
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
