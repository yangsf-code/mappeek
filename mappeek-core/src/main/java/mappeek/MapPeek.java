package mappeek;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * MapPeek M0 可行性验证脚本。
 *
 * 只做两件事：提取 map.put 的字面量 key、提取 MyBatis 查询的列别名。
 * 不做类型推断、不做跨方法数据流、不改任何业务代码。
 *
 * 用法：
 *   java -jar mappeek.jar --src <项目源码根目录> [--mapper <mapper xml 目录>] [--out <输出目录>]
 *   java -jar mappeek.jar --verify <填写后的 mappeek-groundtruth.csv>
 */
public final class MapPeek {

    static final String VERSION = "0.1.7";

    /** 退出码约定：0 成功，2 参数/IO 错误，3 源码输入不存在，4 校验门禁未通过；IDE 插件据此判断成败 */
    static final int EXIT_OK = 0;
    static final int EXIT_ERROR = 2;
    static final int EXIT_INPUT = 3;
    static final int EXIT_VERIFY = 4;

    /** --format 支持的取值，用于校验用户输入 */
    static final Set<String> KNOWN_FORMATS = Set.of("json", "openapi", "md", "dto", "report", "all");

    static final Set<String> MAPPING_ANNOTATIONS = Set.of(
            "RequestMapping", "GetMapping", "PostMapping", "PutMapping", "DeleteMapping", "PatchMapping");

    /** 人工修改接口路径时允许的 HTTP 方法 */
    static final Set<String> HTTP_METHODS = Set.of(
            "GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS");

    /** 只对白名单里的包装方法做解包，避免把业务方法的参数误当成返回值。 */
    static final Set<String> WRAPPER_CALLS = Set.of(
            "ok", "success", "result", "of", "singletonMap", "unmodifiableMap", "wrap", "build", "response");

    public static void main(String[] args) {
        // --json 由原始参数判定：失败时也要输出结构化错误对象，供 CI / IDE 直接解析
        boolean json = hasFlag(args, "--json");
        try {
            execute(args, json);
        } catch (Throwable ex) {
            // 大仓库解析可能耗尽堆内存：给出可操作的提示，而不是只打印 Java 默认信息
            if (ex instanceof OutOfMemoryError) {
                fail(json, EXIT_ERROR, "扫描耗尽 JVM 堆内存，请缩小 --src 范围，或通过 -Xmx 增大堆内存后重试");
                return;
            }
            // 兜底：未预期异常也走统一的错误输出与退出码，IDE 侧不会拿到 0 或裸栈
            String message = ex.getMessage() == null ? ex.toString() : ex.getMessage();
            if (System.getenv("MAPPEEK_DEBUG") != null) {
                ex.printStackTrace();
            }
            fail(json, EXIT_ERROR, message);
        }
    }

    static boolean hasFlag(String[] argv, String flag) {
        for (String arg : argv) {
            if (flag.equals(arg)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 统一失败出口：人类可读错误写 stderr；--json 时额外输出一行结构化错误对象，
     * 集成方无需解析 stderr 就能区分失败原因与退出码。
     */
    static void fail(boolean json, int code, String message) {
        System.err.println("错误: " + message);
        if (json) {
            System.out.println("{\"ok\":false,\"code\":" + code + ",\"error\":\""
                    + jsonEscape(message) + "\"}");
        }
        System.exit(code);
    }

    private static void execute(String[] argv, boolean json) throws Exception {
        Args a = Args.parse(argv);
        if (a == null) {
            // -h/--help 是正常请求，打印用法后按成功退出
            printUsage();
            return;
        }
        if (a.version) {
            // 机器可读的一行版本号：IDE 插件据此判断自身与核心 jar 是否配套
            System.out.println("mappeek " + VERSION);
            return;
        }
        if (a.verifyFile != null) {
            if (!Files.isRegularFile(a.verifyFile)) {
                fail(json, EXIT_INPUT, "找不到校验文件 " + a.verifyFile);
                return;
            }
            Reporter.VerifyResult result = new Reporter(a.outDir, Set.of())
                    .verify(a.verifyFile, a.minRecall, a.maxWrong, json);
            if (json) {
                printVerifyJson(a.outDir, result);
            }
            if (!result.passed()) {
                // 门禁未通过用独立退出码，CI 可据此阻断流水线
                System.exit(EXIT_VERIFY);
            }
            return;
        }
        Set<String> formats = parseFormats(a.format);
        if (a.docsOnly) {
            // 保存路径：不解析源码，只按结构快照 + 最新 mappeek-edit.csv 重生成文档
            try (AutoCloseable ignored = lockOutDir(a.outDir)) {
                Report saved = Exporters.readModel(a.outDir);
                Path editCsv = a.outDir.resolve("mappeek-edit.csv");
                if (!Files.isRegularFile(editCsv)) {
                    System.err.println("警告: 未找到 mappeek-edit.csv，将只按结构快照生成文档");
                }
                applyOverrides(saved, loadOverrides(editCsv), false);
                new Reporter(a.outDir, formats).writeDocsOnly(saved);
                if (a.jsonOutput) {
                    printJson(a.outDir, "docs", saved.apis.size(), countFields(saved), 0, 0);
                } else {
                    System.out.println("已按最新编辑结果重生成文档: " + a.outDir);
                }
            } catch (IOException ex) {
                fail(json, EXIT_ERROR, ioMessage(ex));
            }
            return;
        }
        if (a.srcDir == null || !Files.exists(a.srcDir)) {
            printUsage();
            fail(json, EXIT_INPUT, "--src 必须是存在的目录或 .java 文件");
            return;
        }
        try (AutoCloseable ignored = lockOutDir(a.outDir)) {
            Report report = new Analyzer(a).run();
            if (a.only != null && report.apis.isEmpty()) {
                // 类名/方法名拼错时明确失败，避免集成方把空结果当成扫描成功
                throw new IllegalStateException("--only 未匹配到任何接口: " + a.only);
            }
            applyOverrides(report, loadOverrides(a.overrides), a.prune);
            Reporter reporter = new Reporter(a.outDir, formats);
            reporter.writeAll(report);
            writeTargetMeta(a);
            if (a.jsonOutput) {
                printJson(a.outDir, "scan", report.apis.size(), countFields(report),
                        report.parseFailures, report.diagnostics.size(), report.diagnostics);
            } else {
                report.printConsole(a.outDir);
                printExported(a.outDir, formats);
            }
        } catch (IOException ex) {
            fail(json, EXIT_ERROR, ioMessage(ex));
        }
    }

    /** IOException 的 message 可能为空，统一兜底成异常类名，避免输出 "错误: null" */
    static String ioMessage(IOException ex) {
        return ex.getMessage() == null ? ex.toString() : ex.getMessage();
    }

    /**
     * 输出目录写锁：多个 IDE / 多个进程同时扫描或保存时，避免互相读到写了一半的 CSV / JSON。
     * 锁文件不参与导出，可以随时删除。
     */
    static AutoCloseable lockOutDir(Path outDir) throws IOException {
        Files.createDirectories(outDir);
        FileChannel channel = FileChannel.open(outDir.resolve(".mappeek.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock;
        try {
            lock = channel.tryLock();
        } catch (IOException | RuntimeException ex) {
            channel.close();
            throw ex;
        }
        if (lock == null) {
            channel.close();
            throw new IOException("另一个 MapPeek 进程正在写输出目录，请稍后重试: " + outDir);
        }
        return () -> {
            try {
                lock.release();
            } finally {
                channel.close();
            }
        };
    }

    /** 先写临时文件再原子替换，避免其他进程 / IDE 读到写了一半的文件 */
    static void writeAtomic(Path target, String content) throws IOException {
        writeAtomic(target, content.getBytes(StandardCharsets.UTF_8));
    }

    static void writeAtomic(Path target, byte[] content) throws IOException {
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        // 内容没变就不写：减少磁盘写入，也避免 IDE 每次保存都重新索引未变化的文档
        if (Files.isRegularFile(target)
                && java.util.Arrays.equals(Files.readAllBytes(target), content)) {
            return;
        }
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, content);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * 把本次扫描参数写回输出目录，任何 IDE 插件都能据此实现「只重生成文档」，
     * 不必各自维护私有约定。
     */
    static void writeTargetMeta(Args a) throws IOException {
        Path resolve = a.resolveDirs.isEmpty() || a.resolveDirs.get(0) == null
                ? a.srcDir : a.resolveDirs.get(0);
        List<Path> roots = a.resolveDirs.isEmpty()
                ? (a.srcDir == null ? List.of() : List.of(a.srcDir)) : a.resolveDirs;
        StringBuilder sb = new StringBuilder();
        sb.append("src=").append(targetPath(a.srcDir)).append('\n');
        sb.append("resolve=").append(targetPath(resolve)).append('\n');
        // 多解析根用 '|' 分隔（路径本身不会包含该字符），避免 IDE 二次扫描只带回第一个根
        sb.append("resolveRoots=").append(targetPathList(roots)).append('\n');
        sb.append("only=").append(a.only == null ? "" : a.only).append('\n');
        sb.append("level=").append(a.level == null ? "" : a.level).append('\n');
        sb.append("format=").append(a.format == null ? "" : a.format).append('\n');
        sb.append("toolVersion=").append(VERSION).append('\n');
        writeAtomic(a.outDir.resolve("mappeek-target.properties"), sb.toString());
    }

    private static String targetPathList(List<Path> paths) {
        StringBuilder sb = new StringBuilder();
        for (Path p : paths) {
            if (p == null) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('|');
            }
            sb.append(targetPath(p));
        }
        return sb.toString();
    }

    private static String targetPath(Path path) {
        return path == null ? "" : path.toAbsolutePath().normalize().toString().replace('\\', '/');
    }

    /** --json：给任意 IDE 插件提供稳定的机器可读结果，插件无需解析人类可读文本 */
    /** 机器可读的一行结果；带解析失败与诊断条数，CI 不必再解析退出码之外的产物 */
    static void printJson(Path outDir, String mode, int apis, int fields,
                          int parseFailures, int diagnostics) {
        printJson(outDir, mode, apis, fields, parseFailures, diagnostics, null);
    }

    /** 带诊断明细的版本：最多输出 20 条，第三方 IDE 可直接展示失败原因，无需解析中文报告 */
    static void printJson(Path outDir, String mode, int apis, int fields,
                          int parseFailures, int diagnostics, List<String> detail) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true,\"mode\":\"").append(jsonEscape(mode)).append("\",\"out\":\"")
                .append(jsonEscape(targetPath(outDir))).append("\",\"apis\":").append(apis)
                .append(",\"fields\":").append(fields)
                .append(",\"parseFailures\":").append(parseFailures)
                .append(",\"diagnostics\":").append(diagnostics);
        if (detail != null && !detail.isEmpty()) {
            int limit = Math.min(20, detail.size());
            sb.append(",\"diagnosticList\":[");
            for (int i = 0; i < limit; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append('"').append(jsonEscape(detail.get(i))).append('"');
            }
            sb.append(']');
            if (detail.size() > limit) {
                sb.append(",\"diagnosticsOmitted\":").append(detail.size() - limit);
            }
        }
        sb.append('}');
        System.out.println(sb);
    }

    /** --json 下的校验结果：召回率 / 错误率 / 是否过门禁，CI 直接按 passed 与退出码判断 */
    static void printVerifyJson(Path outDir, Reporter.VerifyResult result) {
        System.out.println("{\"ok\":true,\"mode\":\"verify\",\"out\":\""
                + jsonEscape(targetPath(outDir)) + "\",\"recall\":"
                + String.format(java.util.Locale.ROOT, "%.1f", result.recall())
                + ",\"wrongRate\":"
                + String.format(java.util.Locale.ROOT, "%.1f", result.wrongRate())
                + ",\"passed\":" + result.passed() + "}");
    }

    /** JSON 字符串转义：输出目录可能包含引号或反斜杠，直接拼接会破坏机器可读结果 */
    static String jsonEscape(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    static int countFields(Report report) {
        int total = 0;
        for (ApiModel api : report.apis) {
            total += api.requestFields.size() + api.responseFields.size()
                    + api.deletedRequestFields.size() + api.deletedResponseFields.size();
        }
        return total;
    }

    static Set<String> parseFormats(String raw) {
        Set<String> out = new LinkedHashSet<>();
        if (raw == null) {
            return out;
        }
        for (String part : raw.split(",")) {
            String t = part.trim().toLowerCase();
            if (t.equals("all")) {
                out.addAll(List.of("json", "openapi", "md", "dto", "report"));
            } else if (!t.isEmpty()) {
                if (!KNOWN_FORMATS.contains(t)) {
                    // 拼错格式名时明确提示，避免“扫完了但什么都没产出”被当成成功
                    System.err.println("警告: 未知的 --format 值 " + t + "，已忽略（可选 json/openapi/md/dto/report/all）");
                    continue;
                }
                out.add(t);
            }
        }
        return out;
    }

    static void printExported(Path outDir, Set<String> formats) {
        if (formats.contains("json")) {
            System.out.println("  " + outDir.resolve("mappeek-api.json") + "        <- 给前端");
        }
        if (formats.contains("openapi")) {
            System.out.println("  " + outDir.resolve("mappeek-openapi.json") + "    <- 导入 Apifox/YApi/Swagger");
        }
        if (formats.contains("md")) {
            System.out.println("  " + outDir.resolve("mappeek-api.md") + "           <- 接口字段文档");
        }
        if (formats.contains("dto")) {
            System.out.println("  " + outDir.resolve("dto") + "\\                  <- 带注释的 DTO 骨架");
        }
    }

    static Overrides loadOverrides(Path file) throws IOException {
        Overrides out = new Overrides();
        if (file == null || !Files.isRegularFile(file)) {
            return out;
        }
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        // 有表头时按列名定位，后续加列不会让旧数据的列语义错位；没有表头则沿用早期按位置解析
        Map<String, Integer> header = null;
        int first = 1;
        if (!lines.isEmpty()) {
            String head = stripBom(lines.get(0));
            if (head.contains("apiKey") && head.contains("field")) {
                header = headerIndex(head);
            } else {
                first = 0;
            }
        }
        for (int i = first; i < lines.size(); i++) {
            String line = stripBom(lines.get(i));
            List<String> cols = Reporter.parseCsvLine(line);
            if (cols.size() < 7) {
                // 坏行静默丢弃会让用户以为人工修改没生效，这里记入诊断并即时提示
                String warning = "mappeek-edit.csv 第 " + (i + 1) + " 行列数不足（"
                        + cols.size() + "），已跳过";
                out.warnings.add(warning);
                System.err.println("警告: " + warning);
                continue;
            }
            String apiKey = cell(cols, header, "apiKey", 0).trim();
            String direction = cell(cols, header, "direction", 1).trim()
                    .toLowerCase(java.util.Locale.ROOT);
            String name = cell(cols, header, "field", 2).trim();
            if (apiKey.isEmpty() || name.isEmpty()) {
                continue;
            }
            String fieldKey = apiKey + "|" + direction + "|" + name;
            // deleted=true 表示这一行是人工删除的字段，只用于抑制扫描结果
            if ("true".equalsIgnoreCase(cell(cols, header, "deleted", 8).trim())) {
                out.deleted.add(fieldKey);
                continue;
            }
            String desc = cell(cols, header, "description", 6).trim();
            if (!desc.isEmpty()) {
                out.descriptions.put(fieldKey, desc);
            }
            String type = cell(cols, header, "type", 3).trim();
            if (!type.isEmpty()) {
                out.types.put(fieldKey, type);
            }
            String summary = cell(cols, header, "summary", 7).trim();
            if (!summary.isEmpty()) {
                // 同一接口的标题会重复出现在每行，取第一行非空值（IDE 保存时会把所有行同步成一致）
                out.summaries.putIfAbsent(apiKey, summary);
            }
            String paramIn = normalizeParamIn(cell(cols, header, "in", 12));
            if (paramIn != null) {
                out.paramIns.put(fieldKey, paramIn);
            }
            // endpointEdited=true 表示接口的方法+路径被人工改过，扫描时以人工值为准
            if ("true".equalsIgnoreCase(cell(cols, header, "endpointEdited", 11).trim())) {
                String endpoint = cell(cols, header, "endpoint", 10).trim();
                if (!endpoint.isEmpty()) {
                    out.endpoints.putIfAbsent(apiKey, endpoint);
                }
            }
            ManualField manual = new ManualField();
            manual.name = name;
            manual.type = type;
            manual.confidence = cell(cols, header, "confidence", 5).trim();
            manual.description = desc;
            manual.required = "true".equalsIgnoreCase(cell(cols, header, "required", 4).trim());
            out.declared.computeIfAbsent(apiKey + "|" + direction, k -> new ArrayList<>())
                    .add(manual);
        }
        return out;
    }

    static String stripBom(String line) {
        return line != null && !line.isEmpty() && line.charAt(0) == '\uFEFF'
                ? line.substring(1) : (line == null ? "" : line);
    }

    /** 表头名 -> 列下标；调用方按已知列名取值，未知列自动忽略 */
    static Map<String, Integer> headerIndex(String head) {
        Map<String, Integer> index = new LinkedHashMap<>();
        List<String> names = Reporter.parseCsvLine(head);
        for (int i = 0; i < names.size(); i++) {
            index.putIfAbsent(names.get(i).trim(), i);
        }
        return index;
    }

    static String cell(List<String> cols, Map<String, Integer> header,
                       String name, int fallback) {
        Integer idx = header == null ? null : header.get(name);
        int i = idx == null ? fallback : idx;
        return i >= 0 && i < cols.size() ? cols.get(i) : "";
    }

    /** 旧版 apiKey 不含参数签名；新版形如 Class#method(Type1,Type2) */
    static String legacyApiKey(String apiKey) {
        if (apiKey == null) {
            return "";
        }
        int hash = apiKey.indexOf('#');
        int paren = apiKey.indexOf('(', hash < 0 ? 0 : hash);
        return paren < 0 ? apiKey : apiKey.substring(0, paren);
    }

    /**
     * 旧 CSV 的 apiKey -> 新 apiKey。只在旧写法唯一对应一个接口时改写；
     * 重载造成的歧义保持原样（下次保存会按新格式重写表格），避免把人工内容张冠李戴。
     */
    static Map<String, String> legacyKeyRemap(List<ApiModel> apis) {
        Map<String, List<ApiModel>> byLegacy = new LinkedHashMap<>();
        Set<String> current = new LinkedHashSet<>();
        for (ApiModel api : apis) {
            current.add(api.key);
            byLegacy.computeIfAbsent(legacyApiKey(api.key), k -> new ArrayList<>()).add(api);
        }
        Map<String, String> remap = new LinkedHashMap<>();
        for (Map.Entry<String, List<ApiModel>> e : byLegacy.entrySet()) {
            if (!current.contains(e.getKey()) && e.getValue().size() == 1) {
                remap.put(e.getKey(), e.getValue().get(0).key);
            }
        }
        return remap;
    }

    /** 把 key 首段的 apiKey 换成新写法；key 可能是 apiKey 或 apiKey|direction|field */
    static String remapApiKey(String key, Map<String, String> remap) {
        if (remap.isEmpty() || key == null) {
            return key;
        }
        int bar = key.indexOf('|');
        String head = bar < 0 ? key : key.substring(0, bar);
        String mapped = remap.get(head);
        return mapped == null ? key : mapped + (bar < 0 ? "" : key.substring(bar));
    }

    static <V> void remapKeys(Map<String, V> map, Map<String, String> remap) {
        if (remap.isEmpty() || map.isEmpty()) {
            return;
        }
        Map<String, V> copy = new LinkedHashMap<>(map);
        map.clear();
        copy.forEach((key, value) -> map.put(remapApiKey(key, remap), value));
    }

    static void remapKeys(Set<String> set, Map<String, String> remap) {
        if (remap.isEmpty() || set.isEmpty()) {
            return;
        }
        Set<String> copy = new LinkedHashSet<>(set);
        set.clear();
        copy.forEach(key -> set.add(remapApiKey(key, remap)));
    }

    /** 人工填写的说明、标题与增删优先于静态分析结果 */
    static void applyOverrides(Report report, Overrides overrides) {
        applyOverrides(report, overrides, false);
    }

    /**
     * prune=true 用于「重新扫描」：以源码为准重建，源码里已不存在又不是人工新增的字段直接丢弃，
     * 避免上一次误归属/结构变更留下的旧行被当成人工字段补回来。
     */
    static void applyOverrides(Report report, Overrides overrides, boolean prune) {
        // 解析 CSV 时发现的问题先并入诊断，即使没有任何可回填内容也要让用户看到
        report.diagnostics.addAll(overrides.warnings);
        // 老版本 CSV 的 apiKey 不含参数签名：能唯一对应时先迁移，避免升级后人工说明整体失效
        overrides.remapApiKeys(legacyKeyRemap(report.apis));
        if (overrides.isEmpty()) {
            return;
        }
        for (ApiModel api : report.apis) {
            String summary = overrides.summaries.get(api.key);
            if (summary != null) {
                api.summary = summary;
            }
            String endpoint = overrides.endpoints.get(api.key);
            if (endpoint != null) {
                applyEndpointOverride(api, endpoint);
            }
            applyDirectionOverrides(overrides, api, "request",
                    api.requestFields, api.deletedRequestFields, prune);
            applyDirectionOverrides(overrides, api, "response",
                    api.responseFields, api.deletedResponseFields, prune);
        }
    }

    /** 人工修改的接口方法+路径：支持 "GET /api/user" 或只写 "/api/user"（沿用扫描到的方法） */
    static void applyEndpointOverride(ApiModel api, String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) {
            return;
        }
        String method = api.httpMethod == null ? "" : api.httpMethod;
        String path = text;
        int space = text.indexOf(' ');
        if (space > 0) {
            String maybe = text.substring(0, space).trim()
                    .toUpperCase(java.util.Locale.ROOT);
            if (HTTP_METHODS.contains(maybe)) {
                method = maybe;
                path = text.substring(space + 1).trim();
            }
        }
        if (path.isEmpty()) {
            return;
        }
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        api.httpMethod = method;
        // 人工改了方法后以人工值为准，丢掉扫描出来的多方法声明，避免又导出其它方法
        api.httpMethods = method.isEmpty() ? new java.util.ArrayList<>()
                : new java.util.ArrayList<>(java.util.List.of(method));
        api.path = path.replaceAll("//+", "/");
        // 人工指定端点后其余自动路径失效，否则改了一个端点还会导出其它旧路径
        api.extraPaths.clear();
        api.endpointEdited = true;
    }

    /** 先处理删除，再回填说明/类型，最后追加扫描结果里不存在的人工新增字段 */
    static void applyDirectionOverrides(Overrides overrides, ApiModel api, String direction,
                                        LinkedHashMap<String, FieldModel> fields,
                                        LinkedHashMap<String, FieldModel> deletedFields) {
        applyDirectionOverrides(overrides, api, direction, fields, deletedFields, false);
    }

    static void applyDirectionOverrides(Overrides overrides, ApiModel api, String direction,
                                        LinkedHashMap<String, FieldModel> fields,
                                        LinkedHashMap<String, FieldModel> deletedFields,
                                        boolean prune) {
        String prefix = api.key + "|" + direction + "|";
        for (String key : overrides.deleted) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            String name = key.substring(prefix.length());
            FieldModel removed = fields.remove(name);
            if (removed != null) {
                deletedFields.putIfAbsent(name, removed);
            }
        }
        fields.forEach((name, field) -> applyFieldOverrides(overrides, prefix + name, field));

        List<ManualField> manuals = overrides.declared.get(api.key + "|" + direction);
        if (manuals == null) {
            return;
        }
        boolean added = false;
        for (ManualField manual : manuals) {
            if (fields.containsKey(manual.name) || overrides.deleted.contains(prefix + manual.name)) {
                continue;
            }
            // 旧版本遗留的 * / data.* 占位：已经存在具体子字段时不再补回
            if (manual.name.equals("*")) {
                if (!fields.isEmpty()) {
                    continue;
                }
            } else if (manual.name.endsWith(".*")) {
                String parent = manual.name.substring(0, manual.name.length() - 1);
                boolean hasChild = false;
                for (String key : fields.keySet()) {
                    if (key.startsWith(parent)) {
                        hasChild = true;
                        break;
                    }
                }
                if (hasChild) {
                    continue;
                }
            }
            // 旧版本把 Mapper 字段平铺在根上（如 maxPrice），现在已挂到 lastMonthZbPrice 等节点下。
            // 同名叶子存在时把人工说明迁移过去，不再重新补一条根字段，避免新旧结构并存。
            // 只对扫描遗留行生效：IDE 里手工新增的行是明确要补这个字段，不能被子字段同名迁移吞掉。
            if (!"manual".equalsIgnoreCase(manual.confidence)) {
                List<String> migrated = new ArrayList<>();
                for (String key : fields.keySet()) {
                    if (!key.equals(manual.name) && fieldLeaf(key).equals(manual.name)) {
                        migrated.add(key);
                    }
                }
                if (!migrated.isEmpty()) {
                    for (String key : migrated) {
                        FieldModel field = fields.get(key);
                        if (manual.description != null && !manual.description.isEmpty()
                                && (field.description == null || field.description.isBlank())) {
                            field.description = manual.description;
                        }
                        if (manual.required) {
                            field.required = true;
                        }
                    }
                    continue;
                }
            }
            // 重新扫描：源码里已经没有的旧行（历史误归属、结构变更）直接丢弃，只保留人工新增字段
            if (prune && !"manual".equalsIgnoreCase(manual.confidence)) {
                continue;
            }
            FieldModel field = new FieldModel();
            field.name = manual.name;
            field.type = normalizeSchemaType(manual.type);
            if (field.type == null) {
                field.type = "string";
            }
            field.description = manual.description;
            field.confidence = manual.confidence.isEmpty() ? "manual" : manual.confidence;
            field.required = manual.required;
            field.origin = "manual";
            field.paramIn = overrides.paramIns.get(prefix + manual.name);
            field.file = "mappeek-edit.csv";
            field.line = 0;
            fields.put(field.name, field);
            added = true;
        }
        if (added) {
            // 人工补了字段，就认为该方向需要按 Map 文档导出
            if ("request".equals(direction)) {
                api.mapIn = true;
            } else {
                api.mapOut = true;
            }
        }
        // 导出顺序以 mappeek-edit.csv 的行顺序为准，IDE 工具窗口里上移/下移参数后文档同步生效
        LinkedHashMap<String, FieldModel> ordered = new LinkedHashMap<>();
        for (ManualField manual : manuals) {
            FieldModel field = fields.get(manual.name);
            if (field != null) {
                ordered.putIfAbsent(manual.name, field);
            }
        }
        for (Map.Entry<String, FieldModel> entry : fields.entrySet()) {
            ordered.putIfAbsent(entry.getKey(), entry.getValue());
        }
        fields.clear();
        fields.putAll(ordered);
    }

    /** 字段路径的叶子名，rows[].id -> id */
    static String fieldLeaf(String name) {
        String text = name == null ? "" : name;
        while (text.endsWith("[]")) {
            text = text.substring(0, text.length() - 2);
        }
        int i = text.lastIndexOf('.');
        return i >= 0 ? text.substring(i + 1) : text;
    }

    /** 人工填写的说明与类型优先；类型改动时清掉原有 format，避免出现 integer + date-time 这类冲突 */
    static void applyFieldOverrides(Overrides overrides, String key, FieldModel field) {
        String v = overrides.descriptions.get(key);
        if (v != null) {
            field.description = v;
            field.origin = "manual";
        }
        String type = normalizeSchemaType(overrides.types.get(key));
        if (type != null && !type.equals(field.type)) {
            field.type = type;
            field.format = null;
        }
        String paramIn = overrides.paramIns.get(key);
        if (paramIn != null) {
            field.paramIn = paramIn;
        }
    }

    /** 入参来源只接受 OpenAPI 认识的取值，其它内容当作未指定 */
    static String normalizeParamIn(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if ("path".equals(value) || "query".equals(value) || "body".equals(value)
                || "header".equals(value) || "cookie".equals(value) || "file".equals(value)
                || "form".equals(value)) {
            return value;
        }
        return null;
    }

    /** 把 Java / 数据库常见类型归一成 JSON Schema 类型，规则与插件共用 TextRules */
    static String normalizeSchemaType(String raw) {
        return TextRules.normalizeType(raw);
    }

    static void printUsage() {
        System.out.println("MapPeek v" + VERSION);
        System.out.println();
        System.out.println("用法:");
        System.out.println("  java -jar mappeek.jar --src <源码根目录> [--mapper <mapper目录>] [--out <输出目录>]");
        System.out.println("  java -jar mappeek.jar --verify <填写后的 mappeek-groundtruth.csv> [--out <输出目录>]");
        System.out.println();
        System.out.println("参数:");
        System.out.println("  --src      必填，分析范围：目录或单个 .java 文件");
        System.out.println("  --resolve  可选，解析范围：默认与 --src 相同；可重复传入多个模块根目录");
        System.out.println("  --mapper   可选，MyBatis XML 所在目录，默认与 --resolve 相同；可重复");
        System.out.println("  --out      可选，输出目录，默认 ./mappeek-out");
        System.out.println("  --only     可选，只处理一个接口，格式 Class#method");
        System.out.println("  --format   可选，导出格式：openapi,md,dto,json,report，默认 openapi,md，all 表示全部");
        System.out.println("  --overrides 可选，人工编辑过的 mappeek-edit.csv，扫描时回填说明与标题");
        System.out.println("  --prune    可选，配合 --overrides：以源码为准，丢弃源码里已不存在且非人工新增的字段");
        System.out.println("  --docs     可选，不解析源码，按上次扫描的结构快照 + mappeek-edit.csv 重生成文档");
        System.out.println("  --title-annotations 可选，额外识别为接口标题的注解，逗号分隔，格式 注解名#成员名");
        System.out.println("              例如 com.foo.DocApi#name,com.foo.Doc#value");
        System.out.println("  --level    可选，被扫描项目的 Java 语言级别，支持 8/11/17/21，默认 17");
        System.out.println("  --verify   可选，对比人工填写的 groundtruth，计算召回率与错误率");
        System.out.println("  --min-recall 可选，配合 --verify：召回率低于该值（百分比）时退出码 4，用于 CI 门禁");
        System.out.println("  --max-wrong  可选，配合 --verify：字段名错误率高于该值（百分比）时退出码 4");
        System.out.println("  --json     可选，只输出一行机器可读 JSON，失败时输出 {\"ok\":false,\"code\":..,\"error\":..}");
        System.out.println("  --version  可选，只打印版本号后退出，供 IDE 插件校验核心 jar 版本");
    }

}
