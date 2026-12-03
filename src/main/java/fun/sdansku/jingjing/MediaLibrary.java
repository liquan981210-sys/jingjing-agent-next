package fun.sdansku.jingjing;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Local curated image library stored under files/media/ (max 1280px JPEG).
 * Used for both UI test sends and the model's send_image(tag) tool.
 */
final class MediaLibrary {
    static final class Item {
        final String id;
        final String tag;
        final String file;
        final int bytes;
        final long created;

        Item(String id, String tag, String file, int bytes, long created) {
            this.id = id;
            this.tag = tag;
            this.file = file;
            this.bytes = bytes;
            this.created = created;
        }
    }

    private static final String DIR = "media";
    private static final String INDEX = "index.json";
    private static final int MAX_EDGE = 1280;
    private static final int MAX_BYTES = 600 * 1024;
    private static final int MAX_ITEMS = 50;

    private MediaLibrary() {}

    static synchronized Item addFromUri(Context ctx, Uri uri, String tag) throws Exception {
        String cleanTag = tag == null ? "" : tag.trim();
        if (cleanTag.isEmpty()) cleanTag = "未命名图片";
        if (cleanTag.length() > 60) cleanTag = cleanTag.substring(0, 60);

        byte[] raw = readUriBytes(ctx, uri, 12 * 1024 * 1024);
        byte[] jpeg = compressJpeg(raw);
        if (jpeg == null || jpeg.length == 0) {
            throw new IllegalArgumentException("无法解码该图片或图片过大");
        }

        File dir = mediaDir(ctx);
        String id = "m" + System.currentTimeMillis();
        String fileName = id + ".jpg";
        File out = new File(dir, fileName);
        FileOutputStream fos = new FileOutputStream(out, false);
        try {
            fos.write(jpeg);
            fos.flush();
        } finally {
            try { fos.close(); } catch (Exception ignored) {}
        }

        List<Item> list = loadList(ctx);
        Item created = new Item(id, cleanTag, fileName, jpeg.length, System.currentTimeMillis());
        list.add(0, created);
        while (list.size() > MAX_ITEMS) {
            Item dropped = list.remove(list.size() - 1);
            new File(dir, dropped.file).delete();
        }
        saveList(ctx, list);
        return created;
    }

    static synchronized List<Item> list(Context ctx) {
        return loadList(ctx);
    }

    static synchronized boolean delete(Context ctx, String id) {
        if (id == null || id.trim().isEmpty()) return false;
        List<Item> list = loadList(ctx);
        File dir = mediaDir(ctx);
        boolean removed = false;
        for (int i = list.size() - 1; i >= 0; i--) {
            if (id.equals(list.get(i).id)) {
                new File(dir, list.get(i).file).delete();
                list.remove(i);
                removed = true;
            }
        }
        if (removed) saveList(ctx, list);
        return removed;
    }

    static synchronized Item findByIdOrTag(Context ctx, String query) {
        List<Item> list = loadList(ctx);
        if (list.isEmpty()) return null;
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return list.get(0);
        for (Item item : list) {
            if (item.id.equalsIgnoreCase(q) || item.tag.equalsIgnoreCase(q)) return item;
        }
        for (Item item : list) {
            if (item.tag.toLowerCase(Locale.ROOT).contains(q)
                    || q.contains(item.tag.toLowerCase(Locale.ROOT))) {
                return item;
            }
        }
        return null;
    }

    static synchronized String readBase64(Context ctx, Item item) {
        if (item == null) return null;
        File f = new File(mediaDir(ctx), item.file);
        if (!f.isFile() || f.length() == 0 || f.length() > MAX_BYTES * 2L) return null;
        try {
            byte[] buf = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int off = 0;
            try {
                while (off < buf.length) {
                    int n = in.read(buf, off, buf.length - off);
                    if (n < 0) break;
                    off += n;
                }
            } finally {
                try { in.close(); } catch (Exception ignored) {}
            }
            return Base64.encodeToString(buf, 0, off, Base64.NO_WRAP);
        } catch (Exception e) {
            return null;
        }
    }

    static String tagsSummary(Context ctx) {
        List<Item> list = list(ctx);
        if (list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(list.size(), 15); i++) {
            if (i > 0) sb.append(", ");
            sb.append(list.get(i).tag);
        }
        return sb.toString();
    }

    private static File mediaDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), DIR);
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    private static List<Item> loadList(Context ctx) {
        List<Item> out = new ArrayList<>();
        File f = new File(mediaDir(ctx), INDEX);
        if (!f.isFile() || f.length() == 0) return out;
        try {
            byte[] buf = new byte[(int) Math.min(f.length(), 512 * 1024)];
            FileInputStream in = new FileInputStream(f);
            int off = 0;
            try {
                while (off < buf.length) {
                    int n = in.read(buf, off, buf.length - off);
                    if (n < 0) break;
                    off += n;
                }
            } finally {
                try { in.close(); } catch (Exception ignored) {}
            }
            JSONArray arr = new JSONArray(new String(buf, 0, off, "UTF-8"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "");
                String tag = o.optString("tag", "");
                String file = o.optString("file", "");
                if (id.isEmpty() || file.isEmpty()) continue;
                out.add(new Item(id, tag, file, o.optInt("bytes", 0), o.optLong("created", 0L)));
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static void saveList(Context ctx, List<Item> list) {
        try {
            JSONArray arr = new JSONArray();
            for (Item it : list) {
                arr.put(new JSONObject()
                        .put("id", it.id)
                        .put("tag", it.tag)
                        .put("file", it.file)
                        .put("bytes", it.bytes)
                        .put("created", it.created));
            }
            File f = new File(mediaDir(ctx), INDEX);
            FileOutputStream out = new FileOutputStream(f, false);
            try {
                out.write(arr.toString().getBytes("UTF-8"));
                out.flush();
            } finally {
                try { out.close(); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    /** 读 SAF URI 字节；调用方给上限（素材库 12MB、表情原图 12MB）。包内复用，故不加 private。 */
    static byte[] readUriBytes(Context ctx, Uri uri, int maxBytes) throws Exception {
        InputStream in = ctx.getContentResolver().openInputStream(uri);
        if (in == null) throw new IllegalArgumentException("无法打开图片");
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n, total = 0;
            int cap = maxBytes > 0 ? maxBytes : 12 * 1024 * 1024;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > cap) {
                    throw new IllegalArgumentException("图片超过 " + (cap / 1024 / 1024) + "MB 限制");
                }
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            try { in.close(); } catch (Exception ignored) {}
        }
    }

    static byte[] compressJpeg(byte[] raw) {
        if (raw == null || raw.length == 0) return null;
        BitmapFactory.Options probe = new BitmapFactory.Options();
        probe.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(raw, 0, raw.length, probe);
        int w = probe.outWidth, h = probe.outHeight;
        if (w <= 0 || h <= 0) return null;
        int sample = 1;
        while (Math.max(w, h) / sample > MAX_EDGE * 2) sample *= 2;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
        if (bmp == null) return null;
        int longest = Math.max(bmp.getWidth(), bmp.getHeight());
        if (longest > MAX_EDGE) {
            float scale = (float) MAX_EDGE / longest;
            int nw = Math.max(1, Math.round(bmp.getWidth() * scale));
            int nh = Math.max(1, Math.round(bmp.getHeight() * scale));
            Bitmap scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true);
            if (scaled != bmp) bmp.recycle();
            bmp = scaled;
        }
        int quality = 85;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            while (quality >= 50) {
                bos.reset();
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos)) return null;
                if (bos.size() <= MAX_BYTES) return bos.toByteArray();
                quality -= 10;
            }
            return bos.size() <= MAX_BYTES ? bos.toByteArray() : null;
        } finally {
            bmp.recycle();
        }
    }
}
