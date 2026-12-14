#!/usr/bin/env python3
"""Tiny ADB-over-Wi-Fi client (no adb binary needed; avoids macOS Local Network blocking).

    tv.py --probe                            (TV_HOST env or tools/.tv_host)
    tv.py 'pm list packages'                 one shell command
    tv.py --batch < cmds.txt                 one command per line, same connection
    tv.py --pull /sdcard/x.png x.png
    tv.py --push-b64 local.apk /data/local/tmp/x.apk   chunked base64 upload with md5 check
    tv.py --shot out.png                     screenshot from the TV

Android 11+ Wireless debugging is TLS, which adb-shell can't speak. For that, pair once with
`adb pair`, then set ADB=<path to adb> and TV_HOST/TV_PORT to the "IP address & Port" the TV shows.
"""
import base64
import hashlib
import os
import subprocess
import sys

from adb_shell.adb_device import AdbDeviceTcp
from adb_shell.auth.keygen import keygen
from adb_shell.auth.sign_pythonrsa import PythonRSASigner

HERE = os.path.dirname(os.path.abspath(__file__))
HOST_FILE = os.path.join(HERE, ".tv_host")  # written by find-tv.sh, git-ignored
HOST = os.environ.get("TV_HOST") or (open(HOST_FILE).read().strip() if os.path.exists(HOST_FILE) else "")
if not HOST:
    sys.exit("Don't know your TV's IP. Run tools/find-tv.sh, or set TV_HOST=192.168.x.y")
PORT = int(os.environ.get("TV_PORT", "5555"))
KEY = os.path.join(HERE, "adbkey", "adbkey")


def signer():
    os.makedirs(os.path.dirname(KEY), exist_ok=True)
    if not os.path.exists(KEY):
        keygen(KEY)
    return PythonRSASigner(open(KEY + ".pub").read(), open(KEY).read())


class AdbCli:
    """The subset of AdbDeviceTcp this script uses, backed by the adb binary."""

    def __init__(self, adb, serial):
        self.base = [adb, "-s", serial]
        subprocess.run([adb, "connect", serial], capture_output=True, check=True)

    def shell(self, command, read_timeout_s=None):
        r = subprocess.run(self.base + ["shell", command], capture_output=True, text=True,
                           encoding="utf-8", errors="replace", timeout=read_timeout_s)
        return r.stdout + r.stderr

    def pull(self, remote, local):
        subprocess.run(self.base + ["pull", remote, local], capture_output=True, check=True)

    def push(self, local, remote):
        subprocess.run(self.base + ["push", local, remote], capture_output=True, check=True)
        print(f"pushed {local} -> {remote}")

    def close(self):
        pass


def connect():
    if os.environ.get("ADB"):
        return AdbCli(os.environ["ADB"], f"{HOST}:{PORT}")
    dev = AdbDeviceTcp(HOST, PORT, default_transport_timeout_s=120.0)
    dev.connect(rsa_keys=[signer()], auth_timeout_s=120)
    return dev


def push_b64(dev, local, remote, chunk=48_000):
    data = open(local, "rb").read()
    enc = base64.b64encode(data).decode()
    tmp = remote + ".b64"
    dev.shell(f"rm -f {tmp} {remote}")
    for i in range(0, len(enc), chunk):
        dev.shell(f"echo -n '{enc[i:i + chunk]}' >> {tmp}")
    dev.shell(f"base64 -d {tmp} > {remote} && rm -f {tmp}")
    remote_md5 = dev.shell(f"md5sum {remote}").split()[0]
    local_md5 = hashlib.md5(data).hexdigest()
    if remote_md5 != local_md5:
        sys.exit(f"md5 mismatch: {remote_md5} != {local_md5}")
    print(f"pushed {local} -> {remote} ({len(data)} bytes, md5 ok)")


def main():
    a = sys.argv[1:]
    dev = connect()
    if not a or a == ["--probe"]:
        for p in ("ro.product.manufacturer", "ro.product.brand", "ro.product.model", "ro.product.device",
                  "ro.build.version.release", "ro.build.version.sdk", "ro.build.display.id"):
            print(f"{p} = {dev.shell(f'getprop {p}').strip()}")
    elif a[0] == "--batch":
        for line in sys.stdin:
            line = line.strip()
            if line and not line.startswith("#"):
                print(f"$ {line}\n{dev.shell(line, read_timeout_s=120).rstrip()}")
    elif a[0] == "--pull":
        dev.pull(a[1], a[2])
    elif a[0] == "--push-b64":
        # Base64 chunks don't fit on a Windows command line; adb push doesn't need them anyway.
        dev.push(a[1], a[2]) if isinstance(dev, AdbCli) else push_b64(dev, a[1], a[2])
    elif a[0] == "--shot":
        dev.shell("screencap -p /sdcard/_shot.png")
        dev.pull("/sdcard/_shot.png", a[1])
        dev.shell("rm /sdcard/_shot.png")
        print(f"saved {a[1]}")
    else:
        print(dev.shell(" ".join(a), read_timeout_s=120).rstrip())
    dev.close()


if __name__ == "__main__":
    main()
