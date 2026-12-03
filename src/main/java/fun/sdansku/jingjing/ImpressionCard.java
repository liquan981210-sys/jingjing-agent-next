package fun.sdansku.jingjing;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 「印象卡」渲染器：雷达图 + 性格分析，Canvas 手绘。
 *
 * 版式（1080 宽，高度自适应，深色玻璃拟态）：
 *   ┌──────────────────────────┐
 *   │ ✦ 我对 TA 的印象           │
 *   │ 昵称大字 / 一行摘要         │
 *   │ ──────────────────        │
 *   │     六边形雷达图            │  ← 性格维度可视化
 *   │   话痨  夜猫  靠谱 …        │
 *   │ ──────────────────        │
 *   │ 性格分析正文（自动折行）      │
 *   │ 鲸鲸智能体 · 日期            │
 *   └──────────────────────────┘
 */
final class ImpressionCard {

    private static final String TAG = BridgeServer.TAG;

    private static final int W = 1080;
    private static final int PAD = 72;
    private static final int MIN_H = 900;
    private static final int MAX_H = 2600;

    private static final int BG_TOP = 0xFF1A1030;
    private static final int BG_BOTTOM = 0xFF0B1020;
    private static final int ACCENT = 0xFFB98CFF;
    private static final int ACCENT2 = 0xFF6FE3C4;
    private static final int INK = 0xFFF2EEFF;
    private static final int MUTED = 0xFF9E96B8;
    private static final String PARA_GAP = "\u0000GAP";

    private ImpressionCard() {}

    /** 一个性格维度。 */
    static final class Trait {
        final String name;
        final int score;   // 0-100
        Trait(String name, int score) {
            this.name = name;
            this.score = Math.max(0, Math.min(100, score));
        }
    }

    /** 解析 "话痨:85,夜猫:95" 这种串；最多 6 项。 */
    static List<Trait> parseTraits(String raw) {
        List<Trait> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        for (String seg : raw.split("[,，;；\\n]+")) {
            String s = seg.trim();
            if (s.isEmpty()) continue;
            int idx = s.lastIndexOf(':');
            if (idx < 0) idx = s.lastIndexOf('：');
            if (idx <= 0) continue;
            String n = s.substring(0, idx).trim();
            String v = s.substring(idx + 1).trim().replace("%", "");
            if (n.isEmpty() || n.length() > 6) continue;
            int score;
            try {
                score = Math.round(Float.parseFloat(v));
            } catch (NumberFormatException e) {
                continue;
            }
            out.add(new Trait(n, score));
            if (out.size() >= 6) break;
        }
        return out;
    }

    static byte[] render(Context ctx, String name, String brief, String body,
                         String footer, List<Trait> traits) {
        try {
            Typeface tf = Typeface.create("sans-serif", Typeface.NORMAL);
            Typeface tfBold = Typeface.create("sans-serif", Typeface.BOLD);
            Typeface tfLight = Typeface.create("sans-serif-light", Typeface.NORMAL);

            TextPaint bodyPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            bodyPaint.setTypeface(tf);
            bodyPaint.setTextSize(38f);
            bodyPaint.setColor(INK);
            bodyPaint.setLetterSpacing(0.02f);

            int textW = W - PAD * 2;
            List<String> lines = wrap(bodyPaint, body == null ? "" : body.trim(), textW);
            {
                List<String> spaced = new ArrayList<>();
                for (int i = 0; i < lines.size(); i++) {
                    if (i > 0 && !PARA_GAP.equals(lines.get(i)) && !PARA_GAP.equals(lines.get(i - 1))) {
                        spaced.add(PARA_GAP);
                    }
                    spaced.add(lines.get(i));
                }
                lines = spaced;
            }
            float lineH = 60f;

            boolean hasRadar = traits != null && traits.size() >= 3;
            int radarSize = hasRadar ? 620 : 0;
            int radarHead = hasRadar ? 52 : 0;

            float y = PAD;
            y += 52;                                                  // 顶部标签
            if (notEmpty(name)) y += 86;                              // 昵称
            if (notEmpty(brief)) y += 56;                             // 摘要
            y += 44;                                                  // 分隔线
            if (hasRadar) y += radarHead + radarSize + 34;            // 小节标题 + 雷达图
            for (String ln : lines) y += PARA_GAP.equals(ln) ? lineH * 0.5f : lineH;
            y += 96;                                                  // 页脚

            int h = (int) Math.max(MIN_H, Math.min(MAX_H, y + PAD));
            Bitmap bmp = Bitmap.createBitmap(W, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);

            // 背景
            Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
            bg.setShader(new LinearGradient(0, 0, W * 0.4f, h, BG_TOP, BG_BOTTOM, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, W, h, bg);

            // 光晕
            Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
            glow.setShader(new android.graphics.RadialGradient(
                    W * 0.86f, 120f, 560f,
                    new int[]{0x4CB98CFF, 0x22B98CFF, 0x00B98CFF},
                    new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP));
            c.drawCircle(W * 0.86f, 120f, 560f, glow);
            glow.setShader(new android.graphics.RadialGradient(
                    W * 0.12f, h * 0.86f, 500f,
                    new int[]{0x3A6FE3C4, 0x186FE3C4, 0x006FE3C4},
                    new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
            c.drawCircle(W * 0.12f, h * 0.86f, 500f, glow);

            // 描边
            Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
            border.setStyle(Paint.Style.STROKE);
            border.setStrokeWidth(2f);
            border.setColor(0x33FFFFFF);
            c.drawRoundRect(new RectF(14, 14, W - 14, h - 14), 36, 36, border);

            float cy = PAD;

            // 顶部标签
            TextPaint tag = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            tag.setTypeface(tfBold);
            tag.setTextSize(30f);
            tag.setColor(ACCENT);
            tag.setLetterSpacing(0.16f);
            c.drawText("✦ 我对 TA 的印象", PAD, cy + 30, tag);
            cy += 52;

            // 昵称
            if (notEmpty(name)) {
                TextPaint np = new TextPaint(Paint.ANTI_ALIAS_FLAG);
                np.setTypeface(tfBold);
                np.setTextSize(72f);
                np.setColor(INK);
                String shown = fit(np, name.trim(), textW);
                c.drawText(shown, PAD, cy + 66, np);
                cy += 86;
            }

            // 摘要
            if (notEmpty(brief)) {
                TextPaint bp = new TextPaint(Paint.ANTI_ALIAS_FLAG);
                bp.setTypeface(tfLight);
                bp.setTextSize(34f);
                bp.setColor(ACCENT2);
                String shown = fit(bp, brief.trim(), textW);
                c.drawText(shown, PAD, cy + 36, bp);
                cy += 56;
            }

            // 分隔线
            Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
            line.setStrokeWidth(2f);
            line.setShader(new LinearGradient(PAD, 0, W - PAD, 0,
                    0xFFB98CFF, 0x116FE3C4, Shader.TileMode.CLAMP));
            c.drawLine(PAD, cy + 22, W - PAD, cy + 22, line);
            cy += 44;

            // 雷达图
            if (hasRadar) {
                // 小节标题
                TextPaint secT = new TextPaint(Paint.ANTI_ALIAS_FLAG);
                secT.setTypeface(tfBold);
                secT.setTextSize(26f);
                secT.setColor(ACCENT2);
                secT.setLetterSpacing(0.12f);
                c.drawText("· 性格光谱 ·", PAD, cy + 30, secT);
                cy += radarHead;

                float r = (radarSize - 130) / 2f;
                float cx = W / 2f;
                float ccy = cy + radarSize / 2f;
                drawRadar(c, cx, ccy, r, traits, tf, tfBold);
                cy += radarSize + 34;
            }

            // 正文
            for (String ln : lines) {
                if (PARA_GAP.equals(ln)) {
                    cy += lineH * 0.5f;
                    continue;
                }
                c.drawText(ln, PAD, cy + 42, bodyPaint);
                cy += lineH;
            }

            // 页脚
            String ft = notEmpty(footer) ? footer.trim()
                    : ("鲸鲸智能体 · " + android.text.format.DateFormat.format("yyyy.MM.dd", System.currentTimeMillis()));
            TextPaint fp = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            fp.setTypeface(tf);
            fp.setTextSize(28f);
            fp.setColor(MUTED);
            fp.setLetterSpacing(0.06f);
            c.drawText(ft, PAD, h - PAD, fp);

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 92, out);
            bmp.recycle();
            byte[] jpg = out.toByteArray();
            Log.i(TAG, "impression_card " + W + "x" + h + " " + (jpg.length / 1024)
                    + "KB traits=" + (traits == null ? 0 : traits.size()));
            return jpg;
        } catch (Throwable t) {
            Log.w(TAG, "impression_card_fail " + t.getClass().getSimpleName());
            return null;
        }
    }

    static String renderBase64(Context ctx, String name, String brief, String body,
                               String footer, List<Trait> traits) {
        byte[] jpg = render(ctx, name, brief, body, footer, traits);
        return jpg == null ? null : Base64.encodeToString(jpg, Base64.NO_WRAP);
    }

    // ------------------------------------------------------------------ 雷达图

    private static void drawRadar(Canvas c, float cx, float cy, float r,
                                  List<Trait> traits, Typeface tf, Typeface tfBold) {
        int n = traits.size();
        double step = Math.PI * 2 / n;
        double start = -Math.PI / 2;   // 12 点方向起

        // 网格：4 层
        Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
        grid.setStyle(Paint.Style.STROKE);
        grid.setStrokeWidth(1.6f);
        for (int layer = 1; layer <= 4; layer++) {
            float rr = r * layer / 4f;
            grid.setColor(layer == 4 ? 0x55FFFFFF : 0x22FFFFFF);
            Path p = new Path();
            for (int i = 0; i < n; i++) {
                double a = start + step * i;
                float x = (float) (cx + Math.cos(a) * rr);
                float y = (float) (cy + Math.sin(a) * rr);
                if (i == 0) p.moveTo(x, y); else p.lineTo(x, y);
            }
            p.close();
            c.drawPath(p, grid);
        }

        // 轴线
        Paint axis = new Paint(Paint.ANTI_ALIAS_FLAG);
        axis.setStrokeWidth(1.2f);
        axis.setColor(0x22FFFFFF);
        for (int i = 0; i < n; i++) {
            double a = start + step * i;
            c.drawLine(cx, cy, (float) (cx + Math.cos(a) * r), (float) (cy + Math.sin(a) * r), axis);
        }

        // 数据多边形
        Path data = new Path();
        float[] xs = new float[n];
        float[] ys = new float[n];
        for (int i = 0; i < n; i++) {
            double a = start + step * i;
            float rr = r * traits.get(i).score / 100f;
            xs[i] = (float) (cx + Math.cos(a) * rr);
            ys[i] = (float) (cy + Math.sin(a) * rr);
            if (i == 0) data.moveTo(xs[i], ys[i]); else data.lineTo(xs[i], ys[i]);
        }
        data.close();

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setStyle(Paint.Style.FILL);
        fill.setShader(new LinearGradient(cx - r, cy - r, cx + r, cy + r,
                0xB0B98CFF, 0x706FE3C4, Shader.TileMode.CLAMP));
        c.drawPath(data, fill);

        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(5f);
        stroke.setColor(0xFFD8C4FF);
        stroke.setShadowLayer(18f, 0, 0, 0x99B98CFF);
        c.drawPath(data, stroke);
        stroke.clearShadowLayer();

        // 顶点
        Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        dot.setColor(0xFFFFFFFF);
        for (int i = 0; i < n; i++) {
            c.drawCircle(xs[i], ys[i], 7f, dot);
        }

        // 标签 + 分数
        TextPaint lab = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        lab.setTypeface(tfBold);
        lab.setTextSize(30f);
        lab.setColor(INK);
        lab.setTextAlign(Paint.Align.CENTER);
        TextPaint sc = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        sc.setTypeface(tf);
        sc.setTextSize(26f);
        sc.setColor(ACCENT2);
        sc.setTextAlign(Paint.Align.CENTER);

        for (int i = 0; i < n; i++) {
            double a = start + step * i;
            float lx = (float) (cx + Math.cos(a) * (r + 58));
            float ly = (float) (cy + Math.sin(a) * (r + 58));
            c.drawText(traits.get(i).name, lx, ly + 8, lab);
            c.drawText(String.valueOf(traits.get(i).score), lx, ly + 42, sc);
        }
    }

    // ------------------------------------------------------------------ 工具

    private static boolean notEmpty(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static String fit(TextPaint p, String s, int maxW) {
        String out = s;
        while (p.measureText(out) > maxW && out.length() > 1) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    private static List<String> wrap(TextPaint p, String text, int maxW) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            out.add("");
            return out;
        }
        for (String para : text.split("\n", -1)) {
            if (para.trim().isEmpty()) {
                out.add(PARA_GAP);
                continue;
            }
            StringBuilder line = new StringBuilder();
            int i = 0;
            while (i < para.length()) {
                char ch = para.charAt(i);
                if (isWordChar(ch)) {
                    int j = i;
                    while (j < para.length() && isWordChar(para.charAt(j))) j++;
                    String word = para.substring(i, j);
                    if (p.measureText(line.toString() + word) > maxW && line.length() > 0) {
                        out.add(line.toString());
                        line.setLength(0);
                    }
                    while (p.measureText(word) > maxW) {
                        int k = word.length();
                        while (k > 1 && p.measureText(word.substring(0, k)) > maxW) k--;
                        out.add(word.substring(0, k));
                        word = word.substring(k);
                    }
                    line.append(word);
                    i = j;
                } else {
                    if (p.measureText(line.toString() + ch) > maxW && line.length() > 0) {
                        out.add(line.toString());
                        line.setLength(0);
                    }
                    line.append(ch);
                    i++;
                }
            }
            if (line.length() > 0) out.add(line.toString());
        }
        return out;
    }

    private static boolean isWordChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.'
                || c == '/' || c == ':' || c == '@';
    }
}
