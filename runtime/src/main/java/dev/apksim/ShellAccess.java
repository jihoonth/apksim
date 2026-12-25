package dev.apksim;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ComponentInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowApplication;

/**
 * What a device refuses the shell user ({@link HostShell}): the app's components that are not exported, and those behind
 * a permission the shell does not hold. Root and the app itself are refused nothing, as on a device. Without these checks
 * every activity looks reachable from outside, which a security report would get wrong.
 *
 * <p>The shell's permissions: a device gives it most of the platform's (com.android.shell's manifest), but no app's own and
 * none that only the system may use to bind (BIND_*). That rule stands in for the list.
 */
final class ShellAccess {
  private ShellAccess() {}

  private static boolean free(int uid) {
    return uid == HostShell.ROOT || uid == AdbShell.app().getApplicationInfo().uid;
  }

  static boolean holds(String permission) {
    return permission == null || permission.isEmpty() || permission.startsWith("android.permission.") && !permission.startsWith("android.permission.BIND_");
  }

  private static String from(int uid) {
    return "from null (pid=" + ProcessHandle.current().pid() + ", uid=" + uid + ")";
  }

  /** `am start`, a service: throws what the activity manager answers with. */
  static void component(int uid, String doing, Intent in, ComponentInfo c, String permission) {
    if (free(uid)) return;
    if (!c.exported) {
      throw new SecurityException("Permission Denial: " + doing + " " + in + " " + from(uid) + " not exported from uid " + AdbShell.app().getApplicationInfo().uid);
    }
    if (!holds(permission)) throw new SecurityException("Permission Denial: " + doing + " " + in + " " + from(uid) + " requires " + permission);
  }

  static void provider(int uid, ProviderInfo p, boolean write) {
    if (free(uid)) return;
    if (!p.exported) {
      throw new SecurityException("Permission Denial: opening provider " + p.name + " from (null) (pid=" + ProcessHandle.current().pid() + ", uid=" + uid
          + ") that is not exported from UID " + AdbShell.app().getApplicationInfo().uid);
    }
    String need = write ? p.writePermission : p.readPermission;
    if (!holds(need)) {
      throw new SecurityException("Permission Denial: " + (write ? "writing " : "reading ") + p.name + " uri from pid=" + ProcessHandle.current().pid() + ", uid="
          + uid + " requires " + need + ", or grantUriPermission()");
    }
  }

  /** Who an intent of `am broadcast` finds: receivers it may reach, and those it may not with why. */
  record Reach(int allowed, List<String> refused) {}

  /** As {@link RemoteBroadcasts#receive} picks them for another app. */
  static Reach receivers(int uid, Intent in) {
    if (free(uid)) return new Reach(1, List.of());
    Context app = AdbShell.app();
    Map<String, android.content.pm.ActivityInfo> manifest = new HashMap<>();
    try {
      var pi = app.getPackageManager().getPackageInfo(app.getPackageName(), PackageManager.GET_RECEIVERS);
      if (pi.receivers != null) for (var r : pi.receivers) manifest.put(r.name, r);
    } catch (PackageManager.NameNotFoundException e) {
      // None.
    }
    int target = app.getApplicationInfo().targetSdkVersion, allowed = 0;
    ComponentName to = in.getComponent();
    boolean explicit = to != null || in.getPackage() != null;
    List<String> refused = new java.util.ArrayList<>();
    for (ShadowApplication.Wrapper w : Shadows.shadowOf(AdbShell.app()).getRegisteredReceivers()) {
      BroadcastReceiver r = w.broadcastReceiver;
      String cls = r.getClass().getName();
      if (cls.startsWith("dev.apksim.")) continue;
      var own = manifest.get(cls);
      if (to != null ? !to.getClassName().equals(cls)
          : w.intentFilter.match(in.getAction(), in.getType(), in.getScheme(), in.getData(), in.getCategories(), "apksim") < 0) continue;
      boolean exported = own != null ? own.exported
          : (w.flags & Context.RECEIVER_EXPORTED) != 0 || (w.flags & Context.RECEIVER_NOT_EXPORTED) == 0 && target < 34;
      String permission = own != null ? own.permission : w.broadcastPermission;
      if (!exported) refused.add("Permission Denial: Accessing " + cls + " " + from(uid) + " that is not exported from uid " + app.getApplicationInfo().uid);
      else if (!holds(permission)) refused.add("Permission Denial: broadcasting " + in + " " + from(uid) + " requires " + permission + " due to receiver " + cls);
      else if (own != null && !explicit && target >= 26) refused.add("Background execution not allowed: receiving " + in + " to " + cls);
      else allowed++;
    }
    return new Reach(allowed, refused);
  }
}
