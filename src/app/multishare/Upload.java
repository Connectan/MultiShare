package app.multishare;

import java.io.*;
import java.net.HttpURLConnection;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.zip.CRC32;

/**
 * 壊れない送信。通信経路によっては中身が化ける(TCPでも検出されない例を実機で確認)ため、
 * 4KBごとにCRCを付けて送り、受信側で合わなかった部分だけ送り直す。
 * 1ブロック = 番号(4) + データ(BLOCK, 末尾は0埋め) + CRC32(4)
 */
public class Upload {
    static final int BLOCK = 4096, FRAME = BLOCK + 8;

    public interface Source { InputStream open() throws IOException; }
    public interface Link { HttpURLConnection open(String path) throws IOException; }

    static long crc(byte[] b, int off, int len) {
        CRC32 c = new CRC32();
        c.update(b, off, len);
        return c.getValue();
    }

    static long crc(String s) throws UnsupportedEncodingException {
        byte[] b = s.getBytes("UTF-8");
        return crc(b, 0, b.length);
    }

    public static void send(String name, long size, Source src, Link link) throws IOException {
        String id = UUID.randomUUID().toString();
        String path = "/b?id=" + id + "&n=" + Server.enc(name) + "&s=" + size + "&c=" + crc(id + "/" + name + "/" + size);
        int blocks = (int) ((size + BLOCK - 1) / BLOCK);
        List<Integer> todo = new ArrayList<>(blocks);
        for (int i = 0; i < blocks; i++) todo.add(i);
        int errors = 0;
        int rounds = 2000 + blocks / 250; // 1回の再送は最大500ブロックなので大きさに合わせる
        for (int round = 0; round < rounds; round++) {
            try {
                String res = put(link, path, src, size, todo);
                if (res.equals("OK")) return;
                String[] p = res.split(" ");
                if (p.length < 2 || !p[0].equals("R") || Long.parseLong(p[1]) != crc(p.length > 2 ? p[2] : ""))
                    throw new IOException("bad response");
                todo = new ArrayList<>();
                if (p.length > 2) for (String s : p[2].split(",")) todo.add(Integer.parseInt(s));
                errors = 0;
            } catch (IOException | NumberFormatException e) {
                if (++errors > 8) throw new IOException(e.getMessage());
                todo = new ArrayList<>(); // 何が届いたか問い合わせ直す
            }
        }
        throw new IOException("too many errors");
    }

    private static String put(Link link, String path, Source src, long size, List<Integer> todo) throws IOException {
        HttpURLConnection c = link.open(path);
        c.setRequestMethod("PUT");
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode((long) todo.size() * FRAME);
        try (OutputStream out = c.getOutputStream()) {
            if (!todo.isEmpty()) try (InputStream in = src.open()) {
                DataInputStream data = new DataInputStream(in);
                byte[] f = new byte[FRAME];
                byte[] skip = new byte[BLOCK];
                long pos = 0;
                for (int i : todo) { // 昇順
                    for (long gap = (long) i * BLOCK - pos; gap > 0; ) {
                        int n = data.read(skip, 0, (int) Math.min(skip.length, gap));
                        if (n < 0) throw new EOFException();
                        gap -= n;
                    }
                    int n = (int) Math.min(BLOCK, size - (long) i * BLOCK);
                    Arrays.fill(f, (byte) 0);
                    ByteBuffer.wrap(f).putInt(i);
                    data.readFully(f, 4, n);
                    pos = (long) i * BLOCK + n;
                    ByteBuffer.wrap(f, BLOCK + 4, 4).putInt((int) crc(f, 0, BLOCK + 4));
                    out.write(f);
                }
            }
        }
        if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
            return b.toString("UTF-8");
        }
    }
}
