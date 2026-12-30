package mappeek.idea;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** mappeek-edit.csv 的读写，列：apiKey,direction,field,type,required,confidence,description,summary,deleted,rootArray,endpoint,endpointEdited,in */
final class FieldCsv {

    static final String HEADER =
            "apiKey,direction,field,type,required,confidence,description,summary,deleted,rootArray,endpoint,endpointEdited,in";

    /** 固定列名；表头里出现固定列之外的列时按原顺序保留，避免旧插件保存时丢掉核心新增的列 */
    private static final List<String> KNOWN_COLUMNS = Arrays.asList(HEADER.split(","));

    private FieldCsv() {
    }

    static List<String[]> readRows(Path csv) {
        List<String[]> rows = new ArrayList<>();
        if (!Files.isRegularFile(csv)) {
            return rows;
        }
        try {
            List<String> lines = Files.readAllLines(csv, StandardCharsets.UTF_8);
            if (lines.isEmpty()) {
                return rows;
            }
            // 有表头时按列名取值，核心以后新增列不会让旧数据的列语义错位；无表头沿用早期按位置解析
            Map<String, Integer> header = headerIndex(stripBom(lines.get(0)));
            boolean hasHeader = header.containsKey("apiKey") && header.containsKey("field");
            // 未知列的列下标，按表头顺序追加在固定列之后；无表头的早期数据不认扩展列
            List<Integer> extraIndexes = new ArrayList<>();
            if (hasHeader) {
                for (String name : split(stripBom(lines.get(0)))) {
                    String trimmed = name.trim();
                    Integer index = header.get(trimmed);
                    if (index != null && !KNOWN_COLUMNS.contains(trimmed)) {
                        extraIndexes.add(index);
                    }
                }
            }
            for (int i = hasHeader ? 1 : 0; i < lines.size(); i++) {
                List<String> cols = split(stripBom(lines.get(i)));
                if (cols.size() < 7) {
                    continue;
                }
                String[] row = new String[13 + extraIndexes.size()];
                row[0] = val(cols, header, hasHeader, "apiKey", 0, "");
                row[1] = val(cols, header, hasHeader, "direction", 1, "");
                row[2] = val(cols, header, hasHeader, "field", 2, "");
                row[3] = val(cols, header, hasHeader, "type", 3, "");
                row[4] = val(cols, header, hasHeader, "required", 4, "false");
                row[5] = val(cols, header, hasHeader, "confidence", 5, "");
                row[6] = val(cols, header, hasHeader, "description", 6, "");
                row[7] = val(cols, header, hasHeader, "summary", 7, "");
                row[8] = val(cols, header, hasHeader, "deleted", 8, "false");
                row[9] = val(cols, header, hasHeader, "rootArray", 9, "false");
                row[10] = val(cols, header, hasHeader, "endpoint", 10, "");
                row[11] = val(cols, header, hasHeader, "endpointEdited", 11, "false");
                row[12] = val(cols, header, hasHeader, "in", 12, "");
                for (int j = 0; j < extraIndexes.size(); j++) {
                    int col = extraIndexes.get(j);
                    row[13 + j] = col >= 0 && col < cols.size() ? cols.get(col) : "";
                }
                rows.add(row);
            }
        } catch (IOException ignored) {
            return new ArrayList<>();
        }
        return rows;
    }

    /** 现有 CSV 表头里固定列之外的列名，按出现顺序；没有表头时为空 */
    static List<String> extraColumns(Path csv) {
        List<String> names = new ArrayList<>();
        if (!Files.isRegularFile(csv)) {
            return names;
        }
        try {
            List<String> lines = Files.readAllLines(csv, StandardCharsets.UTF_8);
            if (lines.isEmpty()) {
                return names;
            }
            Map<String, Integer> header = headerIndex(stripBom(lines.get(0)));
            if (!header.containsKey("apiKey") || !header.containsKey("field")) {
                return names;
            }
            for (String name : split(stripBom(lines.get(0)))) {
                String trimmed = name.trim();
                if (!KNOWN_COLUMNS.contains(trimmed)) {
                    names.add(trimmed);
                }
            }
        } catch (IOException ignored) {
            return new ArrayList<>();
        }
        return names;
    }

    private static String stripBom(String line) {
        return !line.isEmpty() && line.charAt(0) == '\uFEFF' ? line.substring(1) : line;
    }

    private static Map<String, Integer> headerIndex(String head) {
        Map<String, Integer> index = new LinkedHashMap<>();
        List<String> names = split(head);
        for (int i = 0; i < names.size(); i++) {
            index.putIfAbsent(names.get(i).trim(), i);
        }
        return index;
    }

    private static String val(List<String> cols, Map<String, Integer> header, boolean hasHeader,
                              String name, int fallback, String dflt) {
        int i = hasHeader ? header.getOrDefault(name, -1) : fallback;
        String value = i >= 0 && i < cols.size() ? cols.get(i) : "";
        return value.isEmpty() ? dflt : value;
    }

    static void write(Path csv, List<String[]> rows) throws IOException {
        // 目标文件里已有的扩展列按原表头顺序写回，行数据不足的补空
        List<String> extras = extraColumns(csv);
        StringBuilder sb = new StringBuilder(HEADER);
        for (String name : extras) {
            sb.append(',').append(quote(name));
        }
        sb.append('\n');
        int width = 13 + extras.size();
        for (String[] r : rows) {
            sb.append(quote(r[0])).append(',').append(r[1]).append(',')
                    .append(quote(r[2])).append(',').append(quote(r[3])).append(',')
                    .append(r[4]).append(',').append(quote(r[5])).append(',')
                    .append(quote(r[6])).append(',')
                    .append(quote(r.length > 7 ? r[7] : "")).append(',')
                    .append("true".equalsIgnoreCase(r.length > 8 ? r[8] : "") ? "true" : "false")
                    .append(',')
                    // 兼容旧版 true/false 与新版数组层数 0/1/2，原样保留
                    .append(quote(r.length > 9 ? r[9] : ""))
                    .append(',')
                    .append(quote(r.length > 10 ? r[10] : ""))
                    .append(',')
                    .append("true".equalsIgnoreCase(r.length > 11 ? r[11] : "") ? "true" : "false")
                    .append(',').append(quote(r.length > 12 ? r[12] : ""));
            for (int i = 13; i < width; i++) {
                sb.append(',').append(quote(r.length > i ? r[i] : ""));
            }
            sb.append('\n');
        }
        // 先写临时文件再原子替换，避免核心进程同时读取时拿到写了一半的 CSV
        Path tmp = csv.resolveSibling(csv.getFileName() + ".tmp");
        Files.write(tmp, ("\uFEFF" + sb).getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(tmp, csv, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tmp, csv, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static String quote(String s) {
        return mappeek.TextRules.csvQuote(s);
    }

    static List<String> split(String line) {
        return mappeek.TextRules.csvSplit(line);
    }
}
