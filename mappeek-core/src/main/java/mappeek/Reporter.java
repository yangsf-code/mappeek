package mappeek;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 扫描结果输出：负责写 mappeek-edit.csv、诊断类 CSV/Markdown，并驱动 Exporters 生成正式文档。
 *
 * 原为 MapPeek 内嵌类，拆分后独立成文件；保存（writeDocsOnly）与扫描（writeAll）两条路径的行为保持不变。
 */
final class Reporter {

    final Path outDir;
    final Set<String> formats;

    Reporter(Path outDir, Set<String> formats) {
        this.outDir = outDir;
        this.formats = formats;
    }

    void writeAll(Report r) throws IOException {
        Files.createDirectories(outDir);
        // 诊断类文件只在显式要求时生成，日常只产出 openapi + md
        if (formats.contains("report")) {
            MapPeek.writeAtomic(outDir.resolve("mappeek-report.md"), buildReport(r));
            MapPeek.writeAtomic(outDir.resolve("mappeek-fields.csv"), buildFieldsCsv(r));
            MapPeek.writeAtomic(outDir.resolve("mappeek-groundtruth.csv"), buildGroundTruth(r));
        }
        MapPeek.writeAtomic(outDir.resolve("mappeek-edit.csv"),
                ("\uFEFF" + buildEditCsv(r)).getBytes(StandardCharsets.UTF_8));
        Exporters.writeModel(outDir, r);
        Exporters.write(outDir, r, formats);
    }

    /** --docs：只按结构快照 + 最新编辑结果重写文档，不重写 CSV、不碰源码 */
    void writeDocsOnly(Report r) throws IOException {
        Files.createDirectories(outDir);
        Exporters.write(outDir, r, formats);
    }

    /** mappeek-edit.csv 的固定列；之外的列按原表头顺序原样保留，不参与扫描语义 */
    static final String EDIT_HEADER = "apiKey,direction,field,type,required,confidence,"
            + "description,summary,deleted,rootArray,endpoint,endpointEdited,in";

    static final List<String> EDIT_COLUMNS = List.of(EDIT_HEADER.split(","));

    /** 供 IDE 页面编辑的字段清单，人工填写的说明、标题与增删会在下次扫描时回填 */
    String buildEditCsv(Report r) {
        // 固定列之外的扩展列先读旧的再写回去：不同版本的核心 / 插件交替运行时不会互相丢掉新列
        EditExtras extras = EditExtras.read(outDir.resolve("mappeek-edit.csv"));
        // 旧 CSV 的 apiKey 没有参数签名：唯一对应时迁移到新 key，扩展列才不会整片丢失
        extras.remapApiKeys(MapPeek.legacyKeyRemap(r.apis));
        StringBuilder sb = new StringBuilder(EDIT_HEADER);
        for (String name : extras.names) {
            sb.append(',').append(csv(name));
        }
        sb.append('\n');
        for (ApiModel a : r.apis) {
            if (a.mapIn) {
                appendEditRows(sb, a, "request", a.requestFields, false, a.requestArrayDepth, extras);
                appendEditRows(sb, a, "request", a.deletedRequestFields, true, a.requestArrayDepth, extras);
            }
            if (a.mapOut) {
                appendEditRows(sb, a, "response", a.responseFields, false, a.responseArrayDepth, extras);
                appendEditRows(sb, a, "response", a.deletedResponseFields, true, a.responseArrayDepth, extras);
            }
        }
        return sb.toString();
    }

    /** 接口在文档里的显示名：HTTP 方法 + Mapping 路径，供 IDE 下拉框直接展示 */
    static String endpointOf(ApiModel api) {
        String method = api.httpMethod == null ? "" : api.httpMethod.trim();
        String path = api.path == null ? "" : api.path.trim();
        return (method + " " + path).trim();
    }

    static void appendEditRows(StringBuilder sb, ApiModel api, String direction,
                               Map<String, FieldModel> fields, boolean deleted, int arrayDepth,
                               EditExtras extras) {
        for (FieldModel f : fields.values()) {
            sb.append(csv(api.key)).append(',').append(direction).append(',')
                    .append(csv(f.name)).append(',').append(csv(f.type)).append(',')
                    .append(f.required).append(',').append(csv(f.confidence)).append(',')
                    .append(csv(f.description == null ? "" : f.description)).append(',')
                    .append(csv(api.summary == null ? "" : api.summary)).append(',')
                    .append(deleted).append(',').append(arrayDepth).append(',')
                    .append(csv(endpointOf(api))).append(',')
                    .append(api.endpointEdited).append(',')
                    .append(csv(f.paramIn == null ? "" : f.paramIn));
            String[] kept = extras.values.get(EditExtras.key(api.key, direction, f.name, deleted));
            for (int i = 0; i < extras.names.size(); i++) {
                sb.append(',').append(csv(kept != null && i < kept.length ? kept[i] : ""));
            }
            sb.append('\n');
        }
    }

    /**
     * mappeek-edit.csv 里固定列之外的扩展列：按 apiKey|direction|field|deleted 定位旧值。
     * 只做原样搬运，不解释列语义，保证新旧版本交替运行时不丢列。
     */
    static final class EditExtras {

        final List<String> names = new ArrayList<>();
        final Map<String, String[]> values = new HashMap<>();

        static String key(String apiKey, String direction, String field, boolean deleted) {
            return apiKey + '|' + direction + '|' + field + '|' + deleted;
        }

        /** 旧 CSV 的 apiKey 没有参数签名：按唯一映射改写 key，避免升级后扩展列整片丢失 */
        void remapApiKeys(Map<String, String> remap) {
            if (remap.isEmpty() || values.isEmpty()) {
                return;
            }
            Map<String, String[]> copy = new HashMap<>(values);
            values.clear();
            copy.forEach((key, kept) -> values.put(MapPeek.remapApiKey(key, remap), kept));
        }

        static EditExtras read(Path csv) {
            EditExtras extras = new EditExtras();
            if (csv == null || !Files.isRegularFile(csv)) {
                return extras;
            }
            List<String> lines;
            try {
                lines = Files.readAllLines(csv, StandardCharsets.UTF_8);
            } catch (IOException ex) {
                return extras;
            }
            if (lines.isEmpty()) {
                return extras;
            }
            String head = MapPeek.stripBom(lines.get(0));
            List<String> headCols = Reporter.parseCsvLine(head);
            List<Integer> indexes = new ArrayList<>();
            for (int i = 0; i < headCols.size(); i++) {
                String name = headCols.get(i).trim();
                if (name.isEmpty() || EDIT_COLUMNS.contains(name)) {
                    continue;
                }
                extras.names.add(name);
                indexes.add(i);
            }
            if (extras.names.isEmpty()) {
                return extras;
            }
            Map<String, Integer> header = MapPeek.headerIndex(head);
            for (int i = 1; i < lines.size(); i++) {
                List<String> cols = Reporter.parseCsvLine(MapPeek.stripBom(lines.get(i)));
                String apiKey = MapPeek.cell(cols, header, "apiKey", 0).trim();
                String direction = MapPeek.cell(cols, header, "direction", 1).trim()
                        .toLowerCase(java.util.Locale.ROOT);
                String field = MapPeek.cell(cols, header, "field", 2).trim();
                if (apiKey.isEmpty() || field.isEmpty()) {
                    continue;
                }
                boolean deleted = "true".equalsIgnoreCase(MapPeek.cell(cols, header, "deleted", 8).trim());
                String[] kept = new String[indexes.size()];
                for (int j = 0; j < indexes.size(); j++) {
                    int col = indexes.get(j);
                    kept[j] = col < cols.size() ? cols.get(col) : "";
                }
                extras.values.put(key(apiKey, direction, field, deleted), kept);
            }
            return extras;
        }
    }

    String buildReport(Report r) {
        StringBuilder sb = new StringBuilder();
        sb.append("# MapPeek M0 验证报告\n\n");
        sb.append("生成时间：").append(java.time.LocalDateTime.now().withNano(0)).append("\n\n");

        sb.append("## 概览\n\n");
        sb.append("| 指标 | 数值 |\n|---|---|\n");
        sb.append("| Java 文件 | ").append(r.javaFiles)
                .append("（解析范围 ").append(r.resolvedFiles)
                .append("，解析失败 ").append(r.parseFailures).append("） |\n");
        sb.append("| 解析范围 | ");
        for (int i = 0; i < r.resolveRoots.size(); i++) {
            if (i > 0) {
                sb.append("<br>");
            }
            sb.append(r.resolveRoots.get(i));
        }
        sb.append(" |\n");
        sb.append("| Controller | ").append(r.controllers).append("（映射方法 ").append(r.mappingMethods).append("） |\n");
        sb.append("| 可导出字段的接口 | ").append(r.mapApis)
                .append("（入参 ").append(r.mapInApis)
                .append(" / 出参 ").append(r.mapOutApis).append("） |\n");
        sb.append("| 自动识别字段 | ").append(r.countFields())
                .append("（去重 ").append(r.distinctFields).append("） |\n");
        sb.append("| 未归属字段 | ").append(r.unattributedKeys)
                .append("（来自 ").append(r.unattributedMethods).append(" 个方法） |\n");
        sb.append("| MyBatis 语句 | ").append(r.mappers.size()).append(" |\n\n");

        long high = 0;
        long mapof = 0;
        long sql = 0;
        for (ApiModel a : r.apis) {
            for (FieldModel f : a.fields.values()) {
                if ("sql".equals(f.origin)) {
                    sql++;
                } else if ("mapof".equals(f.origin)) {
                    mapof++;
                } else {
                    high++;
                }
            }
        }
        sb.append("来源分布：put 字面量 ").append(high)
                .append(" / Map.of ").append(mapof)
                .append(" / SQL 别名 ").append(sql).append("\n\n");

        sb.append("## 接口明细\n\n");
        sb.append("| 接口 | 方法 | 路径 | 角色 | 字段数 | 字段 |\n|---|---|---|---|---|---|\n");
        for (ApiModel a : r.apis) {
            sb.append("| `").append(a.key).append("` | ").append(a.httpMethod)
                    .append(" | `").append(a.path).append("` | ").append(a.role)
                    .append(" | ").append(a.fields.size())
                    .append(" | ").append(a.fields.isEmpty() ? "**未能识别**" : String.join(", ", a.fields.keySet()))
                    .append(" |\n");
        }
        sb.append('\n');

        List<ApiModel> empty = r.apis.stream().filter(a -> a.fields.isEmpty()).toList();
        if (!empty.isEmpty()) {
            sb.append("## 未能识别字段的接口\n\n");
            for (ApiModel a : empty) {
                sb.append("- `").append(a.key).append("`（").append(a.file).append(":").append(a.line).append("）");
                sb.append('\n');
            }
            sb.append('\n');
        }

        List<ApiModel> noted = r.apis.stream().filter(a -> !a.notes.isEmpty()).toList();
        if (!noted.isEmpty()) {
            sb.append("## 备注\n\n");
            for (ApiModel a : noted) {
                sb.append("- `").append(a.key).append("` — ")
                        .append(String.join("；", a.notes)).append('\n');
            }
            sb.append('\n');
        }

        if (!r.mappers.isEmpty()) {
            sb.append("## MyBatis 语句\n\n");
            sb.append("| 语句 | 文件 | 字段数 | 归属 | 备注 |\n|---|---|---|---|---|\n");
            for (MapperStmt st : r.mappers) {
                sb.append("| `").append(st.namespace).append("#").append(st.id).append("` | ")
                        .append(st.file).append(" | ").append(st.fields.size()).append(" | ")
                        .append(st.attributed ? "已归属" : "未归属").append(" | ")
                        .append(st.unknown ? st.reason : "-").append(" |\n");
            }
            sb.append('\n');
        }

        if (!r.unattributedSamples.isEmpty()) {
            sb.append("## 未归属字段（部分）\n\n");
            for (String s : r.unattributedSamples) {
                sb.append("- ").append(s).append('\n');
            }
            sb.append('\n');
        }

        if (!r.diagnostics.isEmpty()) {
            sb.append("## 诊断信息\n\n");
            for (String d : r.diagnostics) {
                sb.append("- ").append(d).append('\n');
            }
            sb.append('\n');
        }

        sb.append("## 下一步\n\n");
        sb.append("1. 打开 `mappeek-groundtruth.csv`，按 `direction` 列分别填写 `expected`（用 `|` 分隔）；请求参数填 request 行，响应字段填 response 行\n");
        sb.append("2. 至少填 20 个涉及 Map 的接口\n");
        sb.append("3. 执行 `java -jar mappeek.jar --verify m0-out/mappeek-groundtruth.csv` 查看总召回率与按方向拆分的召回率\n");
        return sb.toString();
    }

    String buildFieldsCsv(Report r) {
        StringBuilder sb = new StringBuilder("apiKey,role,field,origin,file,line,via\n");
        for (ApiModel a : r.apis) {
            for (FieldModel f : a.fields.values()) {
                sb.append(csv(a.key)).append(',').append(csv(a.role)).append(',')
                        .append(csv(f.name)).append(',').append(csv(f.origin)).append(',')
                        .append(csv(f.file)).append(',').append(f.line).append(',')
                        .append(csv(f.via)).append('\n');
            }
        }
        return sb.toString();
    }

    String buildGroundTruth(Report r) throws IOException {
        Path gt = outDir.resolve("mappeek-groundtruth.csv");
        // 旧版（4 列，不区分方向）已填写的期望；新版按 apiKey|direction 保存
        Map<String, String> previousMerged = new LinkedHashMap<>();
        Map<String, String> previousByDirection = new LinkedHashMap<>();
        if (Files.isRegularFile(gt)) {
            List<String> oldLines = Files.readAllLines(gt, StandardCharsets.UTF_8);
            List<String> header = oldLines.isEmpty()
                    ? List.of() : parseCsvLine(oldLines.get(0));
            int dirIdx = header.indexOf("direction");
            int expectedIdx = header.indexOf("expected");
            for (int i = 1; i < oldLines.size(); i++) {
                List<String> cols = parseCsvLine(oldLines.get(i));
                if (cols.size() < 4) {
                    continue;
                }
                if (dirIdx >= 0 && expectedIdx >= 0 && cols.size() > Math.max(dirIdx, expectedIdx)) {
                    String direction = cols.get(dirIdx).trim();
                    String expected = cols.get(expectedIdx).trim();
                    if (!expected.isBlank()) {
                        previousByDirection.put(cols.get(0) + "|" + direction, expected);
                    }
                } else if (!cols.get(3).isBlank()) {
                    previousMerged.put(cols.get(0), cols.get(3).trim());
                }
            }
        }
        // 旧版 apiKey 不含参数签名：能唯一对应时先迁移，历史人工期望才不会整片丢失
        Map<String, String> remap = MapPeek.legacyKeyRemap(r.apis);
        MapPeek.remapKeys(previousMerged, remap);
        MapPeek.remapKeys(previousByDirection, remap);
        StringBuilder sb = new StringBuilder("apiKey,role,direction,detected,expected\n");
        for (ApiModel a : r.apis) {
            boolean any = false;
            for (String direction : new String[]{"request", "response"}) {
                boolean present = "request".equals(direction) ? a.mapIn : a.mapOut;
                if (!present) {
                    continue;
                }
                any = true;
                Map<String, FieldModel> source = "request".equals(direction)
                        ? a.requestFields : a.responseFields;
                List<String> names = new ArrayList<>(source.keySet());
                Collections.sort(names);
                String detected = String.join("|", names);
                String expected = expectedFor(a, direction, detected,
                        previousMerged, previousByDirection);
                sb.append(csv(a.key)).append(',').append(csv(a.role)).append(',')
                        .append(direction).append(',').append(csv(detected)).append(',')
                        .append(csv(expected)).append('\n');
            }
            if (!any) {
                // 两个方向都没有字段的接口仍保留一行，避免模板里凭空少掉接口
                List<String> names = new ArrayList<>(a.fields.keySet());
                Collections.sort(names);
                sb.append(csv(a.key)).append(',').append(csv(a.role)).append(',')
                        .append(',').append(csv(String.join("|", names))).append(',')
                        .append(csv(previousMerged.getOrDefault(a.key, ""))).append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * 按方向取历史期望：新版模板按 apiKey|direction 直接复用；
     * 旧版 4 列模板迁移时，只保留该方向确实检测到的字段，未匹配到任何方向的
     * 历史人工字段并入 request 行（输入字段占多数），避免静默丢失用户填写内容。
     */
    static String expectedFor(ApiModel a, String direction, String detected,
                              Map<String, String> merged, Map<String, String> byDirection) {
        String saved = byDirection.get(a.key + "|" + direction);
        if (saved != null) {
            return saved;
        }
        String old = merged.get(a.key);
        if (old == null) {
            return "";
        }
        Set<String> detectedSet = splitPipe(detected);
        Set<String> keep = splitPipe(old);
        Set<String> unmatched = new LinkedHashSet<>(keep);
        Set<String> allDetected = new LinkedHashSet<>();
        for (String dir : new String[]{"request", "response"}) {
            Map<String, FieldModel> source = "request".equals(dir) ? a.requestFields : a.responseFields;
            allDetected.addAll(source.keySet());
        }
        unmatched.removeAll(allDetected);
        keep.retainAll(detectedSet);
        if ("request".equals(direction)) {
            keep.addAll(unmatched);
        }
        return String.join("|", keep);
    }

    /** 校验结果：召回率 / 字段名错误率（百分比）与是否满足 CI 门禁 */
    record VerifyResult(double recall, double wrongRate, boolean passed) {
    }

    /**
     * 与人工填写的 groundtruth 对比。
     * minRecall / maxWrong 为可选的 CI 门禁阈值，未传时只要跑完就算通过；
     * quiet=true（--json 模式）时不再打印人类可读文本，保证 stdout 只有一行 JSON。
     */
    VerifyResult verify(Path groundTruth, Double minRecall, Double maxWrong, boolean quiet)
            throws IOException {
        if (!Files.isRegularFile(groundTruth)) {
            throw new IOException("找不到 " + groundTruth);
        }
        Files.createDirectories(outDir);
        List<String> lines = Files.readAllLines(groundTruth, StandardCharsets.UTF_8);
        // 同时兼容旧版 4 列（不区分方向）与新版 5 列（含 direction）模板
        List<String> header = lines.isEmpty() ? List.of() : parseCsvLine(lines.get(0));
        int dirIdx = header.indexOf("direction");
        int detectedIdx = header.indexOf("detected");
        int expectedIdx = header.indexOf("expected");
        boolean directionAware = dirIdx >= 0 && detectedIdx >= 0 && expectedIdx >= 0;
        if (detectedIdx < 0) {
            detectedIdx = 2;
        }
        if (expectedIdx < 0) {
            expectedIdx = 3;
        }
        int hit = 0;
        int expectedTotal = 0;
        int detectedTotal = 0;
        int wrong = 0;
        int unfilled = 0;
        // 每个方向的 {命中, 期望, 检测, 多出}
        Map<String, int[]> byDirection = new LinkedHashMap<>();
        StringBuilder detail = new StringBuilder();
        detail.append("# M0 校验结果\n\n");
        detail.append("| 接口 | 方向 | 期望 | 命中 | 漏掉 | 多出 |\n|---|---|---|---|---|---|\n");

        for (int i = 1; i < lines.size(); i++) {
            List<String> cols = parseCsvLine(lines.get(i));
            if (cols.size() <= Math.max(detectedIdx, expectedIdx)) {
                continue;
            }
            String apiKey = cols.get(0);
            String direction = dirIdx >= 0 && cols.size() > dirIdx ? cols.get(dirIdx).trim() : "";
            String detectedRaw = cols.get(detectedIdx);
            String expectedRaw = cols.get(expectedIdx);
            if (expectedRaw.isBlank()) {
                unfilled++;
                continue;
            }
            Set<String> detected = splitPipe(detectedRaw);
            Set<String> expected = splitPipe(expectedRaw);
            Set<String> hitSet = new LinkedHashSet<>(detected);
            hitSet.retainAll(expected);
            Set<String> missing = new LinkedHashSet<>(expected);
            missing.removeAll(detected);
            Set<String> extra = new LinkedHashSet<>(detected);
            extra.removeAll(expected);

            hit += hitSet.size();
            expectedTotal += expected.size();
            detectedTotal += detected.size();
            wrong += extra.size();
            if (!direction.isEmpty()) {
                int[] stats = byDirection.computeIfAbsent(direction, k -> new int[4]);
                stats[0] += hitSet.size();
                stats[1] += expected.size();
                stats[2] += detected.size();
                stats[3] += extra.size();
            }
            detail.append("| `").append(apiKey).append("` | ")
                    .append(direction.isEmpty() ? "-" : direction).append(" | ")
                    .append(expected.size())
                    .append(" | ").append(hitSet.size())
                    .append(" | ").append(missing.isEmpty() ? "-" : String.join(", ", missing))
                    .append(" | ").append(extra.isEmpty() ? "-" : String.join(", ", extra))
                    .append(" |\n");
        }

        double recall = expectedTotal == 0 ? 0 : (hit * 100.0 / expectedTotal);
        double wrongRate = detectedTotal == 0 ? 0 : (wrong * 100.0 / detectedTotal);
        // CI 门禁：召回率不得低于 minRecall，字段名错误率不得高于 maxWrong
        boolean passed = (minRecall == null || recall >= minRecall)
                && (maxWrong == null || wrongRate <= maxWrong);

        detail.append('\n');
        detail.append("## 结论\n\n");
        detail.append("- 已填写接口数：").append(lines.size() - 1 - unfilled).append("\n");
        detail.append("- 未填写接口数：").append(unfilled).append("\n");
        detail.append("- 召回率：").append(String.format(java.util.Locale.ROOT, "%.1f", recall)).append("%\n");
        detail.append("- 字段名错误率：").append(String.format(java.util.Locale.ROOT, "%.1f", wrongRate)).append("%\n\n");
        detail.append("判定：");
        if (recall >= 75 && wrongRate < 5) {
            detail.append("**达标，可以进入 M1**\n");
        } else if (recall < 60 || wrongRate >= 15) {
            detail.append("**不达标，按方案第 12 节放弃自动化**\n");
        } else {
            detail.append("**处于中间区间，建议只做 MyBatis 那部分**\n");
        }
        if (minRecall != null || maxWrong != null) {
            detail.append("\n门禁：");
            if (minRecall != null) {
                detail.append("召回率 >= ").append(String.format(java.util.Locale.ROOT, "%.1f", minRecall)).append("%");
            }
            if (minRecall != null && maxWrong != null) {
                detail.append("，");
            }
            if (maxWrong != null) {
                detail.append("字段名错误率 <= ").append(String.format(java.util.Locale.ROOT, "%.1f", maxWrong)).append("%");
            }
            detail.append(" -> ").append(passed ? "**通过**\n" : "**未通过**\n");
        }
        if (!directionAware) {
            detail.append("\n> 当前模板未区分方向；重新扫描会生成 direction 列，可分别统计 request / response。\n");
        }
        if (!byDirection.isEmpty()) {
            detail.append("\n## 按方向统计\n\n");
            detail.append("| 方向 | 期望 | 命中 | 召回率 | 多出 | 错误率 |\n");
            detail.append("|---|---|---|---|---|---|\n");
            for (Map.Entry<String, int[]> entry : byDirection.entrySet()) {
                int[] stats = entry.getValue();
                double dirRecall = stats[1] == 0 ? 0 : (stats[0] * 100.0 / stats[1]);
                double dirWrong = stats[2] == 0 ? 0 : (stats[3] * 100.0 / stats[2]);
                detail.append("| ").append(entry.getKey()).append(" | ").append(stats[1])
                        .append(" | ").append(stats[0])
                        .append(" | ").append(String.format(java.util.Locale.ROOT, "%.1f", dirRecall)).append("%")
                        .append(" | ").append(stats[3])
                        .append(" | ").append(String.format(java.util.Locale.ROOT, "%.1f", dirWrong)).append("%")
                        .append(" |\n");
            }
        }

        // 与扫描/保存路径一致：写产物前先拿输出目录锁，避免并发进程写坏同一个文件
        try (AutoCloseable ignored = MapPeek.lockOutDir(outDir)) {
            MapPeek.writeAtomic(outDir.resolve("mappeek-verify.md"), detail.toString());
        } catch (IOException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IOException(ex);
        }
        if (!quiet) {
            System.out.println();
            System.out.println("==== M0 校验结果 ====");
            System.out.printf(java.util.Locale.ROOT, "召回率        : %.1f%%%n", recall);
            System.out.printf(java.util.Locale.ROOT, "字段名错误率  : %.1f%%%n", wrongRate);
            for (Map.Entry<String, int[]> entry : byDirection.entrySet()) {
                int[] stats = entry.getValue();
                double dirRecall = stats[1] == 0 ? 0 : (stats[0] * 100.0 / stats[1]);
                System.out.printf(java.util.Locale.ROOT, "%-13s : 召回 %.1f%%（期望 %d）%n",
                        entry.getKey(), dirRecall, stats[1]);
            }
            if (minRecall != null || maxWrong != null) {
                System.out.println("门禁          : " + (passed ? "通过" : "未通过"));
            }
            System.out.println("明细: " + outDir.resolve("mappeek-verify.md"));
        }
        return new VerifyResult(recall, wrongRate, passed);
    }

    static Set<String> splitPipe(String s) {
        Set<String> out = new LinkedHashSet<>();
        if (s == null || s.isBlank()) {
            return out;
        }
        for (String part : s.split("\\|")) {
            String t = part.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    static String csv(String s) {
        return TextRules.csvQuote(s);
    }

    static List<String> parseCsvLine(String line) {
        return TextRules.csvSplit(line);
    }
}
