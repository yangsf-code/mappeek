package mappeek;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 核心与 IDE 插件共用的文本规则：类型归一、CSV 转义/拆分。
 * 这些规则以前在两边各存一份拷贝，任何一侧单独修改都会让「预览 / 保存 / 导出」行为不一致。
 */
public final class TextRules {

    private TextRules() {
    }

    /** 把 Java / 数据库常见类型归一成 JSON Schema 类型；空值返回 null */
    public static String normalizeType(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String t = raw.trim().toLowerCase(Locale.ROOT);
        if (t.contains("[]") || t.contains("list") || t.contains("set")
                || t.contains("collection") || t.contains("array")) {
            return "array";
        }
        if (t.contains("map") || t.contains("object") || t.contains("jsonobject")
                || t.equals("dto") || t.endsWith("dto") || t.endsWith("vo")) {
            return "object";
        }
        if (t.contains("integer") || t.equals("int") || t.equals("long")
                || t.contains("short") || t.contains("biginteger")) {
            return "integer";
        }
        if (t.equals("number") || t.contains("double") || t.contains("float")
                || t.contains("bigdecimal") || t.contains("decimal")) {
            return "number";
        }
        if (t.equals("boolean") || t.contains("bool")) {
            return "boolean";
        }
        return "string";
    }

    /** 归一类型；空值回退到 fallback（IDE 编辑列需要保留扫描结果的兜底值） */
    public static String normalizeType(String raw, String fallback) {
        String normalized = normalizeType(raw);
        return normalized == null ? fallback : normalized;
    }

    /** CSV 单元格转义：含逗号、引号、换行时加引号并双写引号 */
    public static String csvQuote(String s) {
        if (s == null) {
            return "";
        }
        if (s.contains(",") || s.contains("\"") || s.contains("\n")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    /** 按 CSV 规则拆分一行，支持双引号包裹与 "" 转义 */
    public static List<String> csvSplit(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    cur.append('"');
                    i++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    cur.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        out.add(cur.toString());
        return out;
    }
}
