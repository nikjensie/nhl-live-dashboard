package se.gizmo.rinkside;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.graphics.drawable.IconCompat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pågående matcher som Android 16 "Live Update": en pågående notis per match som systemet visar som
 * chip i statusraden och (på One UI 8) i Samsungs Now Bar. Worker skickar kind "live" till ämnet
 * "live" när ställning, läge, period eller klockans minut ändras (worker/src/live.js).
 *
 * Data: game, away, home, as, hs, state (live|int|ot|so|final), period, rem (sekunder kvar),
 *       playoff, goals ("a1-318,h2-75"), fresh (1 = nytt mål), last, lastTeam, lastWhen, outcome.
 */
public final class LiveScore {
    private LiveScore() {}

    static final int NOTIF_ID = 7;
    private static final int GREY = 0xFF9AA2AE;

    /** Lagens huvudfärger, för emblemrutan och målpunkterna. */
    private static final Map<String, Integer> COLORS = new HashMap<>();
    static {
        String[] c = {
            "ANA", "F47A38", "BOS", "FFB81C", "BUF", "003087", "CAR", "CE1126", "CBJ", "002654", "CGY", "C8102E",
            "CHI", "CF0A2C", "COL", "6F263D", "DAL", "006847", "DET", "CE1126", "EDM", "FF4C00", "FLA", "C8102E",
            "LAK", "A2AAAD", "MIN", "154734", "MTL", "AF1E2D", "NJD", "CE1126", "NSH", "FFB81C", "NYI", "00539B",
            "NYR", "0038A8", "OTT", "C52032", "PHI", "F74902", "PIT", "FCB514", "SEA", "99D9D9", "SJS", "006D75",
            "STL", "002F87", "TBL", "002868", "TOR", "00205B", "UTA", "71AFE5", "VAN", "00205B", "VGK", "B4975A",
            "WPG", "041E42", "WSH", "C8102E",
        };
        for (int i = 0; i < c.length; i += 2) COLORS.put(c[i], 0xFF000000 | Integer.parseInt(c[i + 1], 16));
    }

    static int color(String team) {
        Integer v = COLORS.get(team == null ? "" : team.toUpperCase());
        return v != null ? v : 0xFF5A6270;
    }

    /** Bortalagets och hemmalagets färger, så olika att målpunkterna går att skilja åt. */
    static int[] pair(String away, String home) {
        int a = color(away), h = color(home);
        int d = Math.abs(Color.red(a) - Color.red(h)) + Math.abs(Color.green(a) - Color.green(h)) + Math.abs(Color.blue(a) - Color.blue(h));
        if (d < 120) h = 0xFFE4E6EB;
        return new int[] { a, h };
    }

    static int num(Map<String, String> d, String k, int def) {
        try { return Integer.parseInt(d.getOrDefault(k, "")); } catch (NumberFormatException e) { return def; }
    }

    static String clock(int rem) { return (rem / 60) + ":" + String.format("%02d", rem % 60); }

    static String periodLabel(int n, boolean playoff) {
        if (n <= 3) return "P" + n;
        int k = n - 3;
        return (playoff && k > 1 ? k : "") + "ÖT";
    }

    static int periodLength(int n, boolean playoff) { return n <= 3 || playoff ? 1200 : 300; }

    /** Hur långt matchen kommit (sekunder) vid början av period n. */
    static int periodStart(int n, boolean playoff) {
        int s = 0;
        for (int i = 1; i < n; i++) s += periodLength(i, playoff);
        return s;
    }

    /** Visa eller uppdatera notisen för en match. Returnerar false om den inte ska visas. */
    public static boolean update(Context ctx, Map<String, String> d) {
        Context c = ctx.getApplicationContext();
        String game = d.getOrDefault("game", "");
        String away = d.getOrDefault("away", ""), home = d.getOrDefault("home", "");
        if (game.isEmpty() || away.isEmpty() || home.isEmpty()) return false;
        boolean test = "test".equals(game);
        if (!test && !Prefs.allowsLive(c, game, new String[] { away, home })) return false;
        if (Channels.blocked(c, Channels.LIVE)) return false;

        int as = num(d, "as", 0), hs = num(d, "hs", 0), period = Math.max(1, num(d, "period", 1)), rem = num(d, "rem", 0);
        boolean playoff = num(d, "playoff", 0) == 1;
        boolean fresh = num(d, "fresh", 0) == 1;
        String state = d.getOrDefault("state", "live");
        boolean done = "final".equals(state);
        String last = d.get("last"), lastWhen = d.get("lastWhen"), lastTeam = d.get("lastTeam");

        String title = away + " " + as + "–" + hs + " " + home;
        String text, chip;
        switch (state) {
            case "int": text = "Paus efter " + periodLabel(period, playoff); chip = "Paus"; break;
            case "so": text = "Straffläggning"; chip = as + "–" + hs; break;
            case "final": {
                String o = d.getOrDefault("outcome", "REG");
                text = "Slut" + ("OT".equals(o) ? " · ÖT" : "SO".equals(o) ? " · straffar" : "");
                chip = "Slut"; break;
            }
            case "ot": text = periodLabel(period, playoff) + " · " + clock(rem) + " kvar"; chip = "ÖT"; break;
            default: text = "P" + period + " · " + clock(rem) + " kvar"; chip = as + "–" + hs;
        }
        if (fresh && !done && last != null) { text = "Mål! " + last; chip = "MÅL"; }
        StringBuilder big = new StringBuilder(text);
        if (last != null && !(fresh && !done)) big.append("\nSenast: ").append(last).append(lastWhen != null ? " · " + lastWhen : "");
        else if (fresh && lastWhen != null) big.append("\n").append(lastWhen);

        // Emblemrutan: laget som just gjorde mål, annars det som leder (hemmalaget vid lika)
        String lead = fresh && lastTeam != null ? lastTeam : as > hs ? away : home;

        Intent open = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(c, 2, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        NotificationCompat.Builder b = new NotificationCompat.Builder(c, Channels.LIVE)
            .setSmallIcon(R.drawable.ic_stat_rinkside)
            .setLargeIcon(badge(c, lead, 14))
            .setContentTitle(title)
            .setContentText(text)
            .setSubText("NHL")
            .setStyle(progress(d, period, rem, playoff, done, away, home)
                .setProgressStartIcon(IconCompat.createWithBitmap(badge(c, away, 0)))
                .setProgressEndIcon(IconCompat.createWithBitmap(badge(c, home, 0))))
            .setContentIntent(pi)
            .setColor(Channels.MINE_COLOR)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setSortKey(game);
        // Förloppsstilen har ingen egen brödtext: hela texten (med senaste målet) går som contentText
        b.setContentText(big.toString());
        if (!done) {
            // Kraven för en Live Update: pågående, titel, ingen egen vy, inte färgad, begäran om befordran.
            // Kommer ingen uppdatering på 20 minuter (servern nere) försvinner den av sig själv.
            b.setOngoing(true).setRequestPromotedOngoing(true).setShortCriticalText(chip).setTimeoutAfter(20 * 60_000L);
        } else {
            b.setAutoCancel(true).setTimeoutAfter(15 * 60_000L);
        }
        try {
            NotificationManagerCompat.from(c).notify("live-" + game, NOTIF_ID, b.build());
            return true;
        } catch (SecurityException e) {
            return false;
        }
    }

    /** Perioderna som segment, målen som punkter i lagens färger, pucken där matchen är. */
    static NotificationCompat.ProgressStyle progress(Map<String, String> d, int period, int rem, boolean playoff, boolean done,
                                                    String away, String home) {
        int[] col = pair(away, home);
        int periods = Math.max(3, period);
        List<NotificationCompat.ProgressStyle.Segment> segs = new ArrayList<>();
        for (int i = 1; i <= periods; i++) segs.add(new NotificationCompat.ProgressStyle.Segment(periodLength(i, playoff)).setColor(GREY));
        int total = periodStart(periods + 1, playoff);
        List<NotificationCompat.ProgressStyle.Point> pts = new ArrayList<>();
        for (String g : d.getOrDefault("goals", "").split(",")) {
            if (g.length() < 4) continue;
            try {
                String[] ps = g.substring(1).split("-");
                int p = Integer.parseInt(ps[0]), s = Integer.parseInt(ps[1]);
                int pos = Math.min(total - 1, Math.max(1, periodStart(p, playoff) + s));
                pts.add(new NotificationCompat.ProgressStyle.Point(pos).setColor(g.charAt(0) == 'a' ? col[0] : col[1]));
            } catch (Exception ignored) {}
        }
        int now = done ? total : Math.min(total, periodStart(period, playoff) + periodLength(period, playoff) - rem);
        return new NotificationCompat.ProgressStyle()
            .setProgressSegments(segs)
            .setProgressPoints(pts)
            .setProgress(now)
            .setProgressTrackerIcon(IconCompat.createWithBitmap(puck()));
    }

    /** Klubbens riktiga emblem (NHL:s variant för mörk eller ljus bakgrund efter systemets tema), med luft runt så att det inte beskärs i den runda ikonen. Faller tillbaka på rutan med förkortningen. */
    static Bitmap badge(Context c, String team, int pad) {
        boolean night = (c.getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        Bitmap logo = ScoreWidget.logo(c, team, !night);
        int s = 144;
        Bitmap bm = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        float k = (s - 2f * pad) / Math.max(logo.getWidth(), logo.getHeight()), w = logo.getWidth() * k, h = logo.getHeight() * k;
        android.graphics.RectF fit = new android.graphics.RectF((s - w) / 2, (s - h) / 2, (s + w) / 2, (s + h) / 2);
        new Canvas(bm).drawBitmap(logo, null, fit, new Paint(Paint.FILTER_BITMAP_FLAG));
        return bm;
    }

    /** Rundad ruta i lagets färg med förkortningen, som stor ikon. */
    static Bitmap tile(String team) {
        int s = 192;
        Bitmap bm = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(bm);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        int bg = color(team);
        p.setColor(bg);
        cv.drawRoundRect(new RectF(0, 0, s, s), 44, 44, p);
        double lum = (0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg)) / 255;
        p.setColor(lum > 0.62 ? 0xFF10141A : Color.WHITE);
        p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        p.setTextAlign(Paint.Align.CENTER);
        p.setTextSize(64);
        Paint.FontMetrics fm = p.getFontMetrics();
        cv.drawText(team == null ? "" : team.toUpperCase(), s / 2f, s / 2f - (fm.ascent + fm.descent) / 2, p);
        return bm;
    }

    /** Pucken som markerar var matchen är. */
    static Bitmap puck() {
        int s = 48;
        Bitmap bm = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(bm);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xFF0B0F14);
        cv.drawCircle(s / 2f, s / 2f, s / 2f - 3, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(5);
        p.setColor(0xFFE4E6EB);
        cv.drawCircle(s / 2f, s / 2f, s / 2f - 3, p);
        return bm;
    }

    // ---------- Testmatch (Testa-knappen) ----------
    private static Handler handler;

    /** Spelar upp en påhittad match TOR–MTL på cirka två minuter. */
    public static void startTest(Context ctx) {
        Context c = ctx.getApplicationContext();
        if (handler == null) handler = new Handler(Looper.getMainLooper());
        handler.removeCallbacksAndMessages(null);
        String[][] steps = {
            // state, as, hs, period, rem, goals, fresh, last, lastTeam, lastWhen
            { "live", "0", "0", "1", "1200", "", "0", null, null, null },
            { "live", "1", "0", "1", "588", "a1-612", "1", "W. Nylander (9)", "TOR", "10:12 i första perioden" },
            { "live", "1", "0", "1", "540", "a1-612", "0", "W. Nylander (9)", "TOR", "10:12 i första perioden" },
            { "int", "1", "0", "1", "0", "a1-612", "0", "W. Nylander (9)", "TOR", "10:12 i första perioden" },
            { "live", "1", "1", "2", "1003", "a1-612,h2-197", "1", "N. Suzuki (14)", "MTL", "3:17 i andra perioden" },
            { "live", "2", "1", "2", "754", "a1-612,h2-197,a2-446", "1", "A. Matthews (21)", "TOR", "7:26 i andra perioden" },
            { "live", "2", "1", "3", "400", "a1-612,h2-197,a2-446", "0", "A. Matthews (21)", "TOR", "7:26 i andra perioden" },
            { "live", "2", "2", "3", "125", "a1-612,h2-197,a2-446,h3-1075", "1", "C. Caufield (17)", "MTL", "17:55 i tredje perioden" },
            { "ot", "2", "2", "4", "228", "a1-612,h2-197,a2-446,h3-1075", "0", "C. Caufield (17)", "MTL", "17:55 i tredje perioden" },
            { "final", "3", "2", "4", "0", "a1-612,h2-197,a2-446,h3-1075,a4-72", "0", "A. Matthews (22)", "TOR", "1:12 i förlängningen" },
        };
        for (int i = 0; i < steps.length; i++) {
            final String[] s = steps[i];
            handler.postDelayed(() -> {
                Map<String, String> d = new HashMap<>();
                d.put("game", "test"); d.put("away", "TOR"); d.put("home", "MTL");
                d.put("state", s[0]); d.put("as", s[1]); d.put("hs", s[2]); d.put("period", s[3]); d.put("rem", s[4]);
                d.put("goals", s[5]); d.put("fresh", s[6]); d.put("outcome", "OT");
                if (s[7] != null) { d.put("last", s[7]); d.put("lastTeam", s[8]); d.put("lastWhen", s[9]); }
                // Emblemen kan behöva hämtas: inte på huvudtråden
                new Thread(() -> update(c, d)).start();
            }, i * 10_000L);
        }
    }
}
