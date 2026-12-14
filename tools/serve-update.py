#!/usr/bin/env python3
"""Share the latest launcher build with the TV, so it can update itself over Ethernet, no ADB.

    launcher/build-and-install.sh --build          (makes launcher/build/tvhome.apk + version.json)
    tools/venv/Scripts/python -I tools/serve-update.py   (Windows; bin/python on macOS)

Then press Home on the TV: it finds the new build and installs it by itself (or Home settings >
Updates > Check now > Install). Rebuilding while this runs is fine; it always serves the latest build.
Only those two files are served, nothing else from this computer. Windows may ask whether Python can
use private networks the first time: allow it. Ctrl+C to stop.
"""
import http.server
import os
import socket
import sys
from urllib.parse import parse_qs, urlsplit

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 8765
BUILD = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "launcher", "build")
FILES = {"/tvhome.apk": "application/vnd.android.package-archive", "/version.json": "application/json"}


class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        url = urlsplit(self.path)
        kind = FILES.get(url.path)
        path = os.path.join(BUILD, url.path.lstrip("/"))
        if kind is None or not os.path.isfile(path):
            self.send_error(404)
            return
        with open(path, "rb") as f:
            body = f.read()
        self.send_response(200)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)
        if url.path == "/version.json":
            running = parse_qs(url.query).get("running", ["?"])[0][:40]
            running = "".join(ch for ch in running if ch.isalnum() or ch in ".-_") or "?"
            print(f"TV {self.client_address[0]} checked in, running version {running}", flush=True)
        else:
            print(f"TV {self.client_address[0]} downloaded the update", flush=True)

    def log_message(self, fmt, *args):
        pass  # the lines above say what happened; errors and stray requests aren't worth a line


def lan_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))  # picks the LAN interface; sends nothing
        return s.getsockname()[0]
    finally:
        s.close()


if __name__ == "__main__":
    if not os.path.isfile(os.path.join(BUILD, "version.json")):
        sys.exit("No build yet: run launcher/build-and-install.sh --build first.")
    print(open(os.path.join(BUILD, "version.json")).read().strip())
    print(f"Serving at http://{lan_ip()}:{PORT}  (Home settings > Updates > Update server on the TV)", flush=True)
    http.server.ThreadingHTTPServer(("0.0.0.0", PORT), Handler).serve_forever()
