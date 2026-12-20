package se.gizmo.rinkside;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.RectF;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.RemoteViews;
import com.caverock.androidsvg.SVG;
import com.google.firebase.messaging.FirebaseMessaging;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Matchwidgeten (hemskärm och låsskärm), i samma stil som sportkortet i Now Bar-designen.
 * Visar pågående matcher; när ingen pågår, nästa match som startar.
 *
 * Data hämtas direkt från NHL (score/now, och schedule/now när dagens matcher är slut).
 * Uppdateras när en live-push kommer (PushService), med larm varje minut medan matcher pågår
 * (larmen väcker inte telefonen, de körs när skärmen tänds) och vid nästa matchstart.
 */
public class ScoreWidget extends AppWidgetProvider {
    static final String TAG = "RinksideWidget";
    static final String ACTION_REFRESH = "se.gizmo.rinkside.WIDGET_REFRESH";
    static final String TOPIC_LIVE = "live";
    private static final String NHL = "https://api-web.nhle.com/v1";
    private static final int MAX_ROWS = 4;
    private static final AtomicBoolean busy = new AtomicBoolean(false);
    private static volatile long lastFetch = 0;

    // ---------- Livscykel ----------
    @Override
    public void onUpdate(Context c, AppWidgetManager m, int[] ids) {
        renderCached(c);
        refresh(c, true, goAsync());
    }

    @Override
    public void onAppWidgetOptionsChanged(Context c, AppWidgetManager m, int id, Bundle opts) {
        renderCached(c);
    }

    @Override
    public void onEnabled(Context c) {
        // Widgeten följer live-ämnet även om notiserna för pågående matcher är av
        FirebaseMessaging.getInstance().subscribeToTopic(TOPIC_LIVE);
    }

    @Override
    public void onDisabled(Context c) {
        cancelAlarm(c);
        if (!Prefs.get(c).optBoolean("live", true)) FirebaseMessaging.getInstance().unsubscribeFromTopic(TOPIC_LIVE);
    }

    @Override
    public void onReceive(Context c, Intent i) {
        if (ACTION_REFRESH.equals(i.getAction())) { refresh(c, true, goAsync()); return; }
        super.onReceive(c, i);
    }

    static int[] ids(Context c) {
        return AppWidgetManager.getInstance(c).getAppWidgetIds(new ComponentName(c, ScoreWidget.class));
    }

    public static boolean present(Context c) { return ids(c).length > 0; }

    /** Från PushService när en live-push kommit: hämta nytt läge (högst var 15:e sekund). */
    public static void refreshSoon(Context c) {
        if (present(c)) refresh(c.getApplicationContext(), false, null);
    }

    static void refresh(Context ctx, boolean force, PendingResult pr) {
        Context c = ctx.getApplicationContext();
        if (!force && System.currentTimeMillis() - lastFetch < 15_000) { if (pr != null) pr.finish(); return; }
        if (!busy.compareAndSet(false, true)) { if (pr != null) pr.finish(); return; }
        new Thread(() -> {
            try {
                List<Game> games = fetch(c);
                lastFetch = System.currentTimeMillis();
                JSONArray arr = new JSONArray();
                for (Game g : games) arr.put(g.toJson());
                Prefs.sp(c).edit().putString("widget", arr.toString()).apply();
                render(c, games);
                schedule(c, games);
            } catch (Exception e) {
                Log.w(TAG, "Kunde inte uppdatera widgeten", e);
                schedule(c, cached(c));
            } finally {
                busy.set(false);
                if (pr != null) pr.finish();
            }
        }).start();
    }

    static void renderCached(Context c) { render(c, cached(c)); }

    static List<Game> cached(Context c) {
        List<Game> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(Prefs.sp(c).getString("widget", "[]"));
            for (int i = 0; i < a.length(); i++) out.add(Game.fromJson(a.getJSONObject(i)));
        } catch (Exception ignored) {}
        return out;
    }

    // ---------- Larm ----------
    static PendingIntent alarmIntent(Context c) {
        Intent i = new Intent(c, ScoreWidget.class).setAction(ACTION_REFRESH);
        return PendingIntent.getBroadcast(c, 3, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    static void cancelAlarm(Context c) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am != null) am.cancel(alarmIntent(c));
    }

    /** Medan matcher pågår: om en minut. Annars: vid nästa nedsläpp (högst sex timmar bort). */
    static void schedule(Context c, List<Game> games) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am == null || !present(c)) return;
        long now = System.currentTimeMillis(), at;
        boolean live = false;
        long next = Long.MAX_VALUE;
        for (Game g : games) {
            if (g.isLive()) live = true;
            else if ("pre".equals(g.state) && g.start > 0) next = Math.min(next, g.start);
        }
        if (live) at = now + 60_000;
        else at = Math.min(Math.max(next, now + 60_000), now + 6 * 3600_000L);
        try {
            // RTC (inte WAKEUP): körs när telefonen ändå är vaken, så batteriet sparas
            am.setExact(AlarmManager.RTC, at, alarmIntent(c));
        } catch (SecurityException e) {
            am.set(AlarmManager.RTC, at, alarmIntent(c));
        }
    }

    // ---------- Data ----------
    static final class Game {
        String id, away, home, state, venue = "", last, lastTeam, lastWhen;
        int as, hs, period, rem, asog = -1, hsog = -1;
        long start, changed;
        boolean playoff;

        boolean isLive() { return "live".equals(state) || "int".equals(state) || "ot".equals(state) || "so".equals(state); }

        JSONObject toJson() throws Exception {
            return new JSONObject().put("id", id).put("away", away).put("home", home).put("state", state).put("venue", venue)
                .put("last", last).put("lastTeam", lastTeam).put("lastWhen", lastWhen).put("as", as).put("hs", hs)
                .put("period", period).put("rem", rem).put("asog", asog).put("hsog", hsog).put("start", start)
                .put("changed", changed).put("playoff", playoff);
        }

        static Game fromJson(JSONObject o) {
            Game g = new Game();
            g.id = o.optString("id"); g.away = o.optString("away"); g.home = o.optString("home"); g.state = o.optString("state");
            g.venue = o.optString("venue"); g.last = o.optString("last", null); g.lastTeam = o.optString("lastTeam", null);
            g.lastWhen = o.optString("lastWhen", null); g.as = o.optInt("as"); g.hs = o.optInt("hs"); g.period = o.optInt("period");
            g.rem = o.optInt("rem"); g.asog = o.optInt("asog", -1); g.hsog = o.optInt("hsog", -1); g.start = o.optLong("start");
            g.changed = o.optLong("changed"); g.playoff = o.optBoolean("playoff");
            return g;
        }
    }

    static String get(String url) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(10000);
        con.setReadTimeout(15000);
        con.setRequestProperty("User-Agent", "Rinkside-widget");
        try (InputStream in = con.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString(StandardCharsets.UTF_8.name());
        } finally {
            con.disconnect();
        }
    }

    static long parseUtc(String s) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            return f.parse(s).getTime();
        } catch (Exception e) { return 0; }
    }

    static String text(JSONObject o, String k) {
        Object v = o.opt(k);
        if (v instanceof JSONObject) return ((JSONObject) v).optString("default", "");
        return v == null ? "" : String.valueOf(v);
    }

    static String state(JSONObject g) {
        String s = g.optString("gameState");
        if ("FINAL".equals(s) || "OFF".equals(s)) return "final";
        if (!"LIVE".equals(s) && !"CRIT".equals(s)) return "pre";
        String type = g.optJSONObject("periodDescriptor") != null ? g.optJSONObject("periodDescriptor").optString("periodType") : "REG";
        if ("SO".equals(type)) return "so";
        JSONObject clock = g.optJSONObject("clock");
        if (clock != null && clock.optBoolean("inIntermission")) return "int";
        return "OT".equals(type) ? "ot" : "live";
    }

    /** Pågående matcher (bevakade först), annars nästa som startar. */
    static List<Game> fetch(Context c) throws Exception {
        JSONArray games = new JSONObject(get(NHL + "/score/now")).optJSONArray("games");
        JSONObject prevScores;
        try { prevScores = new JSONObject(Prefs.sp(c).getString("wscore", "{}")); } catch (Exception e) { prevScores = new JSONObject(); }
        JSONObject nextScores = new JSONObject();
        long now = System.currentTimeMillis();
        List<Game> live = new ArrayList<>(), upcoming = new ArrayList<>();
        for (int i = 0; games != null && i < games.length(); i++) {
            JSONObject o = games.getJSONObject(i);
            Game g = new Game();
            g.id = o.optString("id");
            JSONObject a = o.optJSONObject("awayTeam"), h = o.optJSONObject("homeTeam");
            if (a == null || h == null) continue;
            g.away = a.optString("abbrev"); g.home = h.optString("abbrev");
            g.as = a.optInt("score"); g.hs = h.optInt("score");
            g.asog = a.optInt("sog", -1); g.hsog = h.optInt("sog", -1);
            g.state = state(o);
            g.start = parseUtc(o.optString("startTimeUTC"));
            g.venue = text(o, "venue");
            g.playoff = o.optInt("gameType") == 3;
            JSONObject pd = o.optJSONObject("periodDescriptor");
            g.period = pd != null ? pd.optInt("number", o.optInt("period")) : o.optInt("period");
            JSONObject clock = o.optJSONObject("clock");
            g.rem = clock != null ? clock.optInt("secondsRemaining") : 0;
            JSONArray goals = o.optJSONArray("goals");
            if (goals != null && goals.length() > 0) {
                JSONObject x = goals.getJSONObject(goals.length() - 1);
                int n = x.optInt("goalsToDate");
                g.last = text(x, "name") + (n > 0 ? " (" + n + ")" : "");
                g.lastTeam = text(x, "teamAbbrev");
                JSONObject xp = x.optJSONObject("periodDescriptor");
                g.lastWhen = periodText(xp != null ? xp.optInt("number") : x.optInt("period"), xp != null ? xp.optString("periodType") : "REG", x.optString("timeInPeriod"));
            }
            // När ändrades ställningen senast? (målet lyfts fram en stund i widgeten)
            String sc = g.as + "-" + g.hs;
            JSONObject prev = prevScores.optJSONObject(g.id);
            g.changed = prev == null ? 0 : sc.equals(prev.optString("s")) ? prev.optLong("t") : now;
            nextScores.put(g.id, new JSONObject().put("s", sc).put("t", g.changed));
            if (g.isLive()) live.add(g);
            else if ("pre".equals(g.state) && g.start > now - 3600_000L) upcoming.add(g);
        }
        Prefs.sp(c).edit().putString("wscore", nextScores.toString()).apply();
        if (!live.isEmpty()) {
            List<Game> watched = new ArrayList<>(), rest = new ArrayList<>();
            for (Game g : live) (Prefs.allowsLive(c, g.id, new String[] { g.away, g.home }) && watchesSome(c) ? watched : rest).add(g);
            watched.addAll(rest);
            return watched;
        }
        if (upcoming.isEmpty()) {
            // Dagens matcher är slut: leta i veckans schema
            JSONArray week = new JSONObject(get(NHL + "/schedule/now")).optJSONArray("gameWeek");
            for (int d = 0; week != null && d < week.length() && upcoming.isEmpty(); d++) {
                JSONArray gs = week.getJSONObject(d).optJSONArray("games");
                for (int i = 0; gs != null && i < gs.length(); i++) {
                    JSONObject o = gs.getJSONObject(i);
                    long st = parseUtc(o.optString("startTimeUTC"));
                    if (st < now || !"pre".equals(state(o))) continue;
                    Game g = new Game();
                    g.id = o.optString("id"); g.state = "pre"; g.start = st; g.venue = text(o, "venue");
                    g.away = o.optJSONObject("awayTeam").optString("abbrev"); g.home = o.optJSONObject("homeTeam").optString("abbrev");
                    upcoming.add(g);
                }
            }
        }
        upcoming.sort((x, y) -> Long.compare(x.start, y.start));
        // Bevakade lag först bland de som startar samtidigt som den första
        List<Game> out = new ArrayList<>();
        if (!upcoming.isEmpty()) {
            Game first = upcoming.get(0);
            if (watchesSome(c)) for (Game g : upcoming) if (g.start == first.start && Prefs.allowsLive(c, g.id, new String[] { g.away, g.home })) { first = g; break; }
            out.add(first);
        }
        return out;
    }

    /** Har användaren valt lag eller matcher (annars är alla lika bevakade)? */
    static boolean watchesSome(Context c) {
        JSONObject p = Prefs.get(c);
        JSONArray t = p.optJSONArray("teams"), g = p.optJSONArray("games");
        return (t != null && t.length() > 0) || (g != null && g.length() > 0);
    }

    static final String[] ORD = { "", "första", "andra", "tredje", "fjärde", "femte" };

    static String periodText(int n, String type, String time) {
        if ("SO".equals(type)) return "Straffläggning";
        String t = time == null ? "" : time.replaceFirst("^0(\\d)", "$1");
        if ("OT".equals(type)) { int k = n - 3; return t + " i " + (k > 1 ? (k < ORD.length ? ORD[k] : k + ":e") + " " : "") + "förlängningen"; }
        return t + " i " + (n < ORD.length ? ORD[n] : n + ":e") + " perioden";
    }

    // ---------- Ritning ----------
    static final int WHITE = 0xFFF2F4F7, DIM = 0xFF7D8594, ORANGE = 0xFFFF8A00, ICE = 0xFFBFE8FB, MUTED = 0xFFC3C7CF;

    static void render(Context c, List<Game> games) {
        AppWidgetManager m = AppWidgetManager.getInstance(c);
        for (int id : ids(c)) {
            try { m.updateAppWidget(id, views(c, games, m.getAppWidgetOptions(id))); }
            catch (Exception e) { Log.w(TAG, "Widgeten kunde inte ritas", e); }
        }
    }

    static String pillText(Game g) {
        switch (g.state) {
            case "int": return "Paus";
            case "so": return "Straffar";
            case "ot": return LiveScore.periodLabel(g.period, g.playoff) + " · " + LiveScore.clock(g.rem);
            case "pre": return new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(g.start));
            default: return "P" + g.period + " · " + LiveScore.clock(g.rem);
        }
    }

    /** "I kväll", "I natt", "I morgon", "Tis 22/12" */
    static String dayLabel(long start) {
        Calendar now = Calendar.getInstance(), s = Calendar.getInstance();
        s.setTimeInMillis(start);
        Calendar a = (Calendar) now.clone(), b = (Calendar) s.clone();
        for (Calendar x : new Calendar[] { a, b }) { x.set(Calendar.HOUR_OF_DAY, 0); x.set(Calendar.MINUTE, 0); x.set(Calendar.SECOND, 0); x.set(Calendar.MILLISECOND, 0); }
        long days = Math.round((b.getTimeInMillis() - a.getTimeInMillis()) / 86_400_000.0);
        int hour = s.get(Calendar.HOUR_OF_DAY);
        if (days == 0) return hour >= 17 ? "I kväll" : hour < 7 ? "I natt" : "I dag";
        if (days == 1 && hour < 7) return "I natt";
        if (days == 1) return "I morgon";
        String w = new SimpleDateFormat("EEE d/M", new Locale("sv", "SE")).format(s.getTime());
        return Character.toUpperCase(w.charAt(0)) + w.substring(1);
    }

    static RemoteViews views(Context c, List<Game> games, Bundle opts) {
        RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget_scores);
        Intent open = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        v.setOnClickPendingIntent(R.id.w_root, PendingIntent.getActivity(c, 4, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        v.removeAllViews(R.id.w_more);

        if (games.isEmpty()) {
            v.setTextViewText(R.id.w_head, "NHL");
            for (int id : new int[] { R.id.w_main, R.id.w_line1, R.id.w_line2 }) v.setViewVisibility(id, View.GONE);
            v.setViewVisibility(R.id.w_empty, View.VISIBLE);
            v.setTextViewText(R.id.w_empty, "Inga matcher just nu");
            return v;
        }
        v.setViewVisibility(R.id.w_empty, View.GONE);
        for (int id : new int[] { R.id.w_main, R.id.w_line1, R.id.w_line2 }) v.setViewVisibility(id, View.VISIBLE);

        Game g = games.get(0);
        int nLive = 0;
        for (Game x : games) if (x.isLive()) nLive++;
        v.setTextViewText(R.id.w_head, nLive == 0 ? "Nästa match" : nLive == 1 ? "1 match pågår" : nLive + " matcher pågår");

        boolean pre = "pre".equals(g.state);
        boolean fresh = !pre && g.changed > 0 && System.currentTimeMillis() - g.changed < 120_000 && g.last != null;
        v.setImageViewBitmap(R.id.w_alogo, logo(c, g.away));
        v.setImageViewBitmap(R.id.w_hlogo, logo(c, g.home));
        v.setTextViewText(R.id.w_aabbr, g.away);
        v.setTextViewText(R.id.w_habbr, g.home);
        v.setTextViewText(R.id.w_ascore, pre ? "–" : String.valueOf(g.as));
        v.setTextViewText(R.id.w_hscore, pre ? "–" : String.valueOf(g.hs));
        boolean awayScored = fresh && g.away.equals(g.lastTeam);
        v.setTextColor(R.id.w_ascore, pre ? DIM : awayScored ? ORANGE : WHITE);
        v.setTextColor(R.id.w_hscore, pre ? DIM : fresh && !awayScored ? ORANGE : WHITE);

        int pillBg = R.drawable.w_pill_live, pillFg = WHITE;
        String pill = pillText(g);
        if (fresh) { pill = "MÅL"; pillBg = R.drawable.w_pill_goal; pillFg = 0xFF1A1208; }
        else if ("ot".equals(g.state) || "so".equals(g.state)) { pillBg = R.drawable.w_pill_ot; pillFg = ICE; }
        v.setTextViewText(R.id.w_pill, pill);
        v.setInt(R.id.w_pill, "setBackgroundResource", pillBg);
        v.setTextColor(R.id.w_pill, pillFg);
        v.setTextViewText(R.id.w_league, pre ? "NHL · " + dayLabel(g.start) : "int".equals(g.state) ? "NHL · efter " + LiveScore.periodLabel(g.period, g.playoff) : "NHL");

        String l1, l2;
        String sog = g.asog >= 0 && g.hsog >= 0 ? "skott " + g.asog + "–" + g.hsog : null;
        if (pre) { l1 = "Nedsläpp " + pillText(g) + " · " + dayLabel(g.start).toLowerCase(Locale.ROOT); l2 = g.venue; }
        else if (fresh) { l1 = "MÅL " + g.lastTeam + "! " + g.last; l2 = g.lastWhen; }
        else if ("int".equals(g.state)) { l1 = "Paus efter " + (g.period <= 3 ? LiveScore.periodLabel(g.period, g.playoff) : "förlängningen"); l2 = sog != null ? Character.toUpperCase(sog.charAt(0)) + sog.substring(1) : ""; }
        else if (g.last != null) { l1 = "Senast: " + g.last; l2 = g.lastWhen + (sog != null ? " · " + sog : ""); }
        else { l1 = "Inga mål än"; l2 = sog != null ? Character.toUpperCase(sog.charAt(0)) + sog.substring(1) : ""; }
        v.setTextViewText(R.id.w_line1, l1);
        v.setTextColor(R.id.w_line1, fresh ? ORANGE : WHITE);
        v.setTextViewText(R.id.w_line2, l2 == null ? "" : l2);
        v.setViewVisibility(R.id.w_line2, l2 == null || l2.isEmpty() ? View.GONE : View.VISIBLE);

        // Fler pågående matcher som rader, så många som får plats på höjden
        int h = opts != null ? opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0) : 0;
        int rows = Math.max(0, Math.min(MAX_ROWS, (h - 175) / 42));
        int shown = 0;
        for (int i = 1; i < games.size() && shown < rows; i++) {
            Game x = games.get(i);
            if (!x.isLive()) continue;
            RemoteViews r = new RemoteViews(c.getPackageName(), R.layout.widget_row);
            r.setImageViewBitmap(R.id.r_alogo, logo(c, x.away));
            r.setImageViewBitmap(R.id.r_hlogo, logo(c, x.home));
            r.setTextViewText(R.id.r_aabbr, x.away);
            r.setTextViewText(R.id.r_habbr, x.home);
            r.setTextViewText(R.id.r_ascore, String.valueOf(x.as));
            r.setTextViewText(R.id.r_hscore, String.valueOf(x.hs));
            r.setTextViewText(R.id.r_clock, pillText(x));
            v.addView(R.id.w_more, r);
            shown++;
        }
        v.setViewVisibility(R.id.w_more, shown > 0 ? View.VISIBLE : View.GONE);
        return v;
    }

    // ---------- Emblem ----------
    /** NHL:s emblem (mörk variant) som bild, sparat i appens filer; reserv: rutan i lagets färg. */
    static Bitmap logo(Context c, String team) {
        if (team == null || team.isEmpty()) return LiveScore.tile("");
        File dir = new File(c.getFilesDir(), "logos");
        File f = new File(dir, team + "_dark.png");
        try {
            if (f.exists()) {
                Bitmap b = android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath());
                if (b != null) return b;
            }
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return LiveScore.tile(team);
            SVG svg = SVG.getFromString(get("https://assets.nhle.com/logos/nhl/svg/" + team + "_dark.svg"));
            int s = 144;
            Bitmap b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
            svg.renderToCanvas(new Canvas(b), new RectF(0, 0, s, s));
            dir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(f)) { b.compress(Bitmap.CompressFormat.PNG, 100, out); }
            return b;
        } catch (Exception e) {
            Log.w(TAG, "Emblemet för " + team + " kunde inte hämtas", e);
            return LiveScore.tile(team);
        }
    }
}
