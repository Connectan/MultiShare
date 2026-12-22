package app.multishare;

import android.os.Build;
import java.util.Locale;

/** メーカー判定。添字はBluetooth広告に載せる番号なので順序を変えない(追加は末尾)。 */
public class Brand {
    private static final String[][] LIST = { // {判定キー, 表示名, 色}
        {"", "Android", "#3DDC84"},
        {"google", "Google Pixel", "#4285F4"}, {"samsung", "Samsung Galaxy", "#1428A0"},
        {"sharp", "SHARP AQUOS", "#E60012"}, {"sony", "Sony Xperia", "#222222"},
        {"xiaomi", "Xiaomi", "#FF6900"}, {"redmi", "Redmi", "#E4002B"}, {"poco", "POCO", "#D9A900"},
        {"oppo", "OPPO", "#046A38"}, {"motorola", "Motorola", "#5C2D91"}, {"fcnt", "FCNT arrows", "#0068B7"},
        {"kyocera", "Kyocera", "#C8102E"}, {"asus", "ASUS", "#00539B"}, {"nothing", "Nothing", "#444444"},
        {"cmf", "CMF", "#F05A28"}, {"zte", "ZTE", "#008ED3"}, {"nubia", "Nubia", "#B8001F"},
        {"redmagic", "REDMAGIC", "#D00000"}, {"honor", "HONOR", "#00A3E0"}, {"vivo", "vivo", "#415FFF"},
        {"iqoo", "iQOO", "#B8860B"}, {"oneplus", "OnePlus", "#EB0028"}, {"realme", "realme", "#C79100"},
        {"huawei", "HUAWEI", "#C7000B"}, {"lenovo", "Lenovo", "#E2231A"}, {"tecno", "TECNO", "#0077C8"},
        {"infinix", "Infinix", "#2E7D32"}, {"rakuten", "Rakuten", "#BF0000"}};

    public static int detect(String deviceName) {
        String maker = (Build.BRAND + " " + Build.MANUFACTURER).toLowerCase(Locale.ROOT);
        String all = (maker + " " + Build.MODEL + " " + deviceName).toLowerCase(Locale.ROOT).replace(" magic", "magic");
        for (String sub : new String[]{"redmagic", "iqoo", "redmi", "poco", "cmf"}) // 派生ブランドが先
            if (all.matches("(?s).*\\b" + sub + ".*")) return index(sub);
        if (maker.contains("fujitsu") || maker.contains("arrows")) return index("fcnt");
        for (int i = 1; i < LIST.length; i++)
            if (maker.contains(LIST[i][0])) return i;
        return 0;
    }

    private static int index(String key) {
        for (int i = 1; i < LIST.length; i++) if (LIST[i][0].equals(key)) return i;
        return 0;
    }

    public static String label(int i) { return LIST[i < LIST.length ? i : 0][1]; }

    public static int color(int i) { return android.graphics.Color.parseColor(LIST[i < LIST.length ? i : 0][2]); }
}
