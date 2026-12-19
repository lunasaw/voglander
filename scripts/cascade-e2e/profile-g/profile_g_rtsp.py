"""Private GStreamer bindings for a single Profile G replay connection.

The worker runs as a separate process. GStreamer owns RTSP framing, authentication
and H.264 depayloading. Only RTP channel 0 is fed to appsrc. No URI, SDP or user
text is interpolated into the media pipeline.
"""
import ctypes as C
import re
import select
import time
from contextlib import contextmanager

P, S, I, B = C.c_void_p, C.c_char_p, C.c_int, C.c_ubyte
U, L, size = C.c_uint, C.c_int64, C.c_size_t
ref = C.byref


def bind(library, prefix):
    lib = C.CDLL("lib" + library + ".so.0")

    def function(name, result, *arguments):
        f = getattr(lib, prefix + name)
        f.restype, f.argtypes = result, arguments
        return f
    return function


gst = bind("gstreamer-1.0", "gst_")
rtsp = bind("gstrtsp-1.0", "gst_rtsp_")
init = gst("init", None, P, P)
launch = gst("parse_launch", P, S, P)
element = gst("bin_get_by_name", P, P, S)
state = gst("element_set_state", I, P, I)
unref = gst("object_unref", None, P)
allocate = gst("buffer_new_allocate", P, P, size, P)
fill = gst("buffer_fill", size, P, size, P, size)
push = bind("gstapp-1.0", "gst_app_src_")("push_buffer", I, P, P)
get_bus = gst("element_get_bus", P, P)
pop = gst("bus_timed_pop_filtered", P, P, C.c_uint64, I)
unref_event = gst("message_unref", None, P)

parse_url = rtsp("url_parse", I, S, P)
free_url = rtsp("url_free", None, P)
create = rtsp("connection_create", I, P, P)
connect = rtsp("connection_connect_usec", I, P, L)
content_limit = rtsp("connection_set_content_length_limit", None, P, U)
remember = rtsp("connection_set_remember_session_id", None, P, I)
read_socket = rtsp("connection_get_read_socket", P, P)
socket_fd = bind("gio-2.0", "g_socket_")("get_fd", I, P)
send = rtsp("connection_send_usec", I, P, P, L)
receive = rtsp("connection_receive_usec", I, P, P, L)
disconnect = rtsp("connection_free", I, P)

new = rtsp("message_new", I, P)
free = rtsp("message_free", I, P)
kind = rtsp("message_get_type", I, P)
new_request = rtsp("message_new_request", I, P, I, S)
find_method = rtsp("find_method", I, S)
add = rtsp("message_add_header_by_name", I, P, S, S)
get = rtsp("message_get_header_by_name", I, P, S, P, I)
body = rtsp("message_get_body", I, P, P, P)
parse_reply = rtsp("message_parse_response", I, P, P, P, P)
parse_data = rtsp("message_parse_data", I, P, P)


class Parameter(C.Structure):
    _fields_ = [("name", S), ("value", S)]


class Credential(C.Structure):
    _fields_ = [("scheme", I), ("params", C.POINTER(C.POINTER(Parameter))), ("authorization", S)]


header = rtsp("find_header_field", I, S)
challenges = rtsp("message_parse_auth_credentials", C.POINTER(C.POINTER(Credential)), P, I)
free_challenges = rtsp("auth_credentials_free", None, P)
set_auth = rtsp("connection_set_auth", I, P, I, S, S)
clear_params = rtsp("connection_clear_auth_params", None, P)
set_param = rtsp("connection_set_auth_param", None, P, S, S)


def check(result):
    if result != 0:
        raise OSError()


def remaining(deadline):
    usec = int((deadline - time.monotonic()) * 1_000_000)
    if usec <= 0:
        raise TimeoutError()
    return usec


def fields(message, name):
    value = S()
    for index in range(64):
        if get(message, name, ref(value), index) != 0:
            return
        yield value.value.decode("ascii").strip()
    raise ValueError()


def field(message, name):
    values = list(fields(message, name))
    if len(values) > 1:
        raise ValueError()
    return values[0] if values else ""


def content(message):
    data, length = P(), U()
    check(body(message, ref(data), ref(length)))
    # GstRTSPConnection includes its trailing NUL in both SDP and interleaved bodies.
    return C.string_at(data, length.value - 1) if length.value else b""


def entries(array):
    index = 0
    while array and array[index]:
        yield array[index].contents
        index += 1


class Connection:
    def __init__(self, config):
        init(None, None)
        self.config, self.conn, self.seq = config, P(), 0
        self.source = None
        self.stopping = False

    def open(self, deadline):
        url = P()
        check(parse_url(self.config["uri"].encode("ascii"), ref(url)))
        try:
            check(create(url, ref(self.conn)))
        finally:
            free_url(url)
        content_limit(self.conn, 65536)
        # A stale or foreign reply must never reset the current session ID.
        remember(self.conn, 0)
        check(connect(self.conn, remaining(deadline)))
        self.fd = socket_fd(read_socket(self.conn))

    def close(self):
        if self.conn:
            disconnect(self.conn)

    def authenticate(self, message):
        username = self.config.get("username", "")
        if not username:
            raise ValueError()
        options = challenges(message, header(b"WWW-Authenticate"))
        if not options:
            raise ValueError()
        try:
            # Let the same RTSP library as rtspsrc handle the camera challenge.
            supported = [c for c in entries(options) if c.scheme in (1, 2)]
            method = max(supported, key=lambda c: c.scheme)  # prefer Digest
            check(set_auth(self.conn, method.scheme, username.encode(), self.config.get("password", "").encode()))
            clear_params(self.conn)
            for param in entries(method.params):
                if param.name and param.value:
                    set_param(self.conn, param.name, param.value)
        finally:
            free_challenges(options)

    def request(self, verb, target, headers, deadline):
        message = P()
        check(new_request(ref(message), find_method(verb.encode()), target.encode("ascii")))
        try:
            for k, v in headers.items():
                check(add(message, k.encode(), v.encode("ascii")))
            # A signal can also arrive while building the request in GStreamer.
            if self.stopping:
                raise OSError()
            check(send(self.conn, message, remaining(deadline)))
            self.seq += 1  # GstRTSPConnection numbers outgoing requests starting at 1.
        finally:
            free(message)

    @contextmanager
    def read(self, deadline):
        message = P()
        check(new(ref(message)))
        try:
            check(receive(self.conn, message, remaining(deadline)))
            if kind(message) == 5:  # GST_RTSP_MESSAGE_DATA
                channel = B()
                check(parse_data(message, ref(channel)))
                if channel.value == 0 and self.source:
                    packet = content(message)
                    if len(packet) < 12:
                        raise ValueError()
                    buffer = allocate(None, len(packet), None)
                    if not buffer or fill(buffer, 0, packet, len(packet)) != len(packet):
                        raise OSError()
                    check(push(self.source, buffer))  # transfers ownership
                yield None, None
            else:
                code = I()
                check(parse_reply(message, ref(code), None, None))
                yield message, code.value
        finally:
            free(message)

    @contextmanager
    def exchange(self, verb, target, headers, deadline):
        if self.stopping:
            raise OSError()
        self.request(verb, target, headers, deadline)
        retried = False
        while not self.stopping:
            remaining(deadline)
            if not select.select([self.fd], [], [], .05)[0]:
                continue
            if self.stopping:
                break
            with self.read(deadline) as (response, code):
                if self.stopping:
                    break
                # Data can arrive even while waiting for a command response.
                if not response or field(response, b"CSeq") != str(self.seq) or code < 200:
                    continue
                if code != 401 or retried or verb == "TEARDOWN":
                    yield response, code
                    return
                self.authenticate(response)
            # Only a matching first challenge permits a retry. Cancellation and
            # deadline expiry never restart a command, even during negotiation.
            if self.stopping:
                break
            retried = True
            self.request(verb, target, headers, deadline)
        raise OSError()


@contextmanager
def video(connection, payload, parameters):
    if not 0 <= payload <= 127 or not re.fullmatch(r"[a-zA-Z0-9+/=,]*", parameters):
        raise ValueError()
    caps = f"application/x-rtp,media=video,encoding-name=H264,clock-rate=90000,payload={payload}"
    if parameters:
        caps += r',sprop-parameter-sets=(string)\"' + parameters + r'\"'
    # Use capture time for presentation. A recording seek can reset RTP time, but
    # the continuous FLV publisher must keep a monotonic timestamp and the same pipe.
    spec = ('appsrc name=packets is-live=true format=time do-timestamp=true max-buffers=512 '
            f'leaky-type=downstream caps="{caps}" ! rtph264depay ! h264parse '
            '! flvmux streamable=true ! fdsink fd=1 sync=false')
    error = P()
    pipeline = launch(spec.encode(), ref(error))
    if not pipeline:
        raise OSError()
    source, bus = element(pipeline, b"packets"), get_bus(pipeline)
    try:
        if error or not source or not bus or not state(pipeline, 4):
            raise OSError()
        connection.source = source

        def check_media():
            event = pop(bus, 0, 2)  # GST_MESSAGE_ERROR
            if event:
                unref_event(event)
                raise OSError()

        yield check_media
    finally:
        connection.source = None
        state(pipeline, 1)
        if source:
            unref(source)
        if bus:
            unref(bus)
        unref(pipeline)
