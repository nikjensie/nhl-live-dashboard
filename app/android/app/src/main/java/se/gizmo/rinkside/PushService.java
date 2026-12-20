package se.gizmo.rinkside;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import androidx.core.app.NotificationCompat;
import androidx.core.text.HtmlCompat;
import androidx.core.app.NotificationManagerCompat;
import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.json.JSONObject;

/**
 * Tar emot datameddelanden från Rinksides Worker och bygger notisen själv, så att kanal, färg,
 * tysta timmar och bevakade lag avgörs här på telefonen (även när appen är stängd).
 *
 * Data: kind (mine|opp|goal|period|final), title, body, tag, game, teams ("NYI,VGK"), at (ms).
 */
public class PushService extends FirebaseMessagingService {

    @Override
    public void onMessageReceived(RemoteMessage msg) {
        Map<String, String> d = msg.getData();
        if (d == null || d.isEmpty()) return;
        if ("live".equals(d.get("kind"))) {
            // Gamla lägen (telefonen har sovit) hoppas över; nästa minut kommer ett färskt
            try { if (System.currentTimeMillis() - Long.parseLong(d.getOrDefault("at", "0")) > 5 * 60_000L) return; } catch (NumberFormatException ignored) {}
            LiveScore.update(this, d);
            ScoreWidget.refreshSoon(this);
            return;
        }
        show(this, d);
    }

    static void show(Context c, Map<String, String> d) {
        String kind = d.getOrDefault("kind", "goal");
        String tag = d.get("tag");
        String game = d.getOrDefault("game", "");
        String[] teams = d.getOrDefault("teams", "").split(",");
        // Gamla meddelanden (telefonen har varit avstängd) är inte intressanta längre
        try {
            long at = Long.parseLong(d.getOrDefault("at", "0"));
            if (at > 0 && System.currentTimeMillis() - at > 2 * 3600_000L) return;
        } catch (NumberFormatException ignored) {}
        if (!Prefs.allows(c, kind, game, teams)) return;

        String channel;
        int rank;
        Integer color = null;
        switch (kind) {
            case "mine": channel = Channels.MINE; rank = 3; color = Channels.MINE_COLOR; break;
            case "opp": channel = Channels.OPP; rank = 2; color = Channels.OPP_COLOR; break;
            default: channel = Channels.GENERAL; rank = 1;
        }
        if (Channels.blocked(c, channel)) return;
        if (!Prefs.claim(c, tag, rank)) return;

        Intent open = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(c, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        // "html" (fetstil för mina/motståndarens spelare, kursiva assister) går före ren "body"
        String html = d.get("html");
        CharSequence text = html != null && !html.isEmpty()
            ? trim(HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_LEGACY))
            : d.getOrDefault("body", "");
        NotificationCompat.Builder b = new NotificationCompat.Builder(c, channel)
            .setSmallIcon(R.drawable.ic_stat_rinkside)
            .setContentTitle(d.getOrDefault("title", "Rinkside"))
            .setContentText(firstLine(text))
            .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setCategory(rank > 1 ? NotificationCompat.CATEGORY_EVENT : NotificationCompat.CATEGORY_STATUS)
            .setPriority(rank == 3 ? NotificationCompat.PRIORITY_MAX : rank == 2 ? NotificationCompat.PRIORITY_HIGH : NotificationCompat.PRIORITY_LOW)
            .setGroup(rank > 1 ? "rs_personal" : "rs_general");
        if (color != null) b.setColor(color).setColorized(rank == 3);
        if (!game.isEmpty()) b.setSubText(d.getOrDefault("sub", null));
        Notification n = b.build();
        try {
            // Samma tag ersätter en tidigare (allmän) notis om samma mål
            NotificationManagerCompat.from(c).notify(tag != null ? tag : String.valueOf(System.nanoTime()), 1, n);
        } catch (SecurityException ignored) {
            // Notisbehörigheten är inte beviljad
        }
    }

    /** Första raden, som visas när notisen är ihopfälld. */
    static CharSequence firstLine(CharSequence t) {
        for (int i = 0; i < t.length(); i++) if (t.charAt(i) == '\n') return t.subSequence(0, i);
        return t;
    }

    static CharSequence trim(CharSequence t) {
        int end = t.length();
        while (end > 0 && Character.isWhitespace(t.charAt(end - 1))) end--;
        return t.subSequence(0, end);
    }

    @Override
    public void onNewToken(String token) {
        // Skicka om senaste registreringen med den nya token, så att Worker inte tappar enheten
        String reg = Prefs.registration(this);
        String url = Prefs.workerUrl(this);
        if (reg == null || url == null) return;
        new Thread(() -> {
            try {
                JSONObject o = new JSONObject(reg);
                o.put("previous", o.optString("token"));
                o.put("token", token);
                Prefs.setRegistration(this, o.toString());
                post(url + "/register", o.toString());
            } catch (Exception ignored) {}
        }).start();
    }

    static int post(String url, String json) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setRequestMethod("POST");
        con.setConnectTimeout(15000);
        con.setReadTimeout(15000);
        con.setDoOutput(true);
        con.setRequestProperty("Content-Type", "application/json");
        try (OutputStream os = con.getOutputStream()) { os.write(json.getBytes(StandardCharsets.UTF_8)); }
        int code = con.getResponseCode();
        con.disconnect();
        return code;
    }
}
