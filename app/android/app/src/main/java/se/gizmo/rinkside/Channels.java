package se.gizmo.rinkside;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.net.Uri;

/**
 * Notiskanalerna. En kanals ljud, vibration och prioritet kan inte ändras efter att den skapats
 * (bara av användaren i Androids inställningar), så ett nytt recept kräver ett nytt kanal-ID.
 */
public final class Channels {
    /** Min spelare gör mål/assist, eller min målvakt släpper in ett mål. */
    public static final String MINE = "rs_mine_v1";
    /** Motståndarens spelare inblandad. */
    public static final String OPP = "rs_opp_v1";
    /** Övriga mål, periodslut och slutresultat. */
    public static final String GENERAL = "rs_general_v1";
    /** Pågående matchresultat (Live Update / Now Bar), tyst. */
    public static final String LIVE = "rs_live_v1";

    public static final int MINE_COLOR = 0xFFFF8A00;  // orange som i appen
    public static final int OPP_COLOR = 0xFF4FC3F7;   // ljusblå som i appen

    private Channels() {}

    static Uri sound(Context c, String name) {
        int id = c.getResources().getIdentifier(name, "raw", c.getPackageName());
        return Uri.parse(ContentResolver.SCHEME_ANDROID_RESOURCE + "://" + c.getPackageName() + "/" + id);
    }

    public static void create(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        AudioAttributes attrs = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build();

        NotificationChannel mine = new NotificationChannel(MINE, "Mina spelare", NotificationManager.IMPORTANCE_HIGH);
        mine.setDescription("Din spelare gör mål eller assist, eller din målvakt släpper in ett mål");
        mine.setSound(sound(c, "goal_horn"), attrs);
        mine.enableVibration(true);
        mine.setVibrationPattern(new long[] { 0, 600, 150, 600, 150, 900 });
        mine.enableLights(true);
        mine.setLightColor(MINE_COLOR);
        mine.setShowBadge(true);

        NotificationChannel opp = new NotificationChannel(OPP, "Motståndarens spelare", NotificationManager.IMPORTANCE_HIGH);
        opp.setDescription("Någon i motståndarlaget i din matchup är inblandad i ett mål");
        opp.setSound(sound(c, "opp_alert"), attrs);
        opp.enableVibration(true);
        opp.setVibrationPattern(new long[] { 0, 250, 120, 250 });
        opp.enableLights(true);
        opp.setLightColor(OPP_COLOR);

        NotificationChannel general = new NotificationChannel(GENERAL, "Övriga mål och resultat", NotificationManager.IMPORTANCE_LOW);
        general.setDescription("Alla mål, periodslut och slutresultat i bevakade matcher – utan ljud");
        general.setSound(null, null);
        general.enableVibration(false);
        general.setShowBadge(false);

        nm.createNotificationChannel(mine);
        nm.createNotificationChannel(opp);
        nm.createNotificationChannel(general);

        // Live Updates får inte ligga i en kanal med lägsta prioritet; ljudet stängs av i stället
        NotificationChannel live = new NotificationChannel(LIVE, "Pågående matcher", NotificationManager.IMPORTANCE_DEFAULT);
        live.setDescription("Ställningen i en match som pågår, i statusraden och Now Bar");
        live.setSound(null, null);
        live.enableVibration(false);
        live.setShowBadge(false);
        nm.createNotificationChannel(live);
    }

    /** Är kanalen avstängd i Androids inställningar (eller notiser avstängda för appen)? */
    public static boolean blocked(Context c, String id) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null || !nm.areNotificationsEnabled()) return true;
        NotificationChannel ch = nm.getNotificationChannel(id);
        return ch == null || ch.getImportance() == NotificationManager.IMPORTANCE_NONE;
    }
}
