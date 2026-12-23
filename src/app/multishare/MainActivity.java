package app.multishare;

import android.Manifest;
import android.app.*;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.*;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.Log;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.*;
import android.graphics.drawable.BitmapDrawable;
import android.net.*;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.wifi.WifiNetworkSpecifier;
import android.provider.Settings;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.*;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

public class MainActivity extends Activity implements Server.Host {
    private static final ParcelUuid ID = ParcelUuid.fromString("0000ff5b-0000-1000-8000-00805f9b34fb");
    private static final String TAG = "MultiShare";
    private static final int SWAP = 4, MAGIC = 0x4D534832, WIFI = 1, HOTSPOT = 2, BT = 3, DONE = 0;

    private static class Item { Uri uri; String name; long size; }
    private static class Peer { BluetoothDevice dev; int psm, brand; String name; long seen; View view; }

    private final List<Item> items = new CopyOnWriteArrayList<>();
    private final Map<Integer, Peer> peers = new HashMap<>(); // UIスレッド専用
    private final Set<String> allowed = ConcurrentHashMap.newKeySet(); // 利用者が許可したIP
    private final Set<String> tokens = ConcurrentHashMap.newKeySet(); // Bluetoothで渡した合言葉(IPと混ぜない)
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Server server;
    private int port;
    private WifiManager.LocalOnlyHotspotReservation hotspot;
    private boolean hotspotStarting;
    private String[] hotInfo, hotCodes;
    private final int myId = new Random().nextInt(65536);
    private BluetoothServerSocket btServer;
    private BluetoothLeScanner scanner;
    private BluetoothLeAdvertiser advertiser;
    private final java.util.concurrent.atomic.AtomicInteger busy = new java.util.concurrent.atomic.AtomicInteger(); // 実行中の送受信の数
    private Peer pending;
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private int loadId; // UIスレッド専用
    private boolean loading;
    private Peer queued; // 読み込みが終わったら送る相手
    private boolean askedBt, visible;
    private LinearLayout nearby;
    private String myName = Build.MODEL;
    private TextView status, files, info, searching;
    private String lastStatus = "";
    private int myBrand;
    private LinearLayout codes;
    private boolean codesShown; // 画面を作り直したらQRも出し直す
    private String[] shownHot;
    private Locale uiLocale;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        String dn = Settings.Global.getString(getContentResolver(), "device_name");
        if (dn != null && !dn.isEmpty()) myName = dn;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        myBrand = Brand.detect(myName);
        uiLocale = getResources().getConfiguration().getLocales().get(0);
        buildUi();

        server = new Server(this);
        try { port = server.start(8080); } catch (IOException e) { say(getString(R.string.server_fail, e.getMessage())); }
        say(getString(R.string.ready));

        List<String> need = new ArrayList<>();
        need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        need.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (Build.VERSION.SDK_INT >= 31) {
            need.add(Manifest.permission.BLUETOOTH_CONNECT);
            need.add(Manifest.permission.BLUETOOTH_SCAN);
            need.add(Manifest.permission.BLUETOOTH_ADVERTISE);
        }
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        if (Build.VERSION.SDK_INT >= 33) need.add("android.permission.POST_NOTIFICATIONS");
        requestPermissions(need.toArray(new String[0]), 2);
        instance = this;
        registerReceiver(btState, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
        takeShared(getIntent());
        startBackground(getIntent());
    }

    private final BroadcastReceiver btState = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            int s = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
            if (s == BluetoothAdapter.STATE_TURNING_OFF || s == BluetoothAdapter.STATE_OFF) {
                stopBle();
                try { if (btServer != null) btServer.close(); } catch (IOException ignored) { } // busy中でも作り直す
                btServer = null;
                for (Peer p : peers.values()) nearby.removeView(p.view);
                peers.clear();
                searching.setVisibility(View.VISIBLE);
                say(getString(R.string.bt_on));
            } else if (s == BluetoothAdapter.STATE_ON) startBle();
        }
    };

    @Override public void onBackPressed() {
        // Android 11以前は「戻る」で終了してしまうので、待機中は裏に回すだけにする
        if (KeepService.running) moveTaskToBack(true);
        else super.onBackPressed();
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        setTheme(R.style.App); // ライト/ダーク切替: サーバーを止めずに画面だけ作り直す
        getWindow().setBackgroundDrawableResource(R.color.bg);
        getWindow().setStatusBarColor(getColor(R.color.bg));
        getWindow().setNavigationBarColor(getColor(R.color.bg));
        getWindow().getDecorView().setSystemUiVisibility((c.uiMode & 0x30) == 0x20 ? 0
                : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        // 言語が変わったら、古い言語で覚えている文言も差し替える
        Locale now = c.getLocales().get(0);
        if (!now.equals(uiLocale)) {
            uiLocale = now;
            if (busy.get() == 0) lastStatus = said = getString(R.string.ready);
            if (KeepService.running) Notices.keep(this);
        }
        buildUi();
        if (codesShown && (shownHot == null || hotspot != null)) showCodes(shownHot);
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) { startBle(); }

    @Override protected void onStart() { super.onStart(); visible = true; startBle(); ui.post(expire); }

    @Override protected void onStop() { visible = false; if (!KeepService.running) stopBle(); ui.removeCallbacks(expire); super.onStop(); }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); takeShared(i); startBackground(i); }

    @Override protected void onDestroy() {
        stopService(new Intent(this, KeepService.class));
        instance = null;
        unregisterReceiver(btState);
        loadId++; // 読み込み中の結果は捨てる
        loader.shutdownNow();
        server.stop();
        stopBle();
        if (hotspot != null) hotspot.close();
        super.onDestroy();
    }

    // ---- ファイル選択 ----

    @Override protected void onActivityResult(int code, int result, Intent d) {
        if (code == 3) { startBle(); return; }
        Peer target = pending;
        pending = null;
        if (code != 1 || result != RESULT_OK || d == null) return;
        List<Uri> uris = new ArrayList<>();
        ClipData c = d.getClipData();
        if (c != null) for (int i = 0; i < c.getItemCount(); i++) uris.add(c.getItemAt(i).getUri());
        else uris.add(d.getData());
        load(uris, target);
    }

    private void takeShared(Intent i) {
        if ((i.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return;
        String a = i.getAction();
        if (Intent.ACTION_SEND.equals(a)) {
            load(Collections.singletonList(i.getParcelableExtra(Intent.EXTRA_STREAM)), null);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(a)) {
            ArrayList<Uri> l = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (l != null) load(l, null);
        }
    }

    /** サイズ不明のファイルは全部読んで数えるので、UIスレッドではやらない。揃ってから差し替える。 */
    private void load(List<Uri> uris, Peer target) {
        items.clear(); // 読み込み中に前の選択を送らないように
        showSelected();
        int my = ++loadId;
        loading = true;
        queued = target;
        loader.execute(() -> {
            List<Item> l = new ArrayList<>();
            for (Uri u : uris) add(u, l);
            ui.post(() -> {
                if (my != loadId) return; // 後から選び直された
                items.addAll(l);
                showSelected();
                loading = false;
                Peer to = queued;
                queued = null;
                if (to != null && !items.isEmpty()) send(to);
            });
        });
    }

    private void add(Uri u, List<Item> to) {
        // file:// は自アプリ内部のファイルを盗まれる恐れがあるので受け付けない
        if (u == null || !"content".equals(u.getScheme())) return;
        try {
            Item it = new Item();
            it.uri = u;
            it.name = "file";
            try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst() && c.getString(0) != null) it.name = c.getString(0);
            }
            try (AssetFileDescriptor f = getContentResolver().openAssetFileDescriptor(u, "r")) {
                it.size = f.getLength();
            }
            if (it.size < 0) { // サイズ不明なら数える
                it.size = 0;
                try (InputStream in = getContentResolver().openInputStream(u)) {
                    byte[] b = new byte[65536];
                    for (int n; (n = in.read(b)) > 0; ) it.size += n;
                }
            }
            to.add(it);
        } catch (Exception e) {
            say(getString(R.string.read_fail, e.getMessage()));
        }
    }

    // ---- Server.Host ----

    public List<String> names() {
        List<String> l = new ArrayList<>();
        for (Item i : items) l.add(i.name);
        return l;
    }

    public File tempDir() { return getCacheDir(); }

    public void progress(String name, int percent) { Notices.progress(this, getString(R.string.receiving_short), name, percent); }

    private static MainActivity instance;

    static void backgroundOff() {
        MainActivity a = instance;
        if (a != null && !a.visible) a.stopBle();
    }

    private void startBackground(Intent i) {
        if (i.getBooleanExtra("bg", false)) {
            i.removeExtra("bg");
            startForegroundService(new Intent(this, KeepService.class));
        }
    }

    public long size(int i) { return items.get(i).size; }

    public InputStream open(int i) throws IOException { return getContentResolver().openInputStream(items.get(i).uri); }

    public boolean allow(String ip, String token, String agent) {
        String kind = agent.contains("iPhone") ? "iPhone" : agent.contains("iPad") ? "iPad" : agent.contains("Mac OS") ? "Mac"
                : agent.contains("Windows") ? "Windows" : agent.contains("Android") ? "Android" : "Browser";
        return tokens.contains(token) || ask(ip, ip, getString(R.string.allow_ip, kind + " (" + ip + ")"));
    }

    private final Map<String, Long> refused = new HashMap<>(); // ask()の中だけで使う

    /** who=許可を覚える相手(覚えないならnull)、key=拒否を覚える相手 */
    private synchronized boolean ask(String who, String key, String message) {
        if (who != null && allowed.contains(who)) return true;
        Long at = refused.get(key);
        if (at != null && SystemClock.elapsedRealtime() - at < 30_000) return false;
        CountDownLatch latch = new CountDownLatch(1);
        boolean[] ok = {false};
        AlertDialog[] dlg = {null};
        ui.post(() -> {
            if (isFinishing()) { latch.countDown(); return; }
            dlg[0] = new AlertDialog.Builder(this).setTitle(R.string.allow_title)
                    .setMessage(message)
                    .setPositiveButton(R.string.allow, (d, w) -> ok[0] = true)
                    .setNegativeButton(R.string.deny, null)
                    .setOnDismissListener(d -> latch.countDown()).show();
            if (!visible) Notices.ask(this, message);
        });
        try { latch.await(50, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        Notices.askClosed(this);
        ui.post(() -> { if (dlg[0] != null && !isFinishing()) dlg[0].dismiss(); });
        if (ok[0] && who != null) allowed.add(who);
        if (!ok[0]) refused.put(key, SystemClock.elapsedRealtime());
        return ok[0];
    }

    public void save(String name, InputStream in, long len) throws IOException {
        say(getString(R.string.receiving, name));
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/MultiShare");
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            ContentResolver r = getContentResolver();
            Uri u = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (u == null) throw new IOException("保存先を作れません");
            boolean done = false;
            try {
                try (OutputStream out = r.openOutputStream(u)) { Server.copy(in, out, len); }
                v.clear();
                v.put(MediaStore.MediaColumns.IS_PENDING, 0);
                r.update(u, v, null, null);
                done = true;
            } finally {
                if (!done) r.delete(u, null, null);
            }
        } else { // Android 8-9: アプリ専用フォルダ
            File f = new File(getExternalFilesDir(null), name);
            for (int i = 1; f.exists(); i++) f = new File(getExternalFilesDir(null), i + "_" + name);
            boolean done = false;
            try (OutputStream out = new FileOutputStream(f)) {
                Server.copy(in, out, len);
                done = true;
            } finally {
                if (!done) f.delete();
            }
        }
        say(getString(R.string.received, name));
        if (busy.get() == 0) Notices.done(this, getString(R.string.received, name)); // ブラウザからの受信
    }

    // ---- 近くの端末の発見 (BLE・ペアリング不要) ----

    private BluetoothAdapter adapter() { return BluetoothAdapter.getDefaultAdapter(); }

    private boolean btPermitted() {
        if (Build.VERSION.SDK_INT < 31) return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == 0;
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == 0
                && checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == 0
                && checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == 0;
    }

    @SuppressWarnings("MissingPermission")
    private void startBle() {
        if ((!visible && !KeepService.running) || scanner != null) return;
        if (adapter() == null || Build.VERSION.SDK_INT < 29) { say(getString(R.string.bt_unsupported)); return; }
        if (!btPermitted()) return;
        if (!adapter().isEnabled()) {
            if (!askedBt) { askedBt = true; startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 3); }
            say(getString(R.string.bt_on));
            return;
        }
        try {
            if (btServer == null) {
                btServer = adapter().listenUsingInsecureL2capChannel();
                acceptLoop(btServer);
            }
            scanner = adapter().getBluetoothLeScanner();
            scanner.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scan);
            advertise();
            say(getString(R.string.ready));
        } catch (Exception e) {
            say(getString(R.string.bt_fail, e.getMessage()));
        }
    }

    @SuppressWarnings("MissingPermission")
    private void advertise() {
        advertiser = adapter().getBluetoothLeAdvertiser();
        if (advertiser == null) { say(getString(R.string.no_adv)); return; }
        String n = myName; // 広告は31バイトまで: 名前は20バイトに切る
        while (n.getBytes().length > 19) n = n.substring(0, n.offsetByCodePoints(n.length(), -1));
        byte[] name = n.getBytes();
        byte[] data = java.nio.ByteBuffer.allocate(5 + name.length)
                .putShort((short) btServer.getPsm()).putShort((short) myId).put((byte) myBrand).put(name).array();
        advertiser.startAdvertising(new AdvertiseSettings.Builder()
                        .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                        .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH).setConnectable(true).build(),
                new AdvertiseData.Builder().addServiceData(ID, data).build(), adv);
    }

    @SuppressWarnings("MissingPermission")
    private void stopBle() {
        try { if (scanner != null) scanner.stopScan(scan); } catch (Exception ignored) { }
        try { if (advertiser != null) advertiser.stopAdvertising(adv); } catch (Exception ignored) { }
        scanner = null;
        advertiser = null;
        if (busy.get() == 0) {
            try { if (btServer != null) btServer.close(); } catch (IOException ignored) { }
            btServer = null;
        }
    }

    private final AdvertiseCallback adv = new AdvertiseCallback() {
        @Override public void onStartFailure(int e) { say(getString(R.string.no_adv)); }
    };

    private final ScanCallback scan = new ScanCallback() {
        @Override public void onScanFailed(int e) { say(getString(R.string.bt_fail, String.valueOf(e))); }

        @Override public void onScanResult(int type, ScanResult r) {
            byte[] d = r.getScanRecord() == null ? null : r.getScanRecord().getServiceData(ID);
            if (d == null || d.length < 5) return;
            java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(d);
            int psm = b.getShort() & 0xffff, id = b.getShort() & 0xffff;
            Peer p = peers.get(id);
            if (p == null) {
                Peer n = new Peer();
                n.brand = d[4] & 255;
                n.name = new String(d, 5, d.length - 5);
                // 相手がアプリを再起動するとIDが変わる: 同じ名前の古い項目は消す
                for (Iterator<Peer> i = peers.values().iterator(); i.hasNext(); ) {
                    Peer q = i.next();
                    if (q.name.equals(n.name) && SystemClock.elapsedRealtime() - q.seen > 3000) { nearby.removeView(q.view); i.remove(); }
                }
                n.view = peerCard(n);
                nearby.addView(n.view);
                peers.put(id, p = n);
                searching.setVisibility(View.GONE);
            }
            p.dev = r.getDevice();
            p.psm = psm;
            p.seen = SystemClock.elapsedRealtime();
        }
    };

    private final Runnable expire = new Runnable() {
        public void run() {
            for (Iterator<Peer> i = peers.values().iterator(); i.hasNext(); ) {
                Peer p = i.next();
                if (busy.get() == 0 && SystemClock.elapsedRealtime() - p.seen > 15000) { nearby.removeView(p.view); i.remove(); }
            }
            searching.setVisibility(peers.isEmpty() ? View.VISIBLE : View.GONE);
            ui.postDelayed(this, 3000);
        }
    };

    // ---- 送信: Bluetoothで話し合い → 同じWi-Fi → 相手のホットスポット → Bluetooth ----

    private void send(Peer p) {
        if (loading) { queued = p; return; }
        if (items.isEmpty()) {
            pending = p;
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 1);
            return;
        }
        if (busy.get() > 0) return;
        busy.incrementAndGet();
        List<Item> list = new ArrayList<>(items);
        new Thread(() -> {
            try { transfer(p, list); }
            catch (Exception e) { say(getString(R.string.send_fail, e.getMessage())); }
            finally { busy.decrementAndGet(); Notices.done(this, lastStatusNow()); }
        }).start();
    }

    @SuppressWarnings("MissingPermission")
    private void transfer(Peer p, List<Item> list) throws Exception {
        say(getString(R.string.connecting, p.name));
        BluetoothSocket s = null;
        for (int i = 0; s == null; i++) { // BLE接続は一度では失敗することがある
            BluetoothSocket t = p.dev.createInsecureL2capChannel(p.psm);
            try { t.connect(); s = t; }
            catch (IOException e) { t.close(); if (i == 2) throw e; Thread.sleep(800); }
        }
        try (BluetoothSocket sock = s) {
            DataInputStream in = new DataInputStream(new BufferedInputStream(sock.getInputStream(), 65536));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(sock.getOutputStream(), 8192));
            long total = 0;
            for (Item it : list) total += it.size;
            out.writeInt(MAGIC);
            out.writeUTF(myName);
            out.writeInt(list.size());
            out.writeLong(total);
            out.flush();
            say(getString(R.string.waiting, p.name));
            if (!in.readBoolean()) { say(getString(R.string.rejected)); return; }
            String token = in.readUTF(), ips = in.readUTF();
            int peerPort = in.readInt();

            String url = reach(null, ips, peerPort, token, 3);
            if (url != null) {
                out.writeByte(WIFI);
                out.flush();
                sendHttp(null, url, token, list);
                finish(out, in);
                return;
            }
            if (hotspotSend(out, in, peerPort, token, list)) return;
            // ここから低速なBluetooth。遅ければ途中で一度だけホットスポットを試し直す
            say(getString(R.string.slow_bt));
            boolean retried = false;
            long start = SystemClock.elapsedRealtime(), sent = 0;
            byte[] buf = new byte[4096];
            while (!list.isEmpty()) {
                Item it = list.get(0);
                out.writeByte(BT);
                out.writeUTF(it.name);
                out.writeLong(it.size);
                boolean abort = false;
                try (InputStream f = progress(it, getString(R.string.via_bt))) {
                    for (long left = it.size; left > 0 && !abort; ) {
                        int n = f.read(buf, 0, (int) Math.min(buf.length, left));
                        if (n < 0) throw new EOFException();
                        out.writeInt(n);
                        out.write(buf, 0, n);
                        out.flush();
                        left -= n;
                        sent += n;
                        long ms = SystemClock.elapsedRealtime() - start;
                        abort = left > 0 && !retried && ms > 8000 && sent * 1000 / ms < 300_000 && total - sent > 1_000_000;
                    }
                }
                if (abort) out.writeInt(-1);
                out.flush();
                in.readBoolean();
                if (!abort) list.remove(0);
                else {
                    retried = true;
                    Log.i(TAG, "bluetooth slow, retry hotspot");
                    if (hotspotSend(out, in, peerPort, token, list)) return;
                    say(getString(R.string.slow_bt));
                }
            }
            finish(out, in);
        }
    }

    /** 相手→自分の順にホットスポットを立てて高速送信。成功すれば後始末まで行いtrue。 */
    private boolean hotspotSend(DataOutputStream out, DataInputStream in, int peerPort, String token, List<Item> list)
            throws IOException, InterruptedException {
        // 1) 相手がホットスポット、こちらが接続
        if (((WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE)).isWifiEnabled()) {
            out.writeByte(HOTSPOT);
            out.flush();
            String ssid = in.readUTF(), pass = in.readUTF(), ips = in.readUTF();
            Log.i(TAG, "peer hotspot " + !ssid.isEmpty());
            try {
                if (!ssid.isEmpty() && joinAndSend(ssid, pass, ips, peerPort, token, list)) { finish(out, in); return true; }
            } catch (IOException e) { Log.w(TAG, "send via peer hotspot", e); }
        }
        // 2) 役割を入れ替え: こちらがホットスポット、相手が接続
        boolean mine = hotspot == null;
        String[] h = hotspotBlocking();
        Log.i(TAG, "own hotspot " + !h[0].isEmpty());
        if (h[0].isEmpty()) return false;
        try {
            out.writeByte(SWAP);
            out.writeUTF(h[0]);
            out.writeUTF(h[1]);
            out.flush();
            if (!in.readBoolean()) return false;
            String url = reach(null, in.readUTF(), peerPort, token, 5);
            boolean ok = false;
            try {
                if (url != null) { sendHttp(null, url, token, list); ok = true; }
            } catch (IOException e) { Log.w(TAG, "send via own hotspot", e); }
            out.writeByte(DONE); // 相手はここで接続を切る
            out.flush();
            if (ok) finish(out, in);
            return ok;
        } finally {
            if (mine) closeHotspot();
        }
    }

    private void closeHotspot() {
        ui.post(() -> { if (hotspot != null) { hotspot.close(); hotspot = null; } });
    }

    private void finish(DataOutputStream out, DataInputStream in) throws IOException {
        out.writeByte(DONE);
        out.flush();
        in.readBoolean(); // 相手が受け取るまで切らない
        say(getString(R.string.sent));
    }

    private InputStream progress(Item it, String label) throws IOException {
        return new FilterInputStream(getContentResolver().openInputStream(it.uri)) {
            long done;
            int last = -1;
            @Override public int read(byte[] b, int off, int len) throws IOException {
                int n = super.read(b, off, len);
                if (n > 0) {
                    done += n;
                    int pct = (int) (done * 100 / Math.max(1, it.size));
                    if (pct != last) {
                        say(label + " " + (last = pct) + "%: " + it.name);
                        Notices.progress(MainActivity.this, label, it.name, pct);
                    }
                }
                return n;
            }
        };
    }

    private static class Aborted extends IOException { }

    /** [長さ, データ]の連続を読む。長さ-1は送信側の中断。 */
    private static InputStream chunked(DataInputStream in) {
        return new InputStream() {
            int left;
            @Override public int read() throws IOException { throw new IOException("unused"); }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (left == 0) {
                    left = in.readInt();
                    if (left == -1) throw new Aborted();
                    if (left <= 0) throw new IOException("bad chunk");
                }
                int n = in.read(b, off, Math.min(len, left));
                if (n > 0) left -= n;
                return n;
            }
        };
    }

    private InputStream counting(String name, InputStream source, long size) {
        return new FilterInputStream(source) {
            long done;
            @Override public int read(byte[] b, int off, int len) throws IOException {
                int n = super.read(b, off, len);
                if (n > 0) MainActivity.this.progress(name, (int) ((done += n) * 100 / Math.max(1, size)));
                return n;
            }
        };
    }

    private String reach(Network n, String ips, int peerPort, String token, int tries) {
        for (int t = 0; t < tries; t++) {
            for (String ip : ips.split(",")) {
                if (ip.isEmpty()) continue;
                String url = "http://" + ip + ":" + peerPort;
                try {
                    HttpURLConnection c = connect(n, url + "/hello");
                    c.setRequestProperty("X-Token", token);
                    c.setConnectTimeout(2000);
                    c.setReadTimeout(4000);
                    if (c.getResponseCode() == 200) return url;
                } catch (IOException ignored) { }
            }
            if (t + 1 < tries) SystemClock.sleep(1000);
        }
        return null;
    }

    private void sendHttp(Network n, String url, String token, List<Item> list) throws IOException {
        while (!list.isEmpty()) {
            Item it = list.get(0);
            Upload.send(it.name, it.size, () -> progress(it, getString(R.string.via_wifi)), path -> {
                HttpURLConnection c = connect(n, url + path);
                c.setRequestProperty("X-Token", token);
                return c;
            });
            list.remove(0); // 届いた分は、別の経路でやり直すときに送らない
        }
    }

    private boolean joinAndSend(String ssid, String pass, String ips, int peerPort, String token, List<Item> list)
            throws IOException {
        return onHotspot(ssid, pass, net -> {
            String url = reach(net, ips, peerPort, token, 4);
            if (url == null) return false;
            sendHttp(net, url, token, list);
            return true;
        });
    }

    private interface NetTask { boolean run(Network n) throws IOException; }

    /** 相手のホットスポットに接続している間にtaskを実行する。接続できなければfalse。 */
    private boolean onHotspot(String ssid, String pass, NetTask task) throws IOException {
        if (Build.VERSION.SDK_INT < 29) return false;
        say(getString(R.string.joining));
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        CountDownLatch latch = new CountDownLatch(1);
        Network[] net = {null};
        ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) { net[0] = n; latch.countDown(); }
            @Override public void onUnavailable() { latch.countDown(); }
        };
        try {
            WifiNetworkSpecifier.Builder spec = new WifiNetworkSpecifier.Builder().setSsid(ssid);
            if (!pass.isEmpty()) spec.setWpa2Passphrase(pass);
            cm.requestNetwork(new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(spec.build()).build(), cb, 30000);
        } catch (Exception e) { Log.w(TAG, "join request", e); return false; }
        try {
            latch.await(35, TimeUnit.SECONDS);
            Log.i(TAG, "joined " + (net[0] != null));
            return net[0] != null && task.run(net[0]);
        } catch (InterruptedException e) {
            return false;
        } finally {
            cm.unregisterNetworkCallback(cb);
        }
    }

    // ---- 受信 ----

    private void acceptLoop(BluetoothServerSocket server) {
        new Thread(() -> {
            while (true) {
                BluetoothSocket s;
                try { s = server.accept(); } catch (IOException e) { return; }
                busy.incrementAndGet();
                try (BluetoothSocket sock = s) { receive(sock); }
                catch (Exception e) { say(getString(R.string.recv_fail, e.getMessage())); }
                finally { busy.decrementAndGet(); Notices.done(this, lastStatusNow()); }
            }
        }).start();
    }

    private void receive(BluetoothSocket sock) throws Exception {
        DataInputStream in = new DataInputStream(new BufferedInputStream(sock.getInputStream(), 65536));
        DataOutputStream out = new DataOutputStream(sock.getOutputStream());
        if (in.readInt() != MAGIC) return;
        String from = in.readUTF();
        int count = in.readInt();
        long total = in.readLong();
        boolean ok = ask(null, sock.getRemoteDevice().getAddress(), getString(R.string.allow_recv, from, count, android.text.format.Formatter.formatFileSize(this, total)));
        out.writeBoolean(ok);
        if (!ok) { out.flush(); in.read(); return; }
        String token = UUID.randomUUID().toString();
        tokens.add(token);
        out.writeUTF(token);
        out.writeUTF(String.join(",", addresses().keySet()));
        out.writeInt(port);
        out.flush();
        boolean[] mine = {false}; // この受信のために起動したホットスポット
        try {
            for (int cmd; (cmd = in.readByte()) != DONE; ) {
                if (cmd == HOTSPOT) {
                    mine[0] = hotspot == null;
                    String[] h = hotspotBlocking();
                    out.writeUTF(h[0]);
                    out.writeUTF(h[1]);
                    out.writeUTF(h[2]);
                    out.flush();
                } else if (cmd == SWAP) {
                    if (mine[0]) { closeHotspot(); mine[0] = false; Thread.sleep(1500); }
                    String ssid = in.readUTF(), pass = in.readUTF();
                    boolean[] told = {false};
                    try {
                        onHotspot(ssid, pass, net -> {
                            List<String> ips = new ArrayList<>();
                            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
                            for (int t = 0; t < 10 && ips.isEmpty(); t++) {
                                LinkProperties lp = cm.getLinkProperties(net);
                                if (lp != null) for (LinkAddress a : lp.getLinkAddresses())
                                    if (a.getAddress() instanceof Inet4Address) ips.add(a.getAddress().getHostAddress());
                                if (ips.isEmpty()) SystemClock.sleep(500);
                            }
                            told[0] = true;
                            out.writeBoolean(true);
                            out.writeUTF(String.join(",", ips));
                            out.flush();
                            in.readByte(); // 送信側がHTTPで送り終える(DONE)まで接続を保つ
                            return true;
                        });
                    } finally {
                        if (!told[0]) { out.writeBoolean(false); out.flush(); }
                    }
                } else if (cmd == BT) {
                    String name = Server.clean(in.readUTF());
                    long size = in.readLong();
                    boolean saved = true;
                    try { save(name, counting(name, chunked(in), size), size); }
                    catch (Aborted e) { saved = false; }
                    out.writeBoolean(saved);
                    out.flush();
                }
            }
            out.writeBoolean(true);
            out.flush();
            try { in.read(); } catch (IOException ignored) { } // 相手が閉じるまで待つ
        } finally {
            tokens.remove(token);
            if (mine[0]) closeHotspot();
        }
    }

    /** {SSID, パスワード, IP一覧}。失敗時は空文字。 */
    private String[] hotspotBlocking() throws InterruptedException {
        String[] res = {"", "", ""};
        CountDownLatch latch = new CountDownLatch(1);
        boolean[] gaveUp = {false}; // UIスレッド専用
        ui.post(() -> startHotspot(h -> {
            if (gaveUp[0]) { // 待つのをやめた後に起動した
                if (h != null && hotspot != null) { hotspot.close(); hotspot = null; }
                return;
            }
            if (h != null) { res[0] = h[0]; res[1] = h[1]; res[2] = h[2]; }
            latch.countDown();
        }));
        if (!latch.await(20, TimeUnit.SECONDS)) {
            ui.post(() -> {
                if (latch.getCount() > 0) gaveUp[0] = true;
                else if (hotspot != null) { hotspot.close(); hotspot = null; } // 時間切れと同時に起動した
            });
            return new String[]{"", "", ""};
        }
        return res;
    }

    private static HttpURLConnection connect(Network n, String url) throws IOException {
        URL u = new URL(url);
        HttpURLConnection c = (HttpURLConnection) (n == null ? u.openConnection(java.net.Proxy.NO_PROXY) : n.openConnection(u, java.net.Proxy.NO_PROXY));
        c.setConnectTimeout(5000);
        c.setReadTimeout(65000);
        return c;
    }

    // ---- ホットスポットとQR ----

    private Map<String, String> addresses() { // IP -> インターフェース名
        Map<String, String> m = new LinkedHashMap<>();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.getName().matches("(rmnet|ccmni|tun|dummy|lo|pdp|v4-).*")) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses()))
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) m.put(a.getHostAddress(), n.getName());
            }
        } catch (SocketException ignored) { }
        return m;
    }

    @SuppressWarnings({"MissingPermission", "deprecation"})
    private void startHotspot(Consumer<String[]> done) {
        if (hotspotStarting) { if (done != null) done.accept(null); return; }
        if (hotspot != null) { if (done != null) done.accept(hotInfo); else showCodes(hotCodes); return; }
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        Set<String> before = new HashSet<>(addresses().keySet());
        hotspotStarting = true;
        say(getString(R.string.hs_starting));
        try {
            wm.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {
                @Override public void onStarted(WifiManager.LocalOnlyHotspotReservation r) {
                    if (isDestroyed()) { r.close(); return; }
                    hotspot = r;
                    String ssid, pass;
                    if (Build.VERSION.SDK_INT >= 30) {
                        ssid = r.getSoftApConfiguration().getSsid();
                        pass = r.getSoftApConfiguration().getPassphrase();
                    } else {
                        WifiConfiguration c = r.getWifiConfiguration();
                        ssid = c.SSID;
                        pass = c.preSharedKey;
                    }
                    String wifi = "WIFI:T:" + (pass == null ? "nopass" : "WPA") + ";S:" + esc(ssid)
                            + ";P:" + esc(pass == null ? "" : pass) + ";;";
                    String key = pass == null ? "" : pass;
                    say(getString(R.string.hs_started, ssid));
                    ui.postDelayed(() -> {
                        hotspotStarting = false; // IP一覧が揃うまでは「起動中」
                        Set<String> ips = new LinkedHashSet<>(addresses().keySet());
                        ips.removeAll(before);
                        if (ips.isEmpty()) ips = addresses().keySet();
                        hotInfo = new String[]{ssid, key, String.join(",", ips)};
                        hotCodes = new String[]{wifi, String.join(",", before)};
                        if (done != null) done.accept(hotInfo);
                        else showCodes(hotCodes);
                    }, 1500);
                }
                @Override public void onFailed(int reason) {
                    hotspotStarting = false;
                    say(getString(R.string.hs_failed, String.valueOf(reason)));
                    if (done != null) done.accept(null);
                }
                @Override public void onStopped() { hotspot = null; }
            }, ui);
        } catch (Exception e) {
            hotspotStarting = false;
            say(getString(R.string.hs_failed, e.getMessage()));
            if (done != null) done.accept(null);
        }
    }

    private static String esc(String s) { return s.replaceAll("([\\\\;,:\"])", "\\\\$1"); }

    /** hot = {Wi-Fi用QR文字列, 起動前のIP一覧} または null */
    private void showCodes(String[] hot) {
        codesShown = true;
        shownHot = hot;
        codes.removeAllViews();
        Map<String, String> all = addresses();
        List<String> ips = new ArrayList<>();
        for (String ip : all.keySet()) if (hot == null || !Arrays.asList(hot[1].split(",")).contains(ip)) ips.add(ip);
        if (ips.isEmpty()) ips.addAll(all.keySet());
        if (hot != null) qr(getString(R.string.qr_wifi), hot[0]);
        if (ips.isEmpty()) {
            info.setText(R.string.no_wifi);
            return;
        }
        info.setText(R.string.browser_ok);
        for (String ip : ips) qr((hot != null ? "2. " : "") + "http://" + ip + ":" + port, "http://" + ip + ":" + port);
    }

    private void qr(String label, String data) {
        boolean[][] m;
        try { m = Qr.encode(data); } catch (IllegalArgumentException e) { say("QR生成不可: " + data); return; }
        int n = m.length + 8;
        Bitmap b = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < n; y++)
            for (int x = 0; x < n; x++)
                b.setPixel(x, y, x >= 4 && y >= 4 && x < n - 4 && y < n - 4 && m[y - 4][x - 4] ? Color.BLACK : Color.WHITE);
        label(codes, 14, R.color.fg).setText(label);
        ImageView v = new ImageView(this);
        BitmapDrawable d = new BitmapDrawable(getResources(), b);
        d.setFilterBitmap(false);
        v.setImageDrawable(d);
        int size = Math.min(getResources().getDisplayMetrics().widthPixels - 160, 800);
        codes.addView(v, new LinearLayout.LayoutParams(size, size));
    }

    // ---- UI ----

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private void buildUi() {
        LinearLayout root = column();
        root.setPadding(dp(20), dp(20), dp(20), dp(32));

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.mipmap.ic_launcher);
        head.addView(icon, new LinearLayout.LayoutParams(dp(52), dp(52)));
        LinearLayout titles = column();
        titles.setPadding(dp(14), 0, 0, 0);
        label(titles, 24, R.color.fg).setText("MultiShare");
        label(titles, 13, R.color.sub).setText(myName + " · " + Brand.label(myBrand));
        head.addView(titles);
        root.addView(head);

        status = card(label(root, 14, R.color.fg), R.color.soft);
        status.setText(lastStatus);
        button(root, getString(R.string.pick), true, v -> startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 1));
        files = label(root, 13, R.color.sub);
        showSelected();

        label(root, 16, R.color.fg).setText(R.string.nearby);
        nearby = column();
        root.addView(nearby);
        searching = label(root, 13, R.color.sub);
        searching.setText(R.string.searching);
        for (Peer p : peers.values()) nearby.addView(p.view = peerCard(p));
        searching.setVisibility(peers.isEmpty() ? View.VISIBLE : View.GONE);

        button(root, getString(R.string.qr), false, v -> showCodes(null));
        button(root, getString(R.string.hotspot), false, v -> startHotspot(null));
        if (Build.VERSION.SDK_INT >= 33) button(root, getString(R.string.add_tile), false, v ->
                getSystemService(StatusBarManager.class).requestAddTileService(new ComponentName(this, ShareTile.class),
                        getString(R.string.tile), android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_tile),
                        getMainExecutor(), result -> { }));
        info = label(root, 14, R.color.sub);
        codes = column();
        root.addView(codes);

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(root);
        setContentView(scroll);
    }

    private void showSelected() {
        files.setText(items.isEmpty() ? getString(R.string.none_selected)
                : getString(R.string.selected, items.size(), String.join(", ", names())));
    }

    private View peerCard(Peer p) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(14), dp(14), dp(14));
        row.setBackground(ripple(round(getColor(R.color.card), 18)));
        TextView badge = new TextView(this);
        badge.setText(Brand.label(p.brand).substring(0, 1).toUpperCase(Locale.ROOT));
        badge.setTextColor(Color.WHITE);
        badge.setTextSize(20);
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(round(Brand.color(p.brand), 24));
        row.addView(badge, new LinearLayout.LayoutParams(dp(48), dp(48)));
        LinearLayout t = column();
        t.setPadding(dp(14), 0, 0, 0);
        label(t, 17, R.color.fg).setText(p.name);
        label(t, 13, R.color.sub).setText(Brand.label(p.brand));
        row.addView(t);
        row.setOnClickListener(v -> send(p));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        row.setLayoutParams(lp);
        return row;
    }

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private TextView label(LinearLayout p, int sp, int color) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(getColor(color));
        t.setPadding(0, dp(4), 0, dp(4));
        p.addView(t);
        return t;
    }

    private TextView card(TextView t, int color) {
        t.setPadding(dp(16), dp(12), dp(16), dp(12));
        t.setBackground(round(getColor(color), 16));
        ((LinearLayout.LayoutParams) t.getLayoutParams()).topMargin = dp(16);
        return t;
    }

    private GradientDrawable round(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }

    private RippleDrawable ripple(GradientDrawable d) {
        return new RippleDrawable(ColorStateList.valueOf(0x33888888), d, null);
    }

    private void button(LinearLayout p, String text, boolean primary, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setStateListAnimator(null);
        b.setTextColor(getColor(primary ? R.color.card : R.color.accent));
        b.setBackground(ripple(round(getColor(primary ? R.color.accent : R.color.soft), 28)));
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(56));
        lp.topMargin = dp(14);
        p.addView(b, lp);
    }

    // say()はUIスレッドに積むので、直前の文言を読むときは順番を守る
    private String lastStatusNow() { return said; }

    private volatile String said = "";

    private void say(String s) { said = s; Log.i(TAG, s); ui.post(() -> status.setText(lastStatus = s)); }
}
