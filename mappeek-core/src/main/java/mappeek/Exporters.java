package mappeek;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 把扫描结果导出成多种格式：给前端的 JSON、可导入文档工具的 OpenAPI、
 * 人类可读的 Markdown、以及带注释的 DTO 骨架。
 */
final class Exporters {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    /** 上次扫描的结构快照：--docs 模式据此重生成文档，不再解析源码 */
    static final String MODEL_FILE = "mappeek-model.json";

    /** 快照格式版本：字段语义变化时递增，旧版插件读到更高的版本会提示升级 */
    static final int SCHEMA_VERSION = 1;

    private Exporters() {
    }

    static void write(Path outDir, Report report, Set<String> formats) throws IOException {
        if (formats.contains("json")) {
            MapPeek.writeAtomic(outDir.resolve("mappeek-api.json"),
                    MAPPER.writeValueAsString(apiJson(report)));
        }
        if (formats.contains("openapi")) {
            MapPeek.writeAtomic(outDir.resolve("mappeek-openapi.json"),
                    MAPPER.writeValueAsString(openApi(report)));
        }
        if (formats.contains("md")) {
            MapPeek.writeAtomic(outDir.resolve("mappeek-api.md"), markdown(report));
        }
        if (formats.contains("dto")) {
            writeDtos(outDir, report);
        }
    }

    /** 扫描结束时保存结构快照，供「保存」在不再解析源码的前提下重生成文档 */
    static void writeModel(Path outDir, Report report) throws IOException {
        MapPeek.writeAtomic(outDir.resolve(MODEL_FILE), MAPPER.writeValueAsString(apiJson(report)));
    }

    /** --docs：读结构快照还原扫描结果，字段与说明随后由 mappeek-edit.csv 覆盖 */
    static Report readModel(Path outDir) throws IOException {
        Path file = outDir.resolve(MODEL_FILE);
        if (!Files.isRegularFile(file)) {
            throw new IOException("missing " + MODEL_FILE + ", run a scan first");
        }
        JsonNode root = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        int schema = root.path("schemaVersion").asInt(SCHEMA_VERSION);
        if (schema > SCHEMA_VERSION) {
            // 快照比当前核心新：仍然尽力按已知字段读取，同时提示升级，避免静默输出错结构
            System.out.println("警告: 结构快照版本 " + schema + " 高于当前工具支持的 "
                    + SCHEMA_VERSION + "，请升级 MapPeek 后再保存");
        }
        Report report = new Report();
        for (JsonNode node : root.path("apis")) {
            ApiModel api = new ApiModel();
            api.key = text(node, "key");
            api.tag = text(node, "tag");
            api.summary = text(node, "summary");
            api.tagDescription = text(node, "tagDescription");
            api.description = text(node, "description");
            api.httpMethod = text(node, "method");
            api.path = text(node, "path");
            api.file = MODEL_FILE;
            api.role = "map";
            JsonNode request = node.get("request");
            if (request != null) {
                api.mapIn = true;
                fillFields(request, api.requestFields);
                api.requestArrayDepth = request.path("rootArrayDepth").asInt(0);
            }
            JsonNode response = node.get("response");
            if (response != null) {
                api.mapOut = true;
                fillFields(response, api.responseFields);
                api.responseArrayDepth = response.path("rootArrayDepth").asInt(0);
            }
            report.apis.add(api);
        }
        return report;
    }

    private static void fillFields(JsonNode node, Map<String, FieldModel> out) {
        for (JsonNode item : node.path("fields")) {
            FieldModel field = new FieldModel();
            field.name = text(item, "name");
            field.type = text(item, "type");
            field.format = text(item, "format");
            field.required = item.path("required").asBoolean(false);
            field.description = text(item, "description");
            field.confidence = text(item, "confidence");
            field.origin = text(item, "origin");
            field.file = MODEL_FILE;
            out.put(field.name, field);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    // ==================== 前端 JSON ====================

    static ObjectNode apiJson(Report report) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("generatedAt", LocalDateTime.now().withNano(0).toString());
        root.put("tool", "mappeek");
        root.put("toolVersion", MapPeek.VERSION);
        root.put("schemaVersion", SCHEMA_VERSION);
        root.put("note", "字段类型为静态分析尽力推断，confidence=low 的字段需人工确认");
        ArrayNode apis = root.putArray("apis");
        for (ApiModel api : report.apis) {
            ObjectNode node = apis.addObject();
            node.put("key", api.key);
            node.put("tag", api.tag);
            node.put("summary", api.summary);
            if (api.tagDescription != null) {
                node.put("tagDescription", api.tagDescription);
            }
            if (api.description != null) {
                node.put("description", api.description);
            }
            node.put("method", api.httpMethod);
            node.put("path", api.path);
            node.put("source", api.file + ":" + api.line);
            if (api.mapIn) {
                ObjectNode request = fieldsNode(api.requestFields);
                request.put("rootArray", api.requestArrayDepth > 0);
                request.put("rootArrayDepth", api.requestArrayDepth);
                request.set("structure",
                        schemaWithRoot(api.requestFields.values(), api.requestArrayDepth));
                node.set("request", request);
            }
            if (api.mapOut) {
                ObjectNode response = fieldsNode(api.responseFields);
                response.put("rootArray", api.responseArrayDepth > 0);
                response.put("rootArrayDepth", api.responseArrayDepth);
                response.set("structure",
                        schemaWithRoot(api.responseFields.values(), api.responseArrayDepth));
                node.set("response", response);
            }
        }
        return root;
    }

    static ObjectNode fieldsNode(java.util.Map<String, FieldModel> fieldMap) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("count", fieldMap.size());
        ArrayNode fields = node.putArray("fields");
        for (FieldModel f : fieldMap.values()) {
            ObjectNode item = fields.addObject();
            item.put("name", f.name);
            item.put("type", f.type);
            if (f.format != null) {
                item.put("format", f.format);
            }
            item.put("required", f.required);
            if (f.description != null) {
                item.put("description", f.description);
            }
            item.put("confidence", f.confidence);
            item.put("origin", f.origin);
            item.put("source", f.file + ":" + f.line);
        }
        return node;
    }

    // ==================== OpenAPI 3 ====================

    static ObjectNode openApi(Report report) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("openapi", "3.0.3");
        ObjectNode info = root.putObject("info");
        info.put("title", "MapPeek 导出");
        info.put("version", "1.0.0");
        info.put("description", "由 MapPeek M0 从源码生成，字段类型为尽力推断，请人工确认");

        ArrayNode tagNodes = root.putArray("tags");
        Set<String> seenTags = new HashSet<>();
        for (ApiModel api : report.apis) {
            if (api.tag == null || !seenTags.add(api.tag)) {
                continue;
            }
            ObjectNode tag = tagNodes.addObject();
            tag.put("name", api.tag);
            if (api.tagDescription != null) {
                tag.put("description", api.tagDescription);
            }
        }
        if (tagNodes.isEmpty()) {
            root.remove("tags");
        }

        ObjectNode paths = root.putObject("paths");
        ObjectNode schemas = root.putObject("components").putObject("schemas");
        Set<String> usedOperationIds = new HashSet<>();

        for (ApiModel api : report.apis) {
            String simple = simpleClassName(api.key);
            String methodName = methodNameOf(api.key);
            String base = simple + capital(methodName);

            ObjectNode pathNode = paths.has(api.path)
                    ? (ObjectNode) paths.get(api.path)
                    : paths.putObject(api.path);
            ObjectNode operation = pathNode.putObject(api.httpMethod.toLowerCase(Locale.ROOT));
            operation.put("operationId",
                    unique(usedOperationIds, lowerFirst(simple) + capital(methodName)));
            operation.put("summary", api.summary == null ? api.key : api.summary);
            if (api.description != null) {
                operation.put("description", api.description);
            }
            if (api.tag != null) {
                operation.putArray("tags").add(api.tag);
            }
            operation.put("x-source", api.file + ":" + api.line);

            if (api.mapIn) {
                boolean bodyMethod = !("GET".equals(api.httpMethod) || "DELETE".equals(api.httpMethod)
                        || "HEAD".equals(api.httpMethod));
                if (bodyMethod) {
                    String schemaName = base + "Request";
                    schemas.set(schemaName,
                            schemaWithRoot(api.requestFields.values(), api.requestArrayDepth));
                    ObjectNode body = operation.putObject("requestBody");
                    body.put("required", true);
                    body.putObject("content").putObject("application/json")
                            .set("schema", ref(schemaName));
                } else {
                    ArrayNode parameters = operation.putArray("parameters");
                    for (FieldModel f : api.requestFields.values()) {
                        if (f.name.contains("*")) {
                            continue;
                        }
                        ObjectNode p = parameters.addObject();
                        p.put("name", f.name);
                        p.put("in", "query");
                        p.put("required", f.required);
                        if (f.description != null) {
                            p.put("description", f.description);
                        }
                        ObjectNode ps = p.putObject("schema");
                        ps.put("type", f.type == null ? "string" : f.type);
                        if (f.format != null) {
                            ps.put("format", f.format);
                        }
                    }
                }
            }

            ObjectNode responses = operation.putObject("responses");
            ObjectNode ok = responses.putObject("200");
            ok.put("description", "OK");
            if (api.mapOut) {
                String schemaName = base + "Response";
                schemas.set(schemaName,
                        schemaWithRoot(api.responseFields.values(), api.responseArrayDepth));
                ok.putObject("content").putObject("application/json")
                        .set("schema", ref(schemaName));
            }
        }
        return root;
    }

    static ObjectNode ref(String schemaName) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("$ref", "#/components/schemas/" + schemaName);
        return node;
    }

    static final class SchemaNode {
        String type;
        String format;
        String description;
        String confidence;
        String origin;
        int arrayDepth;
        LinkedHashMap<String, SchemaNode> children = new LinkedHashMap<>();
        SchemaNode wildcard;
    }

    static ObjectNode schema(Collection<FieldModel> fields) {
        return schemaWithRoot(fields, 0);
    }

    /** rootDepth>0 时把对象 Schema 包成 N 层 type=array，用于 List<DTO> / List<List<DTO>> */
    static ObjectNode schemaWithRoot(Collection<FieldModel> fields, int rootDepth) {
        SchemaNode root = new SchemaNode();
        for (FieldModel f : fields) {
            SchemaNode current = root;
            String[] parts = f.name.split("\\.");
            for (int i = 0; i < parts.length; i++) {
                String segment = parts[i];
                int depth = 0;
                while (segment.endsWith("[]")) {
                    depth++;
                    segment = segment.substring(0, segment.length() - 2);
                }
                boolean leaf = i == parts.length - 1;
                if ("*".equals(segment)) {
                    if (current.wildcard == null) {
                        current.wildcard = new SchemaNode();
                    }
                    current.wildcard.arrayDepth = Math.max(current.wildcard.arrayDepth, depth);
                    if (leaf) {
                        applyInfo(current.wildcard, f);
                    }
                    current = current.wildcard;
                } else {
                    SchemaNode child = current.children.computeIfAbsent(
                            segment, k -> new SchemaNode());
                    child.arrayDepth = Math.max(child.arrayDepth, depth);
                    if (leaf) {
                        applyInfo(child, f);
                    }
                    current = child;
                }
            }
        }
        ObjectNode node = emitSchemaNode(root);
        ObjectNode current = node;
        for (int i = 0; i < rootDepth; i++) {
            ObjectNode array = MAPPER.createObjectNode();
            array.put("type", "array");
            array.set("items", current);
            current = array;
        }
        return current;
    }

    static void applyInfo(SchemaNode node, FieldModel f) {
        if (f.type != null) {
            node.type = f.type;
        }
        if (f.format != null) {
            node.format = f.format;
        }
        if (f.description != null) {
            node.description = f.description;
        }
        node.confidence = f.confidence;
        node.origin = f.origin;
    }

    static ObjectNode emitSchemaNode(SchemaNode node) {
        boolean hasChildren = !node.children.isEmpty() || node.wildcard != null;
        // 与 IDE 预览共用同一套结构规则，避免“预览是数组、导出成对象”这类不一致
        String type = SchemaRules.resolveType(hasChildren, node.arrayDepth, node.type);
        SchemaNode body = node;
        ObjectNode object = MAPPER.createObjectNode();
        object.put("type", type);
        if (body.format != null) {
            object.put("format", body.format);
        }
        if (body.description != null) {
            object.put("description", body.description);
        }
        if (!body.children.isEmpty()) {
            ObjectNode properties = object.putObject("properties");
            for (Map.Entry<String, SchemaNode> e : body.children.entrySet()) {
                properties.set(e.getKey(), emitSchemaNode(e.getValue()));
            }
        } else if ("object".equals(type)) {
            object.putObject("properties");
        } else if ("array".equals(type)) {
            // 元素类型未知，与 IDE 预览保持一致，按字符串数组输出
            object.putObject("items").put("type", "string");
        }
        if (body.wildcard != null) {
            object.set("additionalProperties", emitSchemaNode(body.wildcard));
        }
        if (body.confidence != null) {
            object.put("x-confidence", body.confidence);
        }
        if (body.origin != null) {
            object.put("x-origin", body.origin);
        }
        ObjectNode current = object;
        for (int i = 0; i < body.arrayDepth; i++) {
            ObjectNode array = MAPPER.createObjectNode();
            array.put("type", "array");
            array.set("items", current);
            current = array;
        }
        return current;
    }

    // ==================== Markdown ====================

    static String markdown(Report report) {
        StringBuilder sb = new StringBuilder();
        sb.append("# 接口字段文档\n\n");
        sb.append("> 由 MapPeek M0 从源码自动生成。类型为静态推断，置信度 low 的字段请人工核对。\n\n");
        for (ApiModel api : report.apis) {
            sb.append("## ").append(api.httpMethod).append(" `").append(api.path).append("`");
            if (api.summary != null) {
                sb.append(" — ").append(api.summary);
            }
            sb.append("\n\n");
            if (api.description != null) {
                sb.append(api.description).append("\n\n");
            }
            sb.append("来源：`").append(api.file).append(":").append(api.line).append("`\n\n");
            if (api.mapIn) {
                sb.append("### 入参\n\n");
                if (api.requestArrayDepth > 0) {
                    sb.append("> 顶层为").append(arrayLabel(api.requestArrayDepth))
                            .append("，以下为元素字段。\n\n");
                }
                appendTable(sb, api.requestFields);
            }
            if (api.mapOut) {
                sb.append("### 出参\n\n");
                if (api.responseArrayDepth > 0) {
                    sb.append("> 顶层为").append(arrayLabel(api.responseArrayDepth))
                            .append("，以下为元素字段。\n\n");
                }
                appendTable(sb, api.responseFields);
            }
        }
        return sb.toString();
    }

    static String arrayLabel(int depth) {
        if (depth <= 1) {
            return "数组";
        }
        StringBuilder sb = new StringBuilder(depth).append(" 层嵌套数组");
        return sb.toString();
    }

    static void appendTable(StringBuilder sb, java.util.Map<String, FieldModel> fieldMap) {
        if (fieldMap.isEmpty()) {
            sb.append("暂未识别到字段。\n\n");
            return;
        }
        sb.append("| 字段 | 类型 | 必填 | 说明 | 置信度 |\n|---|---|---|---|---|\n");
        for (FieldModel f : fieldMap.values()) {
            sb.append("| `").append(f.name).append("` | ").append(typeLabel(f)).append(" | ")
                    .append(f.required ? "是" : "否").append(" | ")
                    .append(f.description == null ? "-" : f.description.replace("|", "\\|")).append(" | ")
                    .append(f.confidence).append(" |\n");
        }
        sb.append('\n');
    }

    static String typeLabel(FieldModel f) {
        if (f.format != null) {
            return f.type + "(" + f.format + ")";
        }
        return f.type == null ? "string" : f.type;
    }

    // ==================== DTO 骨架 ====================

    static final class Node {
        String name;
        String type = "object";
        String format;
        String description;
        String confidence;
        boolean array;
        LinkedHashMap<String, Node> children = new LinkedHashMap<>();
    }

    static void writeDtos(Path outDir, Report report) throws IOException {
        Path dir = outDir.resolve("dto");
        Files.createDirectories(dir);
        Set<String> used = new HashSet<>();
        for (ApiModel api : report.apis) {
            String simple = simpleClassName(api.key);
            String method = capital(methodNameOf(api.key));
            if (api.mapIn) {
                emitDto(dir, used, simple + method + "Request", api, "入参", api.requestFields.values());
            }
            if (api.mapOut) {
                emitDto(dir, used, simple + method + "Response", api, "出参", api.responseFields.values());
            }
        }
    }

    static void emitDto(Path dir, Set<String> used, String baseName, ApiModel api,
                        String roleLabel, Collection<FieldModel> fields) throws IOException {
        String className = baseName;
        int suffix = 2;
        while (!used.add(className)) {
            className = baseName + suffix++;
        }
        Node root = tree(fields);
        StringBuilder sb = new StringBuilder();
        sb.append("package mappeek.generated;\n\n");
        sb.append("import java.math.BigDecimal;\n");
        sb.append("import java.util.List;\n\n");
        sb.append("/**\n");
        sb.append(" * ").append(escapeDoc(api.summary == null ? api.key : api.summary))
                .append(" ").append(roleLabel).append("\n");
        sb.append(" * 来源：").append(escapeDoc(api.key)).append("\n");
        sb.append(" * 自动生成，字段类型为尽力推断，请人工确认\n");
        sb.append(" */\n");
        sb.append("public class ").append(className).append(" {\n\n");
        emitFields(sb, root, "    ");
        sb.append("}\n");
        Files.createDirectories(dir);
        MapPeek.writeAtomic(dir.resolve(className + ".java"), sb.toString());
    }

    static Node tree(Collection<FieldModel> fields) {
        Node root = new Node();
        root.name = "Root";
        for (FieldModel f : fields) {
            String[] parts = f.name.split("\\.");
            Node current = root;
            for (int i = 0; i < parts.length; i++) {
                String segment = parts[i];
                boolean array = segment.endsWith("[]");
                String name = array ? segment.substring(0, segment.length() - 2) : segment;
                while (name.endsWith("[]")) {
                    name = name.substring(0, name.length() - 2);
                }
                if ("*".equals(name)) {
                    break; // 动态 key 无法生成 Java 字段
                }
                Node child = current.children.computeIfAbsent(name, k -> {
                    Node n = new Node();
                    n.name = k;
                    return n;
                });
                if (array) {
                    child.array = true;
                }
                if (i == parts.length - 1) {
                    child.type = f.type;
                    child.format = f.format;
                    child.description = f.description;
                    child.confidence = f.confidence;
                }
                current = child;
            }
        }
        markObjects(root);
        return root;
    }

    static void markObjects(Node node) {
        for (Node child : node.children.values()) {
            if (!child.children.isEmpty()) {
                child.type = child.array ? "array" : "object";
            }
            markObjects(child);
        }
    }

    static void emitFields(StringBuilder sb, Node parent, String indent) {
        for (Node n : parent.children.values()) {
            if (n.description != null || "low".equals(n.confidence)) {
                sb.append(indent).append("/**\n");
                if (n.description != null) {
                    sb.append(indent).append(" * ").append(escapeDoc(n.description)).append("\n");
                }
                if ("low".equals(n.confidence)) {
                    sb.append(indent).append(" * 类型自动推断失败，待确认\n");
                }
                sb.append(indent).append(" */\n");
            }
            sb.append(indent).append("private ").append(javaType(n)).append(" ")
                    .append(javaName(n.name)).append(";\n\n");
        }
        for (Node n : parent.children.values()) {
            if (n.children.isEmpty()) {
                continue;
            }
            sb.append(indent).append("public static class ").append(capital(javaName(n.name))).append(" {\n\n");
            emitFields(sb, n, indent + "    ");
            sb.append(indent).append("}\n\n");
        }
    }

    static String javaType(Node n) {
        if (!n.children.isEmpty()) {
            return n.array ? "List<" + capital(javaName(n.name)) + ">" : capital(javaName(n.name));
        }
        if (n.array) {
            return "List<Object>";
        }
        if ("low".equals(n.confidence)) {
            return "Object";
        }
        String type = n.type == null ? "string" : n.type;
        switch (type) {
            case "integer":
                return "int64".equals(n.format) ? "Long" : "Integer";
            case "number":
                return "BigDecimal";
            case "boolean":
                return "Boolean";
            case "array":
                return "List<Object>";
            case "string":
                return "String";
            default:
                return "Object";
        }
    }

    // ==================== 工具 ====================

    static String simpleClassName(String apiKey) {
        int hash = apiKey.indexOf('#');
        String left = hash >= 0 ? apiKey.substring(0, hash) : apiKey;
        int dot = left.lastIndexOf('.');
        return dot >= 0 ? left.substring(dot + 1) : left;
    }

    static String methodNameOf(String apiKey) {
        int hash = apiKey.indexOf('#');
        return hash >= 0 ? apiKey.substring(hash + 1) : apiKey;
    }

    static String capital(String s) {
        if (s == null || s.isEmpty()) {
            return "Value";
        }
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    static String lowerFirst(String s) {
        if (s == null || s.isEmpty()) {
            return "api";
        }
        return Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    static String javaName(String raw) {
        StringBuilder sb = new StringBuilder();
        boolean upperNext = false;
        for (char c : raw.toCharArray()) {
            if (Character.isLetterOrDigit(c) || c == '_') {
                if (upperNext) {
                    sb.append(Character.toUpperCase(c));
                    upperNext = false;
                } else {
                    sb.append(c);
                }
            } else {
                upperNext = true;
            }
        }
        if (sb.length() == 0) {
            return "field";
        }
        if (Character.isDigit(sb.charAt(0))) {
            sb.insert(0, '_');
        }
        return sb.toString();
    }

    static String escapeDoc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("*/", "* /").replace('\n', ' ').replace('\r', ' ');
    }

    static String unique(Set<String> used, String candidate) {
        String name = candidate;
        int suffix = 2;
        while (!used.add(name)) {
            name = candidate + suffix++;
        }
        return name;
    }
}
