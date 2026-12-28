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
    // När en hämtning startade (0 = ingen); en som hängt sig spärrar högst en minut
    private static final java.util.concurrent.atomic.AtomicLong busy = new java.util.concurrent.atomic.AtomicLong(0);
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
            // Kortet som visas sparas per widget och hela widgeten ritas om (fungerar med storleksvarianterna)
            int id = i.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1);
            android.content.SharedPreferences sp = Prefs.sp(c);
            sp.edit().putInt("wnav" + id, sp.getInt("wnav" + id, 0) + (i.getBooleanExtra("next", true) ? 1 : -1)).apply();
            PendingResult pr = goAsync();
            new Thread(() -> { try { renderCached(c); } finally { pr.finish(); } }).start();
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
        long now0 = System.currentTimeMillis(), was = busy.get();
        if ((was != 0 && now0 - was < 60_000) || !busy.compareAndSet(was, now0)) { if (pr != null) pr.finish(); return; }
        new Thread(() -> {
            try {
                refreshStandings(c);
                refreshPlayers(c);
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
                busy.set(0);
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
        String id, away, home, state, venue = "", last, lastRaw, lastTeam, lastWhen, lastShort;
        List<String> assists = new ArrayList<>();
        int as, hs, period, rem, asog = -1, hsog = -1;
        long start, changed;
        boolean playoff;

        boolean isLive() { return "live".equals(state) || "int".equals(state) || "ot".equals(state) || "so".equals(state); }

        JSONObject toJson() throws Exception {
            return new JSONObject().put("id", id).put("away", away).put("home", home).put("state", state).put("venue", venue)
                .put("last", last).put("lastRaw", lastRaw).put("assists", new JSONArray(assists)).put("lastTeam", lastTeam).put("lastShort", lastShort).put("lastWhen", lastWhen).put("as", as).put("hs", hs)
                .put("period", period).put("rem", rem).put("asog", asog).put("hsog", hsog).put("start", start)
                .put("changed", changed).put("playoff", playoff);
        }

        static Game fromJson(JSONObject o) {
            Game g = new Game();
            g.id = o.optString("id"); g.away = o.optString("away"); g.home = o.optString("home"); g.state = o.optString("state");
            g.venue = o.optString("venue"); g.last = o.optString("last", null); g.lastRaw = o.optString("lastRaw", null); g.lastShort = o.optString("lastShort", null);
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
                {
                    int pn = xp != null ? xp.optInt("number") : x.optInt("period");
                    String pt = xp != null ? xp.optString("periodType") : "REG";
                    String tm = x.optString("timeInPeriod").replaceFirst("^0(\\d)", "$1");
                    g.lastShort = "SO".equals(pt) ? "straffar" : tm + ("OT".equals(pt) ? " ÖT" : " P" + pn);
                }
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
            // Kvällens kommande matcher efter de pågående, så att man kan bläddra till dem också
            upcoming.sort((x, y) -> Long.compare(x.start, y.start));
            for (Game g : upcoming) if (g.start < now + 12 * 3600_000L && live.size() < 12) live.add(g);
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
            // Resten av kvällens matcher att bläddra till: i starttid, flest matchup-spelare först vid samma tid
            List<Game> rest = new ArrayList<>();
            for (Game g : upcoming) if (g != first && g.start < first.start + 12 * 3600_000L) rest.add(g);
            rest.sort((x, y) -> x.start != y.start ? Long.compare(x.start, y.start) : r.count(y) - r.count(x));
            for (Game g : rest) if (out.size() < 12) out.add(g);
        }
        return out;
    }

    /** Säsongsfacit per lag från NHL:s tabell, högst var tredje timme: "TOR" -> "35-27-8-4" (matcher-vinster-förluster-vinster efter förlängning) */
    static void refreshStandings(Context c) {
        if (System.currentTimeMillis() - Prefs.sp(c).getLong("wstandAt", 0) < 3 * 3600_000L) return;
        try {
            JSONArray st = new JSONObject(get(NHL + "/standings/now")).optJSONArray("standings");
            JSONObject out = new JSONObject();
            for (int i = 0; st != null && i < st.length(); i++) {
                JSONObject t = st.getJSONObject(i);
                int w = t.optInt("wins"), gp = t.optInt("gamesPlayed");
                int l = t.optInt("losses") + t.optInt("otLosses");
                int otw = w - t.optInt("regulationWins");
                out.put(text(t, "teamAbbrev"), gp + "-" + w + "-" + l + "-" + otw);
            }
            Prefs.sp(c).edit().putString("wstand", out.toString()).putLong("wstandAt", System.currentTimeMillis()).apply();
        } catch (Exception e) { Log.w(TAG, "Tabellen kunde inte hämtas", e); }
    }

    private static final String API = "https://nhl-live-dashboard.vercel.app/api/league?yahoo=";

    /**
     * Veckans matchup (mitt lag och motståndaren) i varje liga, högst var 25:e minut. Appen skickar också
     * spelarna när den är öppen, men veckan byts på måndagen oavsett om appen öppnas eller inte.
     * Går en liga inte att hämta behålls dess gamla spelare och ett nytt försök görs efter några minuter.
     */
    static synchronized void refreshPlayers(Context c) {
        android.content.SharedPreferences sp = Prefs.sp(c);
        long now = System.currentTimeMillis();
        if (now - sp.getLong("wplayersAt", 0) < 25 * 60_000L) return;
        try {
            JSONArray leagues = new JSONArray(sp.getString("wleagues", "[]"));
            if (leagues.length() == 0) return;
            JSONArray old = new JSONArray(sp.getString("wplayers", "[]")), out = new JSONArray();
            boolean failed = false;
            for (int i = 0; i < leagues.length(); i++) {
                JSONObject l = leagues.getJSONObject(i);
                String id = l.getString("id"), team = l.getString("team");
                try {
                    JSONArray mus = new JSONObject(get(API + id)).getJSONArray("matchups");
                    String opp = null;
                    for (int k = 0; k < mus.length() && opp == null; k++) {
                        JSONArray t = mus.getJSONObject(k).getJSONArray("teams");
                        String a = t.getJSONObject(0).optString("id"), b = t.getJSONObject(1).optString("id");
                        if (a.equals(team)) opp = b; else if (b.equals(team)) opp = a;
                    }
                    if (opp == null) continue; // laget har ingen matchup den här veckan
                    JSONArray me = new JSONObject(get(API + id + "&team=" + team)).getJSONArray("players");
                    JSONArray them = new JSONObject(get(API + id + "&team=" + opp)).getJSONArray("players");
                    addPlayers(out, me, "me", l.optString("me"), id);
                    addPlayers(out, them, "opp", l.optString("opp"), id);
                    Log.i(TAG, "Veckans matchup hämtad: liga " + id + ", lag " + team + " mot " + opp + ", " + me.length() + "+" + them.length() + " spelare");
                } catch (Exception e) {
                    Log.w(TAG, "Matchupen i liga " + id + " kunde inte hämtas", e);
                    failed = true;
                    for (int k = 0; k < old.length(); k++) {
                        String g = old.getJSONObject(k).optString("g");
                        if (g.equals(id) || (g.isEmpty() && i == 0)) out.put(old.getJSONObject(k));
                    }
                }
            }
            // Ändrades ligorna under tiden (i appen) gäller de nya: hämtas vid nästa uppdatering
            if (!leagues.toString().equals(new JSONArray(sp.getString("wleagues", "[]")).toString())) return;
            sp.edit().putString("wplayers", out.toString()).putLong("wplayersAt", failed ? now - 22 * 60_000L : now).apply();
        } catch (Exception e) { Log.w(TAG, "Matchup-spelarna kunde inte uppdateras", e); }
    }

    /** Samma form som widgetPlayers i native.js: lag, initial, efternamn, sida, färg, namn och liga. */
    static void addPlayers(JSONArray out, JSONArray ps, String side, String color, String league) throws Exception {
        for (int i = 0; i < ps.length(); i++) {
            JSONObject p = ps.getJSONObject(i);
            String name = p.optString("name").trim();
            java.util.regex.Matcher m = NAME.matcher(name);
            boolean full = m.find();
            String last = Roster.norm(full ? m.group(2) : name);
            if (last.isEmpty()) continue;
            out.put(new JSONObject().put("t", abbr(p.optString("team"))).put("i", full ? Roster.norm(m.group(1)) : "").put("l", last)
                .put("s", side).put("c", color).put("n", name).put("g", league));
        }
    }

    /** Yahoos lagförkortningar -> NHL:s (samma tabell som ABBR i marks.js) */
    static String abbr(String a) {
        String u = a.toUpperCase(Locale.ROOT);
        switch (u) {
            case "NJ": return "NJD";
            case "TB": return "TBL";
            case "LA": return "LAK";
            case "SJ": return "SJS";
            case "UTAH": case "UTH": return "UTA";
            case "WAS": return "WSH";
            case "MON": return "MTL";
            case "CLS": case "CLB": return "CBJ";
            case "LV": case "VEG": case "VGS": return "VGK";
            case "NAS": return "NSH";
            case "CAL": return "CGY";
            case "WIN": return "WPG";
            default: return u;
        }
    }

    private static final java.util.regex.Pattern NAME = java.util.regex.Pattern.compile("^([A-Za-zÀ-ÿ])[A-Za-zÀ-ÿ.'-]*\\s+(.+)$");

    static JSONObject standings(Context c) {
        try { return new JSONObject(Prefs.sp(c).getString("wstand", "{}")); } catch (Exception e) { return new JSONObject(); }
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

    // ---------- Ritning (v2) ----------
    static final int ORANGE = 0xFFFF8A00, LIVE_RED = 0xFFFF453A;
    static final boolean TINT = android.os.Build.VERSION.SDK_INT >= 31;
    static final int COMPACT = 0, MEDIUM = 1, LARGE = 2;

    /** Färgerna för ett kort i valt utseende */
    static final class Theme {
        int fg, sub, muted, dim, chip, foot;
        Theme(boolean light) {
            fg = light ? 0xFF14171C : 0xFFF4F5F7; sub = light ? 0xFF3F4650 : 0xFFD5D9E0;
            muted = light ? 0xFF59606C : 0xFFA9AFBA; dim = light ? 0xFF9AA0AA : 0xFF6E7583;
            chip = light ? 0x14000000 : 0x1EFFFFFF; foot = light ? 0x0F000000 : 0x17FFFFFF;
        }
    }

    static int alpha(int color, float a) { return (Math.round(Math.max(0, Math.min(1, a)) * 255) << 24) | (color & 0xFFFFFF); }

    static android.content.res.ColorStateList csl(int c) { return android.content.res.ColorStateList.valueOf(c); }

    /** Bakgrund: rökglas, mörkt eller ljust, med glöd i matchup-färgen vid mål (glow != 0) */
    static void background(RemoteViews v, Cfg cfg, int glow) {
        float t = cfg.clear / 100f;
        if ("glas".equals(cfg.look)) {
            v.setImageViewResource(R.id.w_bg, R.drawable.w_glass2);
            v.setInt(R.id.w_bg, "setImageAlpha", Math.round(255 * (1 - 0.65f * t)));
        } else {
            v.setImageViewResource(R.id.w_bg, R.drawable.w_solid2);
            v.setInt(R.id.w_bg, "setColorFilter", cfg.light() ? 0xFFF8F9FB : 0xFF14171D);
            v.setInt(R.id.w_bg, "setImageAlpha", Math.round(255 * (1 - 0.6f * t)));
        }
        v.setViewVisibility(R.id.w_glow, glow != 0 ? View.VISIBLE : View.GONE);
        if (glow != 0) {
            v.setInt(R.id.w_glow, "setColorFilter", glow);
            v.setInt(R.id.w_glow, "setImageAlpha", cfg.light() ? 120 : 200);
        }
    }

    static void pill(RemoteViews v, CharSequence text, int bg, int fg, int fallbackRes) {
        v.setTextViewText(R.id.w_pill, text);
        v.setTextColor(R.id.w_pill, fg);
        if (!TINT) { v.setInt(R.id.w_pill, "setBackgroundResource", fallbackRes); return; }
        v.setInt(R.id.w_pill, "setBackgroundResource", R.drawable.w_pill);
        v.setColorStateList(R.id.w_pill, "setBackgroundTintList", csl(bg));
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

    static void add(android.text.SpannableStringBuilder b, String s, int color) { add(b, s, color, false, 1f); }

    static void add(android.text.SpannableStringBuilder b, String s, int color, boolean bold, float size) {
        int st = b.length();
        b.append(s);
        int f = android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE;
        if (color != 0) b.setSpan(new android.text.style.ForegroundColorSpan(color), st, b.length(), f);
        if (bold) b.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), st, b.length(), f);
        if (size != 1f) b.setSpan(new android.text.style.RelativeSizeSpan(size), st, b.length(), f);
    }

    static String lastName(String n) { int i = n == null ? -1 : n.indexOf(' '); return i > 0 ? n.substring(i + 1) : n; }

    /** "● Hintz, Scheifele +2  ● Harley" i respektive färg, eller null om ingen matchup-spelare spelar */
    static CharSequence players(Roster r, Game g, boolean light, int max) {
        List<List<Hit>> x = r.inGame(g);
        if (x.get(0).isEmpty() && x.get(1).isEmpty()) return null;
        android.text.SpannableStringBuilder b = sb();
        for (List<Hit> side : x) {
            if (side.isEmpty()) continue;
            if (b.length() > 0) b.append("   ");
            int col = pal(side.get(0).pal, light);
            java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
            for (Hit h : side) names.add(lastName(h.name));
            List<String> l = new ArrayList<>(names);
            String txt = l.size() > max ? android.text.TextUtils.join(", ", l.subList(0, max)) + " +" + (l.size() - max) : android.text.TextUtils.join(", ", l);
            txt = "● " + txt;
            // Hårda mellanslag inom en sida, så att en radbrytning hamnar mellan
            // mina spelare och motståndarens. En sida som ensam är för lång får
            // vanliga mellanslag kvar och kan brytas där det behövs.
            if (txt.length() <= 52) txt = txt.replace(' ', '\u00A0').replace('-', '\u2011');
            add(b, txt, col);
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
        for (int id : ids(c)) {
            try {
                RemoteViews v;
                if (TINT) {
                    java.util.Map<android.util.SizeF, RemoteViews> map = new java.util.HashMap<>();
                    map.put(new android.util.SizeF(160f, 60f), build(c, games, cfg, r, COMPACT, id));
                    map.put(new android.util.SizeF(160f, 185f), build(c, games, cfg, r, MEDIUM, id));
                    map.put(new android.util.SizeF(160f, 290f), build(c, games, cfg, r, LARGE, id));
                    v = new RemoteViews(map);
                } else v = build(c, games, cfg, r, MEDIUM, id);
                m.updateAppWidget(id, v);
            } catch (Exception e) { Log.w(TAG, "Widgeten kunde inte ritas", e); }
        }
    }

    static final String ACTION_NAV = "se.gizmo.rinkside.WIDGET_NAV";

    static RemoteViews build(Context c, List<Game> games, Cfg cfg, Roster r, int size, int widgetId) {
        if (cfg.swipe && TINT && games.size() > 1) return stackViews(c, games, cfg, r, size, widgetId);
        return single(c, games, cfg, r, size);
    }

    /** Svepläget: en kortstapel med en pågående match per kort */
    static RemoteViews stackViews(Context c, List<Game> live, Cfg cfg, Roster r, int size, int widgetId) {
        RemoteViews root = new RemoteViews(c.getPackageName(), R.layout.widget_stack);
        RemoteViews.RemoteCollectionItems.Builder b = new RemoteViews.RemoteCollectionItems.Builder().setHasStableIds(true).setViewTypeCount(1);
        int jump = -1;
        String jumped = Prefs.sp(c).getString("wjump", "");
        for (int i = 0; i < live.size(); i++) {
            Game g = live.get(i);
            long sid;
            try { sid = Long.parseLong(g.id); } catch (Exception e) { sid = i; }
            RemoteViews card = card(c, g, cfg, r, size, i, live.size(), true);
            card.setOnClickFillInIntent(R.id.w_root, new Intent());
            b.addItem(sid, card);
            String key = g.id + ":" + g.as + "-" + g.hs;
            if (jump < 0 && fresh(g) && !key.equals(jumped)) jump = i;
        }
        root.setRemoteAdapter(R.id.w_stack, b.build());
        root.setEmptyView(R.id.w_stack, R.id.s_empty);
        Intent open = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        root.setPendingIntentTemplate(R.id.w_stack, PendingIntent.getActivity(c, 5, open, PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        int n = live.size(), shown = Math.floorMod(Prefs.sp(c).getInt("wnav" + widgetId, 0), n);
        if (jump >= 0) {
            shown = jump;
            if (size == MEDIUM) { Game g = live.get(jump); Prefs.sp(c).edit().putString("wjump", g.id + ":" + g.as + "-" + g.hs).putInt("wnav" + widgetId, jump).apply(); }
        }
        root.setDisplayedChild(R.id.w_stack, shown);
        for (int k = 0; k < 2; k++) {
            Intent nav = new Intent(c, ScoreWidget.class).setAction(ACTION_NAV)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId).putExtra("next", k == 1);
            root.setOnClickPendingIntent(k == 1 ? R.id.s_next : R.id.s_prev,
                PendingIntent.getBroadcast(c, widgetId * 2 + k, nav, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        }
        return root;
    }

    static RemoteViews single(Context c, List<Game> games, Cfg cfg, Roster r, int size) {
        Theme th = new Theme(cfg.light());
        if (games.isEmpty()) {
            RemoteViews v = new RemoteViews(c.getPackageName(), size == COMPACT ? R.layout.widget_compact : R.layout.widget_v2);
            openOnTap(c, v);
            background(v, cfg, 0);
            v.setViewVisibility(R.id.w_content, View.GONE);
            v.setViewVisibility(R.id.w_empty, View.VISIBLE);
            v.setTextColor(R.id.w_empty, th.muted);
            v.setTextViewText(R.id.w_empty, "Inga NHL-matcher just nu");
            return v;
        }
        int nLive = 0;
        for (Game x : games) if (x.isLive()) nLive++;
        RemoteViews v = card(c, games.get(0), cfg, r, size, 0, 1, false);
        openOnTap(c, v);
        if (size == LARGE) {
            if (nLive > 1) v.setTextViewText(R.id.w_head, nLive + " LIVE");
            int shown = 0;
            v.removeAllViews(R.id.w_more);
            for (int i = 1; i < games.size() && shown < MAX_ROWS; i++) {
                Game x = games.get(i);
                if (!x.isLive()) continue;
                v.addView(R.id.w_more, row(c, x, cfg, r, th));
                shown++;
            }
            v.setViewVisibility(R.id.w_more, shown > 0 ? View.VISIBLE : View.GONE);
        }
        return v;
    }

    static RemoteViews row(Context c, Game x, Cfg cfg, Roster r, Theme th) {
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
        if (TINT) row.setColorStateList(R.id.r_root, "setBackgroundTintList", csl(cfg.light() ? 0x0D000000 : 0x12FFFFFF));
        return row;
    }

    static void openOnTap(Context c, RemoteViews v) {
        Intent open = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        v.setOnClickPendingIntent(R.id.w_root, PendingIntent.getActivity(c, 4, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
    }

    /** Ett matchkort i vald storlek. I svepläget (inStack) visar rubriken var i stapeln kortet ligger. */
    static RemoteViews card(Context c, Game g, Cfg cfg, Roster r, int size, int idx, int total, boolean inStack) {
        boolean light = cfg.light(), compact = size == COMPACT;
        Theme th = new Theme(light);
        RemoteViews v = new RemoteViews(c.getPackageName(), compact ? R.layout.widget_compact : R.layout.widget_v2);
        v.setViewVisibility(R.id.w_content, View.VISIBLE);
        v.setViewVisibility(R.id.w_empty, View.GONE);

        boolean pre = "pre".equals(g.state), fresh = fresh(g);
        Hit scorer = g.last != null ? r.lookup(g.lastTeam, g.lastRaw) : null;
        List<Hit> assistHits = new ArrayList<>();
        for (String a : g.assists) assistHits.add(r.lookup(g.lastTeam, a));
        Hit goalHit = scorer;
        if (goalHit == null) for (Hit h : assistHits) if (h != null) { goalHit = h; break; }
        int goalCol = goalHit != null ? pal(goalHit.pal, light) : (light ? 0xFFEA7A00 : ORANGE);
        background(v, cfg, fresh && goalHit != null ? goalCol : 0);

        // Läget som etikett
        int onColor = light ? 0xFFFFFFFF : 0xFF1A1208;
        android.text.SpannableStringBuilder chip = sb();
        if (fresh) { add(chip, "MÅL · " + pillText(g).replace(" · ", " "), 0); pill(v, chip, goalCol, onColor, R.drawable.w_pill_goal); }
        else if (pre) { add(chip, dayLabel(g.start).toUpperCase(new Locale("sv", "SE")), 0); pill(v, chip, th.chip, th.fg, R.drawable.w_pill_final); }
        else if ("int".equals(g.state)) {
            add(chip, compact ? "PAUS" : "PAUS · efter " + (g.period <= 3 ? LiveScore.periodLabel(g.period, g.playoff) : "ÖT"), 0);
            pill(v, chip, th.chip, th.fg, R.drawable.w_pill_live);
        } else if ("ot".equals(g.state) || "so".equals(g.state)) {
            add(chip, "● ", LIVE_RED); add(chip, pillText(g), 0);
            pill(v, chip, light ? 0x260369A1 : 0x384FC3F7, light ? 0xFF0369A1 : 0xFFBFE8FB, R.drawable.w_pill_ot);
        } else { add(chip, "● ", LIVE_RED); add(chip, pillText(g), 0); pill(v, chip, th.chip, th.fg, R.drawable.w_pill_live); }

        // Ställningen
        boolean awayScored = fresh && g.away.equals(g.lastTeam);
        v.setImageViewBitmap(R.id.w_alogo, logo(c, g.away, light));
        v.setImageViewBitmap(R.id.w_hlogo, logo(c, g.home, light));
        if (size == LARGE && TINT) {
            // Den stora widgeten har höjd över: ännu större emblem
            int dp = android.util.TypedValue.COMPLEX_UNIT_DIP;
            for (int id : new int[] { R.id.w_acol, R.id.w_hcol }) v.setViewLayoutWidth(id, 100, dp);
            for (int id : new int[] { R.id.w_alogo, R.id.w_hlogo }) v.setViewLayoutHeight(id, 92, dp);
        }
        if (compact) {
            v.setViewVisibility(R.id.w_time, pre ? View.VISIBLE : View.GONE);
            if (pre) { v.setTextViewText(R.id.w_time, pillText(g)); v.setTextColor(R.id.w_time, th.fg); }
            v.setTextViewText(R.id.w_ascore, pre ? g.away : String.valueOf(g.as));
            v.setTextViewText(R.id.w_hscore, pre ? g.home : String.valueOf(g.hs));
            for (int id : new int[] { R.id.w_ascore, R.id.w_hscore }) v.setTextViewTextSize(id, android.util.TypedValue.COMPLEX_UNIT_SP, pre ? 19 : 46);
            v.setTextColor(R.id.w_ascore, awayScored ? goalCol : th.fg);
            v.setTextColor(R.id.w_hscore, fresh && !awayScored ? goalCol : th.fg);
        } else {
            v.setTextViewText(R.id.w_aabbr, g.away);
            v.setTextViewText(R.id.w_habbr, g.home);
            v.setTextColor(R.id.w_aabbr, th.fg);
            v.setTextColor(R.id.w_habbr, th.fg);
            JSONObject rec = standings(c);
            v.setTextViewText(R.id.w_arec, rec.optString(g.away, ""));
            v.setTextViewText(R.id.w_hrec, rec.optString(g.home, ""));
            v.setTextColor(R.id.w_arec, th.muted);
            v.setTextColor(R.id.w_hrec, th.muted);
            android.text.SpannableStringBuilder sc = sb();
            if (pre) {
                add(sc, pillText(g), th.fg);
                v.setTextViewTextSize(R.id.w_score, android.util.TypedValue.COMPLEX_UNIT_SP, 50);
                v.setViewVisibility(R.id.w_sub, View.VISIBLE);
                v.setTextViewText(R.id.w_sub, "Nedsläpp");
                v.setTextColor(R.id.w_sub, th.muted);
            } else {
                add(sc, String.valueOf(g.as), awayScored ? goalCol : th.fg);
                add(sc, "  –  ", th.dim, false, 0.5f);
                add(sc, String.valueOf(g.hs), fresh && !awayScored ? goalCol : th.fg);
                v.setTextViewTextSize(R.id.w_score, android.util.TypedValue.COMPLEX_UNIT_SP, g.as > 9 || g.hs > 9 ? 48 : 62);
                v.setViewVisibility(R.id.w_sub, View.GONE);
            }
            v.setTextViewText(R.id.w_score, sc);

            // Rubriken uppe till höger
            android.text.SpannableStringBuilder hd = sb();
            if (fresh && goalHit != null) add(hd, goalHit.mine ? "DIN SPELARE" : "MOTSTÅNDAREN", goalCol);
            else if (inStack && total > 5) { add(hd, String.valueOf(idx + 1), th.fg); add(hd, " / " + total, th.dim); }
            else if (inStack && total > 1) for (int i = 0; i < total; i++) add(hd, i == idx ? "━" : " • ", i == idx ? th.fg : th.dim);
            else add(hd, g.venue == null || g.venue.isEmpty() ? "NHL" : g.venue.toUpperCase(new Locale("sv", "SE")), 0);
            v.setTextViewText(R.id.w_head, hd);
            if (inStack) {
                v.setViewVisibility(R.id.w_icon, View.GONE);
                v.setViewLayoutMargin(R.id.w_head, RemoteViews.MARGIN_END, 80, android.util.TypedValue.COMPLEX_UNIT_DIP);
            }
            v.setTextColor(R.id.w_head, th.muted);
            if (TINT) v.setColorStateList(R.id.w_footbg, "setBackgroundTintList", csl(fresh && goalHit != null ? 0x2E000000 : th.foot));
        }

        // Listen längst ned
        String sog = cfg.shots && g.asog >= 0 && g.hsog >= 0 ? "skott " + g.asog + "–" + g.hsog : null;
        CharSequence mu = cfg.matchup ? players(r, g, light, 99) : null;
        android.text.SpannableStringBuilder f = sb();
        boolean bar = false;
        if (pre) { if (mu != null) f.append(mu); else add(f, "Nedsläpp " + pillText(g) + " · " + dayLabel(g.start).toLowerCase(Locale.ROOT), th.muted); }
        else if (fresh) {
            if (goalHit != null) add(f, "● ", goalCol);
            add(f, g.last, scorer != null ? goalCol : th.fg, true, 1f);
            if (!compact && !g.assists.isEmpty()) {
                add(f, " · ass. ", th.muted);
                for (int i = 0; i < g.assists.size(); i++) {
                    if (i > 0) add(f, ", ", th.muted);
                    Hit h = assistHits.get(i);
                    add(f, lastName(g.assists.get(i)), h != null ? pal(h.pal, light) : th.sub);
                }
            } else if (compact && goalHit != null) add(f, goalHit.mine ? " · din spelare" : " · motståndaren", th.muted);
        } else if ("int".equals(g.state) && !compact && cfg.shots && g.asog >= 0 && g.hsog >= 0 && g.asog + g.hsog > 0) {
            bar = true;
        } else if ("int".equals(g.state) && mu != null) f.append(mu);
        else if (g.last != null) {
            add(f, "Senast ", th.muted);
            add(f, g.last, scorer != null ? pal(scorer.pal, light) : th.fg, true, 1f);
            if (g.lastShort != null) add(f, " · " + g.lastShort, th.muted);
            if (sog != null && !compact) add(f, " · " + sog, th.muted);
        } else {
            add(f, "Inga mål än", th.fg);
            if (sog != null) add(f, " · " + sog, th.muted);
        }
        if (inStack && total > 1 && compact) add(f, "   " + (idx + 1) + "/" + total, th.dim);
        if (!compact) {
            v.setViewVisibility(R.id.w_shots, bar ? View.VISIBLE : View.GONE);
            v.setViewVisibility(R.id.w_foot, bar ? View.GONE : View.VISIBLE);
            if (bar) {
                android.text.SpannableStringBuilder sa = sb();
                add(sa, "Skott  ", th.muted); add(sa, String.valueOf(g.asog), th.fg, true, 1f);
                v.setTextViewText(R.id.w_sa, sa);
                v.setTextViewText(R.id.w_sh, String.valueOf(g.hsog));
                v.setTextColor(R.id.w_sh, th.fg);
                v.setProgressBar(R.id.w_bar, g.asog + g.hsog, g.asog, false);
            }
        }
        v.setTextViewText(R.id.w_foot, f);
        v.setTextColor(R.id.w_foot, th.fg);
        return v;
    }

    // ---------- Emblem ----------
    /** NHL:s emblem (mörk variant) som bild, sparat i appens filer; reserv: rutan i lagets färg. */
    static Bitmap logo(Context c, String team) { return logo(c, team, false); }

    /** Delas mellan widgetens storlekar, så att samma bild inte skickas flera gånger */
    private static final java.util.Map<String, Bitmap> LOGOS = new java.util.concurrent.ConcurrentHashMap<>();

    /** Skär bort genomskinlig luft runt bilden och skalar så att längsta sidan blir max. */
    static Bitmap trim(Bitmap b, int max) {
        int w = b.getWidth(), h = b.getHeight(), x0 = w, y0 = h, x1 = -1, y1 = -1;
        int[] px = new int[w * h];
        b.getPixels(px, 0, w, 0, 0, w, h);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) if ((px[y * w + x] >>> 24) > 24) {
            if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y;
        }
        if (x1 < 0) return b;
        int cw = x1 - x0 + 1, ch = y1 - y0 + 1;
        float k = Math.min(1f, max / (float) Math.max(cw, ch));
        return Bitmap.createScaledBitmap(Bitmap.createBitmap(b, x0, y0, cw, ch), Math.max(1, Math.round(cw * k)), Math.max(1, Math.round(ch * k)), true);
    }

    /** light: NHL:s variant för ljus bakgrund */
    static Bitmap logo(Context c, String team, boolean light) {
        if (team == null || team.isEmpty()) return LiveScore.tile("");
        File dir = new File(c.getFilesDir(), "logos");
        String v = light ? "_light" : "_dark";
        String key = team + v;
        Bitmap hit = LOGOS.get(key);
        if (hit != null) return hit;
        File f = new File(dir, key + "_trim.png");
        try {
            if (f.exists()) {
                Bitmap b = android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath());
                if (b != null) { LOGOS.put(key, b); return b; }
            }
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return LiveScore.tile(team);
            SVG svg = SVG.getFromString(get("https://assets.nhle.com/logos/nhl/svg/" + team + v + ".svg"));
            // NHL:s bilder är 960×640 med mycket luft runt emblemet: rita stort, beskär och skala ned
            Bitmap full = Bitmap.createBitmap(720, 480, Bitmap.Config.ARGB_8888);
            svg.renderToCanvas(new Canvas(full), new RectF(0, 0, 720, 480));
            Bitmap b = trim(full, 216);
            dir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(f)) { b.compress(Bitmap.CompressFormat.PNG, 100, out); }
            LOGOS.put(key, b);
            new File(dir, key + ".png").delete(); // äldre obeskuren version
            return b;
        } catch (Exception e) {
            Log.w(TAG, "Emblemet för " + team + " kunde inte hämtas", e);
            return LiveScore.tile(team);
        }
    }
}
