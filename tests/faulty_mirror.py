"""Loopback-only Maven mirror used to inject a checksum mismatch.

It forwards GET/HEAD to Maven Central and rewrites the SHA-1 sidecar of one
chosen path so that it no longer matches the artifact. Test use only.
"""

import argparse
import http.server
import urllib.error
import urllib.request

UPSTREAM = "https://repo1.maven.org/maven2"


def make_handler(corrupt_suffix):
    class Handler(http.server.BaseHTTPRequestHandler):
        def _serve(self, with_body):
            path = self.path.split("?", 1)[0]
            try:
                with urllib.request.urlopen(UPSTREAM + path, timeout=60) as resp:
                    body = resp.read()
                    status = resp.status
            except urllib.error.HTTPError as err:
                self.send_response(err.code)
                self.end_headers()
                return
            if path.endswith(corrupt_suffix + ".sha1"):
                body = b"0000000000000000000000000000000000000000"
                self.log_message("CORRUPTED %s", path)
            self.send_response(status)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            if with_body:
                self.wfile.write(body)

        def do_GET(self):
            self._serve(True)

        def do_HEAD(self):
            self._serve(False)

    return Handler


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--port", type=int, required=True)
    p.add_argument("--corrupt", required=True, help="path suffix whose .sha1 is rewritten")
    a = p.parse_args()
    server = http.server.ThreadingHTTPServer(("127.0.0.1", a.port), make_handler(a.corrupt))
    server.serve_forever()


if __name__ == "__main__":
    main()
