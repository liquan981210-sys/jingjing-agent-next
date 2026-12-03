package fun.sdansku.jingjing;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Local cache of WeChat group chats and friends fetched over the bridge,
 * stored owner-only in files/contacts_cache.json for real-name whitelist UI.
 */
final class ContactStore {
    static final class Entry {
        final String username;
        final String name;
        final boolean group;
        final boolean recent;

        Entry(String username, String name, boolean group, boolean recent) {
            this.username = username;
            this.name = name;
            this.group = group;
            this.recent = recent;
        }
    }

    static final class Snapshot {
        final String account;
        final long updatedAt;
        final List<Entry> items;
        final Map<String, Entry> byUser;

        Snapshot(String account, long updatedAt, List<Entry> items) {
            this.account = account;
            this.updatedAt = updatedAt;
            this.items = Collections.unmodifiableList(items);
            Map<String, Entry> map = new HashMap<>(items.size() * 2);
            for (Entry e : items) map.put(e.username, e);
            this.byUser = Collections.unmodifiableMap(map);
        }

        String display(String raw) {
            if (raw == null) return "";
            String s = raw.trim();
            if (s.isEmpty()) return "";
            int bar = s.lastIndexOf('|');
            String talker = bar >= 0 ? s.substring(bar + 1) : s;
            Entry e = byUser.get(talker);
            if (e != null && !e.name.isEmpty()) {
                return (e.group ? "[群] " : "") + e.name;
            }
            return talker;
        }

        String formatAllowSummary(String allowRaw) {
            if (allowRaw == null || allowRaw.trim().isEmpty()) return "未配置（默认不回复任何人）";
            List<String> names = new ArrayList<>();
            for (String part : allowRaw.trim().split("[\\s,，]+")) {
                String item = part.trim();
                if (item.isEmpty()) continue;
                names.add(display(item));
            }
            if (names.isEmpty()) return "未配置（默认不回复任何人）";
            StringBuilder sb = new StringBuilder("已选 ").append(names.size()).append(" 项：");
            int show = Math.min(names.size(), 6);
            for (int i = 0; i < show; i++) {
                if (i > 0) sb.append("、");
                sb.append(names.get(i));
            }
            if (names.size() > show) sb.append(" 等");
            return sb.toString();
        }
    }

    private static final String FILE_NAME = "contacts_cache.json";

    private ContactStore() {}

    static void save(Context context, String account, JSONArray rawItems) throws Exception {
        JSONObject root = new JSONObject();
        root.put("account", account == null ? "" : account);
        root.put("updatedAt", System.currentTimeMillis());
        root.put("items", rawItems == null ? new JSONArray() : rawItems);

        File file = new File(context.getFilesDir(), FILE_NAME);
        FileOutputStream out = new FileOutputStream(file, false);
        try {
            out.write(root.toString().getBytes("UTF-8"));
            out.flush();
        } finally {
            try { out.close(); } catch (Exception ignored) {}
        }
        file.setReadable(false, false);
        file.setReadable(true, true);
        file.setWritable(false, false);
        file.setWritable(true, true);
    }

    static Snapshot load(Context context) {
        File file = new File(context.getFilesDir(), FILE_NAME);
        if (!file.isFile() || file.length() == 0) {
            return new Snapshot("", 0L, new ArrayList<Entry>());
        }
        try {
            FileInputStream in = new FileInputStream(file);
            byte[] buf;
            try {
                int len = (int) Math.min(file.length(), 4 * 1024 * 1024);
                buf = new byte[len];
                int off = 0;
                while (off < len) {
                    int n = in.read(buf, off, len - off);
                    if (n < 0) break;
                    off += n;
                }
            } finally {
                try { in.close(); } catch (Exception ignored) {}
            }
            JSONObject root = new JSONObject(new String(buf, "UTF-8"));
            String account = root.optString("account", "");
            long updatedAt = root.optLong("updatedAt", 0L);
            JSONArray arr = root.optJSONArray("items");
            List<Entry> items = new ArrayList<>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String u = o.optString("u", "").trim();
                    if (u.isEmpty()) continue;
                    String n = o.optString("n", "").trim();
                    boolean g = o.optBoolean("g", u.endsWith("@chatroom"));
                    boolean r = o.optBoolean("r", false);
                    items.add(new Entry(u, n.isEmpty() ? u : n, g, r));
                }
            }
            return new Snapshot(account, updatedAt, items);
        } catch (Throwable ignored) {
            return new Snapshot("", 0L, new ArrayList<Entry>());
        }
    }
}
