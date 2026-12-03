package fun.sdansku.jingjing;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

public final class TextFiles {
    private static final int MAX_CHARS = 12_000;
    // UTF-8 uses at most three bytes per UTF-16 code unit, plus an optional BOM.
    private static final int MAX_BYTES = MAX_CHARS * 3 + 3;
    private static final String TOO_LONG = "文件内容超过 12000 字符，请缩短后重试。";

    private TextFiles() {}

    /** Reads a content URI returned by the user's document picker. */
    public static String read(Context context, Uri uri) throws Exception {
        if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            throw new IOException("请通过系统文件选择器选择文本文件。");
        }

        ContentResolver resolver = context.getContentResolver();
        try {
            if (!isSupported(resolver, uri)) {
                throw new IOException("仅支持 UTF-8 编码的 .txt、.md、.csv 和 .json 文件。");
            }

            byte[] bytes;
            try (InputStream input = resolver.openInputStream(uri)) {
                if (input == null) {
                    throw new IOException("无法打开所选文件，请重新选择。");
                }
                bytes = readBytes(input);
            } catch (SizeLimitException e) {
                throw e;
            } catch (IOException e) {
                throw new IOException("无法读取所选文件，请重新选择。", e);
            }

            String text;
            try {
                text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            } catch (CharacterCodingException e) {
                throw new IOException("文件不是有效的 UTF-8 文本，可能是二进制文件。", e);
            }
            if (text.startsWith("\uFEFF")) {
                text = text.substring(1);
            }
            if (text.length() > MAX_CHARS) {
                throw new SizeLimitException();
            }
            if (text.startsWith("%PDF-")) {
                throw new IOException("所选文件是 PDF，无法作为文本导入。");
            }
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (Character.isISOControl(ch) && ch != '\t' && ch != '\n' && ch != '\r') {
                    throw new IOException("文件含有不支持的控制字符，可能是二进制文件。");
                }
            }
            return text;
        } catch (SecurityException e) {
            throw new IOException("没有权限读取所选文件，请重新选择。", e);
        } catch (IllegalArgumentException | UnsupportedOperationException e) {
            throw new IOException("无法读取所选文件，请重新选择。", e);
        }
    }

    private static boolean isSupported(ContentResolver resolver, Uri uri) {
        String name = null;
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (column >= 0) {
                    name = cursor.getString(column);
                }
            }
        } catch (IllegalArgumentException | UnsupportedOperationException ignored) {
            // Some providers do not expose a display name.
        }

        if (name != null) {
            int dot = name.lastIndexOf('.');
            if (dot >= 0) {
                switch (name.substring(dot + 1).toLowerCase(Locale.ROOT)) {
                    case "txt":
                    case "md":
                    case "csv":
                    case "json":
                        return true;
                    default:
                        return false;
                }
            }
        }

        String mime = resolver.getType(uri);
        if (mime == null) {
            return false;
        }
        switch (mime.split(";", 2)[0].trim().toLowerCase(Locale.ROOT)) {
            case "text/plain":
            case "text/markdown":
            case "text/x-markdown":
            case "text/csv":
            case "application/json":
                return true;
            default:
                return false;
        }
    }

    private static byte[] readBytes(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        while (bytes.size() <= MAX_BYTES) {
            int count = input.read(buffer, 0, Math.min(buffer.length, MAX_BYTES + 1 - bytes.size()));
            if (count == -1) {
                return bytes.toByteArray();
            }
            if (count == 0) {
                int next = input.read();
                if (next == -1) {
                    return bytes.toByteArray();
                }
                bytes.write(next);
            } else {
                bytes.write(buffer, 0, count);
            }
        }
        throw new SizeLimitException();
    }

    private static final class SizeLimitException extends IOException {
        private SizeLimitException() {
            super(TOO_LONG);
        }
    }
}
