"""Static WS-Discovery API response used only in the isolated acceptance stack."""
import json
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import urlsplit


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        if urlsplit(self.path).path != "/index/api/searchOnvifDevice":
            self.send_error(404)
            return
        body = json.dumps({
            "code": 0,
            "data": [{
                "name": "Credential acceptance camera",
                "hardware": "Unverified broadcast label",
                "onvif_url": "http://127.0.0.1:38091/onvif/device_service",
            }],
        }).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    do_POST = do_GET

    def log_message(self, *_):
        pass


HTTPServer(("127.0.0.1", 38092), Handler).serve_forever()
