package mappeek;

import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.comments.Comment;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.CharLiteralExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.DoubleLiteralExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.LongLiteralExpr;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NormalAnnotationExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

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

    static final String VERSION = "0.1.5";

    static final Set<String> MAPPING_ANNOTATIONS = Set.of(
            "RequestMapping", "GetMapping", "PostMapping", "PutMapping", "DeleteMapping", "PatchMapping");

    /** 人工修改接口路径时允许的 HTTP 方法 */
    static final Set<String> HTTP_METHODS = Set.of(
            "GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS");

    /** 只对白名单里的包装方法做解包，避免把业务方法的参数误当成返回值。 */
    static final Set<String> WRAPPER_CALLS = Set.of(
            "ok", "success", "result", "of", "singletonMap", "unmodifiableMap", "wrap", "build", "response");

    public static void main(String[] args) throws Exception {
        Args a = Args.parse(args);
        if (a == null) {
            printUsage();
            return;
        }
        if (a.verifyFile != null) {
            new Reporter(a.outDir, Set.of()).verify(a.verifyFile);
            return;
        }
        if (a.srcDir == null || !Files.exists(a.srcDir)) {
            System.out.println("错误: --src 必须是存在的目录或 .java 文件");
            printUsage();
            return;
        }
        Set<String> formats = parseFormats(a.format);
        Report report = new Analyzer(a).run();
        applyOverrides(report, loadOverrides(a.overrides));
        Reporter reporter = new Reporter(a.outDir, formats);
        reporter.writeAll(report);
        report.printConsole(a.outDir);
        printExported(a.outDir, formats);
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

    /** mappeek-edit.csv 里人工填写的内容：字段说明按 接口|方向|字段 定位，标题按接口定位 */
    static final class Overrides {
        final Map<String, String> descriptions = new LinkedHashMap<>();
        final Map<String, String> summaries = new LinkedHashMap<>();
        final Map<String, String> types = new LinkedHashMap<>();
        /** 人工删除的字段，key 为 接口|方向|字段 */
        final Set<String> deleted = new LinkedHashSet<>();
        /** 人工修改过的接口方法+路径，key 为 apiKey */
        final Map<String, String> endpoints = new LinkedHashMap<>();
        /** CSV 中声明的字段，key 为 接口|方向；扫描结果里没有的会被当作人工新增 */
        final Map<String, List<ManualField>> declared = new LinkedHashMap<>();

        boolean isEmpty() {
            return descriptions.isEmpty() && summaries.isEmpty() && types.isEmpty()
                    && deleted.isEmpty() && endpoints.isEmpty() && declared.isEmpty();
        }
    }

    /** mappeek-edit.csv 中人工新增的一行字段 */
    static final class ManualField {
        String name;
        String type;
        String confidence;
        String description;
        boolean required;
    }

    static Overrides loadOverrides(Path file) throws IOException {
        Overrides out = new Overrides();
        if (file == null || !Files.isRegularFile(file)) {
            return out;
        }
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (!line.isEmpty() && line.charAt(0) == '\uFEFF') {
                line = line.substring(1);
            }
            List<String> cols = Reporter.parseCsvLine(line);
            if (cols.size() < 7) {
                continue;
            }
            String apiKey = cols.get(0).trim();
            String direction = cols.get(1).trim().toLowerCase(java.util.Locale.ROOT);
            String name = cols.get(2).trim();
            if (apiKey.isEmpty() || name.isEmpty()) {
                continue;
            }
            String fieldKey = apiKey + "|" + direction + "|" + name;
            // 第 9 列 deleted=true 表示这一行是人工删除的字段，只用于抑制扫描结果
            if (cols.size() > 8 && "true".equalsIgnoreCase(cols.get(8).trim())) {
                out.deleted.add(fieldKey);
                continue;
            }
            String desc = cols.get(6).trim();
            if (!desc.isEmpty()) {
                out.descriptions.put(fieldKey, desc);
            }
            String type = cols.get(3).trim();
            if (!type.isEmpty()) {
                out.types.put(fieldKey, type);
            }
            if (cols.size() > 7) {
                String summary = cols.get(7).trim();
                if (!summary.isEmpty()) {
                    // 同一接口的标题会重复出现在每行，取第一行非空值（IDE 保存时会把所有行同步成一致）
                    out.summaries.putIfAbsent(apiKey, summary);
                }
            }
            // 第 12 列 endpointEdited=true 表示接口的方法+路径被人工改过，扫描时以人工值为准
            if (cols.size() > 11 && "true".equalsIgnoreCase(cols.get(11).trim())) {
                String endpoint = cols.get(10).trim();
                if (!endpoint.isEmpty()) {
                    out.endpoints.putIfAbsent(apiKey, endpoint);
                }
            }
            ManualField manual = new ManualField();
            manual.name = name;
            manual.type = type;
            manual.confidence = cols.get(5).trim();
            manual.description = desc;
            manual.required = "true".equalsIgnoreCase(cols.get(4).trim());
            out.declared.computeIfAbsent(apiKey + "|" + direction, k -> new ArrayList<>())
                    .add(manual);
        }
        return out;
    }

    /** 人工填写的说明、标题与增删优先于静态分析结果 */
    static void applyOverrides(Report report, Overrides overrides) {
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
                    api.requestFields, api.deletedRequestFields);
            applyDirectionOverrides(overrides, api, "response",
                    api.responseFields, api.deletedResponseFields);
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
        api.path = path.replaceAll("//+", "/");
        api.endpointEdited = true;
    }

    /** 先处理删除，再回填说明/类型，最后追加扫描结果里不存在的人工新增字段 */
    static void applyDirectionOverrides(Overrides overrides, ApiModel api, String direction,
                                        LinkedHashMap<String, FieldModel> fields,
                                        LinkedHashMap<String, FieldModel> deletedFields) {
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
    }

    /** 把 Java / 数据库常见类型归一成 JSON Schema 类型 */
    static String normalizeSchemaType(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String t = raw.trim().toLowerCase(java.util.Locale.ROOT);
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
        System.out.println("  --title-annotations 可选，额外识别为接口标题的注解，逗号分隔，格式 注解名#成员名");
        System.out.println("              例如 com.foo.DocApi#name,com.foo.Doc#value");
        System.out.println("  --level    可选，被扫描项目的 Java 语言级别，支持 8/11/17/21，默认 17");
        System.out.println("  --verify   可选，对比人工填写的 groundtruth，计算召回率与错误率");
    }

    // ==================== 参数 ====================

    static final class Args {
        /** 分析范围：只报告这个目录或文件里的接口 */
        Path srcDir;
        /** 解析范围：方法索引与常量索引的建立范围，默认同 srcDir；可重复传入多个根目录 */
        List<Path> resolveDirs = new ArrayList<>();
        List<Path> mapperDirs = new ArrayList<>();
        Path outDir = Paths.get("mappeek-out");
        Path verifyFile;
        /** 只处理某个接口，格式 Class#method 或全限定名#method */
        String only;
        /** 额外导出格式：openapi,md,dto,json,report，可逗号组合，all 表示全部 */
        String format = "openapi,md";
        /** 人工编辑后的说明文件，扫描时回填 */
        Path overrides;
        String level = "17";
        /** 额外识别为接口标题的注解，格式 注解名#成员名，例如 com.foo.DocApi#name */
        List<String[]> titleAnnotations = new ArrayList<>();

        static Args parse(String[] argv) {
            Args r = new Args();
            for (int i = 0; i < argv.length; i++) {
                String k = argv[i];
                switch (k) {
                    case "--src" -> r.srcDir = Paths.get(next(argv, ++i, k));
                    case "--resolve" -> r.resolveDirs.add(Paths.get(next(argv, ++i, k)));
                    case "--mapper" -> r.mapperDirs.add(Paths.get(next(argv, ++i, k)));
                    case "--out" -> r.outDir = Paths.get(next(argv, ++i, k));
                    case "--verify" -> r.verifyFile = Paths.get(next(argv, ++i, k));
                    case "--only" -> r.only = next(argv, ++i, k);
                    case "--format" -> r.format = next(argv, ++i, k);
                    case "--overrides" -> r.overrides = Paths.get(next(argv, ++i, k));
                    case "--title-annotations" -> r.titleAnnotations.addAll(parseTitleAnnotations(next(argv, ++i, k)));
                    case "--level" -> r.level = next(argv, ++i, k);
                    case "-h", "--help" -> {
                        return null;
                    }
                    default -> System.out.println("忽略未知参数: " + k);
                }
            }
            if (r.resolveDirs.isEmpty()) {
                r.resolveDirs.add(r.srcDir);
            }
            if (r.mapperDirs.isEmpty()) {
                r.mapperDirs.addAll(r.resolveDirs);
            }
            return r;
        }

        static List<String[]> parseTitleAnnotations(String raw) {
            List<String[]> out = new ArrayList<>();
            if (raw == null) {
                return out;
            }
            for (String part : raw.split(",")) {
                String t = part.trim();
                if (t.isEmpty()) {
                    continue;
                }
                int i = t.indexOf('#');
                String name = (i >= 0 ? t.substring(0, i) : t).trim();
                String member = (i >= 0 ? t.substring(i + 1) : "value").trim();
                if (!name.isEmpty()) {
                    out.add(new String[]{name, member.isEmpty() ? "value" : member});
                }
            }
            return out;
        }

        static String next(String[] argv, int i, String key) {
            if (i >= argv.length) {
                throw new IllegalArgumentException("参数 " + key + " 缺少取值");
            }
            return argv[i];
        }
    }

    // ==================== 模型 ====================

    static final class FieldVal {
        int line;
        String origin;
        String type;
        String format;
        String description;
        String confidence;
        /** 字段声明所在文件，实体/DTO 展开时使用 */
        String file;
        /** 来自 @NotNull/@NotBlank 或 @Schema(required) 等 */
        boolean required;

        FieldVal(int line, String origin) {
            this(line, origin, "string", null, null, "low");
        }

        FieldVal(int line, String origin, String type, String format, String description, String confidence) {
            this.line = line;
            this.origin = origin;
            this.type = type;
            this.format = format;
            this.description = description;
            this.confidence = confidence;
        }
    }

    static final class FieldModel {
        String name;
        String origin;
        String file;
        String via;
        int line;
        String type;
        String format;
        String description;
        String confidence;
        boolean required;
    }

    static final class ApiModel {
        String key;
        String httpMethod;
        String path;
        String role;
        String summary;
        /** 接口长描述：@Operation(description) / @ApiOperation(notes) / JavaDoc 正文 */
        String description;
        String tag;
        /** 分组描述：@Tag(description) / @Api(value) */
        String tagDescription;
        String file;
        int line;
        boolean mapIn;
        boolean mapOut;
        /** 接口的方法+路径是否被人工修改过；是的话扫描时以人工值为准 */
        boolean endpointEdited;
        /** 顶层数组层数，例如 List<OrderDto> = 1，List<List<OrderDto>> = 2 */
        int requestArrayDepth;
        int responseArrayDepth;
        LinkedHashMap<String, FieldModel> fields = new LinkedHashMap<>();
        /** 入参字段：来自对 Map 参数的 get/containsKey 读取 */
        LinkedHashMap<String, FieldModel> requestFields = new LinkedHashMap<>();
        /** 出参字段：来自方法内构建的 Map */
        LinkedHashMap<String, FieldModel> responseFields = new LinkedHashMap<>();
        /** 被人工删除的扫描字段，写回 CSV 时保留 deleted 标记，避免下次扫描复活 */
        LinkedHashMap<String, FieldModel> deletedRequestFields = new LinkedHashMap<>();
        LinkedHashMap<String, FieldModel> deletedResponseFields = new LinkedHashMap<>();
        List<String> notes = new ArrayList<>();
    }

    static final class MapperStmt {
        String namespace;
        String id;
        String file;
        List<String> fields = new ArrayList<>();
        boolean unknown;
        String reason;
        boolean attributed;
        /** SQL 中 #{} 引用的入参路径，形如 carNo / p.carNo */
        List<String> inputRefs = new ArrayList<>();
        /** <if test> / <when test> 里引用到的根 key，属于条件入参 */
        Set<String> conditionalKeys = new LinkedHashSet<>();
        /** 只出现在 test 条件里、没有落到 #{} 的 key，置信度更低 */
        Set<String> testOnlyKeys = new LinkedHashSet<>();
        /** 存在 ${}、OGNL 或隐式集合等无法静态枚举的占位符 */
        boolean dynamicInput;
    }

    static final class MethodRef {
        MethodDeclaration md;
        Path file;
        String className;

        String key() {
            return file + "#" + className + "#" + md.getNameAsString() + "#" + md.getRange().map(r -> r.begin.line).orElse(0);
        }
    }

    static final class Report {
        int javaFiles;
        int resolvedFiles;
        int parseFailures;
        List<String> resolveRoots = new ArrayList<>();
        int controllers;
        int mappingMethods;
        int mapApis;
        int mapInApis;
        int mapOutApis;
        List<ApiModel> apis = new ArrayList<>();
        List<MapperStmt> mappers = new ArrayList<>();
        List<String> diagnostics = new ArrayList<>();
        int unattributedMethods;
        int unattributedKeys;
        List<String> unattributedSamples = new ArrayList<>();
        int distinctFields;

        void printConsole(Path outDir) {
            System.out.println();
            System.out.println("==== MapPeek 扫描结果 ====");
            System.out.printf("Java 文件(分析范围): %d（解析范围 %d，解析失败 %d）%n",
                    javaFiles, resolvedFiles, parseFailures);
            System.out.printf("Controller         : %d（映射方法 %d）%n", controllers, mappingMethods);
            System.out.printf("可导出字段的接口    : %d（入参 %d / 出参 %d）%n", mapApis, mapInApis, mapOutApis);
            System.out.printf("自动识别字段        : %d（去重后 %d）%n", countFields(), distinctFields);
            System.out.printf("未归属字段          : %d（来自 %d 个方法）%n", unattributedKeys, unattributedMethods);
            System.out.printf("MyBatis 语句        : %d%n", mappers.size());
            System.out.println();
            System.out.println("可编辑字段清单: " + outDir.resolve("mappeek-edit.csv"));
        }

        int countFields() {
            int n = 0;
            for (ApiModel a : apis) {
                n += a.fields.size();
            }
            return n;
        }
    }

    // ==================== 分析器 ====================

    static final class Analyzer {

        record CommentInfo(int startLine, int endLine, int column, String text) {
        }

        record TypeInfo(String type, String format, String confidence) {
        }

        record KeyInfo(String key, String doc) {
        }

        record ClassRef(String name, ClassOrInterfaceDeclaration cls, RecordDeclaration rec, Path file) {
            ClassRef(String name, ClassOrInterfaceDeclaration cls, Path file) {
                this(name, cls, null, file);
            }
        }

        final Args args;

        /** 项目 application.properties / yml 中读取到的配置，用于解析路径占位符 */
        final Map<String, String> projectProperties = new LinkedHashMap<>();
        /** 配置文件里的全局路径前缀：context-path + servlet-path */
        String endpointPrefix = "";

        final Map<Path, CompilationUnit> units = new LinkedHashMap<>();
        final Map<String, MethodRef> methodsByKey = new LinkedHashMap<>();
        final Map<String, List<MethodRef>> methodIndex = new HashMap<>();
        /** MyBatis 语句按方法名索引，供 Mapper 接口调用处解析出字段 */
        final Map<String, List<MapperStmt>> mapperIndex = new LinkedHashMap<>();
        final Map<String, ClassRef> classIndex = new HashMap<>();
        final Map<String, String> constBySimple = new HashMap<>();
        final Map<String, String> constByQualified = new HashMap<>();
        final Map<String, String> constDocBySimple = new HashMap<>();
        final Map<String, String> constDocByQualified = new HashMap<>();
        final Map<Path, List<CommentInfo>> commentsByFile = new HashMap<>();
        final Set<String> ambiguousConsts = new HashSet<>();
        final Set<String> consumedMethods = new HashSet<>();
        /** 当前接口在调用链里已经嵌套展开过的 Mapper 语句，避免再平铺到响应根 */
        final Set<MapperStmt> apiConsumedMappers = new HashSet<>();

        /** SQL 占位符：#{...} 与 ${...} */
        static final Pattern SQL_REF = Pattern.compile("[#$]\\{([^}]*)}");
        static final Pattern SQL_ROOT = Pattern.compile("^([A-Za-z_$][\\w$]*)");
        static final Pattern SQL_SEGMENT = Pattern.compile("^\\.([A-Za-z_$][\\w$]*)");
        static final Pattern TEST_TOKEN = Pattern.compile("\\b([A-Za-z_$][\\w$]*)\\b");
        /** <if test> 里的关键字，不视为入参 key */
        static final Set<String> TEST_KEYWORDS = Set.of(
                "and", "or", "not", "null", "true", "false", "in", "eq", "ne", "gt", "lt", "ge", "le");
        static final Set<String> STATEMENT_TAGS = Set.of("select", "insert", "update", "delete");
        /** <foreach collection="list|array|collection"> 是隐式集合参数，无法枚举 key */
        static final Set<String> LOOP_COLLECTION_ALIASES = Set.of("list", "array", "collection");

        int javaFiles;
        int resolvedFiles;
        int parseFailures;
        int controllers;
        int mappingMethods;
        int mapApis;
        int mapInApis;
        int mapOutApis;
        List<ApiModel> apis = new ArrayList<>();
        List<MapperStmt> mappers = new ArrayList<>();
        List<String> diagnostics = new ArrayList<>();

        Analyzer(Args args) {
            this.args = args;
        }

        static ParserConfiguration.LanguageLevel resolveLevel(String level) {
            try {
                return ParserConfiguration.LanguageLevel.valueOf("JAVA_" + level);
            } catch (IllegalArgumentException e) {
                System.out.println("警告: 不支持的语言级别 " + level + "，回退到 17");
                return ParserConfiguration.LanguageLevel.JAVA_17;
            }
        }

        Report run() throws IOException {
            StaticJavaParser.getConfiguration()
                    .setLanguageLevel(resolveLevel(args.level));
            collectAndParse();
            indexConstants();
            indexMethods();
            scanMapperXml();
            loadEndpointPrefix();
            scanApis();
            Report r = new Report();
            r.javaFiles = javaFiles;
            r.resolvedFiles = resolvedFiles;
            r.parseFailures = parseFailures;
            for (Path root : args.resolveDirs) {
                r.resolveRoots.add(root.toString());
            }
            r.controllers = controllers;
            r.mappingMethods = mappingMethods;
            r.mapApis = mapApis;
            r.mapInApis = mapInApis;
            r.mapOutApis = mapOutApis;
            r.apis = apis;
            r.mappers = mappers;
            r.diagnostics = diagnostics;
            r.distinctFields = (int) apis.stream()
                    .flatMap(a -> a.fields.keySet().stream())
                    .distinct()
                    .count();
            collectUnattributed(r);
            return r;
        }

        // ---------- 文件收集与解析 ----------

        void collectAndParse() throws IOException {
            LinkedHashSet<Path> all = new LinkedHashSet<>();
            for (Path root : args.resolveDirs) {
                if (!Files.exists(root)) {
                    continue;
                }
                if (Files.isRegularFile(root)) {
                    if (root.toString().endsWith(".java") && !isIgnored(root)) {
                        all.add(root.toAbsolutePath().normalize());
                    }
                    continue;
                }
                try (Stream<Path> s = Files.walk(root)) {
                    s.filter(Files::isRegularFile)
                            .filter(p -> p.toString().endsWith(".java"))
                            .filter(p -> !isIgnored(p))
                            .map(p -> p.toAbsolutePath().normalize())
                            .forEach(all::add);
                } catch (IOException e) {
                    diagnostics.add("解析目录遍历失败: " + root + " -> " + brief(e));
                }
            }
            List<Path> files = new ArrayList<>(all);
            files.sort(null);
            resolvedFiles = files.size();
            javaFiles = (int) files.stream().filter(this::inScope).count();
            for (Path p : files) {
                try {
                    CompilationUnit cu = StaticJavaParser.parse(p);
                    units.put(p, cu);
                    collectComments(p, cu);
                } catch (RuntimeException e) {
                    parseFailures++;
                    diagnostics.add("解析失败: " + rel(p) + " -> " + brief(e));
                }
            }
        }

        /** 预先收集注释，按行号索引，便于取 put 上方或行尾的说明 */
        void collectComments(Path p, CompilationUnit cu) {
            List<CommentInfo> list = new ArrayList<>();
            for (Comment c : cu.getAllContainedComments()) {
                c.getRange().ifPresent(r -> {
                    String text = cleanComment(c.getContent());
                    if (text != null) {
                        list.add(new CommentInfo(r.begin.line, r.end.line, r.begin.column, text));
                    }
                });
            }
            commentsByFile.put(p, list);
        }

        static String cleanComment(String raw) {
            if (raw == null) {
                return null;
            }
            String s = raw.replaceAll("\\s+", " ").trim();
            s = s.replaceAll("^[*\\s]+", "");
            s = s.replaceAll("<[^>]+>", "");
            s = s.replaceAll("\\{@\\w+\\s+([^}]*)}", "$1");
            s = s.trim();
            if (s.isEmpty()) {
                return null;
            }
            return s.length() > 120 ? s.substring(0, 120) + "…" : s;
        }

        /** 取某个位置最近的说明：上一行整行的注释优先，其次是同行行尾注释 */
        String descriptionNear(Path file, int line, int column) {
            List<CommentInfo> list = commentsByFile.get(file);
            if (list == null) {
                return null;
            }
            String above = null;
            String trailing = null;
            for (CommentInfo c : list) {
                if (c.endLine() == line - 1 && above == null) {
                    above = c.text();
                } else if (c.startLine() == line && c.column() > column && trailing == null) {
                    trailing = c.text();
                }
            }
            return above != null ? above : trailing;
        }

        /** 是否落在分析范围内：--src 是目录时按前缀，是文件时要求完全相等 */
        boolean inScope(Path p) {
            Path scope = args.srcDir.toAbsolutePath().normalize();
            Path q = p.toAbsolutePath().normalize();
            if (Files.isDirectory(args.srcDir)) {
                return q.startsWith(scope);
            }
            return q.equals(scope);
        }

        /** 只处理一个接口时用于过滤，支持 Class#method 与全限定名 */
        boolean matchesOnly(String apiKey) {
            String only = args.only;
            if (only == null || only.isBlank()) {
                return true;
            }
            if (apiKey.equals(only)) {
                return true;
            }
            int i = only.indexOf('#');
            if (i < 0) {
                return apiKey.endsWith("#" + only);
            }
            String cls = only.substring(0, i);
            String method = only.substring(i + 1);
            return apiKey.equals(cls + "#" + method) || apiKey.endsWith("." + cls + "#" + method);
        }

        void indexConstants() {
            for (Map.Entry<Path, CompilationUnit> e : units.entrySet()) {
                for (FieldDeclaration fd : e.getValue().findAll(FieldDeclaration.class)) {
                    boolean inInterface = fd.findAncestor(ClassOrInterfaceDeclaration.class)
                            .map(ClassOrInterfaceDeclaration::isInterface)
                            .orElse(false);
                    if (!inInterface && (!fd.isStatic() || !fd.isFinal())) {
                        continue;
                    }
                    String cls = fd.findAncestor(ClassOrInterfaceDeclaration.class)
                            .map(ClassOrInterfaceDeclaration::getNameAsString)
                            .orElse("");
                    for (VariableDeclarator vd : fd.getVariables()) {
                        Expression init = vd.getInitializer().orElse(null);
                        if (!(init instanceof StringLiteralExpr lit)) {
                            continue;
                        }
                        String name = vd.getNameAsString();
                        constByQualified.put(cls + "." + name, lit.asString());
                        String prev = constBySimple.putIfAbsent(name, lit.asString());
                        if (prev != null && !prev.equals(lit.asString())) {
                            ambiguousConsts.add(name);
                        }
                        String doc = fd.getJavadocComment().map(c -> cleanComment(c.getContent())).orElse(null);
                        if (doc != null) {
                            constDocByQualified.put(cls + "." + name, doc);
                            constDocBySimple.putIfAbsent(name, doc);
                        }
                    }
                }
            }
        }

        void indexMethods() {
            for (Map.Entry<Path, CompilationUnit> e : units.entrySet()) {
                String pkg = e.getValue().getPackageDeclaration()
                        .map(p -> p.getNameAsString())
                        .orElse("");
                for (ClassOrInterfaceDeclaration cls : e.getValue().findAll(ClassOrInterfaceDeclaration.class)) {
                    String className = cls.getNameAsString();
                    String fqn = pkg.isEmpty() ? className : pkg + "." + className;
                    for (MethodDeclaration md : cls.getMethods()) {
                        MethodRef ref = new MethodRef();
                        ref.md = md;
                        ref.file = e.getKey();
                        ref.className = fqn;
                        methodsByKey.put(ref.key(), ref);
                        String idx = md.getNameAsString() + "#" + md.getParameters().size();
                        methodIndex.computeIfAbsent(idx, k -> new ArrayList<>()).add(ref);
                    }
                    classIndex.putIfAbsent(className, new ClassRef(className, cls, e.getKey()));
                }
                for (RecordDeclaration rec : e.getValue().findAll(RecordDeclaration.class)) {
                    classIndex.putIfAbsent(rec.getNameAsString(),
                            new ClassRef(rec.getNameAsString(), null, rec, e.getKey()));
                }
            }
        }

        // ---------- MyBatis ----------

        void scanMapperXml() {
            LinkedHashSet<Path> all = new LinkedHashSet<>();
            for (Path root : args.mapperDirs) {
                if (!Files.exists(root)) {
                    continue;
                }
                if (Files.isRegularFile(root)) {
                    if (root.toString().endsWith(".xml") && !isIgnored(root)) {
                        all.add(root.toAbsolutePath().normalize());
                    }
                    continue;
                }
                try (Stream<Path> s = Files.walk(root)) {
                    s.filter(Files::isRegularFile)
                            .filter(p -> p.toString().endsWith(".xml"))
                            .filter(p -> !isIgnored(p))
                            .map(p -> p.toAbsolutePath().normalize())
                            .forEach(all::add);
                } catch (IOException e) {
                    diagnostics.add("mapper 目录遍历失败: " + root + " -> " + brief(e));
                }
            }
            List<Path> xmls = new ArrayList<>(all);
            xmls.sort(null);
            Map<Path, Document> docs = new LinkedHashMap<>();
            Map<String, Element> fragments = new LinkedHashMap<>();
            for (Path p : xmls) {
                Document doc = parseXml(p);
                if (doc == null) {
                    continue;
                }
                Element root = doc.getDocumentElement();
                if (root == null || !"mapper".equals(root.getTagName())) {
                    continue;
                }
                docs.put(p, doc);
                // <sql> 片段先建索引，<include> 展开时按 id 与 namespace.id 两种写法查找
                String ns = root.getAttribute("namespace");
                NodeList sqlNodes = doc.getElementsByTagName("sql");
                for (int i = 0; i < sqlNodes.getLength(); i++) {
                    Element frag = (Element) sqlNodes.item(i);
                    String id = frag.getAttribute("id");
                    if (id.isEmpty()) {
                        continue;
                    }
                    fragments.putIfAbsent(id, frag);
                    if (!ns.isEmpty()) {
                        fragments.putIfAbsent(ns + "." + id, frag);
                    }
                }
            }
            for (Map.Entry<Path, Document> entry : docs.entrySet()) {
                Path p = entry.getKey();
                Document doc = entry.getValue();
                String ns = doc.getDocumentElement().getAttribute("namespace");
                Map<String, List<String>> resultMaps = new HashMap<>();
                NodeList rmNodes = doc.getElementsByTagName("resultMap");
                for (int i = 0; i < rmNodes.getLength(); i++) {
                    Element rm = (Element) rmNodes.item(i);
                    List<String> cols = new ArrayList<>();
                    NodeList children = rm.getChildNodes();
                    for (int j = 0; j < children.getLength(); j++) {
                        if (children.item(j) instanceof Element c && "result".equals(c.getTagName())) {
                            String prop = c.getAttribute("property");
                            if (!prop.isEmpty()) {
                                cols.add(prop);
                            }
                        }
                    }
                    resultMaps.put(rm.getAttribute("id"), cols);
                }
                for (String tag : STATEMENT_TAGS) {
                    NodeList nodes = doc.getElementsByTagName(tag);
                    for (int i = 0; i < nodes.getLength(); i++) {
                        Element el = (Element) nodes.item(i);
                        String id = el.getAttribute("id");
                        if (id.isEmpty()) {
                            continue;
                        }
                        MapperStmt st = new MapperStmt();
                        st.namespace = ns;
                        st.id = id;
                        st.file = rel(p);
                        String sql = fillSqlParams(st, el, fragments, ns);
                        if (!"select".equals(tag)) {
                            // insert/update/delete 的 #{} 只提供入参，不产生响应字段
                            registerMapper(st);
                            continue;
                        }
                        String resultType = el.getAttribute("resultType");
                        String resultMap = el.getAttribute("resultMap");
                        boolean mapish = resultType.toLowerCase().contains("map")
                                || (!resultMap.isEmpty() && resultMaps.containsKey(shortId(resultMap)));
                        if (mapish) {
                            SqlFields sf = extractAliases(sql);
                            st.fields = sf.names;
                            st.unknown = sf.unknown;
                            st.reason = sf.reason;
                            if (st.fields.isEmpty() && !resultMap.isEmpty()) {
                                st.fields = resultMaps.getOrDefault(shortId(resultMap), List.of());
                            }
                        }
                        registerMapper(st);
                    }
                }
            }
            scanAnnotatedSelects();
        }

        /**
         * 展开语句文本：拼上文本节点、递归子标签（if/where/foreach 等）、替换 include 片段，
         * 同时收集 <if test> 引用的条件 key、<foreach collection> 的集合参数与循环变量。
         */
        String sqlText(Element el, Map<String, Element> fragments, String ns, int depth,
                       Set<String> conditions, Set<String> collections, Set<String> loopVars) {
            StringBuilder sb = new StringBuilder();
            if (depth > 8) {
                return sb.toString();
            }
            org.w3c.dom.NodeList children = el.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                org.w3c.dom.Node child = children.item(i);
                if (child.getNodeType() == org.w3c.dom.Node.TEXT_NODE
                        || child.getNodeType() == org.w3c.dom.Node.CDATA_SECTION_NODE) {
                    sb.append(child.getNodeValue()).append(' ');
                    continue;
                }
                if (!(child instanceof Element c)) {
                    continue;
                }
                String tag = c.getTagName();
                if ("include".equals(tag)) {
                    String refid = c.getAttribute("refid");
                    Element frag = fragments.get(refid);
                    if (frag == null) {
                        frag = fragments.get(ns + "." + refid);
                    }
                    if (frag != null) {
                        sb.append(sqlText(frag, fragments, ns, depth + 1, conditions, collections,
                                loopVars)).append(' ');
                    }
                    continue;
                }
                if ("if".equals(tag) || "when".equals(tag)) {
                    String test = c.getAttribute("test");
                    if (!test.isEmpty()) {
                        conditions.addAll(testRoots(test));
                    }
                } else if ("foreach".equals(tag)) {
                    String collection = c.getAttribute("collection");
                    if (!collection.isEmpty()) {
                        collections.add(collection);
                    }
                    for (String attr : List.of("item", "index")) {
                        String v = c.getAttribute(attr);
                        if (!v.isEmpty()) {
                            loopVars.add(v);
                        }
                    }
                } else if ("bind".equals(tag)) {
                    // <bind name="x" value="..."/> 生成的是局部变量，不是入参
                    String v = c.getAttribute("name");
                    if (!v.isEmpty()) {
                        loopVars.add(v);
                    }
                }
                sb.append(sqlText(c, fragments, ns, depth + 1, conditions, collections, loopVars))
                        .append(' ');
            }
            return sb.toString();
        }

        /** <if test="carNo != null and ids.size() > 0"> 里的根标识符 */
        static Set<String> testRoots(String test) {
            Set<String> out = new LinkedHashSet<>();
            Matcher m = TEST_TOKEN.matcher(test);
            while (m.find()) {
                String token = m.group(1);
                if (TEST_KEYWORDS.contains(token)) {
                    continue;
                }
                int end = m.end();
                if (end < test.length() && test.charAt(end) == '(') {
                    continue;
                }
                if (m.start() > 0 && test.charAt(m.start() - 1) == '.') {
                    continue;
                }
                out.add(token);
            }
            return out;
        }

        /** 解析 XML 语句：记录 #{} 引用与条件 key，返回展开后的 SQL 文本 */
        String fillSqlParams(MapperStmt st, Element el, Map<String, Element> fragments, String ns) {
            Set<String> collections = new LinkedHashSet<>();
            Set<String> loopVars = new LinkedHashSet<>();
            String sql = sqlText(el, fragments, ns, 0, st.conditionalKeys, collections, loopVars);
            fillSqlRefs(st, sql);
            st.inputRefs.removeIf(ref -> loopVars.contains(rootOf(ref)));
            for (String collection : collections) {
                if (collection.isEmpty() || loopVars.contains(collection)) {
                    continue;
                }
                if (LOOP_COLLECTION_ALIASES.contains(collection)) {
                    st.dynamicInput = true;
                    continue;
                }
                if (st.inputRefs.contains(collection)) {
                    continue;
                }
                st.inputRefs.add(collection);
            }
            // 只出现在 test 条件里的 key：没落到 #{} 也算读取，但置信度更低
            for (String key : st.conditionalKeys) {
                if (loopVars.contains(key) || hasRoot(st.inputRefs, key)) {
                    continue;
                }
                st.inputRefs.add(key);
                st.testOnlyKeys.add(key);
            }
            return sql;
        }

        static String rootOf(String ref) {
            int dot = ref.indexOf('.');
            return dot > 0 ? ref.substring(0, dot) : ref;
        }

        static boolean hasRoot(List<String> refs, String root) {
            for (String ref : refs) {
                if (ref.equals(root) || ref.startsWith(root + ".")
                        || ref.endsWith("." + root)) {
                    return true;
                }
            }
            return false;
        }

        void fillSqlRefs(MapperStmt st, String sql) {
            if (sql == null || sql.isEmpty()) {
                return;
            }
            Matcher m = SQL_REF.matcher(sql);
            while (m.find()) {
                if (m.group().charAt(0) == '$') {
                    // ${} 多为表名/排序片段拼装，无法枚举具体 key
                    st.dynamicInput = true;
                    continue;
                }
                String expr = m.group(1) == null ? "" : m.group(1).trim();
                if (expr.isEmpty() || expr.startsWith("@")) {
                    st.dynamicInput = true;
                    continue;
                }
                Matcher rootMatcher = SQL_ROOT.matcher(expr);
                if (!rootMatcher.find()) {
                    st.dynamicInput = true;
                    continue;
                }
                String root = rootMatcher.group(1);
                if ("ew".equals(root) || "paramNameValuePairs".equals(root)) {
                    st.dynamicInput = true;
                    continue;
                }
                String path = root;
                Matcher segMatcher = SQL_SEGMENT.matcher(expr.substring(rootMatcher.end()));
                if (segMatcher.find()) {
                    path = root + "." + segMatcher.group(1);
                }
                if (!st.inputRefs.contains(path)) {
                    st.inputRefs.add(path);
                }
            }
        }

        void scanAnnotatedSelects() {
            for (MethodRef ref : methodsByKey.values()) {
                for (String annName : List.of("Select", "Insert", "Update", "Delete")) {
                    AnnotationExpr ann = annotation(ref.md, annName);
                    if (ann == null) {
                        continue;
                    }
                    String sql = annotationStringValue(ann);
                    if (sql == null) {
                        continue;
                    }
                    MapperStmt st = new MapperStmt();
                    st.namespace = ref.className;
                    st.id = ref.md.getNameAsString();
                    st.file = rel(ref.file);
                    fillSqlRefs(st, sql);
                    if ("Select".equals(annName) && isMapType(ref.md.getTypeAsString())) {
                        SqlFields sf = extractAliases(sql);
                        st.fields = sf.names;
                        st.unknown = sf.unknown;
                        st.reason = sf.reason;
                        if (st.fields.isEmpty()) {
                            // @Select(select *) 时字段由 @Results(@Result(property=...)) 声明
                            AnnotationExpr results = annotation(ref.md, "Results");
                            if (results != null) {
                                List<String> props = new ArrayList<>();
                                for (AnnotationExpr inner : results.findAll(AnnotationExpr.class)) {
                                    if (!"Result".equals(inner.getName().getIdentifier())) {
                                        continue;
                                    }
                                    String prop = annotationNamedValue(inner, "property");
                                    if (prop != null && !prop.isEmpty()) {
                                        props.add(prop);
                                    }
                                }
                                st.fields = props;
                            }
                        }
                    }
                    registerMapper(st);
                }
            }
        }

        void registerMapper(MapperStmt st) {
            mappers.add(st);
            if (st.id != null && !st.id.isEmpty()) {
                mapperIndex.computeIfAbsent(st.id, k -> new ArrayList<>()).add(st);
            }
        }

        Document parseXml(Path p) {
            try {
                DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
                f.setFeature("http://xml.org/sax/features/external-general-entities", false);
                f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
                f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
                f.setXIncludeAware(false);
                f.setExpandEntityReferences(false);
                return f.newDocumentBuilder().parse(p.toFile());
            } catch (Exception e) {
                diagnostics.add("XML 解析失败: " + rel(p) + " -> " + brief(e));
                return null;
            }
        }

        // ---------- Controller 扫描 ----------

        void scanApis() {
            for (Map.Entry<Path, CompilationUnit> e : units.entrySet()) {
                Path file = e.getKey();
                if (!inScope(file)) {
                    continue;
                }
                String pkg = e.getValue().getPackageDeclaration()
                        .map(p -> p.getNameAsString())
                        .orElse("");
                for (ClassOrInterfaceDeclaration cls : e.getValue().findAll(ClassOrInterfaceDeclaration.class)) {
                    if (!isController(cls)) {
                        continue;
                    }
                    controllers++;
                    String fqn = pkg.isEmpty() ? cls.getNameAsString() : pkg + "." + cls.getNameAsString();
                    String basePath = classBasePath(cls);
                    for (MethodDeclaration md : cls.getMethods()) {
                        AnnotationExpr mapping = mappingAnnotation(md);
                        if (mapping == null) {
                            continue;
                        }
                        mappingMethods++;
                        boolean pojoIn = md.getParameters().stream()
                                .anyMatch(p -> isPojoType(p.getTypeAsString()));
                        boolean bodyIn = md.getParameters().stream()
                                .anyMatch(p -> parsedBodyType(md, p) != null);
                        boolean pojoOut = pojoReturn(md.getTypeAsString()) != null;
                        boolean listPojoIn = md.getParameters().stream()
                                .anyMatch(p -> listPojoType(p.getTypeAsString()) != null);
                        boolean scalarIn = md.getParameters().stream()
                                .anyMatch(p -> isScalarParam(md, p));
                        boolean mapIn = md.getParameters().stream()
                                .anyMatch(p -> containsMapType(p.getTypeAsString()))
                                || pojoIn || listPojoIn || bodyIn || scalarIn;
                        boolean mapOut = containsMapType(md.getTypeAsString()) || pojoOut;
                        if (!mapIn && !mapOut) {
                            continue;
                        }
                        String apiKey = fqn + "#" + md.getNameAsString();
                        if (!matchesOnly(apiKey)) {
                            continue;
                        }
                        mapApis++;
                        if (mapIn) {
                            mapInApis++;
                        }
                        if (mapOut) {
                            mapOutApis++;
                        }

                        ApiModel api = new ApiModel();
                        api.key = apiKey;
                        api.httpMethod = mapping.getNameAsString().replace("Mapping", "").toUpperCase();
                        // 路径 = 配置文件前缀 + 类级 @RequestMapping + 方法级 Mapping，并解析 ${...} 占位符
                        api.path = joinPath(endpointPrefix,
                                resolveValue(joinPath(basePath, methodPath(mapping))));
                        api.file = rel(file);
                        api.line = md.getBegin().map(pos -> pos.line).orElse(0);
                        api.mapIn = mapIn;
                        api.mapOut = mapOut;
                        api.role = mapIn && mapOut ? "both" : (mapIn ? "requestBody" : "responseBody");
                        api.summary = methodSummary(md);
                        api.description = methodDescription(md);
                        api.tag = classTag(cls);
                        api.tagDescription = classTagDescription(cls);

                        consumedMethods.add(methodRefOf(md, file).key());
                        apiConsumedMappers.clear();
                        mergeFields(api, extractFields(md, file), api.file, "direct", "put");

                        List<MethodRef> callees = callees(md, file);
                        for (MethodRef ref : callees) {
                            consumedMethods.add(ref.key());
                            if (!shouldMergeCallee(md, ref)) {
                                continue;
                            }
                            mergeFields(api, extractFields(ref.md, ref.file), rel(ref.file),
                                    "via:" + ref.md.getNameAsString(), "put");
                        }

                        attributeMappers(api, md, callees);
                        buildDirectionalFields(api, md, file);
                        expandPojoFields(api, md, file);
                        apis.add(api);
                    }
                }
            }
        }

        MethodRef methodRefOf(MethodDeclaration md, Path file) {
            for (MethodRef r : methodsByKey.values()) {
                if (r.md == md) {
                    return r;
                }
            }
            MethodRef r = new MethodRef();
            r.md = md;
            r.file = file;
            r.className = "";
            return r;
        }

        List<MethodRef> callees(MethodDeclaration md, Path file) {
            LinkedHashMap<String, MethodRef> found = new LinkedHashMap<>();
            if (md.getBody().isEmpty()) {
                return List.of();
            }
            for (MethodCallExpr mc : md.getBody().get().findAll(MethodCallExpr.class)) {
                String key = mc.getNameAsString() + "#" + mc.getArguments().size();
                List<MethodRef> cands = methodIndex.get(key);
                if (cands == null || cands.size() != 1) {
                    continue;
                }
                MethodRef ref = cands.get(0);
                if (ref.md == md) {
                    continue;
                }
                found.putIfAbsent(ref.key(), ref);
            }
            return new ArrayList<>(found.values());
        }

        /**
         * 只有被调方法的返回值真正进入响应时才把它整段字段并到根上；
         * map.put("svc", builder.build()) 这种嵌套用法交给值展开处理，避免污染响应根。
         */
        boolean shouldMergeCallee(MethodDeclaration md, MethodRef ref) {
            if (md.getBody().isEmpty()) {
                return false;
            }
            BlockStmt body = md.getBody().get();
            String name = ref.md.getNameAsString();
            int arity = ref.md.getParameters().size();
            Set<String> returnedVars = new HashSet<>();
            for (ReturnStmt ret : body.findAll(ReturnStmt.class)) {
                Expression e = ret.getExpression().orElse(null);
                while (e instanceof EnclosedExpr) {
                    e = ((EnclosedExpr) e).getInner();
                }
                if (e instanceof CastExpr) {
                    e = ((CastExpr) e).getExpression();
                }
                if (e instanceof NameExpr) {
                    returnedVars.add(((NameExpr) e).getNameAsString());
                }
                if (containsCall(e, name, arity)) {
                    return true;
                }
            }
            for (VariableDeclarator vd : body.findAll(VariableDeclarator.class)) {
                if (returnedVars.contains(vd.getNameAsString())
                        && vd.getInitializer().isPresent()
                        && containsCall(vd.getInitializer().get(), name, arity)) {
                    return true;
                }
            }
            if ("void".equals(ref.md.getTypeAsString())) {
                for (ExpressionStmt st : body.findAll(ExpressionStmt.class)) {
                    if (containsCall(st.getExpression(), name, arity)) {
                        return true;
                    }
                }
            }
            return false;
        }

        static boolean containsCall(Expression expression, String name, int arity) {
            if (expression == null) {
                return false;
            }
            if (expression instanceof MethodCallExpr direct
                    && direct.getNameAsString().equals(name)
                    && direct.getArguments().size() == arity) {
                return true;
            }
            for (MethodCallExpr mc : expression.findAll(MethodCallExpr.class)) {
                if (mc.getNameAsString().equals(name) && mc.getArguments().size() == arity) {
                    return true;
                }
            }
            return false;
        }

        void attributeMappers(ApiModel api, MethodDeclaration md, List<MethodRef> callees) {
            String ref = annotationStringOnMethodOrParams(md, "MapSchemaRef");
            List<MapperStmt> hits = new ArrayList<>();
            if (ref != null) {
                for (MapperStmt st : mappers) {
                    if (ref.equals(st.id) || ref.equals(st.namespace + "#" + st.id)) {
                        hits.add(st);
                    }
                }
            } else {
                Set<String> names = new LinkedHashSet<>();
                if (md.getBody().isPresent()) {
                    for (MethodCallExpr mc : md.getBody().get().findAll(MethodCallExpr.class)) {
                        names.add(mc.getNameAsString());
                    }
                }
                for (MethodRef ref2 : callees) {
                    if (ref2.md.getBody().isPresent()) {
                        for (MethodCallExpr mc : ref2.md.getBody().get().findAll(MethodCallExpr.class)) {
                            names.add(mc.getNameAsString());
                        }
                    }
                }
                for (MapperStmt st : mappers) {
                    if (st.fields.isEmpty() && !st.unknown) {
                        continue;
                    }
                    // 已在调用处嵌套展开的 SQL 字段不再平铺到响应根，避免 lastMonthZbPrice.maxPrice 变成根字段
                    if (!apiConsumedMappers.contains(st) && names.contains(st.id)) {
                        hits.add(st);
                    }
                }
            }
            for (MapperStmt st : hits) {
                st.attributed = true;
                Map<String, FieldVal> fields = new LinkedHashMap<>();
                for (String f : st.fields) {
                    fields.putIfAbsent(f, new FieldVal(0, "sql", "string", null, null, "medium"));
                }
                mergeFields(api, fields, st.file, "sql:" + st.id, "sql");
                if (st.unknown) {
                    api.notes.add("SQL " + st.id + " 存在无法解析的部分（" + st.reason + "），字段可能不全");
                }
            }
        }

        // ---------- 入参 / 出参拆分 ----------

        /**
         * 出参 = 方法内构建的 Map；入参 = 方法内对 Map 参数的读取，以及沿调用链传给
         * Mapper 的 SQL 占位符。两者分开，避免把出参字段误标成入参。
         */
        void buildDirectionalFields(ApiModel api, MethodDeclaration md, Path file) {
            if (api.mapOut) {
                api.responseFields.putAll(api.fields);
            }
            Set<String> synthesizedKeys = new LinkedHashSet<>();
            if (api.mapIn) {
                Set<String> paramNames = new LinkedHashSet<>();
                for (Parameter p : md.getParameters()) {
                    if (isMapLikeType(p.getTypeAsString())) {
                        paramNames.add(p.getNameAsString());
                    }
                }
                boolean open = false;
                if (!paramNames.isEmpty()) {
                    open = traceMapInputs(md, file, paramNames, api.requestFields, synthesizedKeys,
                            new HashSet<>(), 0);
                }
                collectScalarParams(md, file, api.requestFields);
                if (open) {
                    // forEach / keySet 这类动态读取无法枚举 key，按开放对象输出
                    FieldModel wildcard = api.requestFields.get("*");
                    if (wildcard == null) {
                        wildcard = new FieldModel();
                        wildcard.name = "*";
                        wildcard.file = rel(file);
                        wildcard.line = md.getBegin().map(pos -> pos.line).orElse(0);
                        wildcard.required = false;
                    }
                    wildcard.origin = "dynamic";
                    wildcard.type = "object";
                    wildcard.confidence = "low";
                    wildcard.via = "dynamic";
                    api.requestFields.put("*", wildcard);
                    api.notes.add("存在动态读取/透传的 key，入参按开放对象输出");
                }
                if (!synthesizedKeys.isEmpty()) {
                    api.requestFields.entrySet().removeIf(e -> synthesizedKeys.contains(e.getKey())
                            && !"param".equals(e.getValue().origin));
                    List<String> shown = new ArrayList<>(synthesizedKeys);
                    int limit = Math.min(6, shown.size());
                    String suffix = shown.size() > limit ? " 等 " + shown.size() + " 个" : "";
                    api.notes.add("服务端补全的 key 未列入入参: "
                            + String.join(", ", shown.subList(0, limit)) + suffix);
                }
            }
        }

        /**
         * 沿“实参 -> 形参”绑定追踪 Map 入参：收集方法体内读取到的 key、转成 DTO 后的字段，
         * 以及最终传给 Mapper 语句的 SQL 入参 key。返回是否存在动态读取（forEach / keySet 等）。
         */
        boolean traceMapInputs(MethodDeclaration md, Path file, Set<String> boundVars,
                               Map<String, FieldModel> out, Set<String> synthesized,
                               Set<String> visited, int depth) {
            if (depth > 4 || boundVars.isEmpty() || md.getBody().isEmpty()) {
                return false;
            }
            TreeSet<String> sorted = new TreeSet<>(boundVars);
            if (!visited.add(callKey(md) + "#" + sorted)) {
                return false;
            }
            // 复制成可变集合：Map 被 new Query(params) 这类子类包装后，包装变量继续携带同一份入参
            LinkedHashSet<String> bound = new LinkedHashSet<>(boundVars);
            bindMapWrappers(md, file, bound, out, synthesized);
            boolean open = detectDynamicRead(md, bound);
            Map<String, String> varTypes = localVarTypes(md);
            collectSynthesizedKeys(md, bound, synthesized);
            collectReadKeys(md, bound, file, out);
            mergeCopiedDtos(md, bound, file, out);
            for (MethodCallExpr mc : md.getBody().get().findAll(MethodCallExpr.class)) {
                addSqlInputs(mc, varTypes, bound, out, synthesized);
                List<MethodRef> cands = methodIndex.get(mc.getNameAsString() + "#" + mc.getArguments().size());
                if (cands == null) {
                    continue;
                }
                MethodRef ref = chooseMethod(mc, cands, varTypes);
                if (ref == null || ref.md == md || ref.md.getBody().isEmpty()) {
                    continue;
                }
                int count = Math.min(mc.getArguments().size(), ref.md.getParameters().size());
                for (int i = 0; i < count; i++) {
                    String arg = argName(mc.getArgument(i));
                    if (arg == null || !bound.contains(arg)) {
                        continue;
                    }
                    if (!isMapLikeType(ref.md.getParameter(i).getTypeAsString())) {
                        continue;
                    }
                    open |= traceMapInputs(ref.md, ref.file,
                            Set.of(ref.md.getParameter(i).getNameAsString()),
                            out, synthesized, visited, depth + 1);
                }
            }
            return open;
        }

        /** new Query(params)：Query 是 Map 子类时，包装变量与源 Map 共享同一份入参 */
        void bindMapWrappers(MethodDeclaration md, Path file, Set<String> bound,
                             Map<String, FieldModel> out, Set<String> synthesized) {
            if (md.getBody().isEmpty()) {
                return;
            }
            for (VariableDeclarator vd : md.getBody().get().findAll(VariableDeclarator.class)) {
                Expression init = vd.getInitializer().orElse(null);
                if (!(init instanceof ObjectCreationExpr oce) || !isMapLikeType(oce.getTypeAsString())) {
                    continue;
                }
                for (Expression arg : oce.getArguments()) {
                    String src = argName(arg);
                    if (src == null || !bound.contains(src)) {
                        continue;
                    }
                    bound.add(vd.getNameAsString());
                    traceMapConstructor(oce, file, bound, out, synthesized);
                    break;
                }
            }
        }

        /**
         * Map 子类构造器里对源 Map 的读取同样属于入参（如 params.get("pageNum")），
         * 而 this.put("offset", ...) 这类写入是服务端补全的 key，不能当作前端入参。
         */
        void traceMapConstructor(ObjectCreationExpr oce, Path file, Set<String> bound,
                                 Map<String, FieldModel> out, Set<String> synthesized) {
            ClassRef ref = classIndex.get(simpleType(oce.getTypeAsString()));
            if (ref == null || ref.cls == null) {
                return;
            }
            for (ConstructorDeclaration ctor : ref.cls.getConstructors()) {
                if (ctor.getParameters().size() != oce.getArguments().size()) {
                    continue;
                }
                Set<String> ctorMaps = new LinkedHashSet<>();
                for (int i = 0; i < ctor.getParameters().size(); i++) {
                    String arg = argName(oce.getArgument(i));
                    if (arg != null && bound.contains(arg)
                            && isMapLikeType(ctor.getParameter(i).getTypeAsString())) {
                        ctorMaps.add(ctor.getParameter(i).getNameAsString());
                    }
                }
                if (ctorMaps.isEmpty()) {
                    continue;
                }
                collectReadKeys(ctor.getBody(), file, ctorMaps, out);
                for (MethodCallExpr mc : ctor.getBody().findAll(MethodCallExpr.class)) {
                    if (!MAP_WRITE_CALLS.contains(mc.getNameAsString()) || mc.getArguments().size() < 2) {
                        continue;
                    }
                    if (!(mc.getScope().orElse(null) instanceof ThisExpr)) {
                        continue;
                    }
                    KeyInfo info = keyInfo(mc.getArgument(0));
                    if (info == null) {
                        continue;
                    }
                    boolean fromClient = false;
                    for (String p : ctorMaps) {
                        if (containsWord(mc.getArgument(1).toString(), p)) {
                            fromClient = true;
                            break;
                        }
                    }
                    if (!fromClient) {
                        synthesized.add(info.key());
                    }
                }
                return;
            }
        }

        /** 动态读取：forEach / keySet / entrySet / values / get(变量 key) 无法枚举具体字段 */
        boolean detectDynamicRead(MethodDeclaration md, Set<String> boundVars) {
            if (md.getBody().isEmpty()) {
                return false;
            }
            for (MethodCallExpr mc : md.getBody().get().findAll(MethodCallExpr.class)) {
                String scope = scopeName(mc);
                if (scope == null || !boundVars.contains(scope)) {
                    continue;
                }
                String call = mc.getNameAsString();
                if (call.equals("forEach") || call.equals("keySet") || call.equals("entrySet")
                        || call.equals("values") || call.equals("putAll")) {
                    return true;
                }
                if ((call.equals("get") || call.equals("getOrDefault") || call.equals("remove"))
                        && !mc.getArguments().isEmpty() && keyInfo(mc.getArgument(0)) == null) {
                    return true;
                }
            }
            return false;
        }

        /** Map 参数经 copyProperties / toBean 转成 DTO 后，入参契约就是 DTO 字段 */
        void mergeCopiedDtos(MethodDeclaration md, Set<String> boundVars, Path file,
                             Map<String, FieldModel> out) {
            if (md.getBody().isEmpty()) {
                return;
            }
            for (MethodCallExpr mc : md.getBody().get().findAll(MethodCallExpr.class)) {
                String call = mc.getNameAsString();
                if (!(call.equals("copyProperties") || call.equals("copy") || call.equals("toBean")
                        || call.equals("toJavaObject") || call.equals("convertValue"))
                        || mc.getArguments().isEmpty()) {
                    continue;
                }
                String src = argName(mc.getArgument(0));
                if (src == null || !boundVars.contains(src)) {
                    continue;
                }
                String type = mc.getArguments().size() >= 2
                        ? targetTypeOf(mc.getArgument(1), md) : null;
                if (type == null) {
                    type = classArgument(mc);
                }
                if (type == null || !isPojoType(type)) {
                    continue;
                }
                mergeDtoFields(out, simpleType(type), file, call);
            }
        }

        void mergeDtoFields(Map<String, FieldModel> out, String type, Path file, String via) {
            Map<String, FieldVal> vals = new LinkedHashMap<>();
            expandObject(type, "", vals, 0, new HashMap<>(), Collections.emptyMap());
            for (Map.Entry<String, FieldVal> e : vals.entrySet()) {
                String name = e.getKey().startsWith(".") ? e.getKey().substring(1) : e.getKey();
                if (name.isEmpty() || out.containsKey(name)) {
                    continue;
                }
                FieldVal v = e.getValue();
                FieldModel f = new FieldModel();
                f.name = name;
                f.origin = "copy";
                f.type = v.type;
                f.format = v.format;
                f.description = v.description;
                f.confidence = "low";
                f.required = v.required;
                f.file = v.file == null ? rel(file) : v.file;
                f.line = v.line;
                f.via = via;
                out.put(name, f);
            }
        }

        static final Set<String> MAP_WRITE_CALLS = Set.of(
                "put", "putIfAbsent", "replace", "computeIfAbsent", "merge");

        /**
         * 收集“服务端自己补进 Map 的 key”：例如 params.put("tenantId", UserContext.getTenantId())。
         * 这些 key 不是前端契约，后续从入参文档里剔除；值里引用了客户端变量时不剔除。
         */
        void collectSynthesizedKeys(MethodDeclaration md, Set<String> boundVars, Set<String> out) {
            if (md.getBody().isEmpty()) {
                return;
            }
            Set<String> clientVars = new HashSet<>(boundVars);
            for (Parameter p : md.getParameters()) {
                if (!isMapType(p.getTypeAsString())) {
                    clientVars.add(p.getNameAsString());
                }
            }
            for (MethodCallExpr mc : md.getBody().get().findAll(MethodCallExpr.class)) {
                if (!MAP_WRITE_CALLS.contains(mc.getNameAsString()) || mc.getArguments().isEmpty()) {
                    continue;
                }
                String scope = scopeName(mc);
                if (scope == null || !boundVars.contains(scope)) {
                    continue;
                }
                KeyInfo info = keyInfo(mc.getArgument(0));
                if (info == null) {
                    continue;
                }
                if (mc.getArguments().size() < 2 || isServerValue(mc.getArgument(1), clientVars)) {
                    out.add(info.key());
                }
            }
        }

        /** 值表达式是否完全由服务端提供（常量、上下文调用、new 对象）而非来自客户端变量 */
        boolean isServerValue(Expression value, Set<String> clientVars) {
            String text = value.toString();
            for (String v : clientVars) {
                if (containsWord(text, v)) {
                    return false;
                }
            }
            Expression v = value;
            while (v instanceof EnclosedExpr en) {
                v = en.getInner();
            }
            if (v instanceof StringLiteralExpr || v instanceof IntegerLiteralExpr
                    || v instanceof LongLiteralExpr || v instanceof DoubleLiteralExpr
                    || v instanceof BooleanLiteralExpr || v instanceof CharLiteralExpr) {
                return true;
            }
            if (v instanceof ObjectCreationExpr) {
                return true;
            }
            if (v instanceof FieldAccessExpr) {
                return true;
            }
            if (v instanceof NameExpr ne) {
                return !clientVars.contains(ne.getNameAsString());
            }
            if (v instanceof MethodCallExpr mc) {
                return mc.getScope().isPresent();
            }
            return false;
        }

        static boolean containsWord(String text, String word) {
            if (word == null || word.isEmpty()) {
                return false;
            }
            return Pattern.compile("\\b" + Pattern.quote(word) + "\\b").matcher(text).find();
        }

        /** 方法内的参数 / 局部变量 / 类字段类型，用于识别接收者与实参类型 */
        Map<String, String> localVarTypes(MethodDeclaration md) {
            Map<String, String> types = new LinkedHashMap<>();
            for (Parameter p : md.getParameters()) {
                types.put(p.getNameAsString(), p.getTypeAsString());
            }
            ClassOrInterfaceDeclaration owner = md.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
            if (owner != null) {
                for (FieldDeclaration fd : owner.getFields()) {
                    for (VariableDeclarator vd : fd.getVariables()) {
                        types.putIfAbsent(vd.getNameAsString(), vd.getTypeAsString());
                    }
                }
            }
            if (md.getBody().isPresent()) {
                for (VariableDeclarator vd : md.getBody().get().findAll(VariableDeclarator.class)) {
                    types.putIfAbsent(vd.getNameAsString(), vd.getTypeAsString());
                }
            }
            return types;
        }

        /** 取实参表达式里的变量名，穿透括号与强转 */
        static String argName(Expression e) {
            while (e != null) {
                if (e instanceof EnclosedExpr en) {
                    e = en.getInner();
                } else if (e instanceof CastExpr ce) {
                    e = ce.getExpression();
                } else {
                    break;
                }
            }
            return e instanceof NameExpr ne ? ne.getNameAsString() : null;
        }

        /** 把 Map 实参对应 Mapper 语句的 SQL 入参，补进入参字段 */
        void addSqlInputs(MethodCallExpr mc, Map<String, String> varTypes, Set<String> boundVars,
                          Map<String, FieldModel> out, Set<String> synthesized) {
            MapperStmt stmt = findMapperStmt(mc, varTypes);
            if (stmt == null || stmt.inputRefs.isEmpty()) {
                return;
            }
            int argIndex = -1;
            for (int i = 0; i < mc.getArguments().size(); i++) {
                String name = argName(mc.getArgument(i));
                if (name != null && boundVars.contains(name)) {
                    argIndex = i;
                    break;
                }
            }
            if (argIndex < 0) {
                return;
            }
            MethodDeclaration mapperMd = mapperMethod(mc, stmt);
            String mapParam = null;
            Set<String> otherParams = new HashSet<>();
            if (mapperMd != null) {
                List<Parameter> params = mapperMd.getParameters();
                if (params.size() == 1 && isMapLikeType(params.get(0).getTypeAsString())) {
                    mapParam = paramLabel(params.get(0));
                } else if (argIndex < params.size()
                        && isMapLikeType(params.get(argIndex).getTypeAsString())) {
                    mapParam = paramLabel(params.get(argIndex));
                    for (int i = 0; i < params.size(); i++) {
                        if (i != argIndex) {
                            otherParams.add(paramLabel(params.get(i)));
                        }
                    }
                } else {
                    // 实参绑定到非 Map 形参，SQL key 属于 DTO 字段，不进入 Map 入参
                    return;
                }
            }
            Set<String> roots = new LinkedHashSet<>();
            for (String ref : stmt.inputRefs) {
                int dot = ref.indexOf('.');
                roots.add(dot > 0 ? ref.substring(0, dot) : ref);
            }
            boolean implicitSingleRoot = mapperMd == null && roots.size() == 1;
            for (String ref : stmt.inputRefs) {
                int dot = ref.indexOf('.');
                String root = dot > 0 ? ref.substring(0, dot) : ref;
                String key;
                if (mapperMd != null) {
                    if (otherParams.contains(root)) {
                        continue;
                    }
                    if (mapParam != null && root.equals(mapParam)) {
                        if (dot <= 0) {
                            // #{p}：整个 Map 作为参数，无法枚举具体 key
                            continue;
                        }
                        key = ref.substring(dot + 1);
                    } else {
                        key = root;
                    }
                } else if (implicitSingleRoot && dot > 0) {
                    key = ref.substring(dot + 1);
                } else {
                    key = root;
                }
                int cut = key.indexOf('.');
                if (cut > 0) {
                    key = key.substring(0, cut);
                }
                if (synthesized.contains(key)) {
                    continue;
                }
                addSqlInputField(out, key, stmt);
            }
        }

        void addSqlInputField(Map<String, FieldModel> out, String key, MapperStmt stmt) {
            if (key == null || key.isEmpty() || out.containsKey(key)) {
                return;
            }
            FieldModel f = new FieldModel();
            f.name = key;
            f.origin = "sqlparam";
            f.type = "string";
            f.confidence = stmt.dynamicInput || stmt.testOnlyKeys.contains(key) ? "low" : "medium";
            f.required = false;
            f.file = stmt.file;
            f.line = 0;
            f.via = "sql:" + stmt.id;
            out.put(key, f);
        }

        /** Mapper 方法与语句按方法名 + 接收者 namespace 对齐 */
        MethodDeclaration mapperMethod(MethodCallExpr mc, MapperStmt stmt) {
            List<MethodRef> cands = methodIndex.get(mc.getNameAsString() + "#" + mc.getArguments().size());
            if (cands == null) {
                return null;
            }
            String ns = namespaceSimple(stmt.namespace);
            for (MethodRef r : cands) {
                if (ns.equals(namespaceSimple(r.className))) {
                    return r.md;
                }
            }
            return cands.size() == 1 ? cands.get(0).md : null;
        }

        /** MyBatis @Param 优先，否则用形参名 */
        static String paramLabel(Parameter p) {
            for (AnnotationExpr a : p.getAnnotations()) {
                if (!"Param".equals(a.getName().getIdentifier())) {
                    continue;
                }
                String v = annotationStringValue(a);
                if (v != null && !v.isBlank()) {
                    return v;
                }
            }
            return p.getNameAsString();
        }

        static final Set<String> SCALAR_PARAM_TYPES = Set.of(
                "String", "CharSequence", "char", "Character",
                "int", "Integer", "long", "Long", "short", "Short", "byte", "Byte",
                "double", "Double", "float", "Float", "BigDecimal", "Number",
                "boolean", "Boolean",
                "LocalDate", "Date", "LocalDateTime", "Instant", "Timestamp", "ZonedDateTime");

        /** 接口直接接收的简单标量参数，例如 getId(String idCode) */
        boolean isScalarParam(MethodDeclaration md, Parameter p) {
            if (hasAnnotation(p, "RequestBody") || hasAnnotation(p, "RequestHeader")
                    || hasAnnotation(p, "CookieValue") || parsedBodyType(md, p) != null) {
                return false;
            }
            return SCALAR_PARAM_TYPES.contains(simpleType(p.getTypeAsString()));
        }

        static boolean hasAnnotation(Parameter p, String simpleName) {
            for (AnnotationExpr a : p.getAnnotations()) {
                if (a.getName().getIdentifier().equals(simpleName)) {
                    return true;
                }
            }
            return false;
        }

        /** 把 String / int 这类参数补进入参，类型明确时置信度记为 high */
        void collectScalarParams(MethodDeclaration md, Path file, Map<String, FieldModel> out) {
            for (Parameter p : md.getParameters()) {
                if (!isScalarParam(md, p)) {
                    continue;
                }
                String name = paramName(p);
                if (name.isEmpty() || out.containsKey(name)) {
                    continue;
                }
                TypeInfo info = fromJavaType(p.getTypeAsString(), "high");
                int line = p.getBegin().map(pos -> pos.line).orElse(0);
                String doc = descriptionNear(file, line, p.getBegin().map(pos -> pos.column).orElse(0));
                FieldModel f = new FieldModel();
                f.name = name;
                f.type = info.type();
                f.format = info.format();
                f.description = doc;
                f.confidence = "high";
                f.required = hasAnnotation(p, "NotNull") || hasAnnotation(p, "NotBlank")
                        || hasAnnotation(p, "NotEmpty");
                f.origin = "param";
                f.file = rel(file);
                f.line = line;
                f.via = "param";
                out.put(f.name, f);
            }
        }

        /** 优先使用 @RequestParam("x") / @PathVariable("x") 里的名字 */
        static String paramName(Parameter p) {
            for (AnnotationExpr a : p.getAnnotations()) {
                String id = a.getName().getIdentifier();
                if (!id.equals("RequestParam") && !id.equals("PathVariable")
                        && !id.equals("RequestHeader") && !id.equals("CookieValue")) {
                    continue;
                }
                String v = annotationStringValue(a);
                if (v != null && !v.isBlank()) {
                    return v;
                }
                if (a instanceof NormalAnnotationExpr na) {
                    for (MemberValuePair pair : na.getPairs()) {
                        if ((pair.getNameAsString().equals("name")
                                || pair.getNameAsString().equals("value"))
                                && pair.getValue() instanceof StringLiteralExpr s
                                && !s.asString().isBlank()) {
                            return s.asString();
                        }
                    }
                }
            }
            return p.getNameAsString();
        }

        void collectReadKeys(MethodDeclaration md, Set<String> paramNames, Path file,
                             Map<String, FieldModel> out) {
            if (md.getBody().isEmpty()) {
                return;
            }
            collectReadKeys(md.getBody().get(), file, paramNames, out);
        }

        /** 构造器等无 MethodDeclaration 的方法体，复用同一套 key 读取识别 */
        void collectReadKeys(BlockStmt body, Path file, Set<String> paramNames,
                             Map<String, FieldModel> out) {
            for (MethodCallExpr mc : body.findAll(MethodCallExpr.class)) {
                String name = mc.getNameAsString();
                String scope = mc.getScope()
                        .map(expr -> expr instanceof NameExpr ne ? ne.getNameAsString() : null)
                        .orElse(null);
                Expression keyExpr = null;
                if (scope != null && paramNames.contains(scope) && !mc.getArguments().isEmpty()
                        && (name.equals("get") || name.equals("getOrDefault")
                        || name.equals("containsKey") || name.equals("remove"))) {
                    keyExpr = mc.getArgument(0);
                } else if (scope != null && scope.endsWith("MapUtils") && mc.getArguments().size() >= 2
                        && name.startsWith("get")) {
                    // MapUtils.getString(map, "x") 这类工具类取值
                    String first = argName(mc.getArgument(0));
                    if (first != null && paramNames.contains(first)) {
                        keyExpr = mc.getArgument(1);
                    }
                }
                if (keyExpr == null) {
                    continue;
                }
                KeyInfo info = keyInfo(keyExpr);
                if (info == null || out.containsKey(info.key())) {
                    continue;
                }
                int line = lineOf(mc);
                String doc = descriptionNear(file, line, mc.getBegin().map(p -> p.column).orElse(0));
                TypeInfo cast = castTypeOf(mc);
                FieldModel f = new FieldModel();
                f.name = info.key();
                f.type = cast == null ? "string" : cast.type();
                f.format = cast == null ? null : cast.format();
                f.description = doc != null ? doc : info.doc();
                f.confidence = cast == null ? "low" : "medium";
                f.origin = "read";
                f.file = rel(file);
                f.line = line;
                f.via = "read";
                out.put(f.name, f);
            }
        }

        /** (Integer) params.get("x") 这类强转能给出入参类型 */
        static TypeInfo castTypeOf(Node n) {
            Node parent = n.getParentNode().orElse(null);
            return parent instanceof CastExpr ce ? fromJavaType(ce.getTypeAsString(), "medium") : null;
        }

        // ---------- 实体 / DTO / VO 入参与出参 ----------

        /** 是否是源码范围内可展开的实体类 */
        boolean isPojoType(String type) {
            if (type == null || type.isBlank() || isMapType(type) || isListType(type)) {
                return false;
            }
            String simple = simpleType(type);
            return !simple.isEmpty() && classIndex.containsKey(simple);
        }

        /** Map 及其子类：Query extends LinkedHashMap 这类参数容器同样按 Map 处理 */
        boolean isMapLikeType(String type) {
            if (type == null || type.isBlank()) {
                return false;
            }
            if (isMapType(type)) {
                return true;
            }
            ClassRef ref = classIndex.get(simpleType(stripWildcard(type)));
            return ref != null && ref.cls != null && isMapSubclass(ref.cls, new HashSet<>());
        }

        boolean isMapSubclass(ClassOrInterfaceDeclaration cls, Set<String> seen) {
            if (cls == null || !seen.add(cls.getNameAsString())) {
                return false;
            }
            List<ClassOrInterfaceType> parents = new ArrayList<>(cls.getImplementedTypes());
            parents.addAll(cls.getExtendedTypes());
            for (ClassOrInterfaceType t : parents) {
                String name = t.getNameAsString();
                if (isMapType(name)) {
                    return true;
                }
                ClassRef ref = classIndex.get(simpleType(name));
                if (ref != null && isMapSubclass(ref.cls, seen)) {
                    return true;
                }
            }
            return false;
        }

        /** 出参实体：支持直接返回、List<VO>、ResponseEntity/Optional 包装，以及源码外的泛型包装如 R<LoginVo> */
        String pojoReturn(String type) {
            if (type == null || type.isBlank()) {
                return null;
            }
            String simple = simpleType(type);
            String unwrapped = unwrapTransparentType(type);
            if (unwrapped != null) {
                return pojoReturn(unwrapped);
            }
            if (isPojoType(type)) {
                return simple;
            }
            if (isListType(type)) {
                String inner = listElementType(type);
                if (inner != null) {
                    if (isPojoType(inner)) {
                        return simpleType(inner);
                    }
                    // List<List<Order>>：继续向内找实体
                    String nested = pojoReturn(inner);
                    if (nested != null) {
                        return nested;
                    }
                }
            }
            String inner = genericInner(type);
            if (inner != null) {
                String nested = isPojoType(inner) ? simpleType(inner) : pojoReturn(inner);
                if (nested != null) {
                    return nested;
                }
            }
            return null;
        }

        /** 顶层数组层数：List<Order> = 1，List<List<Order>> = 2，Order[] = 1 */
        static int listDepth(String type) {
            int depth = 0;
            String current = type;
            while (current != null && isListType(current)) {
                depth++;
                current = listElementType(current);
            }
            return depth;
        }

        /** List<VO> / VO[] 的元素实体类型；List<Map> 返回 "Map" */
        String listPojoType(String type) {
            if (!isListType(type)) {
                return null;
            }
            String inner = listElementType(type);
            if (inner == null) {
                return null;
            }
            if (isListType(inner)) {
                inner = listElementType(inner);
            }
            if (inner == null) {
                return null;
            }
            if (isMapType(inner)) {
                return "Map";
            }
            return isPojoType(inner) ? simpleType(inner) : null;
        }

        /** 参数是 String / Object / Map，方法体里再转成 DTO 的常见写法 */
        String parsedBodyType(MethodDeclaration md, Parameter p) {
            String paramType = p.getTypeAsString();
            boolean mapParam = isMapType(paramType);
            if (!(mapParam || "String".equals(paramType) || "Object".equals(paramType)
                    || "CharSequence".equals(paramType))) {
                return null;
            }
            if (md.getBody().isEmpty()) {
                return null;
            }
            String name = p.getNameAsString();
            for (MethodCallExpr mc : md.getBody().get().findAll(MethodCallExpr.class)) {
                String call = mc.getNameAsString();
                if (PARSE_METHODS.contains(call)) {
                    // 兼容 JSON.parseObject(body).toJavaObject(X.class) 这类链式调用
                    if (!mc.toString().contains(name)) {
                        continue;
                    }
                    String type = classArgument(mc);
                    if (type != null && isPojoType(type)) {
                        return type;
                    }
                }
                // BeanUtil.copyProperties(map, dto) 这类“源是 Map、目标是 DTO 实例”的转换
                if (("copyProperties".equals(call) || "copy".equals(call))
                        && mc.getArguments().size() >= 2) {
                    String src = argName(mc.getArgument(0));
                    if (src == null || !src.equals(name)) {
                        continue;
                    }
                    String target = targetTypeOf(mc.getArgument(1), md);
                    if (target != null && isPojoType(target)) {
                        return target;
                    }
                }
            }
            return null;
        }

        /** copyProperties 的目标类型：Xxx.class / new Xxx() / 变量声明类型 */
        String targetTypeOf(Expression e, MethodDeclaration md) {
            while (e instanceof EnclosedExpr en) {
                e = en.getInner();
            }
            if (e instanceof ClassExpr ce) {
                return ce.getTypeAsString();
            }
            if (e instanceof ObjectCreationExpr oce) {
                return oce.getTypeAsString();
            }
            String var = argName(e);
            if (var == null) {
                return null;
            }
            for (Parameter p : md.getParameters()) {
                if (p.getNameAsString().equals(var)) {
                    return p.getTypeAsString();
                }
            }
            if (md.getBody().isPresent()) {
                for (VariableDeclarator vd : md.getBody().get().findAll(VariableDeclarator.class)) {
                    if (vd.getNameAsString().equals(var)) {
                        return vd.getTypeAsString();
                    }
                }
            }
            ClassOrInterfaceDeclaration owner = md.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
            if (owner != null) {
                for (FieldDeclaration fd : owner.getFields()) {
                    for (VariableDeclarator vd : fd.getVariables()) {
                        if (vd.getNameAsString().equals(var)) {
                            return vd.getTypeAsString();
                        }
                    }
                }
            }
            return null;
        }

        static final Set<String> PARSE_METHODS = Set.of("parseObject", "parse", "readValue",
                "toBean", "toJavaObject", "convertValue", "fromJson");

        /** 从调用的参数里找 Xxx.class 或 TypeReference&lt;Xxx&gt; */
        static String classArgument(MethodCallExpr mc) {
            for (Expression arg : mc.getArguments()) {
                if (arg instanceof ClassExpr ce) {
                    return ce.getTypeAsString();
                }
                if (arg instanceof ObjectCreationExpr oce) {
                    String t = oce.getTypeAsString();
                    if (t.contains("TypeReference")) {
                        String inner = genericInner(t);
                        if (inner != null) {
                            return simpleType(inner);
                        }
                    }
                }
            }
            return null;
        }

        /** 实体入参按字段展开，实体出参同理；Map 已识别的字段优先 */
        void expandPojoFields(ApiModel api, MethodDeclaration md, Path file) {
            for (Parameter p : md.getParameters()) {
                String type = p.getTypeAsString();
                String listPojo = listPojoType(type);
                if (listPojo != null) {
                    api.requestArrayDepth = Math.max(api.requestArrayDepth, listDepth(type));
                    if (!"Map".equals(listPojo)) {
                        Map<String, FieldVal> vals = new LinkedHashMap<>();
                        expandObject(listPojo, "", vals, 0, new HashMap<>(),
                                bindTypeVars(listElementType(type)));
                        mergePojo(api.requestFields, vals, file, "param");
                    } else {
                        String inner = listElementType(type);
                        if (inner != null) {
                            addMapValueModels(api.requestFields, "", inner, file, lineOf(p));
                        }
                    }
                    continue;
                }
                if (isMapType(type)) {
                    // Map<String, DTO> 参数：补充 additionalProperties 结构
                    addMapValueModels(api.requestFields, "", type, file, lineOf(p));
                }
                String pojoParam = isPojoType(type) ? type : parsedBodyType(md, p);
                if (pojoParam == null) {
                    continue;
                }
                Map<String, FieldVal> vals = new LinkedHashMap<>();
                expandObject(simpleType(pojoParam), "", vals, 0, new HashMap<>(),
                        bindTypeVars(pojoParam));
                mergePojo(api.requestFields, vals, file, "param");
            }
            String returnType = md.getTypeAsString();
            if (isListType(returnType)) {
                api.responseArrayDepth = Math.max(api.responseArrayDepth, listDepth(returnType));
            }
            String pojo = pojoReturn(returnType);
            if (pojo != null) {
                Map<String, FieldVal> vals = new LinkedHashMap<>();
                // List 返回值要取元素类型绑定泛型；普通返回值必须用完整返回类型，
                // 否则 Result<Order> / Result<Page<Order>> 会漏绑或错绑 T
                String typeVarsFrom = isListType(returnType) ? listElementType(returnType) : returnType;
                expandObject(pojo, "", vals, 0, new HashMap<>(),
                        bindTypeVars(typeVarsFrom != null ? typeVarsFrom : returnType));
                mergePojo(api.responseFields, vals, file, "return");
            } else if (api.responseFields.isEmpty()) {
                // 方法体解析不到内容，或返回 Result<Map<...>> 这类包装时，
                // 按泛型里的 Map 生成 * 结构，避免整段零字段
                String mapType = findMapType(returnType);
                if (mapType != null) {
                    int line = md.getBegin().map(p -> p.line).orElse(0);
                    addMapValueModels(api.responseFields, "", mapType, file, line);
                }
            }
            if (api.responseArrayDepth > 0 && api.responseFields.isEmpty()) {
                api.responseFields.put("*", openObject(file));
            }
            if (api.requestArrayDepth > 0 && api.requestFields.isEmpty()) {
                api.requestFields.put("*", openObject(file));
            }
            dropRedundantWildcards(api.requestFields);
            dropRedundantWildcards(api.responseFields);
        }

        /** 已知具体字段时，根上的 * 或 data.* 只是旧占位，清掉避免树里多出通配节点 */
        static void dropRedundantWildcards(Map<String, FieldModel> fields) {
            if (fields.size() <= 1) {
                return;
            }
            FieldModel root = fields.get("*");
            // 动态读取（forEach/keySet）产生的通配节点是有效信息，不能因为已有具体字段就删掉
            if (root == null || !"dynamic".equals(root.origin)) {
                fields.remove("*");
            }
            List<String> wildcards = new ArrayList<>();
            for (String key : fields.keySet()) {
                if (key.endsWith(".*")) {
                    wildcards.add(key);
                }
            }
            for (String key : wildcards) {
                String prefix = key.substring(0, key.length() - 1);
                for (String other : fields.keySet()) {
                    if (!other.equals(key) && other.startsWith(prefix)) {
                        fields.remove(key);
                        break;
                    }
                }
            }
        }

        /** Map<String, V> 的 V 结构挂到 * / *.field，用于 Map 参数和 List<Map> 元素 */
        void addMapValueModels(Map<String, FieldModel> out, String prefix, String mapType,
                               Path file, int line) {
            Map<String, FieldVal> vals = new LinkedHashMap<>();
            String valueType = mapValueType(mapType);
            addTypeShape(joinField(prefix, "*"), valueType == null ? "Object" : valueType,
                    null, false, line, file, vals, 0, new HashMap<>(), "low", true);
            mergePojo(out, vals, file, "param");
        }

        FieldModel openObject(Path file) {
            FieldModel f = new FieldModel();
            f.name = "*";
            f.origin = "map";
            f.type = "object";
            f.confidence = "low";
            f.file = rel(file);
            return f;
        }

        void mergePojo(Map<String, FieldModel> out, Map<String, FieldVal> vals, Path file, String via) {
            for (Map.Entry<String, FieldVal> e : vals.entrySet()) {
                String name = e.getKey().startsWith(".") ? e.getKey().substring(1) : e.getKey();
                if (name.isEmpty() || out.containsKey(name)) {
                    continue;
                }
                FieldVal v = e.getValue();
                FieldModel f = new FieldModel();
                f.name = name;
                f.origin = "pojo";
                f.type = v.type;
                f.format = v.format;
                f.description = v.description;
                f.confidence = v.confidence;
                f.required = v.required;
                f.file = v.file == null ? rel(file) : v.file;
                f.line = v.line;
                f.via = via;
                out.put(name, f);
            }
        }

        // ---------- 字段提取 ----------

        static final class ExtractCtx {
            final Path file;
            final Map<String, LinkedHashMap<String, FieldVal>> vars = new LinkedHashMap<>();
            final Map<String, LinkedHashMap<String, FieldVal>> listElems = new LinkedHashMap<>();
            final Map<String, String> objectVars = new LinkedHashMap<>();
            /** new PageUtils(list, total) 这类构造调用：变量 -> 字段名 -> 实参，用于把本地 List 绑定到包装字段 */
            final Map<String, Map<String, Expression>> objectCtorArgs = new LinkedHashMap<>();
            final Map<String, String> varTypes = new LinkedHashMap<>();
            final Set<String> dynamicVars = new LinkedHashSet<>();
            final List<RefPut> refPuts = new ArrayList<>();
            final List<ListPut> listPuts = new ArrayList<>();
            final List<ListElemRef> listElemRefs = new ArrayList<>();
            final Set<String> callStack = new HashSet<>();

            ExtractCtx(Path file) {
                this.file = file;
            }
        }

        static final class RefPut {
            final String target;
            final String prefix;
            final String source;

            RefPut(String target, String prefix, String source) {
                this.target = target;
                this.prefix = prefix;
                this.source = source;
            }
        }

        static final class ListPut {
            final String target;
            final String key;
            final String source;

            ListPut(String target, String key, String source) {
                this.target = target;
                this.key = key;
                this.source = source;
            }
        }

        static final class ListElemRef {
            final String targetList;
            final String source;

            ListElemRef(String targetList, String source) {
                this.targetList = targetList;
                this.source = source;
            }
        }

        static final class Output {
            String var;
            String prefix;
            LinkedHashMap<String, FieldVal> fields;
        }

        static final class ScopePath {
            final String var;
            final String prefix;

            ScopePath(String var, String prefix) {
                this.var = var;
                this.prefix = prefix == null ? "" : prefix;
            }
        }

        Map<String, FieldVal> extractFields(MethodDeclaration md, Path file) {
            return extractFields(md, file, Collections.emptySet());
        }

        Map<String, FieldVal> extractFields(MethodDeclaration md, Path file, Set<String> parentStack) {
            LinkedHashMap<String, FieldVal> result = new LinkedHashMap<>();
            if (md.getBody().isEmpty()) {
                return result;
            }
            BlockStmt body = md.getBody().get();
            ExtractCtx ctx = new ExtractCtx(file);
            ctx.callStack.addAll(parentStack);
            ctx.callStack.add(callKey(md));
            for (Parameter p : md.getParameters()) {
                ctx.varTypes.put(p.getNameAsString(), p.getTypeAsString());
            }
            // 类字段也登记类型，供 this.map / this.order 这类值展开使用；父类字段同样登记
            ClassOrInterfaceDeclaration owner = md.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
            Set<String> visitedClasses = new HashSet<>();
            while (owner != null && visitedClasses.add(owner.getNameAsString())) {
                registerClassFields(owner, ctx);
                ClassOrInterfaceDeclaration parent = null;
                for (ClassOrInterfaceType t : owner.getExtendedTypes()) {
                    ClassRef cr = classIndex.get(simpleType(t.getNameAsString()));
                    if (cr != null && cr.cls != null) {
                        parent = cr.cls;
                        break;
                    }
                }
                owner = parent;
            }

            body.walk(n -> {
                if (n instanceof VariableDeclarator vd) {
                    handleDeclaration(vd, ctx);
                } else if (n instanceof AssignExpr ae) {
                    handleAssign(ae, ctx);
                } else if (n instanceof MethodCallExpr mc) {
                    String name = mc.getNameAsString();
                    if (name.equals("put") || name.equals("putIfAbsent")
                            || name.equals("replace") || name.equals("computeIfAbsent")
                            || name.equals("merge") || name.equals("compute")
                            || name.equals("computeIfPresent")) {
                        handlePut(mc, ctx);
                    } else if (name.equals("putAll")) {
                        handlePutAll(mc, ctx);
                    } else if (name.equals("add") || name.equals("addAll")) {
                        handleListAdd(mc, ctx);
                    }
                }
            });

            resolveDeferred(ctx);
            Output out = resolveOutput(body, ctx);
            if (out != null) {
                LinkedHashMap<String, FieldVal> direct = new LinkedHashMap<>();
                if (out.var != null) {
                    if (ctx.vars.containsKey(out.var)) {
                        direct.putAll(ctx.vars.get(out.var));
                    } else if (ctx.listElems.containsKey(out.var)) {
                        direct.putAll(ctx.listElems.get(out.var));
                    }
                } else if (out.fields != null) {
                    direct.putAll(out.fields);
                }
                // 变量存在但方法体没有任何填充时，按声明的泛型补出结构，避免直接零字段
                if (direct.isEmpty() && out.var != null) {
                    fillShapeFromType(ctx.varTypes.get(out.var), direct, ctx);
                }
                if (out.prefix == null || out.prefix.isEmpty()) {
                    result.putAll(direct);
                } else {
                    for (Map.Entry<String, FieldVal> e : direct.entrySet()) {
                        result.put(joinField(out.prefix, e.getKey()), e.getValue());
                    }
                }
            } else {
                // 找不到返回表达式，退化为方法内全部字段的并集，交给报告标记
                for (LinkedHashMap<String, FieldVal> v : ctx.vars.values()) {
                    result.putAll(v);
                }
                for (LinkedHashMap<String, FieldVal> v : ctx.listElems.values()) {
                    result.putAll(v);
                }
                // 方法体完全解析不到返回内容时，退回声明的返回类型，至少给出结构
                if (result.isEmpty()) {
                    fillShapeFromType(md.getTypeAsString(), result, ctx);
                }
            }
            return result;
        }

        void registerClassFields(ClassOrInterfaceDeclaration cls, ExtractCtx ctx) {
            for (FieldDeclaration fd : cls.getFields()) {
                for (VariableDeclarator vd : fd.getVariables()) {
                    String name = vd.getNameAsString();
                    String type = vd.getTypeAsString();
                    ctx.varTypes.putIfAbsent(name, type);
                    if (isListType(type)) {
                        ctx.listElems.putIfAbsent(name, new LinkedHashMap<>());
                    } else if (isMapType(type)) {
                        ctx.vars.putIfAbsent(name, new LinkedHashMap<>());
                    } else {
                        String simple = simpleType(type);
                        if (classIndex.containsKey(simple)) {
                            ctx.objectVars.putIfAbsent(name, simple);
                        }
                    }
                }
            }
        }

        void handleDeclaration(VariableDeclarator vd, ExtractCtx ctx) {
            String name = vd.getNameAsString();
            String type = vd.getTypeAsString();
            ctx.varTypes.put(name, type);
            Expression init = vd.getInitializer().orElse(null);
            if (isListType(type)) {
                ctx.listElems.putIfAbsent(name, new LinkedHashMap<>());
                if (init instanceof NameExpr ne && ctx.listElems.containsKey(ne.getNameAsString())) {
                    ctx.listElemRefs.add(new ListElemRef(name, ne.getNameAsString()));
                } else if (init instanceof MethodCallExpr mc) {
                    LinkedHashMap<String, FieldVal> elems = listElementFields(mc, ctx, 0);
                    if (elems != null) {
                        ctx.listElems.get(name).putAll(elems);
                    }
                }
            } else if (isMapCreation(init) || isMapType(type)) {
                ctx.vars.putIfAbsent(name, new LinkedHashMap<>());
                if (init instanceof MethodCallExpr mc && (isMapOfCall(mc) || isSingleMapCall(mc))) {
                    ctx.vars.get(name).putAll(mapOfFields(mc, ctx, 0));
                } else if (init instanceof MethodCallExpr mc) {
                    CallShape shape = methodShape(mc, ctx, 0);
                    if (shape != null && !shape.list) {
                        ctx.vars.get(name).putAll(shape.fields);
                    }
                } else if (init instanceof NameExpr ne && ctx.vars.containsKey(ne.getNameAsString())) {
                    ctx.vars.get(name).putAll(ctx.vars.get(ne.getNameAsString()));
                    ctx.refPuts.add(new RefPut(name, "", ne.getNameAsString()));
                } else if (init instanceof ObjectCreationExpr oce && !oce.getArguments().isEmpty()
                        && oce.getArgument(0) instanceof NameExpr ne
                        && ctx.vars.containsKey(ne.getNameAsString())) {
                    // new HashMap<>(existingMap) 保留原 Map 的字段
                    ctx.vars.get(name).putAll(ctx.vars.get(ne.getNameAsString()));
                    ctx.refPuts.add(new RefPut(name, "", ne.getNameAsString()));
                } else if (init instanceof ObjectCreationExpr oce) {
                    Output anon = anonymousMap(oce, ctx);
                    if (anon != null && anon.var != null) {
                        ctx.vars.get(name).putAll(ctx.vars.get(anon.var));
                    }
                }
            } else {
                String simple = simpleType(type);
                if (classIndex.containsKey(simple)) {
                    ctx.objectVars.putIfAbsent(name, simple);
                    if (init instanceof ObjectCreationExpr oce) {
                        recordCtorArgs(name, simple, oce, ctx);
                    }
                }
            }
        }

        /**
         * 变量重赋值：res = service.getZbPrice(map)、list = mapper.getList(map) 这类写法
         * 与声明同等对待，否则返回值会被当成空 Map。
         */
        void handleAssign(AssignExpr ae, ExtractCtx ctx) {
            if (!(ae.getTarget() instanceof NameExpr ne)) {
                return;
            }
            String name = ne.getNameAsString();
            String type = ctx.varTypes.get(name);
            Expression rhs = ae.getValue();
            if (isListType(type)) {
                LinkedHashMap<String, FieldVal> dst =
                        ctx.listElems.computeIfAbsent(name, k -> new LinkedHashMap<>());
                if (rhs instanceof MethodCallExpr mc) {
                    LinkedHashMap<String, FieldVal> elems = listElementFields(mc, ctx, 0);
                    if (elems != null && !elems.isEmpty()) {
                        dst.putAll(elems);
                    }
                } else if (rhs instanceof NameExpr src && ctx.listElems.containsKey(src.getNameAsString())) {
                    ctx.listElemRefs.add(new ListElemRef(name, src.getNameAsString()));
                }
                return;
            }
            if (isMapType(type) || isMapCreation(rhs)) {
                LinkedHashMap<String, FieldVal> dst =
                        ctx.vars.computeIfAbsent(name, k -> new LinkedHashMap<>());
                if (rhs instanceof MethodCallExpr mc) {
                    if (isMapOfCall(mc) || isSingleMapCall(mc)) {
                        dst.putAll(mapOfFields(mc, ctx, 0));
                    } else {
                        CallShape shape = methodShape(mc, ctx, 0);
                        if (shape != null && !shape.list && !shape.fields.isEmpty()) {
                            dst.putAll(shape.fields);
                        }
                    }
                } else if (rhs instanceof NameExpr src && ctx.vars.containsKey(src.getNameAsString())) {
                    dst.putAll(ctx.vars.get(src.getNameAsString()));
                    ctx.refPuts.add(new RefPut(name, "", src.getNameAsString()));
                } else if (rhs instanceof ObjectCreationExpr oce) {
                    if (!oce.getArguments().isEmpty() && oce.getArgument(0) instanceof NameExpr src
                            && ctx.vars.containsKey(src.getNameAsString())) {
                        dst.putAll(ctx.vars.get(src.getNameAsString()));
                        ctx.refPuts.add(new RefPut(name, "", src.getNameAsString()));
                    } else {
                        Output anon = anonymousMap(oce, ctx);
                        if (anon != null && anon.var != null) {
                            dst.putAll(ctx.vars.get(anon.var));
                        }
                    }
                }
            }
        }

        /** 变量引用延迟合并：先 put 后填充、任意层级、链式引用都能补齐 */
        void resolveDeferred(ExtractCtx ctx) {
            boolean changed = true;
            int guard = 0;
            while (changed && guard++ < 16) {
                changed = false;
                for (ListElemRef ref : ctx.listElemRefs) {
                    LinkedHashMap<String, FieldVal> src = ctx.vars.get(ref.source);
                    if (src == null) {
                        src = ctx.listElems.get(ref.source);
                    }
                    if (src == null) {
                        continue;
                    }
                    LinkedHashMap<String, FieldVal> dst =
                            ctx.listElems.computeIfAbsent(ref.targetList, k -> new LinkedHashMap<>());
                    for (Map.Entry<String, FieldVal> e : src.entrySet()) {
                        if (!dst.containsKey(e.getKey())) {
                            dst.put(e.getKey(), copy(e.getValue()));
                            changed = true;
                        }
                    }
                }
                for (RefPut ref : ctx.refPuts) {
                    LinkedHashMap<String, FieldVal> src = ctx.vars.get(ref.source);
                    if (src == null) {
                        continue;
                    }
                    LinkedHashMap<String, FieldVal> dst =
                            ctx.vars.computeIfAbsent(ref.target, k -> new LinkedHashMap<>());
                    for (Map.Entry<String, FieldVal> e : src.entrySet()) {
                        String path = ref.prefix + e.getKey();
                        if (!dst.containsKey(path)) {
                            dst.put(path, copy(e.getValue()));
                            changed = true;
                        }
                    }
                }
                for (ListPut ref : ctx.listPuts) {
                    LinkedHashMap<String, FieldVal> src = ctx.listElems.get(ref.source);
                    if (src == null) {
                        continue;
                    }
                    LinkedHashMap<String, FieldVal> dst =
                            ctx.vars.computeIfAbsent(ref.target, k -> new LinkedHashMap<>());
                    String arrayPath = ref.key + "[]";
                    if (!dst.containsKey(arrayPath)) {
                        dst.put(arrayPath, new FieldVal(0, "put", "array", null, null, "medium"));
                        changed = true;
                    }
                    for (Map.Entry<String, FieldVal> e : src.entrySet()) {
                        String path = arrayPath + "." + e.getKey();
                        if (!dst.containsKey(path)) {
                            dst.put(path, copy(e.getValue()));
                            changed = true;
                        }
                    }
                }
            }
        }

        Output resolveOutput(BlockStmt body, ExtractCtx ctx) {
            List<ReturnStmt> returns = body.findAll(ReturnStmt.class);
            if (returns.isEmpty()) {
                return null;
            }
            return resolveReturn(returns.get(returns.size() - 1).getExpression().orElse(null), ctx, 0);
        }

        Output resolveReturn(Expression e, ExtractCtx ctx, int depth) {
            if (e == null || depth > 8) {
                return null;
            }
            if (e instanceof EnclosedExpr en) {
                return resolveReturn(en.getInner(), ctx, depth + 1);
            }
            if (e instanceof CastExpr ce) {
                return resolveReturn(ce.getExpression(), ctx, depth + 1);
            }
            if (e instanceof NameExpr ne) {
                String name = ne.getNameAsString();
                if (ctx.vars.containsKey(name) || ctx.listElems.containsKey(name)) {
                    Output out = new Output();
                    out.var = name;
                    return out;
                }
                if (ctx.objectVars.containsKey(name)) {
                    Output out = new Output();
                    out.fields = expandObjectVar(name, ctx.objectVars.get(name), ctx, depth + 1);
                    return out;
                }
                String fieldType = ctx.varTypes.get(name);
                if (fieldType != null && classIndex.containsKey(simpleType(fieldType))) {
                    Output out = new Output();
                    out.fields = expandObjectVar(name, simpleType(fieldType), ctx, depth + 1);
                    return out;
                }
                return null;
            }
            if (e instanceof FieldAccessExpr fa) {
                return resolveReturn(new NameExpr(fa.getNameAsString()), ctx, depth + 1);
            }
            if (e instanceof MethodCallExpr mc) {
                if (isMapOfCall(mc) || isSingleMapCall(mc)) {
                    Output out = new Output();
                    out.fields = mapOfFields(mc, ctx, depth + 1);
                    return out;
                }
                if (isListOfCall(mc)) {
                    Output out = new Output();
                    out.fields = listElementFields(mc, ctx, depth + 1);
                    return out;
                }
                if (WRAPPER_CALLS.contains(mc.getNameAsString()) && !mc.getArguments().isEmpty()) {
                    Expression arg = mc.getArgument(0);
                    Output inner = resolveReturn(arg, ctx, depth + 1);
                    if (inner != null) {
                        String wrapperField = wrapperFieldName(mc);
                        if (wrapperField != null) {
                            boolean listPayload = (inner.var != null
                                    && ctx.listElems.containsKey(inner.var))
                                    || isListExpression(arg, ctx);
                            inner.prefix = joinField(inner.prefix,
                                    wrapperField + (listPayload ? "[]" : ""));
                        }
                    }
                    return inner;
                }
                CallShape shape = methodShape(mc, ctx, depth + 1);
                if (shape != null) {
                    Output out = new Output();
                    out.fields = shape.fields;
                    return out;
                }
                return null;
            }
            if (e instanceof ObjectCreationExpr oce) {
                return anonymousMap(oce, ctx);
            }
            return null;
        }

        /**
         * Result.ok(map) 这类包装：找到包装类里唯一承载泛型实参的字段（如 data），
         * 返回字段名，用于把 Map 字段放到 data 下而不是响应根。
         */
        String wrapperFieldName(MethodCallExpr mc) {
            Optional<MethodDeclaration> mdOpt = mc.findAncestor(MethodDeclaration.class);
            if (mdOpt.isEmpty()) {
                return null;
            }
            String wrapper = simpleType(mdOpt.get().getTypeAsString());
            ClassRef ref = classIndex.get(wrapper);
            if (ref == null || ref.cls == null) {
                return null;
            }
            List<String> params = new ArrayList<>();
            ref.cls.getTypeParameters().forEach(tp -> params.add(tp.getNameAsString()));
            if (params.isEmpty()) {
                return null;
            }
            String scope = mc.getScope().map(Object::toString).orElse("");
            String name = mc.getNameAsString();
            if (!(scope.equals(wrapper) || scope.endsWith("." + wrapper)
                    || name.equals("ok") || name.equals("success") || name.equals("result"))) {
                return null;
            }
            List<String> candidates = new ArrayList<>();
            for (FieldDeclaration fd : ref.cls.getFields()) {
                if (fd.isStatic()) {
                    continue;
                }
                for (VariableDeclarator vd : fd.getVariables()) {
                    if (referencesTypeParam(vd.getTypeAsString(), params)) {
                        candidates.add(vd.getNameAsString());
                    }
                }
            }
            return candidates.size() == 1 ? candidates.get(0) : null;
        }

        static boolean referencesTypeParam(String type, List<String> params) {
            if (type == null) {
                return false;
            }
            for (String p : params) {
                if (type.matches(".*\\b" + Pattern.quote(p) + "\\b.*")) {
                    return true;
                }
            }
            return false;
        }

        static final class CallShape {
            boolean list;
            LinkedHashMap<String, FieldVal> fields;
        }

        static String callKey(MethodDeclaration md) {
            // 必须带类名和参数类型：Controller / Service / Mapper 常见同名同参方法，只按方法名会误判为递归
            String pkg = md.findCompilationUnit()
                    .flatMap(cu -> cu.getPackageDeclaration())
                    .map(p -> p.getNameAsString())
                    .orElse("");
            String cls = md.findAncestor(ClassOrInterfaceDeclaration.class)
                    .map(ClassOrInterfaceDeclaration::getNameAsString)
                    .orElse("");
            StringBuilder args = new StringBuilder();
            for (Parameter p : md.getParameters()) {
                if (args.length() > 0) {
                    args.append(',');
                }
                args.append(p.getTypeAsString());
            }
            return pkg + "." + cls + "#" + md.getNameAsString() + "(" + args + ")";
        }

        /** 调用接收者的声明类型，例如 insureTotalCarService -> InsureTotalCarService */
        static String receiverType(MethodCallExpr mc, Map<String, String> varTypes) {
            if (mc.getScope().isEmpty()) {
                return "";
            }
            Expression scope = mc.getScope().get();
            String name = null;
            if (scope instanceof NameExpr ne) {
                name = ne.getNameAsString();
            } else if (scope instanceof FieldAccessExpr fa) {
                name = fa.getNameAsString();
            }
            if (name == null) {
                return "";
            }
            String type = varTypes.get(name);
            return type == null ? "" : simpleType(type);
        }

        /** 实现类/子类是否对应接收者声明的接口或父类（递归父类型） */
        boolean isReceiverType(MethodRef ref, String receiverSimple) {
            return ref != null && ref.className != null
                    && isReceiverType(ref.className, receiverSimple, new HashSet<>());
        }

        boolean isReceiverType(String className, String receiverSimple, Set<String> seen) {
            String clsSimple = simpleType(className);
            if (clsSimple.equals(receiverSimple)) {
                return true;
            }
            if (!seen.add(clsSimple)) {
                return false;
            }
            ClassRef cr = classIndex.get(clsSimple);
            if (cr == null || cr.cls == null) {
                return false;
            }
            for (ClassOrInterfaceType t : cr.cls.getImplementedTypes()) {
                if (isReceiverType(t.getNameAsString(), receiverSimple, seen)) {
                    return true;
                }
            }
            for (ClassOrInterfaceType t : cr.cls.getExtendedTypes()) {
                if (isReceiverType(t.getNameAsString(), receiverSimple, seen)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * 同名同参方法可能同时命中接口、实现类和 Mapper。优先按接收者类型过滤，
         * 再优先选择有方法体的实现，避免接口声明把实现类挡掉。
         */
        MethodRef chooseMethod(MethodCallExpr mc, List<MethodRef> cands,
                               Map<String, String> varTypes) {
            if (cands == null || cands.isEmpty()) {
                return null;
            }
            if (cands.size() == 1) {
                return cands.get(0);
            }
            String receiver = receiverType(mc, varTypes);
            List<MethodRef> matched = new ArrayList<>();
            if (!receiver.isEmpty()) {
                for (MethodRef r : cands) {
                    if (isReceiverType(r, receiver)) {
                        matched.add(r);
                    }
                }
            }
            List<MethodRef> pool = matched.isEmpty() ? cands : matched;
            MethodRef withBody = null;
            int bodyCount = 0;
            for (MethodRef r : pool) {
                if (r.md != null && r.md.getBody().isPresent()) {
                    withBody = r;
                    bodyCount++;
                }
            }
            if (bodyCount == 1) {
                return withBody;
            }
            return pool.size() == 1 ? pool.get(0) : null;
        }

        static String namespaceSimple(String namespace) {
            if (namespace == null) {
                return "";
            }
            int i = namespace.lastIndexOf('.');
            return i >= 0 ? namespace.substring(i + 1) : namespace;
        }

        /**
         * Mapper 接口方法没有方法体，字段来自 mapper XML / @Select。
         * 调用处按方法名 + 接收者类型匹配对应语句，把 SQL 字段作为该调用的返回值结构。
         */
        LinkedHashMap<String, FieldVal> mapperFields(MethodCallExpr mc, ExtractCtx ctx) {
            MapperStmt stmt = findMapperStmt(mc, ctx.varTypes);
            if (stmt == null || stmt.fields.isEmpty()) {
                return null;
            }
            stmt.attributed = true;
            apiConsumedMappers.add(stmt);
            LinkedHashMap<String, FieldVal> fields = new LinkedHashMap<>();
            for (String f : stmt.fields) {
                fields.putIfAbsent(f, new FieldVal(0, "sql", "string", null, null, "medium"));
            }
            return fields;
        }

        /** 按方法名 + 接收者 namespace 定位语句；接收者明确却不是 Mapper 时不套用 SQL */
        MapperStmt findMapperStmt(MethodCallExpr mc, Map<String, String> varTypes) {
            List<MapperStmt> cands = mapperIndex.get(mc.getNameAsString());
            if (cands == null || cands.isEmpty()) {
                return null;
            }
            String receiver = receiverType(mc, varTypes);
            if (!receiver.isEmpty()) {
                for (MapperStmt st : cands) {
                    if (receiver.equals(namespaceSimple(st.namespace))) {
                        return st;
                    }
                }
                return null;
            }
            return cands.size() == 1 ? cands.get(0) : null;
        }

        /**
         * 把方法调用的返回值解析成字段结构，用于 map.put("rows", service.list()) 这类写法。
         * 同名方法按接收者类型优先匹配实现类；Mapper 接口回退到 XML / @Select 的字段。
         */
        CallShape methodShape(MethodCallExpr mc, ExtractCtx ctx, int depth) {
            if (depth > 6) {
                return null;
            }
            List<MethodRef> cands = methodIndex.get(mc.getNameAsString() + "#" + mc.getArguments().size());
            // 先排除调用栈里的当前方法：Controller 与 Service 常常同名同参，
            // 不能让自己参与候选，否则会把唯一的实现类挤掉。
            ClassOrInterfaceDeclaration currentCls =
                    mc.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
            boolean selfCall = mc.getScope().isEmpty()
                    || mc.getScope().get() instanceof ThisExpr
                    || mc.getScope().get() instanceof SuperExpr;
            List<MethodRef> callable = new ArrayList<>();
            if (cands != null) {
                for (MethodRef r : cands) {
                    if (r.md == null || ctx.callStack.contains(callKey(r.md))) {
                        continue;
                    }
                    // 带接收者的调用不会指向当前类自身的方法（如 ((Service) bean).getX()）
                    if (!selfCall && currentCls != null
                            && simpleType(r.className).equals(currentCls.getNameAsString())) {
                        continue;
                    }
                    callable.add(r);
                }
            }
            boolean hasBody = false;
            for (MethodRef r : callable) {
                if (r.md.getBody().isPresent()) {
                    hasBody = true;
                    break;
                }
            }
            MethodRef ref = chooseMethod(mc, callable, ctx.varTypes);
            String receiver = receiverType(mc, ctx.varTypes);
            // 只有“没有可下钻的方法体”时才按 Mapper 字段处理，避免把 Service 调用误判成 SQL
            if ((ref == null && !hasBody) || (ref != null && ref.md != null && ref.md.getBody().isEmpty())) {
                LinkedHashMap<String, FieldVal> sql = mapperFields(mc, ctx);
                if (sql != null) {
                    CallShape shape = new CallShape();
                    shape.list = ref != null && ref.md != null && isListType(ref.md.getTypeAsString());
                    shape.fields = sql;
                    return shape;
                }
            }
            if (ref != null && ref.md != null && ref.md.getBody().isPresent()) {
                boolean list = isListType(ref.md.getTypeAsString());
                LinkedHashMap<String, FieldVal> fields = methodFields(ref, ctx);
                if (fields.isEmpty() && !list) {
                    return null;
                }
                CallShape shape = new CallShape();
                shape.list = list;
                shape.fields = fields;
                return shape;
            }
            // 多个实现类或接收者类型缺失时，合并同名的所有可下钻实现，至少保住响应层级
            List<MethodRef> bodies = new ArrayList<>();
            for (MethodRef r : callable) {
                if (r.md.getBody().isEmpty()) {
                    continue;
                }
                if (!receiver.isEmpty() && !isReceiverType(r, receiver)) {
                    continue;
                }
                bodies.add(r);
            }
            if (bodies.isEmpty() && !receiver.isEmpty()) {
                List<MethodRef> allBodies = new ArrayList<>();
                for (MethodRef r : callable) {
                    if (r.md.getBody().isPresent()) {
                        allBodies.add(r);
                    }
                }
                if (allBodies.size() == 1) {
                    bodies = allBodies;
                }
            }
            if (bodies.isEmpty()) {
                return null;
            }
            boolean list = isListType(bodies.get(0).md.getTypeAsString());
            LinkedHashMap<String, FieldVal> merged = new LinkedHashMap<>();
            for (MethodRef r : bodies) {
                for (Map.Entry<String, FieldVal> e : methodFields(r, ctx).entrySet()) {
                    merged.putIfAbsent(e.getKey(), e.getValue());
                }
            }
            if (merged.isEmpty() && !list) {
                return null;
            }
            CallShape shape = new CallShape();
            shape.list = list;
            shape.fields = merged;
            return shape;
        }

        /** 展开一个有方法体的方法，供单实现和合并多实现复用 */
        LinkedHashMap<String, FieldVal> methodFields(MethodRef ref, ExtractCtx ctx) {
            String key = callKey(ref.md);
            if (ctx.callStack.contains(key)) {
                return new LinkedHashMap<>();
            }
            // 调用链里真正被解析过的实现方法不再算“未归属”
            consumedMethods.add(ref.key());
            String returnType = ref.md.getTypeAsString();
            boolean list = isListType(returnType);
            LinkedHashMap<String, FieldVal> fields = new LinkedHashMap<>();
            ctx.callStack.add(key);
            try {
                String pojo = pojoReturn(returnType);
                if (pojo != null) {
                    String bindFrom = list ? listElementType(returnType) : returnType;
                    expandObject(pojo, "", fields, 0, new HashMap<>(),
                            bindTypeVars(bindFrom != null ? bindFrom : returnType));
                } else {
                    fields.putAll(extractFields(ref.md, ref.file, ctx.callStack));
                }
            } finally {
                ctx.callStack.remove(key);
            }
            return fields;
        }

        void handlePut(MethodCallExpr mc, ExtractCtx ctx) {
            ScopePath scope = scopePath(mc);
            if (scope == null) {
                return;
            }
            applyPut(mc, scope.var, scope.prefix, ctx);
        }

        void applyPut(MethodCallExpr mc, String var, String prefix, ExtractCtx ctx) {
            if (mc.getArguments().isEmpty()) {
                return;
            }
            int line = lineOf(mc);
            int column = mc.getBegin().map(p -> p.column).orElse(0);
            String doc = descriptionNear(ctx.file, line, column);
            KeyInfo keyInfo = keyInfo(mc.getArgument(0));
            String key;
            if (keyInfo == null) {
                // 动态 key：用 * 表示开放对象，避免整段字段静默丢失
                ctx.dynamicVars.add(var);
                key = prefix + "*";
            } else {
                key = prefix + keyInfo.key();
                if (doc == null) {
                    doc = keyInfo.doc();
                }
            }
            LinkedHashMap<String, FieldVal> target =
                    ctx.vars.computeIfAbsent(var, k -> new LinkedHashMap<>());
            if (mc.getArguments().size() < 2) {
                target.putIfAbsent(key, new FieldVal(line, "put", "string", null, doc, "low"));
                return;
            }
            Expression val = mc.getArgument(1);
            LinkedHashMap<String, FieldVal> elems =
                    isListExpression(val, ctx) ? listElementFields(val, ctx, 0) : null;
            if (elems != null) {
                String arrayPath = key + "[]";
                target.putIfAbsent(arrayPath,
                        new FieldVal(line, "put", "array", null, doc, "medium"));
                for (Map.Entry<String, FieldVal> e : elems.entrySet()) {
                    target.putIfAbsent(arrayPath + "." + e.getKey(), copy(e.getValue()));
                }
                if (val instanceof NameExpr ne && ctx.listElems.containsKey(ne.getNameAsString())) {
                    ctx.listPuts.add(new ListPut(var, key, ne.getNameAsString()));
                }
                return;
            }
            LinkedHashMap<String, FieldVal> nested = new LinkedHashMap<>();
            if (expandValueInto(val, key, nested, ctx, 0)) {
                target.putIfAbsent(key, new FieldVal(line, "put", "object", null, doc, "medium"));
                target.putAll(nested);
                if (val instanceof NameExpr ne && ctx.vars.containsKey(ne.getNameAsString())) {
                    ctx.refPuts.add(new RefPut(var, key + ".", ne.getNameAsString()));
                }
                return;
            }
            if (("computeIfAbsent".equals(mc.getNameAsString())
                    || "putIfAbsent".equals(mc.getNameAsString())
                    || "compute".equals(mc.getNameAsString())
                    || "computeIfPresent".equals(mc.getNameAsString()))
                    && (val instanceof LambdaExpr || isMapCreation(val))) {
                target.putIfAbsent(key, new FieldVal(line, "put", "object", null, doc, "low"));
                return;
            }
            TypeInfo type = inferType(val, ctx.varTypes);
            target.putIfAbsent(key,
                    new FieldVal(line, "put", type.type(), type.format(), doc, type.confidence()));
        }

        /** 支持 return new HashMap<>() {{ put("k", v); }} 这种双括号初始化 */
        Output anonymousMap(ObjectCreationExpr oce, ExtractCtx ctx) {
            if (oce.getAnonymousClassBody().isEmpty()) {
                return null;
            }
            String var = "$anon@" + lineOf(oce);
            if (ctx.vars.containsKey(var)) {
                Output existed = new Output();
                existed.var = var;
                return existed;
            }
            ctx.vars.put(var, new LinkedHashMap<>());
            for (com.github.javaparser.ast.body.BodyDeclaration<?> bd
                    : oce.getAnonymousClassBody().get()) {
                for (MethodCallExpr mc : bd.findAll(MethodCallExpr.class)) {
                    String name = mc.getNameAsString();
                    if (mc.getScope().isPresent()) {
                        continue;
                    }
                    if (name.equals("put") || name.equals("putIfAbsent")
                            || name.equals("replace") || name.equals("computeIfAbsent")) {
                        applyPut(mc, var, "", ctx);
                    }
                }
            }
            Output out = new Output();
            out.var = var;
            return out;
        }

        /** 把值展开成以 prefix 开头的多级字段；返回 false 表示是普通标量 */
        boolean expandValueInto(Expression val, String prefix, Map<String, FieldVal> out,
                                ExtractCtx ctx, int depth) {
            if (val == null || depth > 8) {
                return false;
            }
            if (val instanceof EnclosedExpr en) {
                return expandValueInto(en.getInner(), prefix, out, ctx, depth + 1);
            }
            if (val instanceof CastExpr ce) {
                return expandValueInto(ce.getExpression(), prefix, out, ctx, depth + 1);
            }
            if (val instanceof NameExpr ne) {
                String name = ne.getNameAsString();
                if (ctx.vars.containsKey(name)) {
                    for (Map.Entry<String, FieldVal> e : ctx.vars.get(name).entrySet()) {
                        out.putIfAbsent(joinField(prefix, e.getKey()), copy(e.getValue()));
                    }
                    return true;
                }
                if (ctx.objectVars.containsKey(name)) {
                    expandObject(ctx.objectVars.get(name), prefix, out, depth, new HashMap<>(),
                            Collections.emptyMap());
                    applyCtorBindings(name, prefix, out, ctx);
                    return true;
                }
                String fieldType = ctx.varTypes.get(name);
                if (fieldType != null) {
                    String simple = simpleType(fieldType);
                    if (classIndex.containsKey(simple)) {
                        expandObject(simple, prefix, out, depth, new HashMap<>(),
                                bindTypeVars(fieldType));
                        applyCtorBindings(name, prefix, out, ctx);
                        return true;
                    }
                }
                return false;
            }
            if (val instanceof FieldAccessExpr fa) {
                return expandValueInto(new NameExpr(fa.getNameAsString()), prefix, out, ctx, depth + 1);
            }
            if (val instanceof ObjectCreationExpr oce) {
                String type = oce.getTypeAsString();
                if (isMapType(type) || isListType(type)) {
                    return true; // new HashMap<>() / new ArrayList<>()：结构已知但内容为空
                }
                String simple = simpleType(type);
                if (classIndex.containsKey(simple)) {
                    expandObject(simple, prefix, out, depth, new HashMap<>(), bindTypeVars(type));
                    return true;
                }
                return false;
            }
            if (val instanceof MethodCallExpr mc) {
                if (isMapOfCall(mc) || isSingleMapCall(mc)) {
                    for (Map.Entry<String, FieldVal> e : mapOfFields(mc, ctx, depth + 1).entrySet()) {
                        out.putIfAbsent(joinField(prefix, e.getKey()), copy(e.getValue()));
                    }
                    return true;
                }
                Expression mapWrapped = mapWrapperArg(mc);
                if (mapWrapped != null) {
                    return expandValueInto(mapWrapped, prefix, out, ctx, depth + 1);
                }
                if (isListOfCall(mc)) {
                    return true;
                }
                CallShape shape = methodShape(mc, ctx, depth + 1);
                if (shape != null && !shape.list) {
                    for (Map.Entry<String, FieldVal> e : shape.fields.entrySet()) {
                        out.putIfAbsent(joinField(prefix, e.getKey()), copy(e.getValue()));
                    }
                    return true;
                }
                return false;
            }
            return false;
        }

        /** List 值的元素字段；null 表示不是 List 表达式 */
        /** 只有真正的 List 变量 / List.of 才按数组处理，避免把 new DTO() 误判成数组元素 */
        boolean isListExpression(Expression val, ExtractCtx ctx) {
            if (val == null) {
                return false;
            }
            if (val instanceof EnclosedExpr en) {
                return isListExpression(en.getInner(), ctx);
            }
            if (val instanceof CastExpr ce) {
                return isListExpression(ce.getExpression(), ctx);
            }
            if (val instanceof NameExpr ne) {
                return ctx.listElems.containsKey(ne.getNameAsString());
            }
            if (val instanceof FieldAccessExpr fa) {
                return isListExpression(new NameExpr(fa.getNameAsString()), ctx);
            }
            if (val instanceof MethodCallExpr mc) {
                Expression listWrapped = listWrapperArg(mc);
                if (listWrapped != null) {
                    return isListExpression(listWrapped, ctx);
                }
                if (isListOfCall(mc)) {
                    return true;
                }
                CallShape shape = methodShape(mc, ctx, 0);
                return shape != null && shape.list;
            }
            if (val instanceof ObjectCreationExpr oce) {
                return isListType(oce.getTypeAsString());
            }
            return false;
        }

        LinkedHashMap<String, FieldVal> listElementFields(Expression val, ExtractCtx ctx, int depth) {
            if (val == null || depth > 8) {
                return null;
            }
            if (val instanceof EnclosedExpr en) {
                return listElementFields(en.getInner(), ctx, depth + 1);
            }
            if (val instanceof CastExpr ce) {
                return listElementFields(ce.getExpression(), ctx, depth + 1);
            }
            if (val instanceof NameExpr ne) {
                String name = ne.getNameAsString();
                if (ctx.listElems.containsKey(name)) {
                    return copyAll(ctx.listElems.get(name));
                }
                if (ctx.objectVars.containsKey(name)) {
                    return expandObjectVar(name, ctx.objectVars.get(name), ctx, depth + 1);
                }
                return null;
            }
            if (val instanceof FieldAccessExpr fa) {
                return listElementFields(new NameExpr(fa.getNameAsString()), ctx, depth + 1);
            }
            if (val instanceof MethodCallExpr mc) {
                if (isListOfCall(mc)) {
                    LinkedHashMap<String, FieldVal> elems = new LinkedHashMap<>();
                    for (Expression arg : mc.getArguments()) {
                        LinkedHashMap<String, FieldVal> sub = listElementFields(arg, ctx, depth + 1);
                        if (sub == null) {
                            sub = new LinkedHashMap<>();
                            if (!expandValueInto(arg, "", sub, ctx, depth + 1)) {
                                continue;
                            }
                        }
                        elems.putAll(sub);
                    }
                    return elems;
                }
                if (isMapOfCall(mc) || isSingleMapCall(mc)) {
                    return mapOfFields(mc, ctx, depth + 1);
                }
                Expression listWrapped = listWrapperArg(mc);
                if (listWrapped != null) {
                    return listElementFields(listWrapped, ctx, depth + 1);
                }
                CallShape shape = methodShape(mc, ctx, depth + 1);
                if (shape != null && shape.list) {
                    return copyAll(shape.fields);
                }
                return null;
            }
            if (val instanceof ObjectCreationExpr oce) {
                String type = oce.getTypeAsString();
                if (isMapType(type) || isListType(type)) {
                    return new LinkedHashMap<>();
                }
                String simple = simpleType(type);
                if (classIndex.containsKey(simple)) {
                    return expandObjectRelative(simple, ctx, depth + 1);
                }
                return null;
            }
            return null;
        }

        LinkedHashMap<String, FieldVal> expandObjectRelative(String type, ExtractCtx ctx, int depth) {
            LinkedHashMap<String, FieldVal> tmp = new LinkedHashMap<>();
            expandObject(type, "", tmp, depth, new HashMap<>(), Collections.emptyMap());
            LinkedHashMap<String, FieldVal> out = new LinkedHashMap<>();
            for (Map.Entry<String, FieldVal> e : tmp.entrySet()) {
                out.put(trimDot(e.getKey()), copy(e.getValue()));
            }
            return out;
        }

        /** 展开变量对应的对象，并把构造实参里已知的 List 内容补到包装字段下 */
        LinkedHashMap<String, FieldVal> expandObjectVar(String var, String type, ExtractCtx ctx, int depth) {
            LinkedHashMap<String, FieldVal> tmp = new LinkedHashMap<>();
            expandObject(type, "", tmp, depth, new HashMap<>(), Collections.emptyMap());
            applyCtorBindings(var, "", tmp, ctx);
            LinkedHashMap<String, FieldVal> out = new LinkedHashMap<>();
            for (Map.Entry<String, FieldVal> e : tmp.entrySet()) {
                out.put(trimDot(e.getKey()), copy(e.getValue()));
            }
            return out;
        }

        /**
         * 记录 new PageUtils(list, total) 的构造实参：变量 -> 字段名 -> 实参表达式。
         * 参数名与字段名一致时直接绑定；不一致时按“唯一 List 字段 + 唯一 List 实参”兜底。
         */
        void recordCtorArgs(String var, String simple, ObjectCreationExpr oce, ExtractCtx ctx) {
            ClassRef ref = classIndex.get(simple);
            if (ref == null || ref.cls == null) {
                return;
            }
            ConstructorDeclaration ctor = null;
            for (ConstructorDeclaration c : ref.cls.getConstructors()) {
                if (c.getParameters().size() == oce.getArguments().size()) {
                    ctor = c;
                    break;
                }
            }
            if (ctor == null) {
                return;
            }
            List<String> fieldOrder = new ArrayList<>();
            Map<String, String> fieldByParam = new HashMap<>();
            Map<String, Boolean> isListField = new HashMap<>();
            for (FieldDeclaration fd : ref.cls.getFields()) {
                if (fd.isStatic()) {
                    continue;
                }
                for (VariableDeclarator vd : fd.getVariables()) {
                    MethodDeclaration getter = getterOf(ref.cls, vd.getNameAsString());
                    String outName = aliasFrom(mergedAnnotations(fd, getter), vd.getNameAsString());
                    fieldOrder.add(outName);
                    fieldByParam.putIfAbsent(vd.getNameAsString(), outName);
                    isListField.put(outName, isListType(vd.getTypeAsString()));
                }
            }
            LinkedHashMap<String, Expression> bound = new LinkedHashMap<>();
            for (int i = 0; i < ctor.getParameters().size(); i++) {
                String outName = fieldByParam.get(ctor.getParameter(i).getNameAsString());
                if (outName != null) {
                    bound.put(outName, oce.getArgument(i));
                }
            }
            List<String> freeListFields = new ArrayList<>();
            for (String name : fieldOrder) {
                if (Boolean.TRUE.equals(isListField.get(name)) && !bound.containsKey(name)) {
                    freeListFields.add(name);
                }
            }
            List<Expression> freeListArgs = new ArrayList<>();
            for (int i = 0; i < ctor.getParameters().size(); i++) {
                if (fieldByParam.containsKey(ctor.getParameter(i).getNameAsString())) {
                    continue;
                }
                if (isListExpression(oce.getArgument(i), ctx)) {
                    freeListArgs.add(oce.getArgument(i));
                }
            }
            if (freeListFields.size() == 1 && freeListArgs.size() == 1) {
                bound.put(freeListFields.get(0), freeListArgs.get(0));
            }
            if (!bound.isEmpty()) {
                ctx.objectCtorArgs.put(var, bound);
            }
        }

        /** 把构造实参解析出的 List 元素字段补到包装对象的数组节点下 */
        void applyCtorBindings(String var, String prefix, Map<String, FieldVal> fields, ExtractCtx ctx) {
            Map<String, Expression> bindings = ctx.objectCtorArgs.get(var);
            if (bindings == null || bindings.isEmpty()) {
                return;
            }
            for (Map.Entry<String, Expression> e : bindings.entrySet()) {
                String arrayPath = joinField(prefix, e.getKey()) + "[]";
                if (!fields.containsKey(arrayPath)) {
                    continue;
                }
                boolean concrete = false;
                for (String key : fields.keySet()) {
                    if (key.startsWith(arrayPath + ".") && !key.equals(arrayPath + ".*")) {
                        concrete = true;
                        break;
                    }
                }
                if (concrete) {
                    continue;
                }
                LinkedHashMap<String, FieldVal> elems = listElementFields(e.getValue(), ctx, 0);
                if (elems == null || elems.isEmpty()) {
                    continue;
                }
                for (Map.Entry<String, FieldVal> elem : elems.entrySet()) {
                    fields.putIfAbsent(arrayPath + "." + elem.getKey(), copy(elem.getValue()));
                }
            }
        }

        static String trimDot(String path) {
            return path != null && path.startsWith(".") ? path.substring(1) : path;
        }

        static String joinField(String prefix, String name) {
            return prefix == null || prefix.isEmpty() ? name : prefix + "." + name;
        }

        static LinkedHashMap<String, FieldVal> copyAll(Map<String, FieldVal> src) {
            LinkedHashMap<String, FieldVal> out = new LinkedHashMap<>();
            for (Map.Entry<String, FieldVal> e : src.entrySet()) {
                out.put(e.getKey(), copy(e.getValue()));
            }
            return out;
        }

        static FieldVal copy(FieldVal v) {
            return new FieldVal(v.line, v.origin, v.type, v.format, v.description, v.confidence);
        }

        void handlePutAll(MethodCallExpr mc, ExtractCtx ctx) {
            ScopePath scope = scopePath(mc);
            if (scope == null || mc.getArguments().isEmpty()) {
                return;
            }
            Expression arg = mc.getArgument(0);
            LinkedHashMap<String, FieldVal> src = mapFieldsOf(arg, ctx, 0);
            if (src == null) {
                return;
            }
            LinkedHashMap<String, FieldVal> dst =
                    ctx.vars.computeIfAbsent(scope.var, k -> new LinkedHashMap<>());
            for (Map.Entry<String, FieldVal> e : src.entrySet()) {
                dst.putIfAbsent(joinField(scope.prefix, e.getKey()), copy(e.getValue()));
            }
            // 变量来源记录延迟引用，先 putAll 后填充的 Map 也能补齐
            if (arg instanceof NameExpr ne) {
                ctx.refPuts.add(new RefPut(scope.var, scope.prefix, ne.getNameAsString()));
            }
        }

        /** 解析 putAll 来源：变量、Map.of、匿名初始化、Map.copyOf 包装或方法返回值 */
        LinkedHashMap<String, FieldVal> mapFieldsOf(Expression e, ExtractCtx ctx, int depth) {
            if (e == null || depth > 8) {
                return null;
            }
            if (e instanceof EnclosedExpr en) {
                return mapFieldsOf(en.getInner(), ctx, depth + 1);
            }
            if (e instanceof CastExpr ce) {
                return mapFieldsOf(ce.getExpression(), ctx, depth + 1);
            }
            if (e instanceof NameExpr ne) {
                return ctx.vars.get(ne.getNameAsString());
            }
            if (e instanceof FieldAccessExpr fa) {
                return ctx.vars.get(fa.getNameAsString());
            }
            if (e instanceof ObjectCreationExpr oce) {
                Output anon = anonymousMap(oce, ctx);
                return anon != null && anon.var != null ? ctx.vars.get(anon.var) : null;
            }
            if (e instanceof MethodCallExpr mce) {
                if (isMapOfCall(mce) || isSingleMapCall(mce)) {
                    return mapOfFields(mce, ctx, depth + 1);
                }
                Expression wrapped = mapWrapperArg(mce);
                if (wrapped != null) {
                    return mapFieldsOf(wrapped, ctx, depth + 1);
                }
                CallShape shape = methodShape(mce, ctx, depth + 1);
                return shape != null && !shape.list ? shape.fields : null;
            }
            return null;
        }

        void handleListAdd(MethodCallExpr mc, ExtractCtx ctx) {
            ScopePath scope = scopePath(mc);
            if (scope == null || mc.getArguments().isEmpty()) {
                return;
            }
            if (!ctx.listElems.containsKey(scope.var)) {
                return;
            }
            Expression arg = mc.getArgument(0);
            LinkedHashMap<String, FieldVal> elems = listElementFields(arg, ctx, 0);
            if (elems != null) {
                ctx.listElems.get(scope.var).putAll(elems);
            }
            if (arg instanceof NameExpr ne) {
                if (ctx.vars.containsKey(ne.getNameAsString())
                        || ctx.listElems.containsKey(ne.getNameAsString())) {
                    ctx.listElemRefs.add(new ListElemRef(scope.var, ne.getNameAsString()));
                }
            }
        }

        static boolean isKeyedAccess(String name) {
            return name.equals("get") || name.equals("getOrDefault")
                    || name.equals("computeIfAbsent") || name.equals("putIfAbsent")
                    || name.equals("remove");
        }

        /** 解析 put 的目标变量与链式 key 前缀，例如 root.get("page").put(...) -> page. */
        ScopePath scopePath(MethodCallExpr mc) {
            return scopePath(mc.getScope().orElse(null), 0);
        }

        ScopePath scopePath(Expression e, int depth) {
            if (e == null || depth > 8) {
                return null;
            }
            if (e instanceof EnclosedExpr en) {
                return scopePath(en.getInner(), depth + 1);
            }
            if (e instanceof CastExpr ce) {
                return scopePath(ce.getExpression(), depth + 1);
            }
            if (e instanceof NameExpr ne) {
                return new ScopePath(ne.getNameAsString(), "");
            }
            if (e instanceof FieldAccessExpr fa) {
                return new ScopePath(fa.getNameAsString(), "");
            }
            if (e instanceof MethodCallExpr inner) {
                ScopePath base = scopePath(inner.getScope().orElse(null), depth + 1);
                if (base == null) {
                    return null;
                }
                if (isKeyedAccess(inner.getNameAsString()) && !inner.getArguments().isEmpty()) {
                    KeyInfo ki = keyInfo(inner.getArgument(0));
                    if (ki != null) {
                        return new ScopePath(base.var, base.prefix + ki.key() + ".");
                    }
                }
                return base;
            }
            return null;
        }

        /** 递归展开普通 Java 对象（含 record）的字段，最多三层，遇到环就停 */
        void expandObject(String typeName, String prefix, Map<String, FieldVal> out,
                          int depth, Map<String, Integer> visited) {
            expandObject(typeName, prefix, out, depth, visited, Collections.emptyMap());
        }

        void expandObject(String typeName, String prefix, Map<String, FieldVal> out,
                          int depth, Map<String, Integer> visited, Map<String, String> typeVars) {
            int seen = visited.getOrDefault(typeName, 0);
            // 同一类型允许在一条路径上出现两次：既能展开 children / List<Self> 的一层，
            // 又不会因自引用无限递归
            if (depth > 8 || seen >= 2) {
                return;
            }
            Map<String, Integer> path = new HashMap<>(visited);
            path.put(typeName, seen + 1);
            ClassRef ref = classIndex.get(typeName);
            if (ref == null) {
                return;
            }
            if (ref.cls != null) {
                for (FieldDeclaration fd : ref.cls.getFields()) {
                    if (fd.isStatic() || annotationIn(fd.getAnnotations(), "JsonIgnore") != null) {
                        continue;
                    }
                    MethodDeclaration getter = fd.getVariables().isEmpty()
                            ? null : getterOf(ref.cls, fd.getVariables().get(0).getNameAsString());
                    for (VariableDeclarator vd : fd.getVariables()) {
                        List<AnnotationExpr> anns = mergedAnnotations(fd, getter);
                        String fieldName = aliasFrom(anns, vd.getNameAsString());
                        String fieldType = resolveTypeVariable(stripWildcard(vd.getTypeAsString()), typeVars);
                        // 第二层同类实体不再继续展开自引用字段，避免 children.*.children 这类组合爆炸
                        if (seen >= 1 && referencesType(fieldType, typeName)) {
                            continue;
                        }
                        String doc = descriptionFrom(anns,
                                fd.getJavadocComment().map(c -> cleanComment(c.getContent())).orElse(null),
                                ref.file, lineOf(vd), vd.getBegin().map(p -> p.column).orElse(0));
                        addExpandedField(fieldName, fieldType,
                                doc, requiredFrom(anns), lineOf(vd), ref.file,
                                prefix, out, depth, path);
                    }
                }
                // 继承字段：子类字段优先，父类只补缺
                for (ClassOrInterfaceType ext : ref.cls.getExtendedTypes()) {
                    String extType = resolveTypeVariable(ext.asString(), typeVars);
                    String extSimple = simpleType(extType);
                    if (classIndex.containsKey(extSimple)) {
                        expandObject(extSimple, prefix, out, depth + 1, path,
                                bindTypeVars(extType));
                    }
                }
                return;
            }
            if (ref.rec != null) {
                for (Parameter p : ref.rec.getParameters()) {
                    List<AnnotationExpr> anns = p.getAnnotations();
                    String fieldName = aliasFrom(anns, p.getNameAsString());
                    String fieldType = resolveTypeVariable(stripWildcard(p.getTypeAsString()), typeVars);
                    if (seen >= 1 && referencesType(fieldType, typeName)) {
                        continue;
                    }
                    String doc = descriptionFrom(anns, recordParamDoc(ref.rec, p.getNameAsString()),
                            ref.file, lineOf(p), p.getBegin().map(x -> x.column).orElse(0));
                    addExpandedField(fieldName, fieldType,
                            doc, requiredFrom(anns), lineOf(p), ref.file,
                            prefix, out, depth, path);
                }
            }
        }

        void addExpandedField(String fieldName, String fieldType, String doc, boolean required,
                              int line, Path file, String prefix, Map<String, FieldVal> out,
                              int depth, Map<String, Integer> visited) {
            String confidence = doc == null ? "medium" : "high";
            String path = prefix.isEmpty() ? fieldName : prefix + "." + fieldName;
            addTypeShape(path, fieldType, doc, required, line, file, out, depth, visited,
                    confidence, true);
        }

        /** 方法体没解析出字段时，按声明类型补出结构：Map 给 *，List 给元素字段，DTO 给字段 */
        void fillShapeFromType(String type, Map<String, FieldVal> out, ExtractCtx ctx) {
            fillShapeFromType(type, out, ctx, 0);
        }

        void fillShapeFromType(String type, Map<String, FieldVal> out, ExtractCtx ctx, int depth) {
            if (type == null || depth > 8 || !out.isEmpty()) {
                return;
            }
            type = stripWildcard(type);
            String unwrapped = unwrapTransparentType(type);
            if (unwrapped != null) {
                fillShapeFromType(unwrapped, out, ctx, depth + 1);
                return;
            }
            if (isListType(type)) {
                String elem = listElementType(type);
                if (elem != null) {
                    fillShapeFromType(elem, out, ctx, depth + 1);
                }
                return;
            }
            if (isMapType(type)) {
                String valueType = mapValueType(type);
                addTypeShape("*", valueType == null ? "Object" : valueType, null, false, 0,
                        ctx.file, out, 0, new HashMap<>(), "low", true);
                return;
            }
            String simple = simpleType(type);
            if (classIndex.containsKey(simple)) {
                expandObject(simple, "", out, 0, new HashMap<>(), bindTypeVars(type));
                return;
            }
            // Result<Map<...>> 这类源码外的包装：沿泛型向内找真正承载数据的类型
            String inner = genericInner(type);
            if (inner != null) {
                fillShapeFromType(inner, out, ctx, depth + 1);
            }
        }

        /** 统一展开字段类型：普通类、数组、集合、Map 值结构 */
        void addTypeShape(String path, String type, String doc, boolean required, int line, Path file,
                          Map<String, FieldVal> out, int depth, Map<String, Integer> visited,
                          String confidence, boolean emitSelf) {
            type = stripWildcard(type);
            String unwrapped = unwrapTransparentType(type);
            if (unwrapped != null) {
                addTypeShape(path, unwrapped, doc, required, line, file, out, depth + 1,
                        visited, confidence, emitSelf);
                return;
            }
            if (isListType(type)) {
                String inner = listElementType(type);
                FieldVal array = new FieldVal(line, "object", "array", null, doc, confidence);
                array.file = rel(file);
                array.required = required;
                out.putIfAbsent(path + "[]", array);
                if (inner != null) {
                    addTypeShape(path + "[]", inner, doc, required, line, file, out, depth + 1,
                            visited, confidence, false);
                }
                return;
            }
            if (isMapType(type)) {
                if (emitSelf) {
                    FieldVal map = new FieldVal(line, "object", "object", null, doc, confidence);
                    map.file = rel(file);
                    map.required = required;
                    out.putIfAbsent(path, map);
                }
                String valueType = mapValueType(type);
                if (valueType == null) {
                    out.putIfAbsent(joinField(path, "*"),
                            new FieldVal(line, "object", "object", null, doc, "low"));
                } else {
                    addTypeShape(joinField(path, "*"), valueType, doc, required, line, file, out,
                            depth + 1, visited, confidence, true);
                }
                return;
            }
            TypeInfo ti = fromJavaType(type, "medium");
            if (emitSelf) {
                FieldVal fv = new FieldVal(line, "object", ti.type(), ti.format(), doc, confidence);
                fv.file = rel(file);
                fv.required = required;
                out.putIfAbsent(path, fv);
            }
            String simple = simpleType(type);
            if (classIndex.containsKey(simple)) {
                expandObject(simple, path, out, depth + 1, new HashMap<>(visited),
                        bindTypeVars(type));
            }
        }

        /** 字段上的注解 + 同名 getter 上的注解，字段优先 */
        static List<AnnotationExpr> mergedAnnotations(FieldDeclaration fd, MethodDeclaration getter) {
            List<AnnotationExpr> anns = new ArrayList<>(fd.getAnnotations());
            if (getter != null) {
                anns.addAll(getter.getAnnotations());
            }
            return anns;
        }

        static MethodDeclaration getterOf(ClassOrInterfaceDeclaration cls, String field) {
            if (field.isEmpty()) {
                return null;
            }
            String cap = Character.toUpperCase(field.charAt(0)) + field.substring(1);
            for (MethodDeclaration m : cls.getMethods()) {
                if (m.getParameters().isEmpty()
                        && (m.getNameAsString().equals("get" + cap)
                        || m.getNameAsString().equals("is" + cap))) {
                    return m;
                }
            }
            return null;
        }

        /** record 组件的说明写在类 Javadoc 的 @param 里 */
        static String recordParamDoc(RecordDeclaration rec, String name) {
            String raw = rec.getJavadocComment().map(c -> c.getContent()).orElse(null);
            if (raw == null) {
                return null;
            }
            for (String line : raw.split("\\R")) {
                String t = line.trim().replaceFirst("^\\*+", "").trim();
                if (t.startsWith("@param " + name + " ")) {
                    return t.substring(("@param " + name).length()).trim();
                }
            }
            return null;
        }

        /** 绑定泛型实参，如 Result<OrderVO> -> {T: OrderVO} */
        Map<String, String> bindTypeVars(String declaredType) {
            if (declaredType == null) {
                return Collections.emptyMap();
            }
            int open = declaredType.indexOf('<');
            int close = declaredType.lastIndexOf('>');
            if (open < 0 || close <= open) {
                return Collections.emptyMap();
            }
            ClassRef ref = classIndex.get(simpleType(declaredType));
            if (ref == null) {
                return Collections.emptyMap();
            }
            List<String> params = new ArrayList<>();
            if (ref.cls != null) {
                ref.cls.getTypeParameters().forEach(tp -> params.add(tp.getNameAsString()));
            } else if (ref.rec != null) {
                ref.rec.getTypeParameters().forEach(tp -> params.add(tp.getNameAsString()));
            }
            if (params.isEmpty()) {
                return Collections.emptyMap();
            }
            List<String> args = splitGenerics(declaredType.substring(open + 1, close));
            Map<String, String> vars = new LinkedHashMap<>();
            for (int i = 0; i < params.size() && i < args.size(); i++) {
                vars.put(params.get(i), args.get(i).trim());
            }
            return vars;
        }

        static List<String> splitGenerics(String text) {
            List<String> out = new ArrayList<>();
            int depth = 0;
            int start = 0;
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '<') {
                    depth++;
                } else if (c == '>') {
                    depth--;
                } else if (c == ',' && depth == 0) {
                    out.add(text.substring(start, i).trim());
                    start = i + 1;
                }
            }
            out.add(text.substring(start).trim());
            return out;
        }

        /** 把字段类型里的泛型变量替换成实际类型 */
        static String resolveTypeVariable(String type, Map<String, String> typeVars) {
            if (typeVars.isEmpty() || type == null) {
                return type;
            }
            String resolved = type;
            for (Map.Entry<String, String> e : typeVars.entrySet()) {
                resolved = resolved.replaceAll("\\b" + Pattern.quote(e.getKey()) + "\\b",
                        Matcher.quoteReplacement(e.getValue()));
            }
            return resolved;
        }

        /** 字段说明：@Schema > @ApiModelProperty > JavaDoc > 行尾注释 */
        String descriptionFrom(List<AnnotationExpr> anns, String javadoc, Path file, int line, int col) {
            String v = annotationNamedValue(annotationIn(anns, "Schema"), "description");
            if (!isText(v)) {
                AnnotationExpr amp = annotationIn(anns, "ApiModelProperty");
                v = annotationNamedValue(amp, "value");
                if (!isText(v)) {
                    v = annotationNamedValue(amp, "notes");
                }
            }
            if (isText(v)) {
                return v.trim();
            }
            if (isText(javadoc)) {
                return javadoc.trim();
            }
            return descriptionNear(file, line, col);
        }

        /** 必填：校验注解、@Schema(required/requiredMode)、@ApiModelProperty(required)、@JsonProperty(required) */
        static boolean requiredFrom(List<AnnotationExpr> anns) {
            for (String name : new String[]{"NotNull", "NotBlank", "NotEmpty", "NonNull"}) {
                if (annotationIn(anns, name) != null) {
                    return true;
                }
            }
            AnnotationExpr schema = annotationIn(anns, "Schema");
            String mode = annotationToken(schema, "requiredMode");
            return annotationBoolean(schema, "required")
                    || (mode != null && mode.toUpperCase().endsWith("REQUIRED"))
                    || annotationBoolean(annotationIn(anns, "ApiModelProperty"), "required")
                    || annotationBoolean(annotationIn(anns, "JsonProperty"), "required");
        }

        /** 字段对外名称：优先 @JsonProperty / @JSONField 别名 */
        static String aliasFrom(List<AnnotationExpr> anns, String fallback) {
            AnnotationExpr json = annotationIn(anns, "JsonProperty");
            String alias = annotationNamedValue(json, "value");
            if (alias == null) {
                alias = annotationStringValue(json);
            }
            if (alias == null || alias.isBlank()) {
                alias = annotationNamedValue(annotationIn(anns, "JSONField"), "name");
            }
            return alias == null || alias.isBlank() ? fallback : alias.trim();
        }

        static AnnotationExpr annotationIn(Iterable<AnnotationExpr> anns, String simpleName) {
            if (anns == null) {
                return null;
            }
            for (AnnotationExpr a : anns) {
                if (a.getName().getIdentifier().equals(simpleName)) {
                    return a;
                }
            }
            return null;
        }

        static AnnotationExpr fieldAnnotation(FieldDeclaration fd, String simpleName) {
            return annotationIn(fd.getAnnotations(), simpleName);
        }

        /** 取注解成员的字面写法，用于枚举值，如 requiredMode = REQUIRED */
        static String annotationToken(AnnotationExpr a, String name) {
            if (a instanceof NormalAnnotationExpr na) {
                for (MemberValuePair pair : na.getPairs()) {
                    if (pair.getNameAsString().equals(name)) {
                        return pair.getValue().toString();
                    }
                }
            }
            return null;
        }

        static boolean annotationBoolean(AnnotationExpr a, String name) {
            if (a instanceof NormalAnnotationExpr na) {
                for (MemberValuePair pair : na.getPairs()) {
                    if (pair.getNameAsString().equals(name)
                            && pair.getValue() instanceof BooleanLiteralExpr b) {
                        return b.getValue();
                    }
                }
            }
            return false;
        }

        void handlePutAll(MethodCallExpr mc, Map<String, LinkedHashMap<String, FieldVal>> vars) {
            String var = scopeName(mc);
            if (var == null || mc.getArguments().isEmpty()) {
                return;
            }
            if (mc.getArgument(0) instanceof NameExpr ne) {
                LinkedHashMap<String, FieldVal> src = vars.get(ne.getNameAsString());
                if (src != null) {
                    vars.computeIfAbsent(var, k -> new LinkedHashMap<>()).putAll(src);
                }
            }
        }

        String resolveOutputVar(MethodDeclaration md, BlockStmt body) {
            List<com.github.javaparser.ast.stmt.Statement> stmts = body.getStatements();
            for (int i = stmts.size() - 1; i >= 0; i--) {
                Optional<ReturnStmt> ret = stmts.get(i).findFirst(ReturnStmt.class);
                if (ret.isEmpty()) {
                    continue;
                }
                Expression e = ret.get().getExpression().orElse(null);
                Expression unwrapped = unwrapReturn(e);
                if (unwrapped instanceof NameExpr ne) {
                    return ne.getNameAsString();
                }
                return null;
            }
            return null;
        }

        Expression unwrapReturn(Expression e) {
            int guard = 0;
            while (e instanceof MethodCallExpr mc && guard++ < 3) {
                if (isMapOfCall(mc)) {
                    return null;
                }
                if (!WRAPPER_CALLS.contains(mc.getNameAsString()) || mc.getArguments().isEmpty()) {
                    return null;
                }
                e = mc.getArgument(0);
            }
            return e;
        }

        // ==================== SQL 别名提取 ====================

        static final class SqlFields {
            List<String> names = new ArrayList<>();
            boolean unknown;
            String reason = "";
        }

        static SqlFields extractAliases(String rawSql) {
            SqlFields out = new SqlFields();
            String sql = stripSqlComments(rawSql).replaceAll("\\s+", " ").trim();
            int sel = indexOfWord(sql, "select", 0);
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

        // ==================== 通用工具 ====================

        void mergeFields(ApiModel api, Map<String, FieldVal> found, String file, String via, String defaultOrigin) {
            for (Map.Entry<String, FieldVal> e : found.entrySet()) {
                FieldModel existing = api.fields.get(e.getKey());
                if (existing == null) {
                    FieldModel f = new FieldModel();
                    f.name = e.getKey();
                    f.line = e.getValue().line;
                    f.origin = e.getValue().origin == null ? defaultOrigin : e.getValue().origin;
                    f.type = e.getValue().type;
                    f.format = e.getValue().format;
                    f.description = e.getValue().description;
                    f.confidence = e.getValue().confidence;
                    f.required = e.getValue().required;
                    f.file = file;
                    f.via = via;
                    api.fields.put(f.name, f);
                } else if (!"direct".equals(existing.via) && "direct".equals(via)) {
                    existing.via = via;
                    existing.file = file;
                    existing.line = e.getValue().line;
                    existing.type = e.getValue().type;
                    existing.format = e.getValue().format;
                    existing.description = e.getValue().description;
                    existing.confidence = e.getValue().confidence;
                }
            }
        }

        void collectUnattributed(Report r) {
            if (args.only != null && !args.only.isBlank()) {
                return;
            }
            int methodCount = 0;
            Set<String> keys = new LinkedHashSet<>();
            for (MethodRef ref : methodsByKey.values()) {
                if (consumedMethods.contains(ref.key())) {
                    continue;
                }
                if (!inScope(ref.file)) {
                    continue;
                }
                Map<String, FieldVal> fields = extractFields(ref.md, ref.file);
                if (fields.isEmpty()) {
                    continue;
                }
                methodCount++;
                keys.addAll(fields.keySet());
                if (r.unattributedSamples.size() < 30) {
                    r.unattributedSamples.add(ref.className + "#" + ref.md.getNameAsString()
                            + " (" + fields.size() + " 个字段)");
                }
            }
            for (MapperStmt st : mappers) {
                if (st.attributed) {
                    continue;
                }
                if (st.fields.isEmpty() && !st.unknown) {
                    continue;
                }
                keys.addAll(st.fields.stream().map(f -> "sql:" + f).toList());
                if (r.unattributedSamples.size() < 30) {
                    String count = st.fields.isEmpty() ? "无法枚举字段" : st.fields.size() + " 个字段";
                    r.unattributedSamples.add("SQL " + st.namespace + "#" + st.id + "（" + count + "）");
                }
            }
            r.unattributedMethods = methodCount;
            r.unattributedKeys = keys.size();
        }

        KeyInfo keyInfo(Expression e) {
            if (e instanceof StringLiteralExpr s) {
                return new KeyInfo(s.asString(), null);
            }
            if (e instanceof NameExpr ne) {
                String name = ne.getNameAsString();
                if (ambiguousConsts.contains(name)) {
                    return null;
                }
                String v = constBySimple.get(name);
                return v == null ? null : new KeyInfo(v, constDocBySimple.get(name));
            }
            if (e instanceof FieldAccessExpr fa) {
                String scope = fa.getScope().toString();
                String key = scope + "." + fa.getNameAsString();
                String v = constByQualified.get(key);
                if (v != null) {
                    return new KeyInfo(v, constDocByQualified.get(key));
                }
                String simple = constBySimple.get(fa.getNameAsString());
                return simple == null ? null : new KeyInfo(simple, constDocBySimple.get(fa.getNameAsString()));
            }
            if (e instanceof BinaryExpr be && be.getOperator() == BinaryExpr.Operator.PLUS) {
                KeyInfo left = keyInfo(be.getLeft());
                KeyInfo right = keyInfo(be.getRight());
                if (left != null && right != null) {
                    return new KeyInfo(left.key() + right.key(), left.doc() != null ? left.doc() : right.doc());
                }
            }
            return null;
        }

        String literalKey(Expression e) {
            KeyInfo info = keyInfo(e);
            return info == null ? null : info.key();
        }

        LinkedHashMap<String, FieldVal> mapOfFields(MethodCallExpr mc, ExtractCtx ctx, int depth) {
            LinkedHashMap<String, FieldVal> out = new LinkedHashMap<>();
            int line = lineOf(mc);
            if (mc.getNameAsString().equals("ofEntries")) {
                for (Expression arg : mc.getArguments()) {
                    if (arg instanceof MethodCallExpr entry
                            && entry.getNameAsString().equals("entry")
                            && entry.getArguments().size() >= 2) {
                        addMapEntry(out, entry.getArgument(0), entry.getArgument(1),
                                lineOf(entry), ctx, depth);
                    }
                }
            } else if (isSingleMapCall(mc) && mc.getArguments().size() >= 2) {
                addMapEntry(out, mc.getArgument(0), mc.getArgument(1), line, ctx, depth);
            } else {
                for (int i = 0; i + 1 < mc.getArguments().size(); i += 2) {
                    addMapEntry(out, mc.getArgument(i), mc.getArgument(i + 1), line, ctx, depth);
                }
            }
            return out;
        }

        /** Map.of / singletonMap 的单个条目，值可以是嵌套 Map.of、new DTO、List、变量等 */
        void addMapEntry(Map<String, FieldVal> out, Expression keyExpr, Expression value,
                         int line, ExtractCtx ctx, int depth) {
            KeyInfo keyInfo = keyInfo(keyExpr);
            if (keyInfo == null) {
                return;
            }
            String key = keyInfo.key();
            // List 必须先于对象展开判断：List.of(...) 也会被 expandValueInto 当成已处理
            LinkedHashMap<String, FieldVal> elems =
                    isListExpression(value, ctx) ? listElementFields(value, ctx, depth + 1) : null;
            if (elems != null) {
                String arrayPath = key + "[]";
                out.putIfAbsent(arrayPath, new FieldVal(line, "mapof", "array", null,
                        keyInfo.doc(), "medium"));
                for (Map.Entry<String, FieldVal> e : elems.entrySet()) {
                    out.putIfAbsent(arrayPath + "." + e.getKey(), copy(e.getValue()));
                }
                return;
            }
            if (expandValueInto(value, key, out, ctx, depth + 1)) {
                out.putIfAbsent(key, new FieldVal(line, "mapof", "object", null,
                        keyInfo.doc(), "medium"));
                return;
            }
            TypeInfo type = inferType(value, ctx.varTypes);
            out.putIfAbsent(key, new FieldVal(line, "mapof", type.type(), type.format(),
                    keyInfo.doc(), type.confidence()));
        }

        static boolean isMapOfCall(MethodCallExpr mc) {
            String name = mc.getNameAsString();
            String scope = mc.getScope().map(Object::toString).orElse("");
            if (name.equals("ofEntries")) {
                return isMapType(scope);
            }
            return name.equals("of") && isMapType(scope);
        }

        static boolean isSingleMapCall(MethodCallExpr mc) {
            String name = mc.getNameAsString();
            String scope = mc.getScope().map(Object::toString).orElse("");
            return (name.equals("singletonMap") || name.equals("singleton"))
                    && (isMapType(scope) || scope.equals("Collections"));
        }

        /** Map.copyOf / Collections.unmodifiableMap 等包装，取出被包装的表达式 */
        static Expression mapWrapperArg(MethodCallExpr mc) {
            if (mc.getArguments().size() != 1) {
                return null;
            }
            String name = mc.getNameAsString();
            String scope = mc.getScope().map(Object::toString).orElse("");
            boolean matched = name.equals("copyOf") || name.equals("unmodifiableMap")
                    || name.equals("synchronizedMap") || name.equals("checkedMap");
            return matched && (isMapType(scope) || scope.equals("Collections"))
                    ? mc.getArgument(0) : null;
        }

        /** List.copyOf / Collections.unmodifiableList 等包装，取出被包装的表达式 */
        static Expression listWrapperArg(MethodCallExpr mc) {
            if (mc.getArguments().size() != 1) {
                return null;
            }
            String name = mc.getNameAsString();
            String scope = mc.getScope().map(Object::toString).orElse("");
            boolean matched = name.equals("copyOf") || name.equals("unmodifiableList")
                    || name.equals("synchronizedList") || name.equals("checkedList");
            return matched && (isListType(scope) || scope.equals("Collections")
                    || scope.equals("Arrays")) ? mc.getArgument(0) : null;
        }

        static boolean isMapCreation(Expression e) {
            if (e instanceof ObjectCreationExpr oce) {
                return isMapType(oce.getTypeAsString());
            }
            if (e instanceof MethodCallExpr mc) {
                if (isMapOfCall(mc)) {
                    return true;
                }
                String scope = mc.getScope().map(Object::toString).orElse("");
                return (scope.equals("Maps") || scope.endsWith("Maps"))
                        && (mc.getNameAsString().startsWith("new"));
            }
            return false;
        }

        static String scopeName(MethodCallExpr mc) {
            Expression scope = mc.getScope().orElse(null);
            if (scope instanceof NameExpr ne) {
                return ne.getNameAsString();
            }
            if (scope instanceof FieldAccessExpr fa) {
                return fa.getNameAsString();
            }
            if (scope instanceof MethodCallExpr inner && inner.getScope().isPresent()) {
                return inner.getScope().get() instanceof NameExpr ne ? ne.getNameAsString() : null;
            }
            return null;
        }

        static final Set<String> MAP_TYPE_NAMES = Set.of(
                "Map", "HashMap", "LinkedHashMap", "TreeMap", "Hashtable", "Properties",
                "ConcurrentMap", "ConcurrentHashMap", "SortedMap", "NavigableMap",
                "JSONObject", "ModelMap");
        static final Set<String> LIST_TYPE_NAMES = Set.of(
                "List", "ArrayList", "LinkedList", "Vector", "Stack",
                "Set", "HashSet", "LinkedHashSet", "TreeSet", "SortedSet", "NavigableSet",
                "Collection", "Iterable", "CopyOnWriteArrayList", "CopyOnWriteArraySet",
                "Queue", "Deque", "ArrayDeque", "PriorityQueue");

        /** 去掉泛型、包名和数组后缀，只留类名 */
        static String rawType(String type) {
            if (type == null) {
                return "";
            }
            String s = type.trim().replaceAll("<.*>", "").trim();
            while (s.endsWith("[]")) {
                s = s.substring(0, s.length() - 2).trim();
            }
            int dot = s.lastIndexOf('.');
            return dot >= 0 ? s.substring(dot + 1) : s;
        }

        static boolean isArrayType(String type) {
            return type != null && type.trim().endsWith("[]");
        }

        static boolean isMapType(String type) {
            return MAP_TYPE_NAMES.contains(rawType(type));
        }

        static boolean isListType(String type) {
            return isArrayType(type) || LIST_TYPE_NAMES.contains(rawType(type));
        }

        /** 泛型参数或数组元素里是否包含 Map，用于 Result<Map> / List<Map> 这类包装类型 */
        static boolean containsMapType(String type) {
            if (type == null) {
                return false;
            }
            if (isMapType(type)) {
                return true;
            }
            if (isArrayType(type)) {
                return containsMapType(listElementType(type));
            }
            for (String arg : genericArgs(type)) {
                if (containsMapType(arg)) {
                    return true;
                }
            }
            return false;
        }

        /** 在返回类型及其泛型参数里找 Map，用于 Result<Map<...>> / List<Map<...>> */
        static String findMapType(String type) {
            if (type == null) {
                return null;
            }
            if (isMapType(type)) {
                return type;
            }
            for (String arg : genericArgs(type)) {
                String found = findMapType(arg);
                if (found != null) {
                    return found;
                }
            }
            return null;
        }

        static List<String> genericArgs(String type) {
            if (type == null) {
                return List.of();
            }
            int open = type.indexOf('<');
            int close = type.lastIndexOf('>');
            if (open < 0 || close <= open) {
                return List.of();
            }
            return splitGenerics(type.substring(open + 1, close));
        }

        static String mapValueType(String type) {
            List<String> args = genericArgs(type);
            return args.size() >= 2 ? stripWildcard(args.get(1)) : null;
        }

        static String listElementType(String type) {
            if (type == null) {
                return null;
            }
            if (isArrayType(type)) {
                String t = type.trim();
                return stripWildcard(t.substring(0, t.length() - 2).trim());
            }
            List<String> args = genericArgs(type);
            return args.isEmpty() ? null : stripWildcard(args.get(0));
        }

        /** 去掉泛型通配符：? extends Order / ? super Order / ? 都还原成可展开的类型 */
        static String stripWildcard(String type) {
            if (type == null) {
                return null;
            }
            String t = type.trim();
            if (!t.startsWith("?")) {
                return type;
            }
            String rest = t.substring(1).trim();
            if (rest.startsWith("extends")) {
                return rest.substring("extends".length()).trim();
            }
            if (rest.startsWith("super")) {
                return rest.substring("super".length()).trim();
            }
            return "Object";
        }

        static boolean isListOfCall(MethodCallExpr mc) {
            String scope = mc.getScope().map(Object::toString).orElse("");
            String name = mc.getNameAsString();
            return (isListType(scope) || scope.equals("Arrays") || scope.equals("Collections"))
                    && (name.equals("of") || name.equals("asList") || name.equals("singletonList"));
        }

        /** 去掉泛型、包名与数组后缀，只留类名 */
        static String simpleType(String type) {
            return rawType(type);
        }

        /** 透明包装类型：字段是 Optional<Order> 时直接展开 Order，而不是只给 object */
        static final Set<String> TRANSPARENT_WRAPPERS = Set.of("Optional", "ResponseEntity",
                "HttpEntity", "Callable", "CompletionStage", "CompletableFuture", "Future");

        /** 字段类型是否直接或通过 List/Map/数组引用指定实体 */
        static boolean referencesType(String type, String typeName) {
            if (type == null || typeName == null) {
                return false;
            }
            String simple = simpleType(type);
            if (simple.equals(typeName)) {
                return true;
            }
            if (isArrayType(type)) {
                return referencesType(listElementType(type), typeName);
            }
            for (String arg : genericArgs(type)) {
                if (referencesType(arg, typeName)) {
                    return true;
                }
            }
            return false;
        }

        static String unwrapTransparentType(String type) {
            if (type == null || !TRANSPARENT_WRAPPERS.contains(simpleType(type))) {
                return null;
            }
            return genericInnerRaw(type);
        }

        /** 取泛型内部类型，保留嵌套泛型，例如 Optional<Page<Order>> -> Page<Order> */
        static String genericInnerRaw(String type) {
            if (type == null) {
                return null;
            }
            int open = type.indexOf('<');
            int close = type.lastIndexOf('>');
            if (open < 0 || close <= open) {
                return null;
            }
            return type.substring(open + 1, close).trim();
        }

        static String genericInner(String type) {
            if (type == null) {
                return null;
            }
            int open = type.indexOf('<');
            int close = type.lastIndexOf('>');
            if (open < 0 || close <= open) {
                return null;
            }
            return simpleType(type.substring(open + 1, close));
        }

        static boolean isController(ClassOrInterfaceDeclaration cls) {
            return cls.getAnnotations().stream()
                    .map(a -> a.getName().getIdentifier())
                    .anyMatch(n -> n.equals("RestController") || n.equals("Controller"));
        }

        static AnnotationExpr mappingAnnotation(MethodDeclaration md) {
            for (AnnotationExpr a : md.getAnnotations()) {
                if (MAPPING_ANNOTATIONS.contains(a.getName().getIdentifier())) {
                    return a;
                }
            }
            return null;
        }

        static AnnotationExpr annotation(MethodDeclaration md, String simpleName) {
            for (AnnotationExpr a : md.getAnnotations()) {
                if (a.getName().getIdentifier().equals(simpleName)) {
                    return a;
                }
            }
            return null;
        }

        static String annotationStringOnMethodOrParams(MethodDeclaration md, String simpleName) {
            AnnotationExpr a = annotation(md, simpleName);
            if (a != null) {
                return annotationStringValue(a);
            }
            for (Parameter p : md.getParameters()) {
                for (AnnotationExpr pa : p.getAnnotations()) {
                    if (pa.getName().getIdentifier().equals(simpleName)) {
                        return annotationStringValue(pa);
                    }
                }
            }
            return null;
        }

        static String annotationStringValue(AnnotationExpr a) {
            if (a instanceof SingleMemberAnnotationExpr sm) {
                return sm.getMemberValue() instanceof StringLiteralExpr s ? s.asString() : null;
            }
            if (a instanceof NormalAnnotationExpr na) {
                for (MemberValuePair pair : na.getPairs()) {
                    if (pair.getNameAsString().equals("value")
                            && pair.getValue() instanceof StringLiteralExpr s) {
                        return s.asString();
                    }
                }
            }
            return null;
        }

        static String annotationNamedValue(AnnotationExpr a, String name) {
            if (a instanceof NormalAnnotationExpr na) {
                for (MemberValuePair pair : na.getPairs()) {
                    if (pair.getNameAsString().equals(name)
                            && pair.getValue() instanceof StringLiteralExpr s) {
                        return s.asString();
                    }
                }
            }
            return null;
        }

        /** 接口标题：@Operation(summary) > @ApiOperation > 自定义注解 > JavaDoc 首句 > 方法名 */
        String methodSummary(MethodDeclaration md) {
            AnnotationExpr operation = annotation(md, "Operation");
            if (operation != null) {
                String v = annotationNamedValue(operation, "summary");
                if (isText(v)) {
                    return trimTitle(v);
                }
            }
            AnnotationExpr apiOperation = annotation(md, "ApiOperation");
            if (apiOperation != null) {
                String v = annotationNamedValue(apiOperation, "value");
                if (v == null) {
                    v = annotationStringValue(apiOperation);
                }
                if (isText(v)) {
                    return trimTitle(v);
                }
            }
            String custom = customAnnotationValue(md);
            if (isText(custom)) {
                return trimTitle(custom);
            }
            String doc = javadocTitle(md.getJavadocComment().map(c -> c.getContent()).orElse(null));
            return trimTitle(doc == null ? md.getNameAsString() : doc);
        }

        /** 去掉标题末尾的句号，避免「登录方法。」这类多余标点 */
        static String trimTitle(String text) {
            String t = text.trim();
            while (!t.isEmpty() && (t.endsWith("。") || t.endsWith("."))) {
                t = t.substring(0, t.length() - 1).trim();
            }
            return t;
        }

        /** 接口长描述：@Operation(description) > @ApiOperation(notes) > JavaDoc 正文 */
        String methodDescription(MethodDeclaration md) {
            AnnotationExpr operation = annotation(md, "Operation");
            if (operation != null) {
                String v = annotationNamedValue(operation, "description");
                if (isText(v)) {
                    return v.trim();
                }
            }
            AnnotationExpr apiOperation = annotation(md, "ApiOperation");
            if (apiOperation != null) {
                String v = annotationNamedValue(apiOperation, "notes");
                if (isText(v)) {
                    return v.trim();
                }
            }
            return javadocRest(md.getJavadocComment().map(c -> c.getContent()).orElse(null));
        }

        /** 分组：类上 @Tag(name) > @Api(tags) > 类名 */
        String classTag(ClassOrInterfaceDeclaration cls) {
            AnnotationExpr tag = classAnnotation(cls, "Tag");
            if (tag != null) {
                String v = annotationNamedValue(tag, "name");
                if (isText(v)) {
                    return v.trim();
                }
            }
            AnnotationExpr api = classAnnotation(cls, "Api");
            if (api != null) {
                String v = annotationArrayFirst(api, "tags");
                if (!isText(v)) {
                    v = annotationNamedValue(api, "value");
                }
                if (isText(v)) {
                    return v.trim();
                }
            }
            return cls.getNameAsString();
        }

        /** 分组描述：@Tag(description) > @Api(value) > 类 JavaDoc 首句 */
        String classTagDescription(ClassOrInterfaceDeclaration cls) {
            AnnotationExpr tag = classAnnotation(cls, "Tag");
            if (tag != null) {
                String v = annotationNamedValue(tag, "description");
                if (isText(v)) {
                    return v.trim();
                }
            }
            AnnotationExpr api = classAnnotation(cls, "Api");
            if (api != null) {
                String v = annotationNamedValue(api, "value");
                if (isText(v)) {
                    return v.trim();
                }
            }
            return javadocTitle(cls.getJavadocComment().map(c -> c.getContent()).orElse(null));
        }

        /** 按 --title-annotations 配置依次查找自定义注解的标题值 */
        String customAnnotationValue(MethodDeclaration md) {
            for (String[] spec : args.titleAnnotations) {
                for (AnnotationExpr a : md.getAnnotations()) {
                    if (!matchesAnnotation(a, spec[0])) {
                        continue;
                    }
                    String v = annotationNamedValue(a, spec[1]);
                    if (v == null && "value".equals(spec[1])) {
                        v = annotationStringValue(a);
                    }
                    if (isText(v)) {
                        return v;
                    }
                }
            }
            return null;
        }

        static boolean matchesAnnotation(AnnotationExpr a, String name) {
            String actual = a.getNameAsString();
            return actual.equals(name) || actual.endsWith("." + name);
        }

        static AnnotationExpr classAnnotation(ClassOrInterfaceDeclaration cls, String simpleName) {
            for (AnnotationExpr a : cls.getAnnotations()) {
                if (a.getName().getIdentifier().equals(simpleName)) {
                    return a;
                }
            }
            return null;
        }

        /** 取数组注解的第一个字符串，如 @Api(tags = {"订单"}) */
        static String annotationArrayFirst(AnnotationExpr a, String name) {
            if (a instanceof NormalAnnotationExpr na) {
                for (MemberValuePair pair : na.getPairs()) {
                    if (pair.getNameAsString().equals(name)
                            && pair.getValue() instanceof ArrayInitializerExpr arr
                            && !arr.getValues().isEmpty()
                            && arr.getValues().get(0) instanceof StringLiteralExpr s) {
                        return s.asString();
                    }
                }
            }
            return null;
        }

        static boolean isText(String v) {
            return v != null && !v.isBlank();
        }

        /** JavaDoc 首句，去掉块标签与 HTML */
        static String javadocTitle(String raw) {
            String body = javadocBody(raw);
            if (body == null) {
                return null;
            }
            int cut = firstSentenceEnd(body);
            String text = stripInlineHtml(cut > 0 ? body.substring(0, cut) : body);
            return text.isEmpty() ? null : truncate(text, 120);
        }

        /** JavaDoc 首句之后的内容 */
        static String javadocRest(String raw) {
            String body = javadocBody(raw);
            if (body == null) {
                return null;
            }
            int cut = firstSentenceEnd(body);
            if (cut <= 0) {
                return null;
            }
            String text = stripInlineHtml(body.substring(cut));
            return text.isEmpty() ? null : truncate(text, 500);
        }

        /** 只留正文：去掉每行行首的星号，遇到 @param 等块标签就停止 */
        static String javadocBody(String raw) {
            if (raw == null) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            for (String line : raw.split("\\R")) {
                String t = line.trim().replaceFirst("^\\*+", "").trim();
                if (t.startsWith("@")) {
                    break;
                }
                if (!t.isEmpty()) {
                    sb.append(t).append(' ');
                }
            }
            String text = sb.toString().replaceAll("\\s+", " ").trim();
            return text.isEmpty() ? null : text;
        }

        static int firstSentenceEnd(String text) {
            int best = -1;
            for (String sep : new String[]{"。", "！", "？", ". "}) {
                int i = text.indexOf(sep);
                if (i < 0) {
                    continue;
                }
                int end = i + sep.length();
                if (best < 0 || end < best) {
                    best = end;
                }
            }
            return best;
        }

        static String stripInlineHtml(String text) {
            return text.replaceAll("<[^>]+>", "")
                    .replaceAll("\\{@\\w+\\s+([^}]*)}", "$1")
                    .trim();
        }

        static String truncate(String text, int max) {
            return text.length() > max ? text.substring(0, max) + "…" : text;
        }

        /** 尽力推断字段类型，失败降级为 string + low，绝不猜 */
        TypeInfo inferType(Expression e) {
            return inferType(e, Collections.emptyMap());
        }

        TypeInfo inferType(Expression e, Map<String, String> varTypes) {
            if (e == null) {
                return UNKNOWN_TYPE;
            }
            if (e instanceof IntegerLiteralExpr) {
                return new TypeInfo("integer", "int32", "high");
            }
            if (e instanceof LongLiteralExpr) {
                return new TypeInfo("integer", "int64", "high");
            }
            if (e instanceof DoubleLiteralExpr) {
                return new TypeInfo("number", "double", "high");
            }
            if (e instanceof BooleanLiteralExpr) {
                return new TypeInfo("boolean", null, "high");
            }
            if (e instanceof StringLiteralExpr || e instanceof CharLiteralExpr) {
                return new TypeInfo("string", null, "high");
            }
            if (e instanceof EnclosedExpr en) {
                return inferType(en.getInner(), varTypes);
            }
            if (e instanceof CastExpr ce) {
                return fromJavaType(ce.getTypeAsString(), "medium");
            }
            if (e instanceof ObjectCreationExpr oce) {
                return fromJavaType(oce.getTypeAsString(), "medium");
            }
            if (e instanceof NameExpr ne) {
                String type = varTypes.get(ne.getNameAsString());
                return type == null ? UNKNOWN_TYPE : fromJavaType(type, "medium");
            }
            if (e instanceof ConditionalExpr cond) {
                TypeInfo left = inferType(cond.getThenExpr(), varTypes);
                return "high".equals(left.confidence()) ? left : UNKNOWN_TYPE;
            }
            if (e instanceof MethodCallExpr mc) {
                String n = mc.getNameAsString();
                if (n.equals("toString")) {
                    return new TypeInfo("string", null, "medium");
                }
                if (n.equals("size") || n.equals("length") || n.equals("intValue") || n.equals("hashCode")) {
                    return new TypeInfo("integer", "int32", "medium");
                }
                if (n.equals("doubleValue") || n.equals("floatValue")) {
                    return new TypeInfo("number", "double", "medium");
                }
                if (n.equals("booleanValue")) {
                    return new TypeInfo("boolean", null, "medium");
                }
                return UNKNOWN_TYPE;
            }
            if (e instanceof BinaryExpr be) {
                if (be.getOperator() == BinaryExpr.Operator.PLUS
                        && (be.getLeft() instanceof StringLiteralExpr || be.getRight() instanceof StringLiteralExpr)) {
                    return new TypeInfo("string", null, "medium");
                }
                TypeInfo left = inferType(be.getLeft(), varTypes);
                return "high".equals(left.confidence()) ? left : UNKNOWN_TYPE;
            }
            return UNKNOWN_TYPE;
        }

        static final TypeInfo UNKNOWN_TYPE = new TypeInfo("string", null, "low");

        static TypeInfo fromJavaType(String rawType, String confidence) {
            String t = rawType == null ? "" : rawType.replaceAll("<.*>", "").trim();
            switch (t) {
                case "int", "Integer", "short", "Short", "byte", "Byte":
                    return new TypeInfo("integer", "int32", confidence);
                case "long", "Long":
                    return new TypeInfo("integer", "int64", confidence);
                case "double", "Double", "float", "Float", "BigDecimal", "Number":
                    return new TypeInfo("number", "double", confidence);
                case "boolean", "Boolean":
                    return new TypeInfo("boolean", null, confidence);
                case "String", "CharSequence", "char", "Character":
                    return new TypeInfo("string", null, confidence);
                case "LocalDate", "Date":
                    return new TypeInfo("string", "date", confidence);
                case "LocalDateTime", "Instant", "Timestamp", "ZonedDateTime":
                    return new TypeInfo("string", "date-time", confidence);
                case "List", "Set", "Collection", "ArrayList", "LinkedList", "HashSet":
                    return new TypeInfo("array", null, confidence);
                case "Map", "HashMap", "LinkedHashMap", "TreeMap":
                    return new TypeInfo("object", null, confidence);
                default:
                    return new TypeInfo("object", null, "low");
            }
        }

        // ---------- 接口路径前缀 ----------

        static final List<String> CONFIG_NAMES = List.of(
                "application.properties", "application.yml", "application.yaml",
                "bootstrap.properties", "bootstrap.yml", "bootstrap.yaml");

        static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}]+)}");

        /** 读取项目 application / bootstrap 配置，计算 context-path + servlet-path 前缀 */
        void loadEndpointPrefix() {
            Path root = null;
            if (!args.resolveDirs.isEmpty()) {
                Path first = args.resolveDirs.get(0);
                root = Files.isDirectory(first) ? first : first.getParent();
            }
            if (root != null) {
                for (Path file : configFiles(root)) {
                    if (file.getFileName().toString().endsWith(".properties")) {
                        parseProperties(file, projectProperties);
                    } else {
                        parseYaml(file, projectProperties);
                    }
                }
            }
            String context = firstNonBlank(
                    resolveValue(projectProperties.get("server.servlet.context-path")),
                    resolveValue(projectProperties.get("server.context-path")));
            String servlet = resolveValue(projectProperties.get("spring.mvc.servlet.path"));
            if ("/".equals(context)) {
                context = "";
            }
            if ("/".equals(servlet)) {
                servlet = "";
            }
            endpointPrefix = context.isEmpty() && servlet.isEmpty() ? "" : joinPath(context, servlet);
        }

        /** 常见位置：根目录、src/main/resources、各模块的 src/main/resources */
        static List<Path> configFiles(Path root) {
            List<Path> out = new ArrayList<>();
            addConfigs(out, root);
            addConfigs(out, root.resolve("src/main/resources"));
            addConfigs(out, root.resolve("src/main/resources/config"));
            if (Files.isDirectory(root)) {
                try (Stream<Path> dirs = Files.list(root)) {
                    dirs.filter(Files::isDirectory)
                            .filter(d -> !isIgnored(d))
                            .sorted()
                            .forEach(d -> {
                                addConfigs(out, d);
                                addConfigs(out, d.resolve("src/main/resources"));
                                addConfigs(out, d.resolve("src/main/resources/config"));
                            });
                } catch (IOException ignored) {
                    // 目录不可读时按无前缀处理
                }
            }
            return out;
        }

        static void addConfigs(List<Path> out, Path dir) {
            for (String name : CONFIG_NAMES) {
                Path file = dir.resolve(name);
                if (Files.isRegularFile(file) && !out.contains(file)) {
                    out.add(file);
                }
            }
        }

        static void parseProperties(Path file, Map<String, String> out) {
            try {
                for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                    String line = stripBom(raw).trim();
                    if (line.isEmpty() || line.startsWith("#") || line.startsWith("!")) {
                        continue;
                    }
                    int sep = -1;
                    for (int i = 0; i < line.length(); i++) {
                        char c = line.charAt(i);
                        if (c == '=' || c == ':') {
                            sep = i;
                            break;
                        }
                    }
                    if (sep <= 0) {
                        continue;
                    }
                    String key = line.substring(0, sep).trim();
                    String value = line.substring(sep + 1).trim();
                    if (!key.isEmpty() && !value.isEmpty()) {
                        out.putIfAbsent(key, unquoteConfig(value));
                    }
                }
            } catch (IOException ignored) {
                // 单个配置文件读取失败不影响扫描
            }
        }

        /** 轻量 YAML 解析：按缩进还原 server.servlet.context-path 这类嵌套键，不引入额外依赖 */
        static void parseYaml(Path file, Map<String, String> out) {
            List<String> keys = new ArrayList<>();
            List<Integer> indents = new ArrayList<>();
            try {
                for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                    String line = stripBom(raw).replace('\t', ' ');
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                        continue;
                    }
                    if (trimmed.equals("---")) {
                        keys.clear();
                        indents.clear();
                        continue;
                    }
                    if (trimmed.startsWith("- ")) {
                        continue;
                    }
                    int indent = 0;
                    while (indent < line.length() && line.charAt(indent) == ' ') {
                        indent++;
                    }
                    String content = stripComment(line.substring(indent).trim());
                    int colon = content.indexOf(':');
                    if (colon <= 0) {
                        continue;
                    }
                    String key = unquoteConfig(content.substring(0, colon).trim());
                    String value = content.substring(colon + 1).trim();
                    while (!indents.isEmpty() && indents.get(indents.size() - 1) >= indent) {
                        indents.remove(indents.size() - 1);
                        keys.remove(keys.size() - 1);
                    }
                    keys.add(key);
                    indents.add(indent);
                    if (!value.isEmpty()) {
                        out.putIfAbsent(String.join(".", keys), unquoteConfig(value));
                    }
                }
            } catch (IOException ignored) {
                // 单个配置文件读取失败不影响扫描
            }
        }

        /** 去掉行尾注释，跳过引号内的 # */
        static String stripComment(String text) {
            boolean single = false;
            boolean dbl = false;
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '\'' && !dbl) {
                    single = !single;
                } else if (c == '"' && !single) {
                    dbl = !dbl;
                } else if (c == '#' && !single && !dbl
                        && (i == 0 || Character.isWhitespace(text.charAt(i - 1)))) {
                    return text.substring(0, i).trim();
                }
            }
            return text;
        }

        static String stripBom(String text) {
            return !text.isEmpty() && text.charAt(0) == '\uFEFF' ? text.substring(1) : text;
        }

        static String unquoteConfig(String value) {
            String text = value.trim();
            if (text.length() >= 2) {
                char first = text.charAt(0);
                char last = text.charAt(text.length() - 1);
                if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                    return text.substring(1, text.length() - 1);
                }
            }
            return text;
        }

        /** 解析 ${key} / ${key:default} 占位符，最多递归 5 层，未定义的保持原样 */
        String resolveValue(String raw) {
            return resolveValue(projectProperties, raw, 0);
        }

        static String resolveValue(Map<String, String> props, String raw, int depth) {
            if (raw == null || raw.isEmpty() || depth > 5) {
                return raw == null ? "" : raw;
            }
            Matcher matcher = PLACEHOLDER.matcher(raw);
            StringBuilder sb = new StringBuilder();
            boolean changed = false;
            while (matcher.find()) {
                String expr = matcher.group(1);
                String key = expr;
                String fallback = "";
                int colon = expr.indexOf(':');
                if (colon >= 0) {
                    key = expr.substring(0, colon);
                    fallback = expr.substring(colon + 1);
                }
                String replacement = props.get(key.trim());
                if (replacement == null || replacement.isBlank()) {
                    replacement = fallback;
                }
                if (replacement == null || replacement.isEmpty()) {
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group()));
                } else {
                    changed = true;
                    matcher.appendReplacement(sb,
                            Matcher.quoteReplacement(resolveValue(props, replacement, depth + 1)));
                }
            }
            matcher.appendTail(sb);
            return changed ? sb.toString().trim() : raw.trim();
        }

        static String firstNonBlank(String... values) {
            for (String value : values) {
                if (value != null && !value.isBlank()) {
                    return value;
                }
            }
            return "";
        }

        static String classBasePath(ClassOrInterfaceDeclaration cls) {
            AnnotationExpr a = cls.getAnnotations().stream()
                    .filter(x -> x.getName().getIdentifier().equals("RequestMapping"))
                    .findFirst()
                    .orElse(null);
            return a == null ? "" : pathOf(a);
        }

        static String methodPath(AnnotationExpr a) {
            String p = pathOf(a);
            return p;
        }

        static String pathOf(AnnotationExpr a) {
            if (a instanceof SingleMemberAnnotationExpr sm) {
                return literalPath(sm.getMemberValue());
            }
            if (a instanceof NormalAnnotationExpr na) {
                for (MemberValuePair pair : na.getPairs()) {
                    if (pair.getNameAsString().equals("value") || pair.getNameAsString().equals("path")) {
                        return literalPath(pair.getValue());
                    }
                }
            }
            return "";
        }

        static String literalPath(Expression e) {
            if (e instanceof StringLiteralExpr s) {
                return s.asString();
            }
            if (e instanceof ArrayInitializerExpr arr && !arr.getValues().isEmpty()) {
                Expression first = arr.getValues().get(0);
                return first instanceof StringLiteralExpr s ? s.asString() : "";
            }
            return "";
        }

        static String joinPath(String base, String sub) {
            String b = base == null ? "" : base.trim();
            String s = sub == null ? "" : sub.trim();
            if (!b.isEmpty() && !b.startsWith("/")) {
                b = "/" + b;
            }
            if (!s.isEmpty() && !s.startsWith("/")) {
                s = "/" + s;
            }
            String joined = (b + s);
            return joined.isEmpty() ? "/" : joined.replaceAll("//+", "/");
        }

        static String shortId(String id) {
            if (id == null) {
                return "";
            }
            int dot = id.lastIndexOf('.');
            int hash = id.lastIndexOf('#');
            int cut = Math.max(dot, hash);
            return cut >= 0 ? id.substring(cut + 1) : id;
        }

        static int lineOf(Node n) {
            return n.getBegin().map(p -> p.line).orElse(0);
        }

        static boolean isIgnored(Path p) {
            String s = p.toString().replace('\\', '/');
            return s.contains("/target/") || s.contains("/build/") || s.contains("/out/")
                    || s.contains("/.git/") || s.contains("/src/test/") || s.contains("/node_modules/");
        }

        String rel(Path p) {
            Path abs = p.toAbsolutePath();
            for (Path root : args.resolveDirs) {
                try {
                    return root.toAbsolutePath().relativize(abs).toString().replace('\\', '/');
                } catch (RuntimeException ignored) {
                    // 不同盘符时尝试下一个根目录
                }
            }
            return p.toString().replace('\\', '/');
        }

        static String brief(Exception e) {
            String m = e.getMessage();
            if (m == null) {
                return e.getClass().getSimpleName();
            }
            int nl = m.indexOf('\n');
            return nl > 0 ? m.substring(0, nl) : m;
        }
    }

    // ==================== 输出 ====================

    static final class Reporter {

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
                Files.writeString(outDir.resolve("mappeek-report.md"), buildReport(r), StandardCharsets.UTF_8);
                Files.writeString(outDir.resolve("mappeek-fields.csv"), buildFieldsCsv(r), StandardCharsets.UTF_8);
                Files.writeString(outDir.resolve("mappeek-groundtruth.csv"), buildGroundTruth(r),
                        StandardCharsets.UTF_8);
            }
            Files.write(outDir.resolve("mappeek-edit.csv"),
                    ("\uFEFF" + buildEditCsv(r)).getBytes(StandardCharsets.UTF_8));
            Exporters.write(outDir, r, formats);
        }

        /** 供 IDE 页面编辑的字段清单，人工填写的说明、标题与增删会在下次扫描时回填 */
        String buildEditCsv(Report r) {
            StringBuilder sb = new StringBuilder(
                    "apiKey,direction,field,type,required,confidence,description,summary,deleted,rootArray,endpoint,endpointEdited\n");
            for (ApiModel a : r.apis) {
                if (a.mapIn) {
                    appendEditRows(sb, a, "request", a.requestFields, false, a.requestArrayDepth);
                    appendEditRows(sb, a, "request", a.deletedRequestFields, true, a.requestArrayDepth);
                }
                if (a.mapOut) {
                    appendEditRows(sb, a, "response", a.responseFields, false, a.responseArrayDepth);
                    appendEditRows(sb, a, "response", a.deletedResponseFields, true, a.responseArrayDepth);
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
                                   Map<String, FieldModel> fields, boolean deleted, int arrayDepth) {
            for (FieldModel f : fields.values()) {
                sb.append(csv(api.key)).append(',').append(direction).append(',')
                        .append(csv(f.name)).append(',').append(csv(f.type)).append(',')
                        .append(f.required).append(',').append(csv(f.confidence)).append(',')
                        .append(csv(f.description == null ? "" : f.description)).append(',')
                        .append(csv(api.summary == null ? "" : api.summary)).append(',')
                        .append(deleted).append(',').append(arrayDepth).append(',')
                        .append(csv(endpointOf(api))).append(',')
                        .append(api.endpointEdited).append('\n');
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
            sb.append("1. 打开 `mappeek-groundtruth.csv`，在 `expected` 列填写该接口真实存在的字段（用 `|` 分隔）\n");
            sb.append("2. 至少填 20 个涉及 Map 的接口\n");
            sb.append("3. 执行 `java -jar mappeek.jar --verify m0-out/mappeek-groundtruth.csv` 查看召回率与字段名错误率\n");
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
            Map<String, String> previous = new LinkedHashMap<>();
            if (Files.isRegularFile(gt)) {
                List<String> oldLines = Files.readAllLines(gt, StandardCharsets.UTF_8);
                for (int i = 1; i < oldLines.size(); i++) {
                    List<String> cols = parseCsvLine(oldLines.get(i));
                    if (cols.size() >= 4 && !cols.get(3).isBlank()) {
                        previous.put(cols.get(0), cols.get(3).trim());
                    }
                }
            }
            StringBuilder sb = new StringBuilder("apiKey,role,detected,expected\n");
            for (ApiModel a : r.apis) {
                List<String> names = new ArrayList<>(a.fields.keySet());
                Collections.sort(names);
                sb.append(csv(a.key)).append(',').append(csv(a.role)).append(',')
                        .append(csv(String.join("|", names))).append(',')
                        .append(csv(previous.getOrDefault(a.key, ""))).append('\n');
            }
            return sb.toString();
        }

        void verify(Path groundTruth) throws IOException {
            if (!Files.isRegularFile(groundTruth)) {
                System.out.println("错误: 找不到 " + groundTruth);
                return;
            }
            Files.createDirectories(outDir);
            List<String> lines = Files.readAllLines(groundTruth, StandardCharsets.UTF_8);
            int hit = 0;
            int expectedTotal = 0;
            int detectedTotal = 0;
            int wrong = 0;
            int unfilled = 0;
            StringBuilder detail = new StringBuilder();
            detail.append("# M0 校验结果\n\n");
            detail.append("| 接口 | 期望 | 命中 | 漏掉 | 多出 |\n|---|---|---|---|---|\n");

            for (int i = 1; i < lines.size(); i++) {
                List<String> cols = parseCsvLine(lines.get(i));
                if (cols.size() < 4) {
                    continue;
                }
                String apiKey = cols.get(0);
                String detectedRaw = cols.get(2);
                String expectedRaw = cols.get(3);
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
                detail.append("| `").append(apiKey).append("` | ").append(expected.size())
                        .append(" | ").append(hitSet.size())
                        .append(" | ").append(missing.isEmpty() ? "-" : String.join(", ", missing))
                        .append(" | ").append(extra.isEmpty() ? "-" : String.join(", ", extra))
                        .append(" |\n");
            }

            double recall = expectedTotal == 0 ? 0 : (hit * 100.0 / expectedTotal);
            double wrongRate = detectedTotal == 0 ? 0 : (wrong * 100.0 / detectedTotal);

            detail.append('\n');
            detail.append("## 结论\n\n");
            detail.append("- 已填写接口数：").append(lines.size() - 1 - unfilled).append("\n");
            detail.append("- 未填写接口数：").append(unfilled).append("\n");
            detail.append("- 召回率：").append(String.format("%.1f", recall)).append("%\n");
            detail.append("- 字段名错误率：").append(String.format("%.1f", wrongRate)).append("%\n\n");
            detail.append("判定：");
            if (recall >= 75 && wrongRate < 5) {
                detail.append("**达标，可以进入 M1**\n");
            } else if (recall < 60 || wrongRate >= 15) {
                detail.append("**不达标，按方案第 12 节放弃自动化**\n");
            } else {
                detail.append("**处于中间区间，建议只做 MyBatis 那部分**\n");
            }

            Files.writeString(outDir.resolve("mappeek-verify.md"), detail.toString(), StandardCharsets.UTF_8);
            System.out.println();
            System.out.println("==== M0 校验结果 ====");
            System.out.printf("召回率        : %.1f%%%n", recall);
            System.out.printf("字段名错误率  : %.1f%%%n", wrongRate);
            System.out.println("明细: " + outDir.resolve("mappeek-verify.md"));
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
            if (s == null) {
                return "";
            }
            if (s.contains(",") || s.contains("\"") || s.contains("\n")) {
                return "\"" + s.replace("\"", "\"\"") + "\"";
            }
            return s;
        }

        static List<String> parseCsvLine(String line) {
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
}
