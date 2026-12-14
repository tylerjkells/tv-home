#!/usr/bin/env python3
"""Cross-platform find-tv: scans the local /24 for ADB (5555) and Cast (8008), names Cast devices,
and saves the first host with ADB open to tools/.tv_host. Works on Windows where find-tv.sh doesn't.

    python -I tools/find-tv.py              (auto-detects this computer's LAN IP)
    python -I tools/find-tv.py 192.168.1    (scan a specific /24)
"""
import json
import os
import socket
import sys
import urllib.request
from concurrent.futures import ThreadPoolExecutor

HERE = os.path.dirname(os.path.abspath(__file__))


def local_prefix():
    # Connecting a UDP socket sends nothing; it just picks the interface with the default route.
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
    finally:
        s.close()
    return ip, ip.rsplit(".", 1)[0]


def is_open(host, port):
    try:
        with socket.create_connection((host, port), timeout=1):
            return True
    except OSError:
        return False


def cast_name(host):
    try:
        with urllib.request.urlopen(f"http://{host}:8008/setup/eureka_info?params=name", timeout=3) as r:
            return json.load(r).get("name", "")
    except Exception:
        return ""


def main():
    if len(sys.argv) > 1:
        prefix = sys.argv[1].rstrip(".")
        print(f"Scanning {prefix}.0/24 ...")
    else:
        ip, prefix = local_prefix()
        print(f"Scanning {prefix}.0/24 from {ip} ...")

    hosts = [f"{prefix}.{i}" for i in range(1, 255)]
    with ThreadPoolExecutor(max_workers=128) as pool:
        adb = [h for h, ok in zip(hosts, pool.map(lambda h: is_open(h, 5555), hosts)) if ok]
        cast = [h for h, ok in zip(hosts, pool.map(lambda h: is_open(h, 8008), hosts)) if ok]

    for h in cast:
        name = cast_name(h)
        print(f"Cast device: {h}" + (f" ({name})" if name else ""))

    if adb:
        print(f"ADB open on: {' '.join(adb)}")
        with open(os.path.join(HERE, ".tv_host"), "w") as f:
            f.write(adb[0] + "\n")
        print(f"Saved {adb[0]} to tools/.tv_host")
    else:
        print("No TV with ADB open. On the TV turn on Developer options -> USB debugging, then rerun.")
        if cast:
            print("(Your TV is probably one of the Cast devices above.)")
        sys.exit(1)


if __name__ == "__main__":
    main()
