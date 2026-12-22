package app.multishare;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** クイック設定(コントロールセンター)のトグル。 */
public class ShareTile extends TileService {
    @Override public void onStartListening() { show(KeepService.running); }

    private void show(boolean on) {
        Tile t = getQsTile();
        if (t == null) return;
        t.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.updateTile();
    }

    @SuppressWarnings("deprecation")
    @Override public void onClick() {
        android.util.Log.i("MultiShare", "tile click running=" + KeepService.running);
        if (KeepService.running) {
            stopService(new Intent(this, KeepService.class));
            show(false);
            return;
        }
        // 権限の確認が要るので、画面を開いてそこから開始する
        Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("bg", true);
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 1, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        else startActivityAndCollapse(i);
    }
}
