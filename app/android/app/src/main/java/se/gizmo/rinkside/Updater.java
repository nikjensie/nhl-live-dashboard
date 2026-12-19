package se.gizmo.rinkside;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Uppdateringar av själva appen från GitHub-releaser (som i Gizmo/Streamr). Taggen är "app-b<versionCode>"
 * med en APK bifogad; scripts/release-android.sh skapar dem. Repot är publikt, så ingen nyckel behövs.
 * Webbdelen uppdateras redan av sig själv (den laddas från Vercel), så det här gäller bara native-delen.
 */
public final class Updater {
    private static final String LATEST = "https://api.github.com/repos/nikjensie/nhl-live-dashboard/releases/latest";
    private static final long CHECK_EVERY_MS = 3 * 3600_000L;

    public static final class Release {
        public final int versionCode; public final String name, notes, url; public final long size;
        Release(int v, String n, String no, String u, long s) { versionCode = v; name = n; notes = no; url = u; size = s; }
    }

    private Updater() {}

    private static SharedPreferences sp(Context c) { return c.getSharedPreferences("updater", Context.MODE_PRIVATE); }

    /**
     * Vid start (högst var 3:e timme): finns en nyare version laddas den ned i bakgrunden.
     * Har Rinkside själv installerat versionen som körs installeras uppdateringen tyst när appen
     * lämnas (Android 12+). Annars (första gången, t.ex. efter installation via adb) frågar appen.
     */
    public static void checkOnStart(Activity a) {
        long last = sp(a).getLong("lastCheck", 0);
        if (System.currentTimeMillis() - last < CHECK_EVERY_MS) return;
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (silentPossible(a)) autoDownload(a); else promptIfNewer(a, false);
        }, 4000);
    }

    /** Kan Android installera utan bekräftelse? Kräver Android 12+ och att vi installerade appen. */
    static boolean silentPossible(Context c) {
        if (Build.VERSION.SDK_INT < 31) return false;
        if (!c.getPackageManager().canRequestPackageInstalls()) return false;
        try {
            String by = c.getPackageManager().getInstallSourceInfo(c.getPackageName()).getInstallingPackageName();
            return c.getPackageName().equals(by);
        } catch (Exception e) { return false; }
    }

    private static volatile File pending;

    static void autoDownload(Activity a) {
        new Thread(() -> {
            try {
                Release r = checkNewer();
                sp(a).edit().putLong("lastCheck", System.currentTimeMillis()).apply();
                if (r == null) return;
                pending = fetch(a, r);
            } catch (Exception ignored) {
                // Nästa start försöker igen
            }
        }).start();
    }

    /** Anropas när appen lämnas: installera en nedladdad uppdatering (tyst). */
    public static void installPending(Context c) {
        File f = pending;
        if (f == null || !f.exists()) return;
        pending = null;
        new Thread(() -> { try { install(c, f); } catch (Exception ignored) {} }).start();
    }

    /** Sök efter ny version och fråga användaren. manual = visa även "senaste versionen" och fel. */
    public static void promptIfNewer(Activity a, boolean manual) {
        new Thread(() -> {
            Release r;
            try {
                r = checkNewer();
                sp(a).edit().putLong("lastCheck", System.currentTimeMillis()).apply();
            } catch (Exception e) {
                if (manual) a.runOnUiThread(() -> Toast.makeText(a, "Kunde inte söka efter uppdatering", Toast.LENGTH_SHORT).show());
                return;
            }
            if (r == null) {
                if (manual) a.runOnUiThread(() -> Toast.makeText(a, "Du har senaste versionen (" + BuildConfig.VERSION_NAME + ")", Toast.LENGTH_SHORT).show());
                return;
            }
            if (!manual && sp(a).getInt("skipped", 0) == r.versionCode) return;
            final Release rel = r;
            a.runOnUiThread(() -> {
                if (a.isFinishing()) return;
                String notes = rel.notes == null || rel.notes.isEmpty() ? "" : "\n\n" + rel.notes;
                new AlertDialog.Builder(a)
                    .setTitle("Ny version av Rinkside")
                    .setMessage(rel.name + " finns att installera." + notes)
                    .setPositiveButton("Uppdatera", (d, w) -> download(a, rel))
                    .setNegativeButton("Senare", null)
                    .setNeutralButton("Hoppa över", (d, w) -> sp(a).edit().putInt("skipped", rel.versionCode).apply())
                    .show();
            });
        }).start();
    }

    public static Release checkNewer() throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(LATEST).openConnection();
        con.setRequestProperty("Accept", "application/vnd.github+json");
        con.setRequestProperty("User-Agent", "Rinkside-updater");
        con.setConnectTimeout(15000);
        con.setReadTimeout(30000);
        if (con.getResponseCode() == 404) return null; // ingen release än
        if (con.getResponseCode() != 200) throw new Exception("GitHub svarade " + con.getResponseCode());
        String body;
        try (InputStream in = con.getInputStream()) { body = new String(in.readAllBytes(), "UTF-8"); }
        JSONObject o = new JSONObject(body);
        String tag = o.optString("tag_name");
        int i = tag.lastIndexOf('b');
        int code;
        try { code = Integer.parseInt(tag.substring(i + 1)); } catch (Exception e) { return null; }
        if (code <= BuildConfig.VERSION_CODE) return null;
        JSONArray assets = o.optJSONArray("assets");
        if (assets == null) return null;
        for (int k = 0; k < assets.length(); k++) {
            JSONObject as = assets.getJSONObject(k);
            if (as.optString("name").endsWith(".apk")) {
                return new Release(code, o.optString("name", tag), o.optString("body"), as.getString("browser_download_url"), as.optLong("size"));
            }
        }
        return null;
    }

    static void download(Activity a, Release r) {
        if (Build.VERSION.SDK_INT >= 26 && !a.getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(a, "Tillåt Rinkside att installera appar och tryck Uppdatera igen", Toast.LENGTH_LONG).show();
            a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.getPackageName())));
            return;
        }
        Toast.makeText(a, "Laddar ned " + r.name + " …", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                install(a, fetch(a, r));
            } catch (Exception e) {
                a.runOnUiThread(() -> Toast.makeText(a, "Uppdateringen misslyckades: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    static File fetch(Context c, Release r) throws Exception {
        File dir = new File(c.getCacheDir(), "updates");
        dir.mkdirs();
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) f.delete();
        File file = new File(dir, "rinkside-" + r.versionCode + ".apk");
        HttpURLConnection con = (HttpURLConnection) new URL(r.url).openConnection();
        con.setInstanceFollowRedirects(true);
        con.setRequestProperty("User-Agent", "Rinkside-updater");
        if (con.getResponseCode() != 200) throw new Exception("Nedladdningen misslyckades (" + con.getResponseCode() + ")");
        try (InputStream in = con.getInputStream(); OutputStream out = new FileOutputStream(file)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        return file;
    }

    /** Installerar via PackageInstaller-session; Androids bekräftelseruta öppnas av InstallReceiver. */
    static void install(Context c, File file) throws Exception {
        PackageInstaller installer = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(c.getPackageName());
        params.setSize(file.length());
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        int id = installer.createSession(params);
        try (PackageInstaller.Session session = installer.openSession(id)) {
            try (InputStream in = new FileInputStream(file); OutputStream out = session.openWrite("rinkside.apk", 0, file.length())) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                session.fsync(out);
            }
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(c, id, new Intent(c, InstallReceiver.class).setPackage(c.getPackageName()), flags);
            session.commit(pi.getIntentSender());
        }
    }

    /** Öppnar Androids bekräftelseruta när installationen väntar på användaren. */
    public static class InstallReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context c, Intent intent) {
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                    : intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm == null) return;
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try { c.startActivity(confirm); } catch (Exception ignored) {}
            } else if (status != PackageInstaller.STATUS_SUCCESS) {
                String m = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                Toast.makeText(c, "Uppdateringen avbröts" + (m != null ? ": " + m : ""), Toast.LENGTH_LONG).show();
            }
        }
    }
}
