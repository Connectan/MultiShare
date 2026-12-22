package app.multishare;

import java.nio.charset.StandardCharsets;

/** 最小QRエンコーダ: バイトモード / 型番1-5 / 誤り訂正L / マスク0(最大106バイト)。 */
public class Qr {
    private static final int[] DATA = {19, 34, 55, 80, 108}, ECC = {7, 10, 15, 20, 26};

    public static boolean[][] encode(String text) {
        byte[] src = text.getBytes(StandardCharsets.UTF_8);
        int v = 0;
        while (v < 5 && src.length > DATA[v] - 2) v++;
        if (v == 5) throw new IllegalArgumentException("too long");
        int nd = DATA[v], ne = ECC[v];
        int[] cw = new int[nd + ne];
        int[] bit = {0};
        put(cw, bit, 4, 4);
        put(cw, bit, src.length, 8);
        for (byte b : src) put(cw, bit, b & 255, 8);
        put(cw, bit, 0, 4);
        for (int i = (bit[0] + 7) / 8, p = 0; i < nd; i++, p++) cw[i] = p % 2 == 0 ? 0xEC : 0x11;

        // Reed-Solomon
        int[] gen = new int[ne];
        gen[ne - 1] = 1;
        for (int i = 0, root = 1; i < ne; i++, root = mul(root, 2))
            for (int j = 0; j < ne; j++)
                gen[j] = mul(gen[j], root) ^ (j + 1 < ne ? gen[j + 1] : 0);
        int[] rem = new int[ne];
        for (int i = 0; i < nd; i++) {
            int f = cw[i] ^ rem[0];
            System.arraycopy(rem, 1, rem, 0, ne - 1);
            rem[ne - 1] = 0;
            for (int j = 0; j < ne; j++) rem[j] ^= mul(gen[j], f);
        }
        System.arraycopy(rem, 0, cw, nd, ne);

        int n = 21 + 4 * v;
        boolean[][] m = new boolean[n][n], used = new boolean[n][n];
        for (int i = 0; i < n; i++) { set(m, used, 6, i, i % 2 == 0); set(m, used, i, 6, i % 2 == 0); }
        int[][] finders = {{3, 3}, {n - 4, 3}, {3, n - 4}};
        for (int[] c : finders)
            for (int y = -4; y <= 4; y++)
                for (int x = -4; x <= 4; x++) {
                    int d = Math.max(Math.abs(x), Math.abs(y));
                    set(m, used, c[0] + x, c[1] + y, d != 2 && d != 4);
                }
        if (v > 0)
            for (int y = -2; y <= 2; y++)
                for (int x = -2; x <= 2; x++)
                    set(m, used, n - 7 + x, n - 7 + y, Math.max(Math.abs(x), Math.abs(y)) != 1);
        int fmt = 0x77C4; // L, mask 0
        for (int i = 0; i < 15; i++) {
            boolean b = (fmt >> i & 1) != 0;
            if (i < 6) set(m, used, 8, i, b);
            else if (i < 8) set(m, used, 8, i + 1, b);
            else if (i == 8) set(m, used, 7, 8, b);
            else set(m, used, 14 - i, 8, b);
            if (i < 8) set(m, used, n - 1 - i, 8, b);
            else set(m, used, 8, n - 15 + i, b);
        }
        set(m, used, 8, n - 8, true);

        int k = 0;
        for (int right = n - 1; right > 0; right -= 2) {
            if (right == 6) right = 5;
            for (int i = 0; i < n; i++) {
                int y = ((right + 1) & 2) == 0 ? n - 1 - i : i;
                for (int x = right; x > right - 2; x--) {
                    if (used[y][x]) continue;
                    boolean b = k < cw.length * 8 && (cw[k / 8] >> (7 - k % 8) & 1) != 0;
                    k++;
                    m[y][x] = b ^ ((x + y) % 2 == 0);
                }
            }
        }
        return m;
    }

    private static void set(boolean[][] m, boolean[][] used, int x, int y, boolean dark) {
        if (x < 0 || y < 0 || x >= m.length || y >= m.length) return;
        m[y][x] = dark;
        used[y][x] = true;
    }

    private static void put(int[] cw, int[] bit, int val, int len) {
        for (int i = len - 1; i >= 0; i--, bit[0]++)
            if (bit[0] / 8 < cw.length) cw[bit[0] / 8] |= (val >> i & 1) << (7 - bit[0] % 8);
    }

    private static int mul(int a, int b) {
        int r = 0;
        for (int i = 7; i >= 0; i--) {
            r = (r << 1) ^ ((r >> 7) * 0x11D);
            r ^= ((b >> i) & 1) * a;
        }
        return r;
    }
}
