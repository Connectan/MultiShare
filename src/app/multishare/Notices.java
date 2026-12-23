package app.multishare;

import android.app.*;
import android.content.*;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;

/** 通知。進捗はAndroid 16の「ライブ更新」を要求するので、対応機ではステータスバーの島/チップに出る。 */
class Notices {
    private static final int PROGRESS = 1, DONE = 2, ASK = 4;
    static final int KEEP = 3;
    private static int lastPct = -1;
    private static long lastAt;

    private static NotificationManager manager(Context c) {
        NotificationManager m = c.getSystemService(NotificationManager.class);
        m.createNotificationChannel(new NotificationChannel("progress", c.getString(R.string.ch_progress), NotificationManager.IMPORTANCE_DEFAULT));
        m.createNotificationChannel(new NotificationChannel("ask", c.getString(R.string.allow_title), NotificationManager.IMPORTANCE_HIGH));
        m.createNotificationChannel(new NotificationChannel("keep", c.getString(R.string.tile), NotificationManager.IMPORTANCE_LOW));
        m.getNotificationChannel("progress").setSound(null, null);
        return m;
    }

    static void keep(Context c) {
        manager(c).notify(KEEP, base(c, "keep", c.getString(R.string.bg_on)).setOngoing(true).build());
    }

    static Notification.Builder base(Context c, String channel, String title) {
        manager(c);
        PendingIntent open = PendingIntent.getActivity(c, 0, new Intent(c, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(c, channel).setSmallIcon(R.drawable.ic_tile).setContentTitle(title).setContentIntent(open);
    }

    static synchronized void progress(Context c, String title, String file, int pct) {
        long now = SystemClock.elapsedRealtime();
        if (pct == lastPct || (now - lastAt < 500 && pct != 100)) return; // 更新しすぎると捨てられる
        lastPct = pct;
        lastAt = now;
        Notification.Builder b = base(c, "progress", title + " " + pct + "%").setContentText(file)
                .setProgress(100, pct, false).setOngoing(true).setOnlyAlertOnce(true)
                .setTimeoutAfter(120_000); // 途中で切れても残り続けないように
        Bundle live = new Bundle();
        live.putBoolean("android.requestPromotedOngoing", true);
        live.putCharSequence("android.shortCriticalText", pct + "%");
        b.addExtras(live);
        manager(c).notify(PROGRESS, b.build());
    }

    static synchronized void done(Context c, String message) {
        boolean shown = lastPct >= 0;
        lastPct = -1;
        manager(c).cancel(PROGRESS);
        if (shown) manager(c).notify(DONE, base(c, "progress", message).setAutoCancel(true).build());
    }

    static void ask(Context c, String message) {
        manager(c).notify(ASK, base(c, "ask", c.getString(R.string.tap_to_accept)).setContentText(message).setAutoCancel(true).build());
    }

    static void askClosed(Context c) { manager(c).cancel(ASK); }
}
