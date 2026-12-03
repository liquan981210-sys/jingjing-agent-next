package fun.sdansku.jingjing;

import android.database.Cursor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/**
 * 表情库里用到的零散静态工具：列名拼接、行读取、数值夹取、字符串裁剪、JSON 序列化。
 *
 * 从 {@link EmojiLibrary} 拆出来是因为这些方法只做「数据形态转换」，
 * 既不需要数据库句柄也不持有账号，放在主类里会把查询逻辑挤散。
 */
final class EmojiUtil {
    /** 工具类不创建实例。 */
    private EmojiUtil() {}

    static String prefix(String p) {
        return p + "md5," + p + "name," + p + "source," + p + "thumb," + p + "tags," + p + "descr,"
                + p + "status," + p + "manual," + p + "bytes," + p + "added," + p + "last_error";
    }

    static EmojiLibrary.Item read(Cursor c) {
        return new EmojiLibrary.Item(c.getString(0), c.getString(1), c.getString(2), c.getString(3),
                c.getString(4), c.getString(5), c.getString(6), c.getInt(7) == 1,
                c.getInt(8), c.getLong(9), c.getString(10));
    }

    static int clampInt(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    static String[] concat(String[] base, String a, String b) {
        String[] out = new String[base.length + 2];
        System.arraycopy(base, 0, out, 0, base.length);
        out[base.length] = a;
        out[base.length + 1] = b;
        return out;
    }

    static String cap(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    static JSONArray toJson(List<EmojiLibrary.Item> items) {
        JSONArray arr = new JSONArray();
        for (EmojiLibrary.Item it : items) arr.put(it.toJson());
        return arr;
    }

}
