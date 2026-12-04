"""Small shared wire primitives for the isolated ONVIF Media1 lab."""
import base64
import hashlib
import ipaddress
import secrets
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from urllib.parse import urlsplit

SOAP = "http://www.w3.org/2003/05/soap-envelope"
DEVICE = "http://www.onvif.org/ver10/device/wsdl"
MEDIA = "http://www.onvif.org/ver10/media/wsdl"
SCHEMA = "http://www.onvif.org/ver10/schema"
WSA = "http://schemas.xmlsoap.org/ws/2004/08/addressing"
WSA10 = "http://www.w3.org/2005/08/addressing"
DISCOVERY = "http://schemas.xmlsoap.org/ws/2005/04/discovery"
DISCOVERY11 = "http://docs.oasis-open.org/ws-dd/ns/discovery/2009/01"
WSSE = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd"
WSU = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd"
DIGEST = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest"
NONCE = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary"
LIMIT = 64 * 1024
MULTICAST = "239.255.255.250"

for prefix, ns in (("s", SOAP), ("tds", DEVICE), ("trt", MEDIA), ("tt", SCHEMA), ("a", WSA),
                   ("d", DISCOVERY), ("wsse", WSSE), ("wsu", WSU)):
    ET.register_namespace(prefix, ns)


def q(ns, tag):
    return f"{{{ns}}}{tag}"


def append(element, ns, tag, value=None, **attrs):
    child = ET.SubElement(element, q(ns, tag), attrs)
    child.text = value
    return child


def envelope():
    root = ET.Element(q(SOAP, "Envelope"))
    return root, append(root, SOAP, "Header"), append(root, SOAP, "Body")


def serialize(root):
    return ET.tostring(root, encoding="utf-8", xml_declaration=True)


def parse(data):
    if not data or len(data) > LIMIT or b"\0" in data or b"<!DOCTYPE" in data.upper() or b"<!ENTITY" in data.upper():
        raise ValueError("invalid or oversized XML")
    return ET.fromstring(data)


def value(node, ns, tag):
    return node.findtext(q(ns, tag), default="") if node is not None else ""


def local_only(address):
    ip = ipaddress.IPv4Address(address)
    if ip.is_unspecified or ip.is_link_local or ip.is_multicast or ip.is_reserved:
        raise ValueError("use a loopback or explicitly isolated private IPv4 address")
    if not (ip.is_loopback or any(ip in ipaddress.IPv4Network(net) for net in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16"))):
        raise ValueError("use a loopback or explicitly isolated private IPv4 address")
    return str(ip)


def checked_url(raw, scheme, host=None):
    """Reject foreign origins, credentials and fragments before connecting."""
    if len(raw) > 1024 or any(ord(c) <= 32 for c in raw):
        raise ValueError("invalid lab URL")
    url = urlsplit(raw)
    ip = local_only(url.hostname or "")
    if (url.scheme != scheme or (host is not None and ip != host) or url.username is not None
            or url.password is not None or url.fragment or url.port == 0 or not url.path.startswith("/")):
        raise ValueError("invalid lab URL")
    return url


def digest(nonce, created, password):
    raw = hashlib.sha1(nonce + created.encode("utf-8") + password.encode("utf-8")).digest()
    return base64.b64encode(raw).decode("ascii")


def security(header, username, password):
    if username is None:
        return
    nonce = secrets.token_bytes(20)
    created = datetime.now(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")
    token = append(append(header, WSSE, "Security"), WSSE, "UsernameToken")
    append(token, WSSE, "Username", username)
    append(token, WSSE, "Password", digest(nonce, created, password), Type=DIGEST)
    append(token, WSSE, "Nonce", base64.b64encode(nonce).decode("ascii"), EncodingType=NONCE)
    append(token, WSU, "Created", created)
