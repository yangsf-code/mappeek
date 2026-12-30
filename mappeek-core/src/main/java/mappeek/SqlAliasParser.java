package mappeek;

import java.util.ArrayList;
import java.util.List;

/**
 * SQL 别名解析：从 select 语句里取出列别名，供 Mapper 语句的字段推断使用。
 *
 * 全部为无状态静态方法，原为 Analyzer 的内部实现，拆分后独立成文件；解析规则未改动。
 */
final class SqlAliasParser {

    // ==================== SQL 别名提取 ====================
    static final class SqlFields {
        List<String> names = new ArrayList<>();
        boolean unknown;
        String reason = "";
    }

    static SqlFields extractAliases(String rawSql) {
        SqlFields out = new SqlFields();
        String sql = stripSqlComments(rawSql).replaceAll("\\s+", " ").trim();
        // 必须是顶层的 SELECT：WITH ... AS (SELECT ...) 里 CTE 内部的 select 在括号内，
        // 按深度 0 取第一个才能拿到真正的主查询，避免把 CTE 的列当成出参字段
        int sel = indexOfWordAtDepth0(sql, "select", 0);
        if (sel < 0) {
            sel = indexOfWord(sql, "select", 0);
        }
        if (sel < 0) {
            out.unknown = true;
            out.reason = "未找到 select";
            return out;
        }
        int from = indexOfWordAtDepth0(sql, "from", sel + 6);
        if (from < 0) {
            out.unknown = true;
            out.reason = "未找到顶层 from";
            return out;
        }
        String list = sql.substring(sel + 6, from).trim();
        if (list.toLowerCase().startsWith("distinct ")) {
            list = list.substring("distinct ".length()).trim();
        }
        for (String item : splitTop(list, ',')) {
            String t = item.trim();
            if (t.isEmpty()) {
                continue;
            }
            if (t.equals("*") || t.endsWith(".*")) {
                out.unknown = true;
                out.reason = "存在 SELECT *";
                continue;
            }
            String alias = aliasOf(t);
            if (alias == null) {
                out.unknown = true;
                out.reason = "存在无别名的表达式列";
                continue;
            }
            out.names.add(alias);
        }
        return out;
    }

    static String aliasOf(String item) {
        String lower = item.toLowerCase();
        int as = lastIndexOfWordAtDepth0(lower, "as");
        String candidate;
        if (as >= 0) {
            candidate = item.substring(as + 2).trim();
        } else {
            int sp = lastSpaceAtDepth0(item);
            if (sp < 0) {
                candidate = item;
            } else {
                String tail = item.substring(sp + 1).trim();
                candidate = isIdentifierTail(tail) ? tail : item;
            }
        }
        candidate = unquote(candidate);
        if (candidate.contains("(") || candidate.contains(" ")) {
            return null;
        }
        int dot = candidate.lastIndexOf('.');
        if (dot >= 0) {
            candidate = candidate.substring(dot + 1);
        }
        candidate = unquote(candidate);
        if (!candidate.matches("[A-Za-z_][A-Za-z0-9_$]*") && !candidate.matches("[\\u4e00-\\u9fa5A-Za-z0-9_$]+")) {
            return null;
        }
        return candidate;
    }

    static boolean isIdentifierTail(String s) {
        String t = unquote(s.trim());
        return t.matches("[A-Za-z_][A-Za-z0-9_$]*");
    }

    static String unquote(String s) {
        String t = s.trim();
        if (t.length() >= 2) {
            char c0 = t.charAt(0);
            char c1 = t.charAt(t.length() - 1);
            if ((c0 == '`' && c1 == '`') || (c0 == '"' && c1 == '"')
                    || (c0 == '[' && c1 == ']')) {
                return t.substring(1, t.length() - 1);
            }
        }
        return t;
    }

    static String stripSqlComments(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!inDouble && c == '\'') {
                inSingle = !inSingle;
            } else if (!inSingle && c == '"') {
                inDouble = !inDouble;
            }
            if (!inSingle && !inDouble && c == '-' && i + 1 < s.length() && s.charAt(i + 1) == '-') {
                while (i < s.length() && s.charAt(i) != '\n') {
                    i++;
                }
                sb.append(' ');
                continue;
            }
            if (!inSingle && !inDouble && c == '/' && i + 1 < s.length() && s.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < s.length() && !(s.charAt(i) == '*' && s.charAt(i + 1) == '/')) {
                    i++;
                }
                i++;
                sb.append(' ');
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    static int indexOfWord(String s, String word, int from) {
        String lower = s.toLowerCase();
        for (int i = from; i <= lower.length() - word.length(); i++) {
            if (!lower.startsWith(word, i)) {
                continue;
            }
            boolean leftOk = i == 0 || !isWordChar(lower.charAt(i - 1));
            int end = i + word.length();
            boolean rightOk = end >= lower.length() || !isWordChar(lower.charAt(end));
            if (leftOk && rightOk) {
                return i;
            }
        }
        return -1;
    }

    static int indexOfWordAtDepth0(String s, String word, int from) {
        String lower = s.toLowerCase();
        int depth = 0;
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = from; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (!inDouble && c == '\'') {
                inSingle = !inSingle;
            } else if (!inSingle && c == '"') {
                inDouble = !inDouble;
            }
            if (inSingle || inDouble) {
                continue;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (depth == 0 && lower.startsWith(word, i)) {
                boolean leftOk = i == 0 || !isWordChar(lower.charAt(i - 1));
                int end = i + word.length();
                boolean rightOk = end >= lower.length() || !isWordChar(lower.charAt(end));
                if (leftOk && rightOk) {
                    return i;
                }
            }
        }
        return -1;
    }

    static int lastIndexOfWordAtDepth0(String s, String word) {
        int found = -1;
        int from = 0;
        while (true) {
            int idx = indexOfWordAtDepth0(s, word, from);
            if (idx < 0) {
                return found;
            }
            found = idx;
            from = idx + word.length();
        }
    }

    static int lastSpaceAtDepth0(String s) {
        int depth = 0;
        boolean inSingle = false;
        int found = -1;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\'') {
                inSingle = !inSingle;
            }
            if (inSingle) {
                continue;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (depth == 0 && Character.isWhitespace(c)) {
                found = i;
            }
        }
        return found;
    }

    static List<String> splitTop(String s, char sep) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        boolean inSingle = false;
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\'') {
                inSingle = !inSingle;
            }
            if (inSingle) {
                continue;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (depth == 0 && c == sep) {
                out.add(s.substring(start, i));
                start = i + 1;
            }
        }
        out.add(s.substring(start));
        return out;
    }

    static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }
}
