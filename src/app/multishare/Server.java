package app.multishare;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.util.*;

/** 依存なしの小さなHTTPサーバー。ブラウザ(iPhone含む)とアプリの両方が使う。 */
public class Server {
    public interface Host {
        boolean allow(String ip, String token, String agent); // 利用者の許可(ブロックする)
        List<String> names();                  // 配布中ファイル名
        long size(int i);
        InputStream open(int i) throws IOException;
        void save(String name, InputStream in, long len) throws IOException;
        File tempDir();
        void progress(String name, int percent);
    }

    private static class Part { File file; BitSet got = new BitSet(); int blocks; boolean done; }

    private final Host host;
    private final Map<String, Part> parts = new HashMap<>();
    private ServerSocket ss;

    public Server(Host host) { this.host = host; }

    public int start(int port) throws IOException {
        try { ss = new ServerSocket(port); } catch (IOException e) { ss = new ServerSocket(0); }
        File[] old = host.tempDir().listFiles((d, n) -> n.startsWith("part") && n.endsWith(".tmp"));
        if (old != null) for (File f : old) f.delete(); // 前回中断した受信の残り
        new Thread(() -> {
            while (!ss.isClosed()) {
                try {
                    Socket s = ss.accept();
                    new Thread(() -> handle(s)).start();
                } catch (IOException ignored) { }
            }
        }).start();
        return ss.getLocalPort();
    }

    public void stop() { try { if (ss != null) ss.close(); } catch (IOException ignored) { } }

    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        int c;
        while ((c = in.read()) != -1 && c != '\n') {
            if (c != '\r') b.append((char) c);
            if (b.length() > 8192) throw new IOException("header too long");
        }
        return b.toString();
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(60000);
            InputStream in = new BufferedInputStream(sock.getInputStream(), 65536);
            OutputStream out = new BufferedOutputStream(sock.getOutputStream(), 65536);
            String[] req = line(in).split(" ");
            long len = -1;
            String token = "", agent = "", hostName = "";
            int headers = 0;
            for (String h; !(h = line(in)).isEmpty(); ) {
                if (++headers > 100) throw new IOException("too many headers");
                if (h.regionMatches(true, 0, "Host:", 0, 5)) hostName = h.substring(5).trim();
                if (h.regionMatches(true, 0, "X-Token:", 0, 8)) token = h.substring(8).trim();
                if (h.regionMatches(true, 0, "User-Agent:", 0, 11)) agent = h.substring(11).trim();
                if (h.toLowerCase(Locale.ROOT).startsWith("content-length:")) len = Long.parseLong(h.substring(15).trim());
            }
            if (req.length < 2) return;
            // 正しい利用者はIPで開く。別のドメイン名で届くのはDNSリバインディング
            if (!hostName.isEmpty() && !hostName.matches("(\\d{1,3}(\\.\\d{1,3}){3}|localhost|\\[[0-9a-fA-F:.]+\\])(:\\d+)?")) {
                text(out, "403 Forbidden", "403");
                return;
            }
            String method = req[0], path = req[1];
            if (path.equals("/favicon.ico")) { text(out, "404 Not Found", ""); return; }
            if (!host.allow(sock.getInetAddress().getHostAddress(), token, agent)) { text(out, "403 Forbidden", "403"); return; }

            if (method.equals("GET") && path.equals("/")) {
                text(out, "200 OK", page());
            } else if (method.equals("GET") && path.equals("/hello")) {
                text(out, "200 OK", "ok");
            } else if (method.equals("GET") && path.startsWith("/f/")) {
                int i = Integer.parseInt(path.substring(3));
                if (i < 0 || i >= host.names().size()) { text(out, "404 Not Found", ""); return; }
                try (InputStream f = host.open(i)) {
                    head(out, "200 OK", "application/octet-stream", host.size(i),
                            "Content-Disposition: attachment; filename*=UTF-8''" + enc(host.names().get(i)) + "\r\n");
                    copy(f, out, host.size(i));
                }
            } else if (method.equals("PUT") && path.startsWith("/b?") && len >= 0 && len % Upload.FRAME == 0) {
                Map<String, String> q = new HashMap<>();
                for (String kv : path.substring(3).split("&")) {
                    int eq = kv.indexOf('=');
                    if (eq > 0) q.put(kv.substring(0, eq), URLDecoder.decode(kv.substring(eq + 1), "UTF-8"));
                }
                String id = q.get("id"), name = q.get("n");
                long size = Long.parseLong(q.get("s"));
                if (size < 0 || Upload.crc(id + "/" + name + "/" + size) != Long.parseLong(q.get("c"))) {
                    text(out, "400 Bad Request", ""); // URLが化けた: 送信側が再試行する
                    return;
                }
                text(out, "200 OK", receive(id, clean(name), size, in, len));
            } else {
                text(out, "404 Not Found", "");
            }
            out.flush();
        } catch (Exception e) {
            android(e);
        }
    }

    /** ブロックを受け取り、揃えば保存して"OK"、足りなければ "R crc 番号,番号" を返す。 */
    private String receive(String id, String name, long size, InputStream in, long len) throws IOException {
        Part p;
        synchronized (parts) {
            p = parts.get(id);
            if (p == null) {
                p = new Part();
                p.blocks = (int) ((size + Upload.BLOCK - 1) / Upload.BLOCK);
                p.file = File.createTempFile("part", null, host.tempDir());
                parts.put(id, p);
            }
        }
        synchronized (p) {
            DataInputStream data = new DataInputStream(in);
            byte[] f = new byte[Upload.FRAME];
            try (RandomAccessFile file = p.done ? null : new RandomAccessFile(p.file, "rw")) {
                for (long left = len; left > 0; left -= f.length) {
                    data.readFully(f);
                    ByteBuffer b = ByteBuffer.wrap(f);
                    int i = b.getInt(0);
                    if (file == null || i < 0 || i >= p.blocks || b.getInt(Upload.BLOCK + 4) != (int) Upload.crc(f, 0, Upload.BLOCK + 4))
                        continue;
                    file.seek((long) i * Upload.BLOCK);
                    file.write(f, 4, (int) Math.min(Upload.BLOCK, size - (long) i * Upload.BLOCK));
                    p.got.set(i);
                }
            }
            if (p.done) return "OK";
            if (p.blocks > 0) host.progress(name, p.got.cardinality() * 100 / p.blocks);
            StringBuilder miss = new StringBuilder();
            for (int i = p.got.nextClearBit(0), n = 0; i < p.blocks && n < 500; i = p.got.nextClearBit(i + 1), n++)
                miss.append(n == 0 ? "" : ",").append(i);
            if (miss.length() > 0) return "R " + Upload.crc(miss.toString()) + " " + miss;
            try (InputStream f2 = new FileInputStream(p.file)) { host.save(name, f2, size); }
            p.done = true;
            p.file.delete();
            return "OK";
        }
    }

    private static void android(Exception e) { System.err.println("Server: " + e); }

    static String clean(String n) {
        n = n.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_");
        if (n.isEmpty() || n.startsWith(".")) n = "file" + n;
        int dot = n.lastIndexOf('.');
        String ext = dot > 0 && n.length() - dot <= 16 ? n.substring(dot) : "";
        String base = n.substring(0, n.length() - ext.length());
        while ((base + ext).getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 200)
            base = base.substring(0, base.offsetByCodePoints(base.length(), -1));
        return base + ext;
    }

    public static String enc(String s) throws UnsupportedEncodingException {
        return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
    }

    static void copy(InputStream in, OutputStream out, long len) throws IOException {
        byte[] b = new byte[65536];
        while (len > 0) {
            int n = in.read(b, 0, (int) Math.min(b.length, len));
            if (n < 0) throw new EOFException("途中で切断されました");
            out.write(b, 0, n);
            len -= n;
        }
    }

    private static void head(OutputStream out, String status, String type, long len, String extra) throws IOException {
        out.write(("HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + len
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n" + extra + "\r\n").getBytes("UTF-8"));
    }

    private static void text(OutputStream out, String status, String body) throws IOException {
        byte[] b = body.getBytes("UTF-8");
        head(out, status, "text/html; charset=utf-8", b.length, "");
        out.write(b);
        out.flush();
    }

    private String page() throws IOException {
        StringBuilder h = new StringBuilder("<!DOCTYPE html><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>"
                + "<title>MultiShare</title><style>:root{color-scheme:light dark}body{font:17px system-ui,sans-serif;margin:20px}"
                + "a,label{display:block;margin:12px 0;padding:16px;border-radius:14px;background:#8884;color:inherit;text-decoration:none}"
                + "label{background:#5563f5;color:#fff;text-align:center}input{display:none}</style>"
                + "<h2 id=a></h2><label><span id=b></span><input type=file id=f multiple></label><p id=s></p><h2 id=c></h2>");
        List<String> names = host.names();
        for (int i = 0; i < names.size(); i++)
            h.append("<a href='/f/").append(i).append("'>").append(names.get(i).replace("&", "&amp;").replace("<", "&lt;")).append("</a>");
        if (names.isEmpty()) h.append("<p id=e></p>");
        h.append("<script>const D={en:['Send to this device','Choose files','Receive','Reload after the other side picks files','Sending','Failed','sent'],"
                + "ja:['この端末へ送る','ファイルを選ぶ','受け取る','相手がファイルを選んだら再読み込みしてください','送信中','失敗','件 送信完了'],"
                + "zh:['发送到此设备','选择文件','接收','对方选择文件后请刷新','正在发送','失败','个已发送'],"
                + "tw:['傳送到此裝置','選擇檔案','接收','對方選擇檔案後請重新整理','傳送中','失敗','個已傳送'],"
                + "ko:['이 기기로 보내기','파일 선택','받기','상대가 파일을 고른 뒤 새로고침하세요','보내는 중','실패','개 전송 완료']};"
                + "let l=navigator.language;const t=D[/^zh.*(TW|HK|Hant)/i.test(l)?'tw':l.slice(0,2)]||D.en;"
                + "a.textContent=t[0];b.textContent=t[1];c.textContent=t[2];if(window.e)e.textContent=t[3];"
                + "const T=[...Array(256)].map((_,n)=>{for(let k=0;k<8;k++)n=n&1?0xEDB88320^(n>>>1):n>>>1;return n>>>0});"
                + "const crc=(u,len)=>{let c=~0;for(let i=0;i<len;i++)c=T[(c^u[i])&255]^(c>>>8);return (~c)>>>0};"
                + "const str=v=>{const u=new TextEncoder().encode(v);return crc(u,u.length)};"
                + "async function up(x){const id=Date.now()+'-'+Math.random().toString(36).slice(2),B=4096,N=Math.ceil(x.size/B);"
                + "const path='/b?id='+id+'&n='+encodeURIComponent(x.name)+'&s='+x.size+'&c='+str(id+'/'+x.name+'/'+x.size);"
                + "const put=async L=>{const body=new Uint8Array(L.length*(B+8)),v=new DataView(body.buffer);"
                + "for(let k=0;k<L.length;k++){const o=k*(B+8);v.setUint32(o,L[k]);"
                + "body.set(new Uint8Array(await x.slice(L[k]*B,L[k]*B+B).arrayBuffer()),o+4);v.setUint32(o+B+4,crc(body.subarray(o),B+4))}"
                + "const r=await fetch(path,{method:'PUT',body});if(!r.ok)throw 0;return r.text()};"
                + "let err=0;for(let i=0;i<N;i+=500){try{await put([...Array(Math.min(500,N-i)).keys()].map(k=>i+k))}catch(_){}}"
                + "let todo=[];for(let n=0;n<2000+N/250;n++){try{const r=await put(todo);if(r=='OK')return;const p=r.split(' ');"
                + "if(p[0]!='R'||+p[1]!=str(p[2]||''))throw 0;todo=p[2]?p[2].split(',').map(Number):[];err=0}"
                + "catch(_){if(++err>8)throw 0;todo=[]}}throw 0}"
                + "f.onchange=async()=>{let n=0;const L=[...f.files];f.value='';for(const x of L){s.textContent=t[4]+' '+x.name;"
                + "try{await up(x);n++}catch(_){s.textContent=t[5]+': '+x.name;return}}s.textContent=n+' '+t[6]}</script>");
        return h.toString();
    }
}
