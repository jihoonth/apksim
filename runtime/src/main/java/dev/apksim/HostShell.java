package dev.apksim;

import android.content.pm.ApplicationInfo;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * `adb shell` as a real shell of the shell user's (uid 2000), for the image docker/type1 builds (docs/type1.md).
 *
 * <p>Upstream's {@link AdbShell} is a small shell of its own that answers as root: no pipes, variables or `sh -c`, and
 * nothing it refuses. A security check needs the opposite: what another app, or somebody with a cable, can reach. With
 * {@code APKSIM_HOST_SHELL=DIR} a command line runs in the container's own sh as uid 2000, while the app is uid 10100,
 * so the kernel itself keeps the shell out of the app's data folder. docker/type1/supervisor.py (root, outside the app)
 * starts those processes: {@code DIR/spawn.sock}. Android's own commands (am, pm, content...) are small programs on the
 * PATH there that hand their arguments back to {@link AdbShell} over {@code DIR/app/cmd.sock}, which knows the caller's uid
 * from the socket and refuses what a device would ({@link ShellAccess}).
 *
 * <p>Both sockets speak the same: a line of JSON, then the standard input as it is; back come frames as adb's shell
 * protocol has them (id, little-endian length, data): 1 output, 2 errors, 3 the exit status.
 */
final class HostShell {
  private static final String DIR = System.getenv("APKSIM_HOST_SHELL");
  static final int ROOT = 0, SHELL = 2000;
  /** The kernel's for the app (supervisor.py); its PackageManager names another. */
  private static final int APP = 10100;
  /** Who adbd runs commands as: `adb root` and `adb unroot` change it. */
  static volatile int uid = SHELL;

  /** What {@link AdbShell} answers itself when a line is nothing but one of these and plain words. */
  private static final Set<String> OWN = Set.of("am", "pm", "cmd", "content", "input", "wm", "settings", "dumpsys", "logcat", "log",
      "screencap", "screenrecord", "uiautomator", "getprop", "setprop", "monkey", "svc", "pidof", "ps", "run-as", "apksim", "hook",
      "perfetto", "atrace");

  private HostShell() {}

  /** The process that takes this one's place starts with the app's data deleted. */
  static volatile boolean wipe;

  /**
   * The app has crashed: on a device its process ends and the device stays, with the crash in the log. Here one process is
   * both, so it takes its own place with the app stopped and the log kept. Returns when it could not, or when the app
   * crashes as its process starts, which would go round for ever; the exit then stands.
   */
  static void crashed() {
    if (!on() || Restarts.handed("crashed") != null && Updates.stopAsked) return;
    System.err.println("[apksim] the device stays on without the app; start it again with am start or monkey");
    System.err.println("[apksim] could not stay on: " + Restarts.crashed());
  }

  /** This process is about to be replaced (a stop, a crash, an update): a device's log goes on. */
  static void leaving() {
    if (on()) AdbLog.save(log());
  }

  private static Path log() {
    return Path.of(DIR, "app", "log");
  }

  /** The log the process before left ({@link #leaving}), taken once. */
  static Path keptLog() {
    return on() && Files.exists(log()) ? log() : null;
  }

  static boolean on() {
    return DIR != null;
  }

  /**
   * Whether apksim's own shell runs the line: one command of apksim's without anything a shell would read. Also several,
   * one after another, when `am force-stop`, `pm clear` or `pm uninstall` is among them: that replaces this process, the container's sh would lose its
   * connection with it, and apksim's shell goes on with the rest in the new one.
   */
  static boolean plain(String line) {
    if (!line.contains("force-stop") && !line.contains("clear") && !line.contains("uninstall")) return one(line, false);
    int from = 0;
    boolean quoted = false;
    for (int i = 0; i < line.length(); i++) {
      char c = line.charAt(i);
      if (c == '\'') quoted = !quoted;
      if (quoted || c != ';' && !line.startsWith("&&", i)) continue;
      if (!one(line.substring(from, i), true)) return false;
      if (c == '&') i++;
      from = i + 1;
    }
    return line.substring(from).isBlank() || one(line.substring(from), true);
  }

  private static boolean one(String line, boolean steps) {
    String t = line.strip();
    int end = 0;
    while (end < t.length() && !Character.isWhitespace(t.charAt(end))) end++;
    String name = t.substring(0, end).replace("'", "");
    if (!OWN.contains(name) && !(steps && java.util.Set.of("cd", "echo", "sleep", "true").contains(name))) return false;
    boolean quoted = false;
    for (int i = 0; i < t.length(); i++) {
      char c = t.charAt(i);
      if (c == '\'') quoted = !quoted;
      else if (!quoted && "|&;<>$`()*?[]{}~#!\"\\\n".indexOf(c) >= 0) return false;
    }
    return !quoted;
  }

  // ---------------------------------------------------------------- running a program

  /** Runs ARGV as UID in CWD (a path of the container's); its exit status. `err` null: errors go to `out`. */
  static int spawn(int uid, List<String> argv, String cwd, boolean terminal, InputStream in, OutputStream out, OutputStream err, BooleanSupplier gone)
      throws IOException {
    prepare();
    JSONObject q = new JSONObject();
    try {
      q.put("uid", uid).put("argv", new JSONArray(argv)).put("cwd", cwd).put("tty", terminal).put("pkg", AdbShell.pkg());
    } catch (org.json.JSONException e) {
      throw new IOException(e);
    }
    try (SocketChannel ch = SocketChannel.open(UnixDomainSocketAddress.of(Path.of(DIR, "spawn.sock")))) {
      OutputStream to = Channels.newOutputStream(ch);
      to.write((q + "\n").getBytes(StandardCharsets.UTF_8));
      daemon("apksim-shell-in", () -> {
        byte[] b = new byte[1 << 16];
        for (int n; (n = in.read(b)) >= 0; ) if (n > 0) to.write(b, 0, n);
        ch.shutdownOutput();
      });
      Thread watch = daemon("apksim-shell-gone", () -> {
        while (ch.isOpen() && !gone.getAsBoolean()) Thread.sleep(200);
        ch.close();  // the supervisor ends the program with its socket
      });
      try {
        return frames(new DataInputStream(Channels.newInputStream(ch)), out, err == null ? out : err);
      } catch (EOFException | java.nio.channels.ClosedChannelException e) {
        return 137;
      } finally {
        watch.interrupt();
      }
    }
  }

  private static int frames(DataInputStream in, OutputStream out, OutputStream err) throws IOException {
    for (;;) {
      int id = in.readUnsignedByte(), n = Integer.reverseBytes(in.readInt());
      byte[] b = new byte[n];
      in.readFully(b);
      if (id == 3) return b[0] & 0xff;
      OutputStream to = id == 2 ? err : out;
      to.write(b);
      to.flush();
    }
  }

  private interface Body {
    void run() throws Exception;
  }

  private static Thread daemon(String name, Body r) {
    Thread t = new Thread(() -> {
      try {
        r.run();
      } catch (Exception e) {
        // Its other side has gone, or it was told to end.
      }
    }, name);
    t.setDaemon(true);
    t.start();
    return t;
  }

  /** `run-as`: the app's own uid in its data folder, for a debuggable app only. */
  static int runAs(List<String> a, InputStream in, OutputStream out, BooleanSupplier gone) throws IOException {
    int i = 1;
    if (i + 1 < a.size() && a.get(i).equals("--user")) i += 2;
    if (i >= a.size() || !a.get(i).equals(AdbShell.pkg())) {
      out.write((i >= a.size() ? "run-as: usage: run-as <package-name> [--user <uid>] [<command>] [<args>]\n" : "run-as: unknown package: " + a.get(i) + "\n").getBytes(StandardCharsets.UTF_8));
      return 1;
    }
    i++;
    ApplicationInfo info = AdbShell.app().getApplicationInfo();
    if ((info.flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
      out.write(("run-as: package not debuggable: " + AdbShell.pkg() + "\n").getBytes(StandardCharsets.UTF_8));
      return 1;
    }
    List<String> argv = i < a.size() ? a.subList(i, a.size()) : List.of("/system/bin/sh");
    return spawn(APP, argv, "/data/data/" + AdbShell.pkg(), false, in, out, null, gone);
  }

  // ---------------------------------------------------------------- the device's folders

  private static boolean prepared;

  /** The device's paths as links to where the app's files are, and those folders' modes as a device has them. */
  static synchronized void prepare() throws IOException {
    if (prepared || AdbShell.app() == null) return;
    prepared = true;
    // Made outside this process, where libdevicepaths answers for these paths itself. /sdcard and its like are the image's links.
    List<String> argv = new ArrayList<>(List.of("/bin/sh", "-c", "while [ $# -gt 1 ]; do mkdir -p \"$2\"; ln -sfn \"$2\" \"$1\"; shift 2; done", "links"));
    for (var m : AdbShell.Paths.mounts().entrySet()) {
      if (m.getKey().startsWith("/data/") || m.getKey().startsWith("/storage/emulated/")) {
        Path to = m.getKey().startsWith("/storage/") && DevicePaths.sdcard != null ? DevicePaths.sdcard : m.getValue();  // the JVM's own name for it is the link's
        argv.addAll(List.of(m.getKey(), to.toAbsolutePath().toString()));
      }
    }
    OutputStream said = new ByteArrayOutputStream();
    if (spawn(APP, argv, "/", false, InputStream.nullInputStream(), said, null, () -> false) != 0) System.err.println("[apksim] adb shell: its folders: " + said);
    Path data = AdbShell.app().getDataDir().toPath().toAbsolutePath();
    Path sd = (DevicePaths.sdcard != null ? DevicePaths.sdcard : android.os.Environment.getExternalStorageDirectory().toPath()).toAbsolutePath();
    Path tmp = AdbShell.Paths.host("/data/local/tmp", "/").toAbsolutePath();
    for (Path p : List.of(data, sd, tmp)) {
      for (Path up = p.getParent(); up != null; up = up.getParent()) {
        try {
          Set<PosixFilePermission> s = Files.getPosixFilePermissions(up);
          if (s.add(PosixFilePermission.OTHERS_EXECUTE)) Files.setPosixFilePermissions(up, s);
        } catch (IOException e) {
          break;  // not the app's: the image's own, which anybody may pass through
        }
      }
    }
    mode(data, "rwx------");
    mode(sd, "rwxrwxrwx");
    mode(tmp, "rwxrwxrwx");
  }

  private static void mode(Path p, String mode) throws IOException {
    Files.setPosixFilePermissions(p, java.nio.file.attribute.PosixFilePermissions.fromString(mode));
  }

  /** Whether adbd's user may not have this path: `adb pull /data/data/PKG/...` without root. */
  static boolean denied(String path) {
    if (!on() || uid == ROOT) return false;
    String p = AdbShell.Paths.normalize(path, "/"), pkg = AdbShell.pkg();
    for (String root : List.of("/data/data", "/data/user", "/data/misc")) {
      if (p.equals(root) || p.startsWith(root + "/")) return true;
    }
    return false;
  }

  // ---------------------------------------------------------------- the device's commands, called from that shell

  static void start() {
    if (!on()) return;
    daemon("apksim-shell-commands", () -> {
      Path at = Path.of(DIR, "app", "cmd.sock");
      Files.deleteIfExists(at);
      try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
        server.bind(UnixDomainSocketAddress.of(at));
        mode(at, "rw-rw-rw-");
        for (;;) {
          SocketChannel c = server.accept();
          daemon("apksim-shell-command", () -> serve(c));
        }
      } catch (IOException e) {
        System.err.println("[apksim] adb shell: am, pm and the like cannot be called from a script: " + e);
      }
    });
  }

  private static void serve(SocketChannel c) throws Exception {
    try (c) {
      InputStream in = Channels.newInputStream(c);
      OutputStream to = Channels.newOutputStream(c);
      ByteArrayOutputStream line = new ByteArrayOutputStream();
      for (int b; (b = in.read()) >= 0 && b != '\n'; ) line.write(b);
      JSONObject q = new JSONObject(line.toString(StandardCharsets.UTF_8));
      List<String> argv = new ArrayList<>();
      for (int i = 0; i < q.getJSONArray("argv").length(); i++) argv.add(q.getJSONArray("argv").getString(i));
      String user = c.getOption(jdk.net.ExtendedSocketOptions.SO_PEERCRED).user().getName();
      int caller = user.equals("root") ? ROOT : user.equals("shell") ? SHELL : AdbShell.app().getApplicationInfo().uid;
      OutputStream out = frames(to, 1);
      AtomicEnd gone = new AtomicEnd();
      int status = 1;
      try {
        status = new AdbShell(out, new InputStream() {
          @Override public int read() throws IOException {
            byte[] b = new byte[1];
            return read(b, 0, 1) < 0 ? -1 : b[0] & 0xff;
          }

          @Override public int read(byte[] b, int off, int len) throws IOException {
            return in.read(b, off, len);
          }
        }, gone).as(caller, q.optString("cwd", "/")).exec(argv);
      } catch (Crashes.AppCrash e) {
        out.write(("error: the app crashed: " + e + "\n").getBytes(StandardCharsets.UTF_8));
      } catch (IOException e) {
        gone.set();
        throw e;
      } catch (Exception e) {
        out.write(("error: " + e + "\n").getBytes(StandardCharsets.UTF_8));
      }
      to.write(new byte[] {3, 1, 0, 0, 0, (byte) status});
    }
  }

  private static final class AtomicEnd implements BooleanSupplier {
    private volatile boolean ended;

    void set() {
      ended = true;
    }

    @Override public boolean getAsBoolean() {
      return ended;
    }
  }

  static OutputStream frames(OutputStream to, int id) {
    return new OutputStream() {
      @Override public void write(int b) throws IOException {
        write(new byte[] {(byte) b}, 0, 1);
      }

      @Override public void write(byte[] b, int off, int len) throws IOException {
        if (len == 0) return;
        ByteBuffer f = ByteBuffer.allocate(5 + len).order(java.nio.ByteOrder.LITTLE_ENDIAN).put((byte) id).putInt(len).put(b, off, len);
        synchronized (to) {
          to.write(f.array());
        }
      }

      @Override public void flush() throws IOException {
        to.flush();
      }
    };
  }

  /** The client's side of shell protocol v2: standard input out of its frames; what else comes (window sizes) is dropped. */
  static InputStream input(InputStream framed) {
    DataInputStream in = new DataInputStream(framed);
    return new InputStream() {
      private int left;
      private boolean ended;

      @Override public int read() throws IOException {
        byte[] b = new byte[1];
        return read(b, 0, 1) < 0 ? -1 : b[0] & 0xff;
      }

      @Override public int read(byte[] b, int off, int len) throws IOException {
        while (left == 0) {
          if (ended) return -1;
          int id;
          try {
            id = in.readUnsignedByte();
            left = Integer.reverseBytes(in.readInt());
          } catch (EOFException e) {
            ended = true;
            return -1;
          }
          if (id == 0) continue;
          in.skipNBytes(left);
          left = 0;
          if (id == 4) ended = true;
        }
        int n = in.read(b, off, Math.min(len, left));
        if (n > 0) left -= n;
        return n;
      }
    };
  }
}
