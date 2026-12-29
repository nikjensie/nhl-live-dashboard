package se.gizmo.rinkside;

import android.Manifest;
import android.content.Intent;
import android.os.Build;
import android.provider.Settings;
import androidx.core.app.NotificationManagerCompat;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import com.google.firebase.messaging.FirebaseMessaging;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;

/**
 * Bryggan mellan webbsidan och telefonen: notisbehörighet, FCM-token och ämnen, notisinställningar,
 * registrering hos Worker, testnotiser och appuppdateringar. Nås från sidan som
 * window.Capacitor.Plugins.Rinkside (se public/native.js).
 */
@CapacitorPlugin(name = "Rinkside", permissions = { @Permission(alias = "notifications", strings = { Manifest.permission.POST_NOTIFICATIONS }) })
public class RinksidePlugin extends Plugin {

    @PluginMethod
    public void info(PluginCall call) {
        JSObject r = new JSObject();
        r.put("versionCode", BuildConfig.VERSION_CODE);
        r.put("versionName", BuildConfig.VERSION_NAME);
        r.put("notifications", NotificationManagerCompat.from(getContext()).areNotificationsEnabled());
        r.put("blockedMine", Channels.blocked(getContext(), Channels.MINE));
        r.put("blockedOpp", Channels.blocked(getContext(), Channels.OPP));
        r.put("blockedGeneral", Channels.blocked(getContext(), Channels.GENERAL));
        // Pågående matcher (Live Update). promoted: systemet visar dem i statusraden/Now Bar
        r.put("live", true);
        android.appwidget.AppWidgetManager wm = android.appwidget.AppWidgetManager.getInstance(getContext());
        r.put("widgetPin", wm.isRequestPinAppWidgetSupported());
        r.put("widgets", ScoreWidget.ids(getContext()).length);
        r.put("widget", 2); // widgetinställningar och matchup-färger
        r.put("blockedLive", Channels.blocked(getContext(), Channels.LIVE));
        if (Build.VERSION.SDK_INT >= 36) {
            android.app.NotificationManager nm = getContext().getSystemService(android.app.NotificationManager.class);
            r.put("promoted", nm != null && nm.canPostPromotedNotifications());
        }
        call.resolve(r);
    }

    @PluginMethod
    public void requestNotifications(PluginCall call) {
        if (Build.VERSION.SDK_INT < 33 || getPermissionState("notifications") == PermissionState.GRANTED) {
            JSObject r = new JSObject();
            r.put("granted", NotificationManagerCompat.from(getContext()).areNotificationsEnabled());
            call.resolve(r);
            return;
        }
        requestPermissionForAlias("notifications", call, "notifPermCallback");
    }

    @PermissionCallback
    private void notifPermCallback(PluginCall call) {
        JSObject r = new JSObject();
        r.put("granted", getPermissionState("notifications") == PermissionState.GRANTED);
        call.resolve(r);
    }

    @PluginMethod
    public void token(PluginCall call) {
        FirebaseMessaging.getInstance().getToken().addOnCompleteListener(t -> {
            if (!t.isSuccessful() || t.getResult() == null) { call.reject("Kunde inte hämta FCM-token"); return; }
            JSObject r = new JSObject();
            r.put("token", t.getResult());
            call.resolve(r);
        });
    }

    @PluginMethod
    public void subscribe(PluginCall call) {
        String topic = call.getString("topic");
        if (topic == null) { call.reject("topic saknas"); return; }
        boolean on = call.getBoolean("on", true);
        // Matchwidgeten behöver live-ämnet även när notiserna för pågående matcher är av
        if (!on && ScoreWidget.TOPIC_LIVE.equals(topic) && ScoreWidget.present(getContext())) { call.resolve(); return; }
        (on ? FirebaseMessaging.getInstance().subscribeToTopic(topic) : FirebaseMessaging.getInstance().unsubscribeFromTopic(topic))
            .addOnCompleteListener(t -> { if (t.isSuccessful()) call.resolve(); else call.reject("Ämnet kunde inte ändras"); });
    }

    @PluginMethod
    public void getPrefs(PluginCall call) {
        try { call.resolve(new JSObject(Prefs.get(getContext()).toString())); } catch (Exception e) { call.resolve(new JSObject()); }
    }

    @PluginMethod
    public void setPrefs(PluginCall call) {
        JSObject p = call.getObject("prefs", new JSObject());
        Prefs.set(getContext(), p);
        call.resolve();
    }

    /** POST {url}/register med payload, och minns den så att PushService kan skicka om vid ny token. */
    @PluginMethod
    public void register(PluginCall call) {
        String url = call.getString("url");
        JSObject payload = call.getObject("payload");
        if (url == null || payload == null) { call.reject("url och payload krävs"); return; }
        Prefs.setWorkerUrl(getContext(), url);
        Prefs.setRegistration(getContext(), payload.toString());
        new Thread(() -> {
            try {
                int code = PushService.post(url + "/register", payload.toString());
                JSObject r = new JSObject();
                r.put("status", code);
                if (code >= 200 && code < 300) call.resolve(r); else call.reject("Worker svarade " + code);
            } catch (Exception e) {
                call.reject("Kunde inte nå notisservern: " + e.getMessage());
            }
        }).start();
    }

    /** Visa en testnotis i en kanal (mine|opp|goal), utan att gå via servern. */
    @PluginMethod
    public void test(PluginCall call) {
        String kind = call.getString("kind", "mine");
        if ("live".equals(kind)) { LiveScore.startTest(getContext()); call.resolve(); return; }
        Map<String, String> d = new HashMap<>();
        d.put("kind", kind);
        d.put("tag", "test-" + kind + "-" + System.currentTimeMillis());
        d.put("game", "test");
        d.put("teams", "");
        switch (kind) {
            case "mine":
                d.put("title", "🚨 Din spelare · UTA 2–5 EDM");
                d.put("body", "Connor McDavid (12) (Leon Draisaitl, Evan Bouchard)\n3:04 i tredje perioden · PP");
                d.put("html", "<b>Connor McDavid</b> (12) <i>(Leon Draisaitl, Evan Bouchard)</i><br>3:04 i tredje perioden · PP");
                break;
            case "opp":
                d.put("title", "Motståndarens spelare · TOR 2–1 BOS");
                d.put("body", "W. Nylander (9) (Matthews, Rielly)\n12:47 i andra perioden");
                d.put("html", "W. Nylander (9) <i>(<b>Matthews</b>, Rielly)</i><br>12:47 i andra perioden");
                break;
            default:
                d.put("title", "🚨 Mål TOR! TOR 2–1 BOS");
                d.put("body", "W. Nylander (9) (Matthews, Rielly)\n12:47 i andra perioden");
                d.put("html", "W. Nylander (9) <i>(Matthews, Rielly)</i><br>12:47 i andra perioden");
        }
        // Testet ska synas även under tysta timmar och med kanalen avstängd i appen
        JSONObject saved = Prefs.get(getContext());
        Prefs.set(getContext(), new JSONObject());
        PushService.show(getContext(), d);
        Prefs.set(getContext(), saved);
        call.resolve();
    }

    /** Öppna Androids inställningar för en kanal (eller för appens notiser). */
    @PluginMethod
    public void openSettings(PluginCall call) {
        String ch = call.getString("channel");
        Intent i = ch != null
            ? new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, ch)
            : new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
        i.putExtra(Settings.EXTRA_APP_PACKAGE, getContext().getPackageName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        getContext().startActivity(i);
        call.resolve();
    }

    /** Widgetens utseende och matchup-spelarna (från appens Fantasy-kolumn): ritas om direkt. */
    @PluginMethod
    public void setWidget(PluginCall call) {
        android.content.SharedPreferences.Editor e = Prefs.sp(getContext()).edit();
        JSObject cfg = call.getObject("cfg");
        if (cfg != null) e.putString("wcfg", cfg.toString());
        com.getcapacitor.JSArray players = call.getArray("players");
        if (players != null) e.putString("wplayers", players.toString()).putLong("wplayersAt", System.currentTimeMillis());
        // Ligorna, så att widgeten själv kan hämta veckans matchup när appen är stängd
        com.getcapacitor.JSArray leagues = call.getArray("leagues");
        boolean changed = leagues != null && !leagues.toString().equals(Prefs.sp(getContext()).getString("wleagues", null));
        if (leagues != null) e.putString("wleagues", leagues.toString());
        if (changed && players == null) e.putLong("wplayersAt", 0);
        if (leagues != null && leagues.length() == 0) e.putString("wplayers", "[]");
        e.apply();
        android.content.Context c = getContext().getApplicationContext();
        if (ScoreWidget.present(c)) new Thread(() -> {
            if (changed && players == null) ScoreWidget.refreshPlayers(c);
            ScoreWidget.renderCached(c);
        }).start();
        call.resolve();
    }

    /** Be startskärmen att lägga till matchwidgeten (Android frågar användaren). */
    @PluginMethod
    public void pinWidget(PluginCall call) {
        android.appwidget.AppWidgetManager wm = android.appwidget.AppWidgetManager.getInstance(getContext());
        boolean ok = wm.isRequestPinAppWidgetSupported()
            && wm.requestPinAppWidget(new android.content.ComponentName(getContext(), ScoreWidget.class), null, null);
        JSObject r = new JSObject();
        r.put("ok", ok);
        call.resolve(r);
    }

    @PluginMethod
    public void checkUpdate(PluginCall call) {
        new Thread(() -> {
            try {
                Updater.Release r = Updater.checkNewer();
                JSObject o = new JSObject();
                o.put("available", r != null);
                if (r != null) { o.put("versionCode", r.versionCode); o.put("name", r.name); o.put("notes", r.notes); }
                call.resolve(o);
            } catch (Exception e) {
                call.reject("Kunde inte söka efter uppdatering: " + e.getMessage());
            }
        }).start();
    }

    @PluginMethod
    public void installUpdate(PluginCall call) {
        getActivity().runOnUiThread(() -> Updater.promptIfNewer(getActivity(), true));
        call.resolve();
    }
}
