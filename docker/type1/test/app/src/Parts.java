package dev.type1.probe;

import android.app.*;
import android.content.*;
import android.database.*;
import android.net.Uri;
import android.os.*;
import java.io.*;

class App extends Application { public void onCreate() { super.onCreate(); if (new File(getFilesDir(), "die").exists()) throw new IllegalStateException("probe dies as it starts"); } }
class Guarded extends Activity {}
class Open extends Service { public IBinder onBind(Intent i) { return null; } public int onStartCommand(Intent i, int f, int s) { Main.say("service", "open"); return START_NOT_STICKY; } }
class Closed extends Service { public IBinder onBind(Intent i) { return null; } public int onStartCommand(Intent i, int f, int s) { Main.say("service", "closed"); return START_NOT_STICKY; } }
class Heard extends BroadcastReceiver { static Context context; public void onReceive(Context c, Intent i) { Main.say("receiver", "heard"); setResultCode(5); setResultData("got " + i.getStringExtra("k")); } }
class Unheard extends BroadcastReceiver { public void onReceive(Context c, Intent i) { Main.say("receiver", "unheard"); setResultCode(6); } }
class Data extends ContentProvider {
  static final java.util.List<Object[]> rows = new java.util.ArrayList<>();
  public boolean onCreate() { return true; }
  public Cursor query(Uri u, String[] p, String s, String[] a, String o) { MatrixCursor c = new MatrixCursor(new String[] {"id", "name", "uid"}); for (Object[] r : rows) c.addRow(new Object[] {r[0], r[1], Binder.getCallingUid()}); return c; }
  public String getType(Uri u) { return "text/x-probe"; }
  public Uri insert(Uri u, ContentValues v) { rows.add(new Object[] {v.getAsInteger("id"), v.getAsString("name")}); return u; }
  public int delete(Uri u, String s, String[] a) { int n = rows.size(); rows.clear(); return n; }
  public int update(Uri u, ContentValues v, String s, String[] a) { for (Object[] r : rows) r[1] = v.getAsString("name"); return rows.size(); }
  public Bundle call(String m, String a, Bundle e) { Bundle b = new Bundle(); b.putString("said", m + "/" + a + "/" + e.getInt("n")); return b; }
  public ParcelFileDescriptor openFile(Uri u, String mode) throws FileNotFoundException {
    File f = new File(getContext().getFilesDir(), u.getLastPathSegment());
    try (FileWriter w = new FileWriter(f)) { w.write("file " + f.getName()); } catch (IOException x) { throw new FileNotFoundException(); }
    return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY); }
}
class Data2 extends Data {}
class Data3 extends Data {}
