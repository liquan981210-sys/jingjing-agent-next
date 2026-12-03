package fun.sdansku.jingjing;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 自测入口：渲染样例印象卡到应用外部目录，用于验证版式。
 * 由 RENDER_CARD_SAMPLE 广播触发，不参与微信流程。
 */
final class CardPreview {

    private CardPreview() {}

    static String renderSample(Context ctx) {
        String name = "清辞";
        String brief = "潜水型深夜话痨";
        String body =
                "平时几乎不冒泡，但一开口就是三句话连着发，中间不带喘气。\n"
                        + "嘴上说随便，实际对型号和价格记得比谁都清楚。\n"
                        + "被拆穿的时候会突然安静，过一会儿换个话题回来。\n"
                        + "群里讨论到深夜基本都有他，早上九点永远不在。";
        List<ImpressionCard.Trait> traits = new ArrayList<>();
        traits.add(new ImpressionCard.Trait("话痨", 78));
        traits.add(new ImpressionCard.Trait("夜猫", 95));
        traits.add(new ImpressionCard.Trait("靠谱", 62));
        traits.add(new ImpressionCard.Trait("较真", 84));
        traits.add(new ImpressionCard.Trait("热心", 70));
        traits.add(new ImpressionCard.Trait("潜水", 88));

        byte[] jpg = ImpressionCard.render(ctx, name, brief, body, "", traits);
        if (jpg == null) return "render failed";
        try {
            File dir = new File(ctx.getExternalFilesDir(null), "preview");
            if (!dir.isDirectory()) dir.mkdirs();
            File out = new File(dir, "impression_sample.jpg");
            FileOutputStream fos = new FileOutputStream(out, false);
            fos.write(jpg);
            fos.close();
            return "ok " + jpg.length + " bytes -> " + out.getAbsolutePath();
        } catch (Exception e) {
            return "write fail " + e.getClass().getSimpleName();
        }
    }
}
