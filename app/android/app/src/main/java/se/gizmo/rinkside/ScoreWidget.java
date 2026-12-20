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
        if (ACTION_NAV.equals(i.getAction())) {
            int id = i.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1);
            RemoteViews rv = new RemoteViews(c.getPackageName(), R.layout.widget_stack);
            if (i.getBooleanExtra("next", true)) rv.showNext(R.id.w_stack); else rv.showPrevious(R.id.w_stack);
            if (id != -1) AppWidgetManager.getInstance(c).partiallyUpdateAppWidget(id, rv);
            return;
        }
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
        String id, away, home, state, venue = "", last, lastRaw, lastTeam, lastWhen;
        List<String> assists = new ArrayList<>();
        int as, hs, period, rem, asog = -1, hsog = -1;
        long start, changed;
        boolean playoff;

        boolean isLive() { return "live".equals(state) || "int".equals(state) || "ot".equals(state) || "so".equals(state); }

        JSONObject toJson() throws Exception {
            return new JSONObject().put("id", id).put("away", away).put("home", home).put("state", state).put("venue", venue)
                .put("last", last).put("lastRaw", lastRaw).put("assists", new JSONArray(assists)).put("lastTeam", lastTeam).put("lastWhen", lastWhen).put("as", as).put("hs", hs)
                .put("period", period).put("rem", rem).put("asog", asog).put("hsog", hsog).put("start", start)
                .put("changed", changed).put("playoff", playoff);
        }

        static Game fromJson(JSONObject o) {
            Game g = new Game();
            g.id = o.optString("id"); g.away = o.optString("away"); g.home = o.optString("home"); g.state = o.optString("state");
            g.venue = o.optString("venue"); g.last = o.optString("last", null); g.lastRaw = o.optString("lastRaw", null);
            JSONArray as = o.optJSONArray("assists");
            for (int i = 0; as != null && i < as.length(); i++) g.assists.add(as.optString(i)); g.lastTeam = o.optString("lastTeam", null);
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
                g.lastRaw = text(x, "name");
                g.lastTeam = text(x, "teamAbbrev");
                JSONArray asx = x.optJSONArray("assists");
                for (int k = 0; asx != null && k < asx.length(); k++) g.assists.add(text(asx.getJSONObject(k), "name"));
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
            Cfg cfg = Cfg.load(c);
            Roster r = cfg.matchup && cfg.first ? Roster.load(c) : new Roster();
            boolean ws = watchesSome(c);
            java.util.Map<Game, Integer> rank = new java.util.HashMap<>();
            for (Game g : live) rank.put(g, r.count(g) * 2 + (ws && Prefs.allowsLive(c, g.id, new String[] { g.away, g.home }) ? 1 : 0));
            live.sort((x, y) -> rank.get(y) - rank.get(x));
            return live;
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
            Cfg cfg = Cfg.load(c);
            Roster r = cfg.matchup && cfg.first ? Roster.load(c) : new Roster();
            int best = r.count(first);
            for (Game g : upcoming) if (g.start == first.start && r.count(g) > best) { first = g; best = r.count(g); }
            if (best == 0 && watchesSome(c)) for (Game g : upcoming) if (g.start == first.start && Prefs.allowsLive(c, g.id, new String[] { g.away, g.home })) { first = g; break; }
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

    // ---------- Utseende och matchup ----------
    /** Widgetinställningarna från appen (RinksidePlugin.setWidget). */
    static final class Cfg {
        String look = "glas";
        int clear = 40; // genomskinlighet 0–100
        boolean matchup = true, first = true, shots = true, swipe = true;

        static Cfg load(Context c) {
            Cfg k = new Cfg();
            try {
                JSONObject o = new JSONObject(Prefs.sp(c).getString("wcfg", "{}"));
                k.look = o.optString("look", k.look);
                k.clear = Math.max(0, Math.min(100, o.optInt("clear", k.clear)));
                k.matchup = o.optBoolean("matchup", true); k.first = o.optBoolean("first", true);
                k.shots = o.optBoolean("shots", true); k.swipe = o.optBoolean("swipe", true);
            } catch (Exception ignored) {}
            return k;
        }
        boolean light() { return "ljus".equals(look); }
    }

    /** Ligornas färger (som --pal-* i appen): ljus variant på mörkt kort, mörkare på ljust. */
    static int pal(String id, boolean light) {
        switch (id == null ? "" : id) {
            case "sky": return light ? 0xFF0369A1 : 0xFF7DD3FC;
            case "green": return light ? 0xFF15803D : 0xFF4ADE80;
            case "yellow": return light ? 0xFFA16207 : 0xFFFACC15;
            case "pink": return light ? 0xFFBE185D : 0xFFF472B6;
            case "violet": return light ? 0xFF6D28D9 : 0xFFA78BFA;
            case "red": return light ? 0xFFB91C1C : 0xFFF87171;
            case "teal": return light ? 0xFF0F766E : 0xFF2DD4BF;
            default: return light ? 0xFFC2410C : 0xFFFB923C;
        }
    }

    static final class Hit { boolean mine; String name, pal; }

    /** Matchup-spelarna (mitt lag och motståndaren i varje liga), kopplade på lag + initial + efternamn som i appen. */
    static final class Roster {
        final java.util.Map<String, List<Hit>> full = new java.util.HashMap<>(), last = new java.util.HashMap<>();
        final java.util.Map<String, List<Hit>> byTeam = new java.util.HashMap<>();

        static Roster load(Context c) {
            Roster r = new Roster();
            try {
                JSONArray a = new JSONArray(Prefs.sp(c).getString("wplayers", "[]"));
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    Hit h = new Hit();
                    h.mine = "me".equals(o.optString("s")); h.name = o.optString("n"); h.pal = o.optString("c");
                    String t = o.optString("t");
                    put(r.full, t + "|" + o.optString("i") + "|" + o.optString("l"), h);
                    put(r.last, t + "|" + o.optString("l"), h);
                    put(r.byTeam, t, h);
                }
            } catch (Exception ignored) {}
            return r;
        }
        static void put(java.util.Map<String, List<Hit>> m, String k, Hit h) { m.computeIfAbsent(k, x -> new ArrayList<>()).add(h); }

        static String norm(String s) {
            return java.text.Normalizer.normalize(s == null ? "" : s, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
        }

        /** "W. Nylander" på laget TOR -> spelaren i min matchup, eller null. */
        Hit lookup(String team, String name) {
            if (name == null || name.isEmpty() || full.isEmpty()) return null;
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^([A-Za-zÀ-ÿ])[A-Za-zÀ-ÿ.'-]*\\s+(.+)$").matcher(name.trim());
            String init = "", lst;
            if (m.find()) { init = norm(m.group(1)); lst = norm(m.group(2)); } else lst = norm(name);
            if (!init.isEmpty()) { List<Hit> h = full.get(team + "|" + init + "|" + lst); if (h != null) return h.get(0); }
            List<Hit> c = last.get(team + "|" + lst);
            if (c == null) return null;
            java.util.Set<String> names = new java.util.HashSet<>();
            for (Hit h : c) names.add(h.name);
            return names.size() == 1 && init.isEmpty() ? c.get(0) : null;
        }

        /** Matchup-spelarna i lagen som möts: [mina, motståndarens] */
        List<List<Hit>> inGame(Game g) {
            List<Hit> me = new ArrayList<>(), op = new ArrayList<>();
            for (String t : new String[] { g.away, g.home }) {
                List<Hit> l = byTeam.get(t);
                if (l != null) for (Hit h : l) (h.mine ? me : op).add(h);
            }
            List<List<Hit>> out = new ArrayList<>();
            out.add(me); out.add(op);
            return out;
        }

        int count(Game g) { List<List<Hit>> x = inGame(g); return x.get(0).size() * 2 + x.get(1).size(); }
    }

    // ---------- Ritning ----------
    static final int ORANGE = 0xFFFF8A00;

    /** Färgerna för ett kort i valt utseende */
    static final class Theme {
        int fg, sub, muted, dim;
        Theme(boolean light) {
            fg = light ? 0xFF14171C : 0xFFF2F4F7; sub = light ? 0xFF3F4650 : 0xFFD5D9E0;
            muted = light ? 0xFF59606C : 0xFFC3C7CF; dim = light ? 0xFF9AA0AA : 0xFF7D8594;
        }
    }

    static int alpha(int color, float a) { return (Math.round(Math.max(0, Math.min(1, a)) * 255) << 24) | (color & 0xFFFFFF); }

    static int blend(int a, int b, float t) {
        int r = Math.round(((a >> 16) & 255) * (1 - t) + ((b >> 16) & 255) * t);
        int g = Math.round(((a >> 8) & 255) * (1 - t) + ((b >> 8) & 255) * t);
        int bl = Math.round((a & 255) * (1 - t) + (b & 255) * t);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    static final boolean TINT = android.os.Build.VERSION.SDK_INT >= 31;

    /** Kortets bakgrund: glas, mörkt eller ljust; tonat i matchup-färgen när tint != 0 */
    static void background(RemoteViews v, Cfg cfg, int tint) {
        float t = cfg.clear / 100f;
        if (!TINT) { v.setInt(R.id.w_root, "setBackgroundResource", "glas".equals(cfg.look) ? R.drawable.w_glass : R.drawable.w_card); return; }
        int color;
        if ("glas".equals(cfg.look)) {
            v.setInt(R.id.w_root, "setBackgroundResource", R.drawable.w_glass);
            color = tint != 0 ? alpha(tint, (1 - 0.6f * t) * 1.1f) : alpha(0xFFFFFF, 1 - 0.75f * t);
        } else {
            v.setInt(R.id.w_root, "setBackgroundResource", R.drawable.w_solid);
            boolean light = cfg.light();
            int base = light ? 0xFFF8F9FB : 0xFF12151B;
            if (tint != 0) base = blend(base, tint, light ? 0.16f : 0.24f);
            color = alpha(base, 1 - 0.6f * t);
        }
        v.setColorStateList(R.id.w_root, "setBackgroundTintList", android.content.res.ColorStateList.valueOf(color));
    }

    static void pill(RemoteViews v, String text, int bg, int fg, int fallbackRes) {
        v.setTextViewText(R.id.w_pill, text);
        v.setTextColor(R.id.w_pill, fg);
        if (!TINT) { v.setInt(R.id.w_pill, "setBackgroundResource", fallbackRes); return; }
        v.setInt(R.id.w_pill, "setBackgroundResource", R.drawable.w_pill);
        v.setColorStateList(R.id.w_pill, "setBackgroundTintList", android.content.res.ColorStateList.valueOf(bg));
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

    static android.text.SpannableStringBuilder sb() { return new android.text.SpannableStringBuilder(); }

    static void add(android.text.SpannableStringBuilder b, String s, int color) {
        int st = b.length();
        b.append(s);
        if (color != 0) b.setSpan(new android.text.style.ForegroundColorSpan(color), st, b.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    static String lastName(String n) { int i = n == null ? -1 : n.indexOf(' '); return i > 0 ? n.substring(i + 1) : n; }

    /** "● Nylander, Marner   ● Suzuki" i respektive färg, eller null om ingen matchup-spelare spelar */
    static CharSequence players(Roster r, Game g, boolean light) {
        List<List<Hit>> x = r.inGame(g);
        if (x.get(0).isEmpty() && x.get(1).isEmpty()) return null;
        android.text.SpannableStringBuilder b = sb();
        for (List<Hit> side : x) {
            if (side.isEmpty()) continue;
            if (b.length() > 0) b.append("   ");
            int col = pal(side.get(0).pal, light);
            add(b, "● ", col);
            java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
            for (Hit h : side) names.add(lastName(h.name));
            add(b, android.text.TextUtils.join(", ", names), col);
        }
        return b;
    }

    static boolean fresh(Game g) {
        return !"pre".equals(g.state) && g.changed > 0 && System.currentTimeMillis() - g.changed < 120_000 && g.last != null;
    }

    static void render(Context c, List<Game> games) {
        AppWidgetManager m = AppWidgetManager.getInstance(c);
        Cfg cfg = Cfg.load(c);
        Roster r = cfg.matchup ? Roster.load(c) : new Roster();
        int nLive = 0;
        for (Game x : games) if (x.isLive()) nLive++;
        boolean stack = cfg.swipe && TINT && nLive > 1;
        for (int id : ids(c)) {
            try { m.updateAppWidget(id, stack ? stackViews(c, games, cfg, r, id) : views(c, games, cfg, r, m.getAppWidgetOptions(id))); }
            catch (Exception e) { Log.w(TAG, "Widgeten kunde inte ritas", e); }
        }
    }

    static final String ACTION_NAV = "se.gizmo.rinkside.WIDGET_NAV";

    /** Svepläget: en kortstapel med en pågående match per kort */
    static RemoteViews stackViews(Context c, List<Game> games, Cfg cfg, Roster r, int widgetId) {
        RemoteViews root = new RemoteViews(c.getPackageName(), R.layout.widget_stack);
        List<Game> live = new ArrayList<>();
        for (Game g : games) if (g.isLive()) live.add(g);
        android.widget.RemoteViews.RemoteCollectionItems.Builder b = new android.widget.RemoteViews.RemoteCollectionItems.Builder()
            .setHasStableIds(true).setViewTypeCount(1);
        int jump = -1;
        String jumped = Prefs.sp(c).getString("wjump", "");
        for (int i = 0; i < live.size(); i++) {
            Game g = live.get(i);
            long sid;
            try { sid = Long.parseLong(g.id); } catch (Exception e) { sid = i; }
            b.addItem(sid, card(c, g, cfg, r, i, live.size(), true, nLiveText(live.size())));
            String key = g.id + ":" + g.as + "-" + g.hs;
            if (jump < 0 && fresh(g) && !key.equals(jumped)) { jump = i; Prefs.sp(c).edit().putString("wjump", key).apply(); }
        }
        root.setRemoteAdapter(R.id.w_stack, b.build());
        root.setEmptyView(R.id.w_stack, R.id.s_empty);
        Intent open = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        root.setPendingIntentTemplate(R.id.w_stack, PendingIntent.getActivity(c, 5, open, PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        for (int k = 0; k < 2; k++) {
            Intent nav = new Intent(c, ScoreWidget.class).setAction(ACTION_NAV)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId).putExtra("next", k == 1);
            root.setOnClickPendingIntent(k == 1 ? R.id.s_next : R.id.s_prev,
                PendingIntent.getBroadcast(c, 100 + widgetId * 2 + k, nav, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        }
        if (cfg.light() && TINT) {
            for (int a : new int[] { R.id.s_prev, R.id.s_next }) {
                root.setColorStateList(a, "setBackgroundTintList", android.content.res.ColorStateList.valueOf(0x1F000000));
                root.setInt(a, "setColorFilter", 0xFF14171C);
            }
        }
        if (jump >= 0) root.setDisplayedChild(R.id.w_stack, jump);
        return root;
    }

    static String nLiveText(int n) { return n == 1 ? "1 match pågår" : n + " matcher pågår"; }

    /** Listläget: den första matchen stor, fler pågående som rader under om höjden räcker */
    static RemoteViews views(Context c, List<Game> games, Cfg cfg, Roster r, Bundle opts) {
        Theme th = new Theme(cfg.light());
        if (games.isEmpty()) {
            RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget_scores);
            openOnTap(c, v);
            background(v, cfg, 0);
            v.removeAllViews(R.id.w_more);
            v.setTextViewText(R.id.w_head, "NHL");
            v.setTextColor(R.id.w_brand, th.fg);
            for (int id : new int[] { R.id.w_main, R.id.w_line1, R.id.w_line2, R.id.w_more }) v.setViewVisibility(id, View.GONE);
            v.setViewVisibility(R.id.w_empty, View.VISIBLE);
            v.setTextColor(R.id.w_empty, th.muted);
            v.setTextViewText(R.id.w_empty, "Inga matcher just nu");
            return v;
        }
        int nLive = 0;
        for (Game x : games) if (x.isLive()) nLive++;
        RemoteViews v = card(c, games.get(0), cfg, r, 0, 1, false, nLive == 0 ? "Nästa match" : nLiveText(nLive));
        openOnTap(c, v);
        int h = opts != null ? opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0) : 0;
        int rows = Math.max(0, Math.min(MAX_ROWS, (h - 175) / 42));
        int shown = 0;
        for (int i = 1; i < games.size() && shown < rows; i++) {
            Game x = games.get(i);
            if (!x.isLive()) continue;
            RemoteViews row = new RemoteViews(c.getPackageName(), R.layout.widget_row);
            row.setImageViewBitmap(R.id.r_alogo, logo(c, x.away, cfg.light()));
            row.setImageViewBitmap(R.id.r_hlogo, logo(c, x.home, cfg.light()));
            row.setTextViewText(R.id.r_aabbr, x.away);
            row.setTextViewText(R.id.r_habbr, x.home);
            row.setTextViewText(R.id.r_ascore, String.valueOf(x.as));
            row.setTextViewText(R.id.r_hscore, String.valueOf(x.hs));
            android.text.SpannableStringBuilder cl = sb();
            add(cl, pillText(x), 0);
            List<List<Hit>> in = r.inGame(x);
            if (!in.get(0).isEmpty()) add(cl, "  ●", pal(in.get(0).get(0).pal, cfg.light()));
            if (!in.get(1).isEmpty()) add(cl, (in.get(0).isEmpty() ? "  " : "") + "●", pal(in.get(1).get(0).pal, cfg.light()));
            row.setTextViewText(R.id.r_clock, cl);
            row.setTextColor(R.id.r_clock, th.muted);
            for (int t : new int[] { R.id.r_aabbr, R.id.r_habbr, R.id.r_ascore, R.id.r_hscore }) row.setTextColor(t, th.fg);
            if (cfg.light() && TINT) row.setColorStateList(R.id.r_root, "setBackgroundTintList", android.content.res.ColorStateList.valueOf(0x0F000000));
            v.addView(R.id.w_more, row);
            shown++;
        }
        v.setViewVisibility(R.id.w_more, shown > 0 ? View.VISIBLE : View.GONE);
        return v;
    }

    static void openOnTap(Context c, RemoteViews v) {
        Intent open = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        v.setOnClickPendingIntent(R.id.w_root, PendingIntent.getActivity(c, 4, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
    }

    /** Ett matchkort. I svepläget (inStack) visar rubriken var i stapeln kortet ligger. */
    static RemoteViews card(Context c, Game g, Cfg cfg, Roster r, int idx, int total, boolean inStack, String head) {
        boolean light = cfg.light();
        Theme th = new Theme(light);
        RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget_scores);
        v.removeAllViews(R.id.w_more);
        v.setViewVisibility(R.id.w_more, View.GONE);
        v.setViewVisibility(R.id.w_empty, View.GONE);
        for (int id : new int[] { R.id.w_main, R.id.w_line1, R.id.w_line2 }) v.setViewVisibility(id, View.VISIBLE);
        if (inStack) v.setOnClickFillInIntent(R.id.w_root, new Intent());

        boolean pre = "pre".equals(g.state);
        boolean fresh = fresh(g);
        Hit scorer = fresh || g.last != null ? r.lookup(g.lastTeam, g.lastRaw) : null;
        List<Hit> assistHits = new ArrayList<>();
        for (String a : g.assists) assistHits.add(r.lookup(g.lastTeam, a));
        Hit goalHit = scorer;
        if (goalHit == null) for (Hit h : assistHits) if (h != null) { goalHit = h; break; }
        int goalCol = goalHit != null ? pal(goalHit.pal, light) : (light ? 0xFFEA7A00 : ORANGE);

        background(v, cfg, fresh && goalHit != null ? goalCol : 0);
        v.setTextColor(R.id.w_brand, th.fg);

        // Rubriken till höger: vem som gjorde mål, var i stapeln, eller antal matcher
        CharSequence hd;
        if (fresh && goalHit != null) {
            android.text.SpannableStringBuilder b = sb();
            add(b, goalHit.mine ? (scorer != null ? "Din spelare gjorde mål" : "Din spelare har assist") : (scorer != null ? "Motståndaren gjorde mål" : "Motståndaren har assist"), goalCol);
            hd = b;
        } else if (inStack && total > 1) {
            android.text.SpannableStringBuilder b = sb();
            for (int i = 0; i < total; i++) add(b, i == idx ? "━" : " • ", i == idx ? th.fg : th.dim);
            hd = b;
        } else hd = head;
        v.setTextViewText(R.id.w_head, hd);
        v.setTextColor(R.id.w_head, th.muted);
        if (inStack && TINT) v.setViewLayoutMargin(R.id.w_head, RemoteViews.MARGIN_END, 66f, android.util.TypedValue.COMPLEX_UNIT_DIP);

        v.setImageViewBitmap(R.id.w_alogo, logo(c, g.away, light));
        v.setImageViewBitmap(R.id.w_hlogo, logo(c, g.home, light));
        v.setTextViewText(R.id.w_aabbr, g.away);
        v.setTextViewText(R.id.w_habbr, g.home);
        v.setTextColor(R.id.w_aabbr, th.fg);
        v.setTextColor(R.id.w_habbr, th.fg);
        v.setTextViewText(R.id.w_ascore, pre ? "–" : String.valueOf(g.as));
        v.setTextViewText(R.id.w_hscore, pre ? "–" : String.valueOf(g.hs));
        boolean awayScored = fresh && g.away.equals(g.lastTeam);
        v.setTextColor(R.id.w_ascore, pre ? th.dim : awayScored ? goalCol : th.fg);
        v.setTextColor(R.id.w_hscore, pre ? th.dim : fresh && !awayScored ? goalCol : th.fg);

        // Pillen i mitten
        int pillFgOnColor = light ? 0xFFFFFFFF : 0xFF1A1208;
        if (fresh) pill(v, "MÅL", goalCol, pillFgOnColor, R.drawable.w_pill_goal);
        else if ("ot".equals(g.state) || "so".equals(g.state)) pill(v, pillText(g), light ? 0x260369A1 : 0x384FC3F7, light ? 0xFF0369A1 : 0xFFBFE8FB, R.drawable.w_pill_ot);
        else if (pre) pill(v, pillText(g), light ? 0x0F000000 : 0x1FFFFFFF, th.fg, R.drawable.w_pill_final);
        else pill(v, pillText(g), light ? 0x14000000 : 0x2EFFFFFF, th.fg, R.drawable.w_pill_live);
        String league = pre ? "NHL · " + dayLabel(g.start)
            : fresh ? pillText(g)
            : "int".equals(g.state) ? "efter " + LiveScore.periodLabel(g.period, g.playoff)
            : inStack && total > 1 ? (idx + 1) + " av " + total : "NHL";
        v.setTextViewText(R.id.w_league, league);
        v.setTextColor(R.id.w_league, th.muted);

        // Raderna under
        String sog = cfg.shots && g.asog >= 0 && g.hsog >= 0 ? "skott " + g.asog + "–" + g.hsog : null;
        String Sog = sog == null ? null : Character.toUpperCase(sog.charAt(0)) + sog.substring(1);
        CharSequence mu = cfg.matchup ? players(r, g, light) : null;
        android.text.SpannableStringBuilder l1 = sb();
        CharSequence l2;
        int l1col = th.fg;
        if (pre) { add(l1, "Nedsläpp " + pillText(g) + " · " + dayLabel(g.start).toLowerCase(Locale.ROOT), 0); l2 = mu != null ? mu : g.venue; }
        else if (fresh) {
            add(l1, "MÅL " + g.lastTeam + "! ", goalHit != null && scorer == null ? 0 : goalCol);
            add(l1, g.last, scorer != null ? goalCol : goalHit != null ? 0 : goalCol);
            l2 = assistLine(g, assistHits, light, th);
        } else if ("int".equals(g.state)) {
            add(l1, "Paus efter " + (g.period <= 3 ? LiveScore.periodLabel(g.period, g.playoff) : "förlängningen"), 0);
            l2 = mu != null ? mu : Sog;
        } else if (g.last != null) {
            add(l1, "Senast: ", 0);
            add(l1, g.last, scorer != null ? pal(scorer.pal, light) : 0);
            android.text.SpannableStringBuilder b = sb();
            add(b, g.lastWhen == null ? "" : g.lastWhen, 0);
            if (sog != null) add(b, " · " + sog, 0);
            l2 = b;
        } else { add(l1, "Inga mål än", 0); l2 = mu != null ? mu : Sog; }
        v.setTextViewText(R.id.w_line1, l1);
        v.setTextColor(R.id.w_line1, l1col);
        v.setTextViewText(R.id.w_line2, l2 == null ? "" : l2);
        v.setTextColor(R.id.w_line2, th.sub);
        v.setViewVisibility(R.id.w_line2, l2 == null || l2.length() == 0 ? View.GONE : View.VISIBLE);
        return v;
    }

    static CharSequence assistLine(Game g, List<Hit> hits, boolean light, Theme th) {
        android.text.SpannableStringBuilder b = sb();
        if (!g.assists.isEmpty()) {
            add(b, "Assist: ", 0);
            for (int i = 0; i < g.assists.size(); i++) {
                if (i > 0) add(b, ", ", 0);
                Hit h = hits.get(i);
                add(b, g.assists.get(i), h != null ? pal(h.pal, light) : 0);
            }
            add(b, " · ", 0);
        }
        add(b, g.lastWhen == null ? "" : g.lastWhen, 0);
        return b;
    }

    // ---------- Emblem ----------
    /** NHL:s emblem (mörk variant) som bild, sparat i appens filer; reserv: rutan i lagets färg. */
    static Bitmap logo(Context c, String team) { return logo(c, team, false); }

    /** light: NHL:s variant för ljus bakgrund */
    static Bitmap logo(Context c, String team, boolean light) {
        if (team == null || team.isEmpty()) return LiveScore.tile("");
        File dir = new File(c.getFilesDir(), "logos");
        String v = light ? "_light" : "_dark";
        File f = new File(dir, team + v + ".png");
        try {
            if (f.exists()) {
                Bitmap b = android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath());
                if (b != null) return b;
            }
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return LiveScore.tile(team);
            SVG svg = SVG.getFromString(get("https://assets.nhle.com/logos/nhl/svg/" + team + v + ".svg"));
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
