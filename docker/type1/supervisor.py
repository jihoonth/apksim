#!/usr/bin/python3
"""PID 1 of the type1 image (docs/type1.md): makes the app and the shell two different users of one kernel.

The app (apksim's JVM and Chromium) runs as uid 10100, `adb shell` as uid 2000, as on a device, so the app's data folder is
closed to the shell by its mode, not by a check of apksim's. This process alone is root. It starts apksim, passes the adb
port on (apksim listens on the container's loopback only) and starts the shell's programs for apksim's HostShell.
An app may be hostile, and may talk to spawn.sock as apksim does: so nothing here ever runs as another user than those two.
"""
import json, os, pty, pwd, select, shutil, signal, socket, struct, subprocess, sys, threading

APP, SHELL = 10100, 2000
DIR = "/run/apksim"
ADB_IN, ADB_OUT = 5554, 5555
ENV = {"PATH": "/system/bin:/usr/bin:/bin", "HOME": "/", "TMPDIR": "/data/local/tmp", "LANG": "C.UTF-8", "ANDROID_DATA": "/data",
       "ANDROID_ROOT": "/system", "EXTERNAL_STORAGE": "/sdcard"}


def become(uid, extra=()):
    def f():
        os.setsid()
        os.setgroups(list(extra))
        os.setresgid(uid, uid, uid)
        os.setresuid(uid, uid, uid)
        os.umask(0o022)
    return f


def frame(kind, data):
    return struct.pack("<BI", kind, len(data)) + data


def spawn(c):
    try:
        uid = struct.unpack("3i", c.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))[1]
        if uid != APP:
            return
        head = b""
        while not head.endswith(b"\n"):
            b = c.recv(1)
            if not b:
                return
            head += b
        q = json.loads(head)
        if q["uid"] not in (APP, SHELL):
            c.sendall(frame(2, b"apksim: no such user here\n") + frame(3, b"\x01"))
            return
        run(c, q)
    except OSError:
        pass
    finally:
        c.close()


def run(c, q):
    env = dict(ENV, USER="shell" if q["uid"] == SHELL else "app")
    tty = q.get("tty")
    keys = {"env": env, "preexec_fn": become(q["uid"])}
    try:
        # Entered as the user itself, who may not be allowed to.
        argv = ["/bin/sh", "-c", 'cd "$0" 2>/dev/null || cd /; exec "$@"', q["cwd"]] + q["argv"]
        if tty:
            master, slave = pty.openpty()
            p = subprocess.Popen(argv, stdin=slave, stdout=slave, stderr=slave, **keys)
            os.close(slave)
            to, outs = master, {master: 1}
        else:
            p = subprocess.Popen(argv, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, **keys)
            to, outs = p.stdin.fileno(), {p.stdout.fileno(): 1, p.stderr.fileno(): 2}
    except OSError as e:
        c.sendall(frame(2, ("%s\n" % e).encode()) + frame(3, b"\x7f"))
        return

    def feed():
        # The input, and the end of the connection: its programs go with it.
        try:
            while True:
                b = c.recv(65536)
                if not b:
                    break
                os.write(to, b)
        except OSError:
            pass
        if not tty:
            try:
                p.stdin.close()
            except OSError:
                pass

    threading.Thread(target=feed, daemon=True).start()
    client = select.poll()
    client.register(c, 0)  # tells only of a client that is gone, not of one that has no more input
    try:
        while outs:
            if client.poll(0):
                raise OSError
            ready = select.select(list(outs), [], [], 0.5)[0]
            if not ready and p.poll() is not None:
                break  # something it left in the background holds the pipe
            for fd in ready:
                try:
                    b = os.read(fd, 65536)
                except OSError:
                    b = b""
                if b:
                    c.sendall(frame(outs[fd], b))
                else:
                    del outs[fd]
        code = p.wait()
        c.sendall(frame(3, bytes([code & 0xff if code >= 0 else 128 - code])))
    except OSError:
        try:
            os.killpg(p.pid, signal.SIGKILL)
        except OSError:
            pass
        p.wait()
    finally:
        if tty:
            os.close(to)


def pipe(a, b):
    try:
        while True:
            d = a.recv(65536)
            if not d:
                break
            b.sendall(d)
    except OSError:
        pass
    for s in (a, b):
        try:
            s.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass


def adb():
    s = socket.create_server(("0.0.0.0", ADB_OUT))
    while True:
        a, _ = s.accept()
        try:
            b = socket.create_connection(("127.0.0.1", ADB_IN), 5)
            b.settimeout(None)
        except OSError:
            a.close()
            continue
        for x in ((a, b), (b, a)):
            threading.Thread(target=pipe, args=x, daemon=True).start()


def main():
    s = socket.socket(socket.AF_UNIX)
    path = DIR + "/spawn.sock"
    if os.path.exists(path):
        os.remove(path)
    s.bind(path)
    os.chmod(path, 0o666)  # spawn() looks at who has connected
    s.listen(64)
    threading.Thread(target=adb, daemon=True).start()
    env = dict(os.environ, HOME="/home/app", USER="app", APKSIM_STANDBY="0", APKSIM_HOST_SHELL=DIR)
    app = subprocess.Popen(["/opt/apksim/apksim", "--headless", "--no-sandbox", "--adb", str(ADB_IN)] + sys.argv[2:] + sys.argv[1:2],
                           env=env, cwd="/work", preexec_fn=become(APP))
    signal.signal(signal.SIGTERM, lambda *_: os.killpg(app.pid, signal.SIGTERM))

    def serve():
        while True:
            c, _ = s.accept()
            threading.Thread(target=spawn, args=(c,), daemon=True).start()

    threading.Thread(target=serve, daemon=True).start()
    sys.exit(app.wait() & 0xff)


main()
