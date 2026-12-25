#!/usr/bin/python3 -I
"""Android's commands (am, pm, content, ...) for a shell in the type1 image: links to this file in /system/bin. Each hands its
arguments to the running app's AdbShell (HostShell.java), which sees the caller's uid in the socket."""
import json, os, socket, struct, sys, threading

s = socket.socket(socket.AF_UNIX)
try:
    s.connect("/run/apksim/app/cmd.sock")
except OSError:
    sys.exit("%s: the device is still starting" % os.path.basename(sys.argv[0]))
s.sendall(json.dumps({"argv": [os.path.basename(sys.argv[0])] + sys.argv[1:], "cwd": os.getcwd()}).encode() + b"\n")


def feed():
    try:
        while True:
            b = os.read(0, 65536)
            if not b:
                break
            s.sendall(b)
        s.shutdown(socket.SHUT_WR)
    except OSError:
        pass


threading.Thread(target=feed, daemon=True).start()
f = s.makefile("rb")
while True:
    h = f.read(5)
    if len(h) < 5:
        os._exit(1)
    kind, n = struct.unpack("<BI", h)
    d = f.read(n)
    if kind == 3:
        os._exit(d[0])
    try:
        while d:
            d = d[os.write(2 if kind == 2 else 1, d):]
    except BrokenPipeError:
        os._exit(141)
