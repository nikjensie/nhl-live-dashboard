package se.gizmo.rinkside;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.Calendar;
import java.util.Iterator;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Notisinställningarna, satta från webbsidan (RinksidePlugin.setPrefs) och lästa av PushService
 * när en notis kommer – så att tysta timmar, kanaler och bevakade lag gäller även när appen är stängd.
 *
 * prefs-JSON: { mine, opp, goals, periods, finals: bool, teams: ["TOR",…] (tom = alla),
 *               games: [id,…], quiet: { on, from: "23:00", to: "07:00", mineThrough: bool } }
 */
public final class Prefs {
    private static final String FILE = "rinkside";
    private Prefs() {}

    static SharedPreferences sp(Context c) { return c.getSharedPreferences(FILE, Context.MODE_PRIVATE); }

    public static JSONObject get(Context c) {
        try { return new JSONObject(sp(c).getString("prefs", "{}")); } catch (Exception e) { return new JSONObject(); }
    }

    public static void set(Context c, JSONObject prefs) { sp(c).edit().putString("prefs", prefs.toString()).apply(); }

    /** Senaste registreringen hos Worker (skickas om automatiskt när FCM byter token). */
    public static String registration(Context c) { return sp(c).getString("registration", null); }
    public static void setRegistration(Context c, String json) { sp(c).edit().putString("registration", json).apply(); }
    public static String workerUrl(Context c) { return sp(c).getString("worker", null); }
    public static void setWorkerUrl(Context c, String url) { sp(c).edit().putString("worker", url).apply(); }

    /** Ska en notis av typen kind visas för matchen game med lagen teams? */
    public static boolean allows(Context c, String kind, String game, String[] teams) {
        JSONObject p = get(c);
        boolean personal = "mine".equals(kind) || "opp".equals(kind);
        String key;
        switch (kind) {
            case "mine": key = "mine"; break;
            case "opp": key = "opp"; break;
            case "period": key = "periods"; break;
            case "final": key = "finals"; break;
            default: key = "goals";
        }
        if (!p.optBoolean(key, true)) return false;

        JSONObject q = p.optJSONObject("quiet");
        if (q != null && q.optBoolean("on") && inQuiet(q.optString("from", "23:00"), q.optString("to", "07:00"))) {
            if (!("mine".equals(kind) && q.optBoolean("mineThrough"))) return false;
        }
        // Mina spelare och motståndarens följs alltid, oavsett vilka lag som bevakas
        if (personal) return true;
        JSONArray games = p.optJSONArray("games");
        if (games != null) for (int i = 0; i < games.length(); i++) if (games.optString(i).equals(game)) return true;
        JSONArray watch = p.optJSONArray("teams");
        if (watch == null || watch.length() == 0) return true;
        for (int i = 0; i < watch.length(); i++) for (String t : teams) if (watch.optString(i).equalsIgnoreCase(t)) return true;
        return false;
    }

    /**
     * Ska en pågående match visas i statusraden/Now Bar? Tysta timmar gäller inte (notisen är tyst).
     * Matcher och lag som bevakas; med "Alla matcher" visas alla.
     */
    public static boolean allowsLive(Context c, String game, String[] teams) {
        JSONObject p = get(c);
        if (!p.optBoolean("live", true)) return false;
        JSONArray games = p.optJSONArray("games");
        if (games != null) for (int i = 0; i < games.length(); i++) if (games.optString(i).equals(game)) return true;
        JSONArray watch = p.optJSONArray("teams");
        if (watch == null || watch.length() == 0) return true;
        for (int i = 0; i < watch.length(); i++) for (String t : teams) if (watch.optString(i).equalsIgnoreCase(t)) return true;
        return false;
    }

    static int minutes(String hhmm) {
        try {
            String[] s = hhmm.split(":");
            return Integer.parseInt(s[0]) * 60 + Integer.parseInt(s[1]);
        } catch (Exception e) { return -1; }
    }

    static boolean inQuiet(String from, String to) {
        int a = minutes(from), b = minutes(to);
        if (a < 0 || b < 0 || a == b) return false;
        Calendar now = Calendar.getInstance();
        int m = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE);
        return a < b ? (m >= a && m < b) : (m >= a || m < b);
    }

    /**
     * Samma mål kan komma både som allmän notis (ämnet) och personlig. Visa den viktigaste:
     * returnerar true om en notis med rangen rank ska visas för tag (och minns den i 12 timmar).
     */
    public static synchronized boolean claim(Context c, String tag, int rank) {
        if (tag == null || tag.isEmpty()) return true;
        long now = System.currentTimeMillis();
        JSONObject seen;
        try { seen = new JSONObject(sp(c).getString("seen", "{}")); } catch (Exception e) { seen = new JSONObject(); }
        for (Iterator<String> it = seen.keys(); it.hasNext(); ) {
            JSONArray v = seen.optJSONArray(it.next());
            if (v == null || now - v.optLong(1) > 12 * 3600_000L) it.remove();
        }
        JSONArray prev = seen.optJSONArray(tag);
        if (prev != null && prev.optInt(0) >= rank) return false;
        try { seen.put(tag, new JSONArray().put(rank).put(now)); } catch (Exception ignored) {}
        sp(c).edit().putString("seen", seen.toString()).apply();
        return true;
    }
}
