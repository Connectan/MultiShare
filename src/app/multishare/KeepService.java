package app.multishare;

import android.app.Service;
import android.content.ComponentName;
import android.content.Intent;
import android.os.IBinder;
import android.service.quicksettings.TileService;

/** トグルがONの間、アプリを終了させず裏でも受信できるようにする。 */
public class KeepService extends Service {
    static volatile boolean running;

    @Override public int onStartCommand(Intent i, int flags, int id) {
        startForeground(Notices.KEEP, Notices.base(this, "keep", getString(R.string.bg_on)).setOngoing(true).build());
        running = true;
        refreshTile();
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        running = false;
        refreshTile();
        MainActivity.backgroundOff();
    }

    private void refreshTile() { TileService.requestListeningState(this, new ComponentName(this, ShareTile.class)); }

    @Override public IBinder onBind(Intent i) { return null; }
}
