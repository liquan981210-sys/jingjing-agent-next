package fun.sdansku.jingjing;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 消息流水用到的文件读写小工具：原子写、整读、追加 NDJSON 与轮转。
 *
 * 从 {@link InboxStore} 拆出来是因为这些只与「怎么安全落盘」有关，
 * 不涉及条目结构、状态推进或 Token 统计。
 */
final class InboxFiles {
    /** 日志文件名的前缀，轮转时按序号改名。 */
    private static final String JOURNAL_PREFIX = "inbox_journal";
    /** 单个日志文件的上限，超过就轮转。 */
    private static final long JOURNAL_MAX = 512L * 1024L;
    /** 轮转时保留的份数。 */
    private static final int JOURNAL_KEEP = 3;

    /** 工具类不创建实例。 */
    private InboxFiles() {}

    /** 读整个文本文件；不存在或读失败返回 null。 */
    static String readText(File file /* 目标文件 */) {
        if (file == null || !file.isFile()) return null;
        try (FileInputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = in.read(buffer)) > 0) out.write(buffer, 0, count);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    /** 原子写：先写 .tmp 并 fsync 再 rename，进程被杀或掉电不会留下半截 JSON。 */
    static void writeText(File file /* 目标文件 */, String content /* 完整内容 */) throws Exception {
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        }
        if (!tmp.renameTo(file)) {
            file.delete();
            if (!tmp.renameTo(file)) throw new java.io.IOException("rename failed: " + file);
        }
    }

    /** 追加一行 NDJSON；超过上限先轮转。 */
    static void appendJournal(File dir /* 存放目录 */, String line /* 单行 JSON */) {
        File file = new File(dir, JOURNAL_PREFIX + ".ndjson");
        try {
            if (file.isFile() && file.length() > JOURNAL_MAX) rotate(dir, file);
            try (FileOutputStream out = new FileOutputStream(file, true)) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }

    /** 依次把旧文件改名腾位，最老的一份自然被覆盖。 */
    private static void rotate(File dir /* 存放目录 */, File current /* 当前日志 */) {
        for (int i = JOURNAL_KEEP - 1; i >= 1; i--) {
            File source = new File(dir, JOURNAL_PREFIX + "." + i + ".ndjson");
            if (source.isFile()) source.renameTo(new File(dir, JOURNAL_PREFIX + "." + (i + 1) + ".ndjson"));
        }
        current.renameTo(new File(dir, JOURNAL_PREFIX + ".1.ndjson"));
    }

    /** 把文本裁到上限，超出的用省略号收尾。 */
    static String clip(String value /* 原始文本 */, int max /* 上限字符数 */) {
        String trimmed = value == null ? "" : value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max) + "…";
    }

    /** 当天日期键，用于按天累计统计。 */
    static String todayKey() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(new Date());
    }
}