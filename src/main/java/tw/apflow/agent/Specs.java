package tw.apflow.agent;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** 品名裡的規格。同一種單位的數字不同（70g 與 80g、A4 與 B5），就不是同一個品項；對應錯會付錯錢，所以不交給模型決定。 */
final class Specs {
    private static final Pattern MEASURE = Pattern.compile("([0-9]+(?:\\.[0-9]+)?)\\s*(gsm|kg|g|mm|cm|ml|l|μm|μ|磅|吋|公分|公釐)(?![a-z])");
    private static final Pattern PAPER = Pattern.compile("(?<![a-z0-9])([ab][0-9])(?![0-9a-z])");

    private Specs() {}

    /** 回傳互相衝突的規格說明；沒有衝突或有一邊沒寫，就回傳空值。 */
    static Optional<String> conflict(String a, String b) {
        var x = of(a);
        var y = of(b);
        return x.entrySet().stream().filter(e -> y.containsKey(e.getKey()) && Collections.disjoint(e.getValue(), y.get(e.getKey())))
                .map(e -> e.getValue() + " 與 " + y.get(e.getKey()) + (e.getKey().equals("紙張") ? "" : "（" + e.getKey() + "）")).findFirst();
    }

    private static Map<String, Set<String>> of(String text) {
        String s = Normalizer.normalize(Objects.requireNonNullElse(text, ""), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        var out = new TreeMap<String, Set<String>>();
        var m = MEASURE.matcher(s);
        // 紙張的「磅」在台灣通稱每平方公尺克數，與 g、gsm 相同
        while (m.find()) out.computeIfAbsent(switch (m.group(2)) { case "gsm", "磅" -> "g"; case "公分" -> "cm"; case "公釐" -> "mm"; case "μm" -> "μ"; default -> m.group(2); }, k -> new TreeSet<>())
                .add(new java.math.BigDecimal(m.group(1)).stripTrailingZeros().toPlainString());
        var p = PAPER.matcher(s);
        while (p.find()) out.computeIfAbsent("紙張", k -> new TreeSet<>()).add(p.group(1).toUpperCase(Locale.ROOT));
        return out;
    }
}
