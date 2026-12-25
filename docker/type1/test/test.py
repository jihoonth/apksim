"""Checks docker/type1's image with the probe app (build-app.sh): shell user, component rules, content, hook, WebView, input.
python test.py --adb ADB --serial 127.0.0.1:PORT, the container started with probe.apk and --network-host 10.0.2.2=host.docker.internal."""
import argparse, http.server, os, re, ssl, subprocess, sys, tempfile, threading, time
from pathlib import Path

p = argparse.ArgumentParser()
p.add_argument("--adb", default="adb"); p.add_argument("--serial", required=True); p.add_argument("--port", type=int, default=8791); p.add_argument("--shot", default="")
p.add_argument("--slow", type=int, default=1, help="waits after a restart this many times longer: 4 for the arm64 image under qemu")
a = p.parse_args()
P = "dev.type1.probe"
bad = []
T0 = time.time()


def adb(*x, binary=False, timeout=40):
    r = subprocess.run([a.adb, "-s", a.serial, *x], capture_output=True, timeout=timeout)
    return r.stdout if binary else (r.stdout + r.stderr).decode("utf-8", "replace").replace("\r\n", "\n")


def sh(c, **k):
    return adb("shell", c, **k)


def check(name, got, want):
    ok = want(got) if callable(want) else want.search(got) is not None if hasattr(want, "search") else got == want
    print("%5.1f " % (time.time() - T0) + ("ok    " if ok else "WRONG ") + name + ("" if ok else ": " + repr(got)[:500]), flush=True)
    if not ok:
        bad.append(name)


class H(http.server.BaseHTTPRequestHandler):
    def log_message(self, *x):
        pass

    def page(self, code, body):
        body = ("<title>served</title>" + body).encode()
        self.send_response(code); self.send_header("Content-Type", "text/html"); self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)

    def do_GET(self):
        if self.path == "/redirect":
            self.send_response(302); self.send_header("Location", "/echo?after"); self.end_headers()
        elif self.path.startswith("/echo"):
            self.page(200, "%s|%s|%s" % (self.path, self.headers.get("X-Probe"), self.headers.get("Cookie")))
        elif self.path == "/secret":
            self.page(200, "tls")
        else:
            self.page(404, "none")

    def do_POST(self):
        self.page(200, "POST " + self.rfile.read(int(self.headers["Content-Length"])).decode())


def serve(port, tls):
    s = http.server.ThreadingHTTPServer(("127.0.0.1", port), H)
    if tls:
        from cryptography import x509
        from cryptography.hazmat.primitives import hashes, serialization as z
        from cryptography.hazmat.primitives.asymmetric import ec
        import datetime
        k = ec.generate_private_key(ec.SECP256R1()); n = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "self")]); now = datetime.datetime.now(datetime.timezone.utc)
        c = x509.CertificateBuilder().subject_name(n).issuer_name(n).public_key(k.public_key()).serial_number(5).not_valid_before(now - datetime.timedelta(1)).not_valid_after(now + datetime.timedelta(9)).sign(k, hashes.SHA256())
        f = Path(tempfile.mkdtemp()) / "c.pem"
        f.write_bytes(k.private_bytes(z.Encoding.PEM, z.PrivateFormat.PKCS8, z.NoEncryption()) + c.public_bytes(z.Encoding.PEM))
        x = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER); x.load_cert_chain(f); s.socket = x.wrap_socket(s.socket, server_side=True)
    threading.Thread(target=s.serve_forever, daemon=True).start()


serve(a.port, False); serve(a.port + 1, True)

# --- the shell
check("provider authorities", sh(f"dumpsys package {P}"), re.compile(r"ContentProvider Authorities:\n  \[[^\]]+\]:\n    Provider\{\w+ dev\.type1\.probe/"))
check("id", sh("id"), re.compile(r"^uid=2000\(shell\)"))
check("exit status", subprocess.run([a.adb, "-s", a.serial, "shell", "exit 7"]).returncode, 7)
check("pipes, variables, stderr", sh("X=3; echo a b | tr a-z A-Z; echo $((X+1)); ls /none 2>/dev/null || echo no"), "A B\n4\nno\n")
check("data closed", sh("ls /data/data/%s/ /data/data 2>&1; cat /data/data/%s/files/x" % (P, P)), lambda s: s.count("Permission denied") >= 2)
check("pull closed", adb("pull", "/data/data/%s/shared_prefs" % P, tempfile.gettempdir()), re.compile("denied|does not exist|No such"))
check("run-as refused (not debuggable)", sh("run-as %s id" % P), "run-as: package not debuggable: %s\n" % P)
check("run-as another", sh("run-as com.other id"), "run-as: unknown package: com.other\n")
check("adb root", adb("root"), re.compile("cannot run as root in production"))
blob = os.urandom(300000)
f = Path(tempfile.mkdtemp()) / "blob"; f.write_bytes(blob)
adb("push", str(f), "/sdcard/blob"); adb("pull", "/sdcard/blob", str(f) + "2")
check("push and pull", Path(str(f) + "2").read_bytes() == blob and sh("wc -c < /sdcard/blob; rm /sdcard/blob").strip() == "300000", True)
check("exec-out is binary", adb("exec-out", "head -c 3 /dev/zero | tr '\\0' '\\n'", binary=True), b"\n\n\n")

# --- components
check("exported activity", sh("am start -n %s/.Main" % P), lambda s: "Exception" not in s and "Error" not in s)
check("activity behind a permission", sh("am start -n %s/.Guarded; echo $?" % P), re.compile(r"SecurityException: Permission Denial: starting Intent .* requires dev.type1.probe.OWN\n255"))
check("exported service", sh("am startservice -n %s/.Open" % P), lambda s: "Error" not in s)
check("closed service", sh("am startservice -n %s/.Closed" % P), re.compile("Error: Requires permission not exported from uid"))
check("exported receiver", sh("am broadcast -n %s/.Heard --es k 'v w'" % P), re.compile(r'result=5, data="got v w"'))
check("closed receiver", sh("am broadcast -n %s/.Unheard" % P), re.compile(r"Broadcast completed: result=0\n$"))
u = "content://" + P
check("insert, query", sh("content insert --uri %s.open --bind id:i:1 --bind name:s:'a b'; content query --uri %s.open" % (u, u)), "Row: 0 id=1, name=a b, uid=2000\n")
check("update, delete", sh("content update --uri %s.open --bind name:s:z; content query --uri %s.open; content delete --uri %s.open; content query --uri %s.open" % (u, u, u, u)), "Row: 0 id=1, name=z, uid=2000\nNo result found.\n")
check("call, gettype, read", sh("content call --uri %s.open --method m --arg r --extra n:i:4; content gettype --uri %s.open; content read --uri %s.open/f.txt" % (u, u, u)), "Result: Bundle[{said=m/r/4}]\nResult: text/x-probe\nfile f.txt")
check("closed provider", sh("content query --uri %s.closed" % u), re.compile("SecurityException: Permission Denial: opening provider .* not exported"))
check("provider behind a permission", sh("content query --uri %s.guarded" % u), re.compile("SecurityException: Permission Denial: reading .* requires dev.type1.probe.OWN"))
check("no such provider", sh("content query --uri content://nobody"), re.compile("Could not find provider: nobody"))
log = sh("logcat -d -s PROBE")
check("only the open ones ran", (log.count("service=open"), log.count("service=closed"), log.count("receiver=unheard")), (1, 0, 0))

# --- hooks
M = P + ".Main"
check("call", sh("hook call %s.all" % M), '"5,true,ab,x"\n')
sh("hook trace %s" % M); sh("hook return %s.rooted false" % M); sh("hook arg %s.add 1 40" % M); sh("hook return %s.seal hex:4142" % M)
check("hooked", sh("hook call %s.all" % M), '"42,false,AB,x"\n')
check("hook log", sh("hook log"), lambda s: all(x in s for x in ("argument 1: 3 -> 40", "add = 42", 'fail("x")', "answered false by the hook")))
check("bad hooks", sh("hook return %s.rooted maybe; hook return %s.nothing 1; hook trace no.Such.x; hook arg %s.add 9 1" % (M, M, M)), lambda s: s.count("error:") == 4)
sh("hook remove all")
check("unhooked", sh("hook call %s.all" % M), '"5,true,ab,x"\n')
check("fields", sh("hook get %s.secret; hook set %s.secret new; hook get %s.secret" % (M, M, M)), '"field-secret"\n"new"\n"new"\n')

# --- WebView
sh("logcat -c")
sh("am start -S -W -f 0x10008000 -n %s/.Main --es server 10.0.2.2:%d --es tls 10.0.2.2:%d" % (P, a.port, a.port + 1))
got = {}
for _ in range(120):
    got = dict(m.groups() for m in re.finditer(r"PROBE\s*: (\w+)=(.*)", sh("logcat -d -s PROBE")))
    if "DONE" in got:
        break
    time.sleep(0.5)
S = "10.0.2.2:%d" % a.port
for k, w in {
    "defaults": "false,false,false", "js_off": "true", "js_on": "true", "title": "첫 페이지",
    "bridge": '"가:7:true:true|6|undefined|undefined"', "eval_object": '{"a":[1,"x"],"b":null}', "eval_undefined": "null", "confirm": "false", "alert": "true",
    "headers_cookies": '"/echo|yes|sid=from-app"', "url": "http://%s/echo" % S,
    "redirect": re.compile(r"override http://%s/echo\?after.*finished http://%s/echo\?after" % (S, S)), "can_go_back": "true", "back": "http://%s/echo" % S,
    "http_error": "true", "intercept": "made here", "post": '"POST a=1&b=2"', "refused": re.compile("^error -(6|2) net::ERR_CONNECTION_REFUSED"),
    "ssl_cancel": re.compile(r"ssl 3"), "ssl_proceed": "served", "base_url": re.compile("^https://trusted.example object "), "data": "data",
    "file_denied": "error -1 net::ERR_ACCESS_DENIED", "file_allowed": "blocked", "file_frame": '"frame blocked"', "file_universal": "read SECRET", "TIMEOUT": None}.items():
    if w is None:
        check("no timeouts", got.get(k), None)
    else:
        check("webview " + k, got.get(k, ""), w)


# --- the page seen and used from outside
def nodes():
    x = sh("uiautomator dump /data/local/tmp/u.xml >/dev/null; cat /data/local/tmp/u.xml")
    return [dict(re.findall(r'([\w-]+)="([^"]*)"', n)) for n in re.findall(r"<node [^>]*>", x)]


def tap(**want):
    for n in nodes():
        if all(n.get(k.replace("_", "-")) == v for k, v in want.items()):
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", n["bounds"]))
            sh("input tap %d %d" % ((x1 + x2) // 2, (y1 + y2) // 2)); time.sleep(0.6)
            return True
    return False


time.sleep(1)
check("page texts in the dump", [n["text"] for n in nodes() if n["text"] in ("안녕 WebView", "대기", "딥링크")], ["안녕 WebView", "대기", "딥링크"])
check("typing into a page", (tap(resource_id="name"), sh("input text probe123"), time.sleep(0.4), tap(text="보내기"), [n["text"] for n in nodes() if n["text"].startswith("입력")])[-1], ["입력: probe123"])
check("home, end and backspace in a page", (tap(resource_id="name"), sh("input keyevent KEYCODE_MOVE_HOME; input text ab; input keyevent 123 67 67; input text Z"), time.sleep(0.4), [n["text"] for n in nodes() if n.get("resource-id", "").endswith("name")])[-1], ["abprobe1Z"])
tap(text="딥링크")
png = adb("exec-out", "screencap", "-p", binary=True)
check("screenshot", png[:4] == b"\x89PNG" and len(png) > 8000, True)
if a.shot:
    Path(a.shot).write_bytes(png)


def anon():
    return int(re.search(r"^anon (\d+)", sh("cat /sys/fs/cgroup/memory.stat"), re.M)[1]) >> 20


# Each screencap after a quiet moment once left 5.9 MB behind: a watched device was killed at its 2 GB within 5 minutes.
grown = [adb("exec-out", "screencap", "-p", binary=True) and anon() for _ in range(60)]
check("memory over 60 screenshots (MB)", grown[-1] - grown[9], lambda g: g < 100)
check("force-stop with more after it", sh(f"cd /data/local/tmp && 'am' 'force-stop' '{P}'; echo stopped; am start -n {P}/.Main"), re.compile(r"^stopped\nStarting: Intent"))
check("a new process after it", sh("sleep 1; logcat -d -s PROBE | grep -c kept="), lambda g: int(g) >= 2)
# The app crashes, five times over: the device stays, with the crash in its log, the app's files and no process left behind.
sh(f"am force-stop {P}; am start -n {P}/.Main --es packages 1; sleep 1")
check("package manager with flags", re.findall(r"packages=(.*)", sh("logcat -d -s PROBE"))[-1:], ["activity:true service:false receiver:true provider:false package:true application:true installed:true resolve:true query:1 service-resolve:true authority:true"])
for n in range(5):
    sh(f"am force-stop {P}; am start -n {P}/.Main --es crash n{n}")
    for _ in range(40):
        time.sleep(0.3)
        try:
            adb("disconnect", a.serial), adb("connect", a.serial)
            if f"probe crash n{n}" in sh("logcat -d -b crash", timeout=5) and not sh(f"pidof {P}", timeout=5).strip():
                break
        except subprocess.TimeoutExpired:
            pass
check("crashes in the log", re.findall(r"IllegalStateException: probe crash (n\d)", sh("logcat -d -b crash")), lambda g: set(g) >= {"n0", "n1", "n2", "n3", "n4"})
check("no app in front after a crash", sh("dumpsys activity activities | grep -c 'mResumedActivity: Act'"), "0\n")
check("the app starts again", (sh(f"am start -n {P}/.Main"), time.sleep(2 * a.slow), sh("dumpsys activity activities | grep mResumed"))[-1], re.compile(P))
check("its files after a crash", re.findall(r"kept=(.*)", sh("logcat -d -s PROBE"))[-1:], ["5"])
check("a page after a crash", [n["text"] for n in nodes() if n["text"] in ("안녕 WebView", "대기")], ["안녕 WebView", "대기"])
check("pm clear", sh(f"pm clear {P}; am start -n {P}/.Main"), re.compile(r"^Success\nStarting: Intent"))
check("its data is gone", (time.sleep(1.5 * a.slow), re.findall(r"kept=(.*)", sh("logcat -d -s PROBE"))[-1:])[1], ["0"])
sh(f"am force-stop {P}; am start -n {P}/.Main --es crash again"); time.sleep(2 * a.slow); adb("connect", a.serial)
check("uninstall and install", (adb("uninstall", P), sh(f"am start -n {P}/.Main"), time.sleep(1.5 * a.slow), re.findall(r"kept=(.*)", sh("logcat -d -s PROBE"))[-1:])[-1], ["0"])
# One that crashes as its process starts, before anything asks for it, ends the container instead of going round.
sh(f"am force-stop {P}; am start -n {P}/.Main --es die 1")
gone = False
for _ in range(20 * a.slow):
    time.sleep(0.5 * a.slow)
    adb("disconnect", a.serial)
    if gone := "connected to" not in adb("connect", a.serial) or "1" not in sh("getprop sys.boot_completed"):
        time.sleep(3 * a.slow)
        gone = "connected to" not in adb("connect", a.serial) or "1" not in sh("getprop sys.boot_completed")
        if gone:
            break
check("an app that cannot start", gone, True)
print("\n%s" % ("ALL OK" if not bad else "%d WRONG: %s" % (len(bad), ", ".join(bad))))
sys.exit(bool(bad))
