package dev.apksim;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.robolectric.shadows.ShadowBinder;

/** The device's `content` tool (AOSP cmds/content): the app's providers from the shell, with a device's checks and output. */
final class ContentCommand {
  private ContentCommand() {}

  static int run(List<String> a, int uid, InputStream in, OutputStream to) throws IOException {
    PrintStream out = new PrintStream(to, true, StandardCharsets.UTF_8);
    String op = a.isEmpty() ? "" : a.get(0);
    if (!List.of("query", "insert", "update", "delete", "call", "read", "write", "gettype").contains(op)) {
      out.println("usage: adb shell content [subcommand] [options]\n  insert|update|delete|query|call|read|write|gettype --uri <URI> [--bind <COLUMN>:<TYPE>:<VALUE>...]"
          + " [--where <WHERE>] [--projection <A:B>] [--sort <ORDER>] [--method <METHOD> --arg <ARG>] [--extra <KEY>:<TYPE>:<VALUE>...]");
      return 1;
    }
    Uri uri = null;
    String where = null, sort = null, method = null, arg = null;
    String[] projection = null;
    ContentValues values = new ContentValues();
    Bundle extras = new Bundle();
    try {
      for (int i = 1; i < a.size(); i++) {
        String o = a.get(i);
        if (i + 1 >= a.size()) throw new IllegalArgumentException("Argument expected after \"" + o + "\"");
        String v = a.get(++i);
        switch (o) {
          case "--uri" -> uri = Uri.parse(v);
          case "--where" -> where = v;
          case "--sort" -> sort = v;
          case "--projection" -> projection = v.split("[:]+");
          case "--method" -> method = v;
          case "--arg" -> arg = v;
          case "--bind" -> bind(v, values, null);
          case "--extra" -> bind(v, null, extras);
          case "--user" -> {}
          default -> throw new IllegalArgumentException("Unsupported argument: " + o);
        }
      }
      if (uri == null || uri.getAuthority() == null) throw new IllegalArgumentException("Content provider URI not specified. Did you specify --uri argument?");
      if (op.equals("call") && method == null) throw new IllegalArgumentException("Content provider method not specified.");
      if (op.equals("insert") && values.isEmpty()) throw new IllegalArgumentException("Bindings not specified. Did you specify --bind argument(s)?");
    } catch (RuntimeException e) {
      out.println("[ERROR] " + e.getMessage());
      return 1;
    }
    String authority = uri.getAuthority().substring(uri.getAuthority().lastIndexOf('@') + 1);
    ContentResolver r = AdbShell.app().getContentResolver();
    // The caller, as the provider asks for it (Binder.getCallingUid()): the shell, not the app.
    ShadowBinder.CallingIdentity before = ShadowBinder.setCallingIdentityForCurrentThread(
        ShadowBinder.CallingIdentity.newBuilder().setUid(uid).setPid((int) ProcessHandle.current().pid()).build());
    try {
      ProviderInfo p = AdbShell.app().getPackageManager().resolveContentProvider(authority, 0);
      if (p == null) throw new IllegalStateException("Could not find provider: " + authority);
      boolean write = List.of("insert", "update", "delete", "write").contains(op);
      if (!op.equals("gettype") && !op.equals("call")) ShellAccess.provider(uid, p, write);
      else if (!p.exported) ShellAccess.provider(uid, p, false);  // both take no permission of an exported provider's
      switch (op) {
        case "query" -> query(r.query(uri, projection, where, null, sort), out);
        case "insert" -> r.insert(uri, values);
        case "update" -> r.update(uri, values, where, null);
        case "delete" -> r.delete(uri, where, null);
        case "gettype" -> out.println("Result: " + r.getType(uri));
        case "call" -> {
          Bundle b = r.call(uri, method, arg, extras);
          if (b != null) b.size();  // unparceled, so that it prints
          out.println("Result: " + b);
        }
        case "read" -> {
          try (ParcelFileDescriptor fd = r.openFileDescriptor(uri, "r")) {
            if (fd != null) new FileInputStream(fd.getFileDescriptor()).transferTo(out);
          }
        }
        default -> {
          try (ParcelFileDescriptor fd = r.openFileDescriptor(uri, "w")) {
            if (fd != null) in.transferTo(new FileOutputStream(fd.getFileDescriptor()));
          }
        }
      }
      out.flush();
      return 0;
    } catch (Crashes.AppCrash e) {
      throw e;
    } catch (Exception e) {
      out.println("Error while accessing provider:" + authority);
      e.printStackTrace(out);
      return 1;
    } finally {
      ShadowBinder.setCallingIdentityForCurrentThread(before);
    }
  }

  private static void query(Cursor c, PrintStream out) {
    if (c == null) {
      out.println("No result found.");
      return;
    }
    try (c) {
      if (!c.moveToFirst()) {
        out.println("No result found.");
        return;
      }
      int row = 0;
      do {
        StringBuilder b = new StringBuilder("Row: ").append(row++).append(' ');
        for (int i = 0; i < c.getColumnCount(); i++) {
          if (i > 0) b.append(", ");
          b.append(c.getColumnName(i)).append('=').append(switch (c.getType(i)) {
            case Cursor.FIELD_TYPE_NULL -> "NULL";
            case Cursor.FIELD_TYPE_BLOB -> "BLOB";
            case Cursor.FIELD_TYPE_FLOAT -> String.valueOf(c.getFloat(i));
            case Cursor.FIELD_TYPE_INTEGER -> String.valueOf(c.getLong(i));
            default -> c.getString(i);
          });
        }
        out.println(b);
      } while (c.moveToNext());
    }
  }

  /** NAME:TYPE:VALUE, as --bind and --extra take it. */
  private static void bind(String s, ContentValues values, Bundle extras) {
    int first = s.indexOf(':'), second = s.indexOf(':', first + 1);
    if (first < 0 || second < 0) throw new IllegalArgumentException("Binding not well formed: " + s);
    String name = s.substring(0, first), type = s.substring(first + 1, second), v = s.substring(second + 1);
    Object o = switch (type) {
      case "s" -> v;
      case "b" -> Boolean.parseBoolean(v);
      case "i" -> values != null ? (Object) Long.valueOf(v) : (Object) Integer.valueOf(v);
      case "l" -> Long.valueOf(v);
      case "f" -> Float.valueOf(v);
      case "d" -> Double.valueOf(v);
      case "n" -> null;
      default -> throw new IllegalArgumentException("Unsupported type: " + type);
    };
    if (values != null) {
      if (o == null) values.putNull(name);
      else if (o instanceof String t) values.put(name, t);
      else if (o instanceof Boolean t) values.put(name, t);
      else if (o instanceof Long t) values.put(name, t);
      else if (o instanceof Float t) values.put(name, t);
      else values.put(name, (Double) o);
    } else if (o == null) extras.putString(name, null);
    else if (o instanceof String t) extras.putString(name, t);
    else if (o instanceof Boolean t) extras.putBoolean(name, t);
    else if (o instanceof Integer t) extras.putInt(name, t);
    else if (o instanceof Long t) extras.putLong(name, t);
    else if (o instanceof Float t) extras.putFloat(name, t);
    else extras.putDouble(name, (Double) o);
  }
}
