"""Offline checks for the local UI gateway. No listeners or external programs."""
import importlib.util
import io
from pathlib import Path
import unittest
from unittest.mock import patch, Mock

HERE = Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location("kit", HERE / "kit.py")
kit = importlib.util.module_from_spec(SPEC)
chain = HERE.parents[2] / "scripts/vision-mps-chain/run.py"
load_module = importlib.util.spec_from_file_location
with patch("importlib.util.spec_from_file_location", side_effect=lambda name, _: load_module(name, chain)):
    SPEC.loader.exec_module(kit)


class GatewayTest(unittest.TestCase):
    def request(self, host="127.0.0.1:19666", origin="http://127.0.0.1:19666"):
        handler = kit.handler(19666, 19818)
        gateway = object.__new__(handler)
        gateway.path = "/api/api/v1/vision/pipeline-templates?page=1"
        gateway.command = "POST"
        gateway.headers = {"Host": host, "Origin": origin, "Authorization": "Bearer fixture", "Content-Length": "2"}
        gateway.rfile = io.BytesIO(b"{}")
        gateway.wfile = io.BytesIO()
        gateway.send_response = Mock()
        gateway.send_error = Mock()
        gateway.send_header = Mock()
        gateway.end_headers = Mock()
        return gateway

    @patch("http.client.HTTPConnection")
    def test_single_prefix_and_private_evidence(self, connection):
        gateway = self.request()
        upstream = connection.return_value
        response = upstream.getresponse.return_value
        response.status = 200
        response.getheaders.return_value = [("Cache-Control", "no-store"), ("Transfer-Encoding", "chunked")]
        response.read1.side_effect = [b"photo", b""]
        gateway.dispatch()
        connection.assert_called_once_with("127.0.0.1", 19818, timeout=120)
        upstream.request.assert_called_once_with("POST", "/api/v1/vision/pipeline-templates?page=1",
                                                 b"{}", {"Authorization": "Bearer fixture", "Content-Length": "2"})
        gateway.send_header.assert_called_once_with("Cache-Control", "no-store")
        self.assertEqual(gateway.wfile.getvalue(), b"photo")
        upstream.close.assert_called_once()

    @patch("http.client.HTTPConnection")
    def test_wrong_host_and_cross_origin_are_rejected(self, connection):
        for gateway in (self.request(host="example.invalid"), self.request(origin="https://example.invalid")):
            gateway.dispatch()
            gateway.send_error.assert_called_once_with(403)
        connection.assert_not_called()

    @patch("http.client.HTTPConnection")
    def test_invalid_lengths_are_rejected(self, connection):
        for size in ("-1", str(17 * 1024 * 1024)):
            gateway = self.request()
            gateway.headers["Content-Length"] = size
            gateway.dispatch()
            gateway.send_error.assert_called_once_with(413)
        connection.assert_not_called()


if __name__ == "__main__":
    unittest.main()
