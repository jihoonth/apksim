package dev.apksim.webview;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A headless Chromium for WebViews on Linux ({@link ChromeWebView}), spoken to in the DevTools protocol over a pipe: no port
 * is opened, which the app (or anything else on the network) could connect to. It is started at the first page. Two settings
 * of a WebView are the whole browser's in Chromium (what a file: page may read), so there is a browser for each combination in use.
 */
final class Cdp {
  interface Listener {
    /** On the reading thread: must not wait. */
    void event(String method, JSONObject params);
  }

  private static final String BINARY = System.getProperty("apksim.chromium", "/opt/chromium/chrome-headless-shell");
  private static final Map<String, Cdp> RUNNING = new ConcurrentHashMap<>();

  private final Process process;
  private final OutputStream out;
  private final AtomicInteger ids = new AtomicInteger();
  private final Map<Integer, CompletableFuture<JSONObject>> waiting = new ConcurrentHashMap<>();
  private final Map<String, Listener> sessions = new ConcurrentHashMap<>();

  static boolean available() {
    return Files.isExecutable(Path.of(BINARY));
  }

  /** The browser for these settings, started if it does not run. */
  static synchronized Cdp get(Path data, boolean filesReadFiles, boolean filesReadAll) throws IOException {
    String key = filesReadAll ? "all" : filesReadFiles ? "files" : "";
    Cdp c = RUNNING.get(key);
    if (c == null || !c.process.isAlive()) RUNNING.put(key, c = new Cdp(key.isEmpty() ? data : data.resolveSibling(data.getFileName() + "_" + key), key));
    return c;
  }

  private Cdp(Path data, String files) throws IOException {
    Files.createDirectories(data);
    for (String lock : List.of("SingletonLock", "SingletonCookie", "SingletonSocket")) Files.deleteIfExists(data.resolve(lock));
    List<String> a = new ArrayList<>(List.of(BINARY, "--no-sandbox", "--disable-gpu", "--disable-dev-shm-usage", "--hide-scrollbars", "--no-first-run",
        "--disable-background-networking", "--disable-component-update", "--disable-sync", "--disable-extensions", "--mute-audio", "--password-store=basic",
        "--renderer-process-limit=2", "--user-data-dir=" + data, "--remote-debugging-pipe"));
    if (!files.isEmpty()) a.add("--allow-file-access-from-files");
    if (files.equals("all")) a.add("--disable-web-security");
    String hosts = System.getProperty("apksim.networkHost");
    if (hosts != null) {
      List<String> rules = new ArrayList<>();
      for (String h : hosts.split(",")) if (h.contains("=")) rules.add("MAP " + h.replaceFirst("=", " "));
      a.add("--host-resolver-rules=" + String.join(",", rules));
    }
    List<String> sh = new ArrayList<>(List.of("sh", "-c", "exec \"$@\" 3<&0 4>&1 0</dev/null 1>&2", "chromium"));
    sh.addAll(a);
    ProcessBuilder b = new ProcessBuilder(sh).redirectError(ProcessBuilder.Redirect.DISCARD);
    b.environment().remove("LD_PRELOAD");  // apksim's, for the app's own libraries
    b.environment().remove("LD_LIBRARY_PATH");
    b.environment().put("HOME", data.toString());
    process = b.start();
    Runtime.getRuntime().addShutdownHook(new Thread(process::destroyForcibly));
    out = process.getOutputStream();
    Thread t = new Thread(this::read, "apksim-chromium");
    t.setDaemon(true);
    t.start();
  }

  private void read() {
    try (InputStream in = process.getInputStream()) {
      ByteArrayOutputStream part = new ByteArrayOutputStream();
      byte[] b = new byte[1 << 16];
      for (int n; (n = in.read(b)) > 0; ) {
        int from = 0;
        for (int i = 0; i < n; i++) {
          if (b[i] != 0) continue;
          part.write(b, from, i - from);
          from = i + 1;
          message(part.toString(StandardCharsets.UTF_8));
          part.reset();
        }
        part.write(b, from, n - from);
      }
    } catch (IOException e) {
      // It has ended.
    }
    waiting.values().forEach(f -> f.completeExceptionally(new IOException("Chromium has ended")));
    waiting.clear();
    sessions.values().forEach(l -> l.event("apksim.gone", new JSONObject()));
    sessions.clear();
  }

  private void message(String s) {
    try {
      JSONObject m = new JSONObject(s);
      if (m.has("id")) {
        CompletableFuture<JSONObject> f = waiting.remove(m.getInt("id"));
        if (f == null) return;
        if (m.has("error")) f.completeExceptionally(new IOException(m.getJSONObject("error").optString("message")));
        else f.complete(m.optJSONObject("result"));
        return;
      }
      Listener l = sessions.get(m.optString("sessionId"));
      JSONObject p = m.optJSONObject("params");
      if (l != null) l.event(m.getString("method"), p == null ? new JSONObject() : p);
    } catch (JSONException | RuntimeException e) {
      System.err.println("[apksim] webview: " + e);
    }
  }

  void listen(String session, Listener l) {
    sessions.put(session, l);
  }

  void forget(String session) {
    sessions.remove(session);
  }

  /** Sent in the order of the calls. `keysAndValues`: the parameters. */
  CompletableFuture<JSONObject> send(String session, String method, Object... keysAndValues) {
    CompletableFuture<JSONObject> f = new CompletableFuture<>();
    int id = ids.incrementAndGet();
    try {
      JSONObject p = new JSONObject();
      for (int i = 0; i < keysAndValues.length; i += 2) p.put((String) keysAndValues[i], keysAndValues[i + 1]);
      JSONObject m = new JSONObject().put("id", id).put("method", method).put("params", p);
      if (session != null) m.put("sessionId", session);
      waiting.put(id, f);
      byte[] b = (m + "\0").getBytes(StandardCharsets.UTF_8);
      synchronized (out) {
        out.write(b);
        out.flush();
      }
    } catch (IOException | JSONException e) {
      waiting.remove(id);
      f.completeExceptionally(e);
    }
    return f;
  }

  static JSONObject await(CompletableFuture<JSONObject> f, long ms) throws IOException {
    try {
      return f.get(ms, TimeUnit.MILLISECONDS);
    } catch (Exception e) {
      throw new IOException(e.getCause() != null ? e.getCause() : e);
    }
  }
}
