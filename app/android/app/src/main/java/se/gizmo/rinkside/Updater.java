package se.gizmo.rinkside;

import android.app.Activity;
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
import android.util.Log;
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
            } catch (Exception e) {
                Log.w("RinksideUpdater", "Nedladdningen misslyckades", e); // nästa start försöker igen
            }
        }).start();
    }

    /** Anropas när appen lämnas: installera en nedladdad uppdatering (tyst). */
    public static void installPending(Context c) {
        File f = pending;
        if (f == null || !f.exists()) return;
        pending = null;
        new Thread(() -> { try { install(c, f); } catch (Exception e) { Log.w("RinksideUpdater", "Installationen misslyckades", e); } }).start();
    }

    /** Sök efter ny version och fråga användaren. manual = visa även "senaste versionen" och fel. */
    public static void promptIfNewer(Activity a, boolean manual) {
        new Thread(() -> {
            Release r;
            try {
                r = checkNewer();
                sp(a).edit().putLong("lastCheck", System.currentTimeMillis()).apply();
            } catch (Exception e) {
                Log.w("RinksideUpdater", "Sökningen misslyckades", e);
                if (manual) a.runOnUiThread(() -> Toast.makeText(a, "Kunde inte söka efter uppdatering", Toast.LENGTH_SHORT).show());
                return;
            }
            if (r == null) {
                if (manual) a.runOnUiThread(() -> Toast.makeText(a, "Du har senaste versionen (" + BuildConfig.VERSION_NAME + ")", Toast.LENGTH_SHORT).show());
                return;
            }
            if (!manual && sp(a).getInt("skipped", 0) == r.versionCode) return;
            final Release rel = r;
            a.runOnUiThread(() -> { if (!a.isFinishing()) new UpdateDialog(a, rel).show(); });
        }).start();
    }

    public static Release checkNewer() throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(LATEST).openConnection();
        con.setRequestProperty("Accept", "application/vnd.github+json");
        con.setRequestProperty("User-Agent", "Rinkside-updater");
        con.setRequestProperty("Cache-Control", "no-cache");
        con.setUseCaches(false);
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
        Log.i("RinksideUpdater", "Senaste release " + code + ", appen " + BuildConfig.VERSION_CODE);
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

    interface Progress { void on(float fraction); }

    static File fetch(Context c, Release r) throws Exception { return fetch(c, r, null); }

    static File fetch(Context c, Release r, Progress progress) throws Exception {
        File dir = new File(c.getCacheDir(), "updates");
        dir.mkdirs();
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) f.delete();
        File file = new File(dir, "rinkside-" + r.versionCode + ".apk");
        HttpURLConnection con = (HttpURLConnection) new URL(r.url).openConnection();
        con.setInstanceFollowRedirects(true);
        con.setRequestProperty("User-Agent", "Rinkside-updater");
        if (con.getResponseCode() != 200) throw new Exception("Nedladdningen misslyckades (" + con.getResponseCode() + ")");
        long total = con.getContentLengthLong() > 0 ? con.getContentLengthLong() : r.size;
        long read = 0;
        try (InputStream in = con.getInputStream(); OutputStream out = new FileOutputStream(file)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                read += n;
                if (progress != null && total > 0) progress.on(Math.min(1f, (float) read / total));
            }
        }
        return file;
    }

    /** Installerar via PackageInstaller-session; Androids bekräftelseruta öppnas av InstallReceiver. */
    static int install(Context c, File file) throws Exception {
        PackageInstaller installer = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(c.getPackageName());
        params.setSize(file.length());
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        int id = installer.createSession(params);
        sp(c).edit().putLong("installStarted", System.currentTimeMillis()).apply(); // UpdatedReceiver startar om appen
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
        return id;
    }

    /** Dialogen vars installation pågår (får felet från InstallReceiver). */
    private static UpdateDialog installing;
    private static int installingSession = -1;

    /** Dialogen som väntar på att "Installera okända appar" ska tillåtas. */
    private static UpdateDialog awaitingPermission;

    /** Sant medan appen syns (MainActivity onResume–onStop). */
    static volatile boolean visible;
    /** Androids bekräftelse för en uppdatering som installerades medan appen låg i bakgrunden. */
    private static Intent pendingConfirm;

    public static void onStop() { visible = false; }

    /** Från MainActivity.onResume: fortsätt när användaren kommer tillbaka från inställningen. */
    public static void onResume(Activity a) {
        visible = true;
        Intent confirm = pendingConfirm;
        if (confirm != null) {
            pendingConfirm = null;
            try { a.startActivity(confirm); } catch (Exception e) { Log.w("RinksideUpdater", "Kunde inte visa bekräftelsen", e); }
        }
        UpdateDialog d = awaitingPermission;
        if (d == null) return;
        if (Build.VERSION.SDK_INT >= 26 && !a.getPackageManager().canRequestPackageInstalls()) {
            d.status("Rinkside behöver få installera appar. Tryck Uppdatera för att öppna inställningen igen.");
            d.buttons(true);
            return;
        }
        awaitingPermission = null;
        d.start();
    }

    /** Uppdateringsrutan i Rinksides stil: ikon, versioner, nyheter, förlopp under nedladdningen. */
    static final class UpdateDialog {
        private final Activity a;
        private final Release r;
        private final android.app.Dialog dlg;
        private final android.view.View progressBox, buttons, skip;
        private final android.widget.ProgressBar bar;
        private final android.widget.TextView statusView;

        UpdateDialog(Activity a, Release r) {
            this.a = a;
            this.r = r;
            dlg = new android.app.Dialog(a);
            dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
            dlg.setContentView(R.layout.dialog_update);
            android.view.Window w = dlg.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
                int width = Math.min(a.getResources().getDisplayMetrics().widthPixels - dp(32), dp(440));
                w.setLayout(width, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
                w.setDimAmount(0.72f);
            }
            android.widget.TextView title = dlg.findViewById(R.id.upd_title);
            android.widget.TextView versions = dlg.findViewById(R.id.upd_versions);
            android.widget.TextView notes = dlg.findViewById(R.id.upd_notes);
            progressBox = dlg.findViewById(R.id.upd_progress_box);
            buttons = dlg.findViewById(R.id.upd_buttons);
            skip = dlg.findViewById(R.id.upd_skip);
            bar = dlg.findViewById(R.id.upd_progress);
            statusView = dlg.findViewById(R.id.upd_status);
            title.setText(r.name == null || r.name.isEmpty() ? "Rinkside" : r.name);
            versions.setText(BuildConfig.VERSION_NAME.replace("-debug", "") + "  →  1." + r.versionCode);
            String n = r.notes == null ? "" : r.notes.trim();
            notes.setText(n.isEmpty() ? "En ny version av Rinkside finns att installera." : n);
            dlg.findViewById(R.id.upd_later).setOnClickListener(v -> dlg.dismiss());
            skip.setOnClickListener(v -> { sp(a).edit().putInt("skipped", r.versionCode).apply(); dlg.dismiss(); });
            dlg.findViewById(R.id.upd_go).setOnClickListener(v -> go());
            dlg.setOnDismissListener(d -> { if (awaitingPermission == this) awaitingPermission = null; });
        }

        private int dp(int v) { return Math.round(v * a.getResources().getDisplayMetrics().density); }

        void show() { dlg.show(); }

        void status(String s) { progressBox.setVisibility(android.view.View.VISIBLE); statusView.setText(s); }

        void buttons(boolean on) {
            buttons.setVisibility(on ? android.view.View.VISIBLE : android.view.View.GONE);
            skip.setVisibility(on ? android.view.View.VISIBLE : android.view.View.GONE);
        }

        private void go() {
            if (Build.VERSION.SDK_INT >= 26 && !a.getPackageManager().canRequestPackageInstalls()) {
                awaitingPermission = this;
                buttons(false);
                bar.setVisibility(android.view.View.GONE);
                status("Slå på \"Tillåt behörigheten\" och gå tillbaka – uppdateringen fortsätter av sig själv.");
                a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.getPackageName())));
                return;
            }
            start();
        }

        void start() {
            buttons(false);
            dlg.setCancelable(false);
            bar.setVisibility(android.view.View.VISIBLE);
            bar.setProgress(0);
            status("Laddar ned …");
            new Thread(() -> {
                try {
                    File f = fetch(a, r, frac -> a.runOnUiThread(() -> {
                        bar.setProgress(Math.round(frac * 100));
                        statusView.setText("Laddar ned … " + Math.round(frac * 100) + " %");
                    }));
                    a.runOnUiThread(() -> { bar.setProgress(100); statusView.setText("Installerar …"); });
                    installing = this;
                    installingSession = install(a, f);
                } catch (Exception e) {
                    Log.w("RinksideUpdater", "Uppdateringen misslyckades", e);
                    failed("Det gick inte att uppdatera: " + e.getMessage());
                }
            }).start();
        }

        void failed(String msg) {
            a.runOnUiThread(() -> {
                if (installing == this) installing = null;
                if (a.isFinishing()) return;
                dlg.setCancelable(true);
                bar.setVisibility(android.view.View.GONE);
                status(msg);
                buttons(true);
            });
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
                // I bakgrunden stoppar Android rutan: visa den när appen öppnas nästa gång
                if (!visible) { pendingConfirm = confirm; return; }
                try { c.startActivity(confirm); } catch (Exception e) { pendingConfirm = confirm; }
            } else if (status != PackageInstaller.STATUS_SUCCESS) {
                String m = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                Log.w("RinksideUpdater", "Installationen avbröts: " + status + " " + m);
                int session = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -2);
                UpdateDialog d = session == installingSession ? installing : null; // gamla sessioners besked hör inte hit
                if (d != null) installing = null;
                if (d != null) d.failed(status == PackageInstaller.STATUS_FAILURE_ABORTED
                    ? "Uppdateringen avbröts."
                    : status == PackageInstaller.STATUS_FAILURE_CONFLICT || status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE
                        ? "Versionen kunde inte installeras över den här appen."
                        : "Det gick inte att installera" + (m != null ? ": " + m : "."));
                else if (installing == null) Toast.makeText(c, "Uppdateringen avbröts" + (m != null ? ": " + m : ""), Toast.LENGTH_LONG).show();
            }
        }
    }

    /**
     * Körs i den nya versionen direkt efter en uppdatering (MY_PACKAGE_REPLACED) och öppnar appen igen,
     * om uppdateringen gjordes av Updater de senaste 30 minuterna. Android stoppar ofta starter från
     * bakgrunden, så starten görs även via ett väckarklockelarm om en sekund (som får öppna aktiviteter).
     */
    public static class UpdatedReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context c, Intent intent) {
            if (!Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) return;
            long started = sp(c).getLong("installStarted", 0);
            sp(c).edit().remove("installStarted").apply();
            if (System.currentTimeMillis() - started > 30 * 60_000L) return;
            Intent launch = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
            if (launch == null) return;
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try { c.startActivity(launch); } catch (Exception ignored) {}
            try {
                android.app.AlarmManager am = c.getSystemService(android.app.AlarmManager.class);
                if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) return;
                PendingIntent pi = PendingIntent.getActivity(c, 7, launch, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                am.setAlarmClock(new android.app.AlarmManager.AlarmClockInfo(System.currentTimeMillis() + 1000, pi), pi);
            } catch (Exception e) {
                Log.w("RinksideUpdater", "Kunde inte starta om", e);
            }
        }
    }
}
