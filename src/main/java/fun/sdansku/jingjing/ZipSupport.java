package fun.sdansku.jingjing;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * OOXML 的 zip 容器读取：只把白名单条目读进内存，并守住解压总量与单条上限。
 *
 * 从 {@link DocTools} 拆出来是因为这一块只回答「从压缩包里安全取出特定文件」，
 * 与具体文档结构无关。条目名里的 {@code ../} 只当字符串处理、从不落盘，所以路径穿越无处可去。
 */
final class ZipSupport {
    /** 单个条目解压后的上限，超过即跳过该条目。 */
    private static final long MAX_ENTRY_BYTES = 8L * 1024L * 1024L;
    /** 整包解压总量上限，超过即放弃解析。 */
    private static final long MAX_UNZIP_BYTES = 32L * 1024L * 1024L;

    /** 工具类不创建实例。 */
    private ZipSupport() {}

    /** 把候选名单规范成小写集合，zip 条目名一律按小写比较。 */
    static Set<String> setOf(String... values) {
        Set<String> set = new LinkedHashSet<>();
        for (String value : values) {
            set.add(value.toLowerCase(Locale.ROOT));
        }
        return set;
    }

    /**
     * 单遍遍历压缩包，只把白名单里的条目读进内存（key 统一小写）。
     * @param exact 精确匹配的文件名集合
     * @param prefixes 前缀匹配的目录（只取 .xml）
     */
    static Map<String, byte[]> unzip(byte[] raw /* 压缩包字节 */, Set<String> exact /* 精确名单 */,
                                     Set<String> prefixes /* 前缀名单 */) throws IOException {
        if (!isZip(raw)) {
            throw new IOException("不是 zip 容器，文件可能已损坏，或者不是 Office 文档。");
        }
        Map<String, byte[]> out = new LinkedHashMap<>();
        long total = 0;
        byte[] buffer = new byte[16 * 1024];
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(raw))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName() == null ? "" : entry.getName().toLowerCase(Locale.ROOT);
                if (name.endsWith("/")) {
                    zip.closeEntry();
                    continue;
                }
                if (!wanted(name, exact, prefixes)) {
                    zip.closeEntry();
                    continue;
                }
                ByteArrayOutputStream sink = new ByteArrayOutputStream();
                long size = 0;
                boolean tooBig = false;
                int read;
                while ((read = zip.read(buffer)) > 0) {
                    size += read;
                    total += read;
                    if (size > MAX_ENTRY_BYTES) {
                        tooBig = true;
                        break;
                    }
                    if (total > MAX_UNZIP_BYTES) {
                        tooBig = true;
                        break;
                    }
                    sink.write(buffer, 0, read);
                }
                if (tooBig) {
                    if (total > MAX_UNZIP_BYTES) {
                        throw new IOException("解压后体积超过 " + (MAX_UNZIP_BYTES / (1024 * 1024)) + "MB，放弃解析。");
                    }
                } else {
                    out.put(name, sink.toByteArray());
                }
                zip.closeEntry();
            }
        } catch (IOException e) {
            throw new IOException("压缩包读取失败，文件可能已损坏或不是 Office 文档。", e);
        }
        return out;
    }

    /** zip 只用两种签名判断：普通条目 PK\003\004，空包 PK\005\006。 */
    static boolean isZip(byte[] raw /* 待判断字节 */) {
        if (raw.length < 4) return false;
        return raw[0] == 'P' && raw[1] == 'K'
                && ((raw[2] == 3 && raw[3] == 4) || (raw[2] == 5 && raw[3] == 6));
    }

    /** 条目是否在白名单内：精确命中，或落在某个目录前缀下且是 .xml。 */
    private static boolean wanted(String name /* 小写条目名 */, Set<String> exact /* 精确名单 */,
                                  Set<String> prefixes /* 前缀名单 */) {
        if (exact.contains(name)) return true;
        for (String prefix : prefixes) {
            if (!prefix.isEmpty() && name.startsWith(prefix) && name.endsWith(".xml")) return true;
        }
        return false;
    }
}