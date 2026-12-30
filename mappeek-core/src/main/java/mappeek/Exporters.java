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
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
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
        annotateLossyParams(report);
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
        annotateLossyParams(report);
        MapPeek.writeAtomic(outDir.resolve(MODEL_FILE), MAPPER.writeValueAsString(apiJson(report)));
    }

    /**
     * GET/HEAD/OPTIONS/DELETE 没有请求体，非标量字段既进不了 query 也进不了 body，
     * 导出时会自然丢掉；必须留下提示，避免前端以为字段齐全。
     */
    static void annotateLossyParams(Report report) {
        for (ApiModel api : report.apis) {
            if (!api.mapIn || api.effectiveHttpMethods().stream().anyMatch(Exporters::isBodyMethod)) {
                continue;
            }
            for (FieldModel f : api.requestFields.values()) {
                if (isSimpleParam(f) || "path".equals(f.paramIn) || "body".equals(f.paramIn)
                        || "form".equals(f.paramIn) || "file".equals(f.paramIn)) {
                    continue;
                }
                String note = "参数 " + f.name + " 不是标量，未导出为 query 参数，需人工确认";
                if (!api.notes.contains(note)) {
                    api.notes.add(note);
                }
            }
        }
    }

    /** --docs：读结构快照还原扫描结果，字段与说明随后由 mappeek-edit.csv 覆盖 */
    static Report readModel(Path outDir) throws IOException {
        Path file = outDir.resolve(MODEL_FILE);
        if (!Files.isRegularFile(file)) {
            throw new IOException("missing " + MODEL_FILE + ", run a scan first");
        }
        // 快照可能被第三方 IDE 插件重写并带上 BOM，先剥掉再解析
        JsonNode root = MAPPER.readTree(
                MapPeek.stripBom(Files.readString(file, StandardCharsets.UTF_8)));
        int schema = root.path("schemaVersion").asInt(SCHEMA_VERSION);
        if (schema > SCHEMA_VERSION) {
            // 快照比当前核心新：仍然尽力按已知字段读取，同时提示升级，避免静默输出错结构
            System.err.println("警告: 结构快照版本 " + schema + " 高于当前工具支持的 "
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
            JsonNode notes = node.get("notes");
            if (notes != null && notes.isArray()) {
                for (JsonNode note : notes) {
                    String value = note.asText("");
                    if (!value.isBlank()) {
                        api.notes.add(value);
                    }
                }
            }
            api.httpMethod = text(node, "method");
            JsonNode methods = node.get("methods");
            if (methods != null && methods.isArray()) {
                for (JsonNode method : methods) {
                    String value = method.asText("");
                    if (!value.isBlank()) {
                        api.httpMethods.add(value);
                    }
                }
            }
            api.path = text(node, "path");
            JsonNode extraPaths = node.get("extraPaths");
            if (extraPaths != null && extraPaths.isArray()) {
                for (JsonNode extra : extraPaths) {
                    String value = extra.asText("");
                    if (!value.isBlank() && !value.equals(api.path)) {
                        api.extraPaths.add(value);
                    }
                }
            }
            // 人工改过端点、映射条件都要从快照恢复：保存后冲突诊断与人工值不能丢
            api.endpointEdited = node.path("endpointEdited").asBoolean(false);
            String conditions = node.path("mappingConditions").asText("");
            if (!conditions.isBlank()) {
                api.mappingConditions = conditions;
            }
            // 快照里带上源码位置，保存后重生成的文档仍能指回真实文件，而不是 mappeek-model.json:0
            String[] source = splitSource(text(node, "source"));
            api.file = source == null ? MODEL_FILE : source[0];
            api.line = source == null ? 0 : parseLine(source[1]);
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
            field.paramIn = text(item, "in");
            String[] source = splitSource(text(item, "source"));
            field.file = source == null ? MODEL_FILE : source[0];
            field.line = source == null ? 0 : parseLine(source[1]);
            out.put(field.name, field);
        }
    }

    /** 拆分 "文件:行号"；文件路径本身可能带盘符冒号，按最后一个冒号切分 */
    private static String[] splitSource(String source) {
        if (source == null || source.isBlank()) {
            return null;
        }
        int colon = source.lastIndexOf(':');
        if (colon <= 0) {
            return null;
        }
        return new String[]{source.substring(0, colon), source.substring(colon + 1)};
    }

    private static int parseLine(String raw) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            return 0;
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
        ArrayNode conflicts = root.putArray("endpointConflicts");
        for (String conflict : report.endpointConflicts) {
            conflicts.add(conflict);
        }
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
            if (!api.notes.isEmpty()) {
                // 扫描提示（深度截断、SQL 解析不完整等）随接口一起导出，前端无需再读 report
                ArrayNode notes = node.putArray("notes");
                for (String note : api.notes) {
                    notes.add(note);
                }
            }
            node.put("method", api.httpMethod);
            ArrayNode methodsNode = node.putArray("methods");
            for (String method : api.effectiveHttpMethods()) {
                methodsNode.add(method);
            }
            node.put("path", api.path);
            // 人工改过端点、映射条件都写进快照：保存（--docs）后冲突诊断与人工值不能丢
            node.put("endpointEdited", api.endpointEdited);
            if (api.mappingConditions != null && !api.mappingConditions.isBlank()) {
                node.put("mappingConditions", api.mappingConditions);
            }
            if (!api.extraPaths.isEmpty()) {
                // 多路径 Mapping 的其余路径：保存（--docs）后仍要能导出全部路径
                ArrayNode extraNode = node.putArray("extraPaths");
                for (String extra : api.extraPaths) {
                    extraNode.add(extra);
                }
            }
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
            if (f.paramIn != null) {
                item.put("in", f.paramIn);
            }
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
        // 同名重载接口必须各自成 schema，否则后写的会覆盖前者的字段
        Set<String> usedSchemaNames = new HashSet<>();

        for (ApiModel api : report.apis) {
            String simple = simpleClassName(api.key);
            String methodName = methodNameOf(api.key);
            String base = simple + capital(methodName);
            String requestSchemaName = null;
            String responseSchemaName = null;

            List<String> httpMethods = api.effectiveHttpMethods();
            // 一个方法可能声明多个路径（数组写法），逐个路径生成 operation，不能只导出第一个
            for (String declaredPath : api.allPaths()) {
                String apiPath = openApiPath(declaredPath);
                ObjectNode pathNode = paths.has(apiPath)
                        ? (ObjectNode) paths.get(apiPath)
                        : paths.putObject(apiPath);
                Set<String> pathVars = pathVariables(apiPath);
                for (String declared : httpMethods) {
                    String http = openApiMethod(declared);
                    ObjectNode operation = pathNode.putObject(http);
                    String operationBase = lowerFirst(simple) + capital(methodName);
                    if (httpMethods.size() > 1) {
                        operationBase += capital(http);
                    }
                    operation.put("operationId", unique(usedOperationIds, operationBase));
                    operation.put("summary", api.summary == null ? api.key : api.summary);
                    if (api.description != null) {
                        operation.put("description", api.description);
                    }
                    if (api.tag != null) {
                        operation.putArray("tags").add(api.tag);
                    }
                    operation.put("x-source", api.file + ":" + api.line);

                    ArrayNode parameters = null;
                    // 路径模板里的 {var} 必须声明成 in=path 且 required=true，否则 OpenAPI 校验不通过
                    if (!pathVars.isEmpty()) {
                        parameters = operation.putArray("parameters");
                        emitPathParams(parameters, api, pathVars);
                    }

                    if (api.mapIn) {
                        boolean bodyMethod = !("get".equals(http) || "delete".equals(http)
                                || "head".equals(http) || "options".equals(http));
                        List<FieldModel> bodyFields = new ArrayList<>();
                        List<FieldModel> queryFields = new ArrayList<>();
                        List<FieldModel> headerFields = new ArrayList<>();
                        List<FieldModel> cookieFields = new ArrayList<>();
                        for (FieldModel f : api.requestFields.values()) {
                            if (pathVars.contains(f.name) || "path".equals(f.paramIn)) {
                                continue; // 路径变量统一按路径模板声明
                            }
                            // 请求头 / Cookie 与 HTTP 方法无关，始终按 in=header / in=cookie 输出
                            if ("header".equals(f.paramIn)) {
                                if (isSimpleParam(f)) {
                                    headerFields.add(f);
                                }
                                continue;
                            }
                            if ("cookie".equals(f.paramIn)) {
                                if (isSimpleParam(f)) {
                                    cookieFields.add(f);
                                }
                                continue;
                            }
                            // 文件参数属于 multipart 表单的一部分，不能走 query
                            if ("file".equals(f.paramIn)) {
                                bodyFields.add(f);
                                continue;
                            }
                            // @RequestPart 的 DTO 字段同样属于 multipart 表单
                            if ("form".equals(f.paramIn)) {
                                bodyFields.add(f);
                                continue;
                            }
                            boolean explicitBody = "body".equals(f.paramIn);
                            boolean explicitQuery = "query".equals(f.paramIn);
                            // 未标注来源时按 HTTP 方法兜底：body 方法进 body，GET 等进 query
                            boolean asBody = bodyMethod ? !explicitQuery : explicitBody;
                            if (asBody) {
                                bodyFields.add(f);
                            } else if (isSimpleParam(f)) {
                                queryFields.add(f);
                            }
                        }
                        if (!bodyFields.isEmpty()) {
                            if (requestSchemaName == null) {
                                requestSchemaName = unique(usedSchemaNames, base + "Request");
                            }
                            schemas.set(requestSchemaName,
                                    schemaWithRoot(bodyFields, api.requestArrayDepth));
                            // 含二进制字段或表单 part 时按 multipart/form-data 声明，否则仍是 JSON 请求体
                            boolean multipart = bodyFields.stream()
                                    .anyMatch(f -> "binary".equals(f.format) || "form".equals(f.paramIn));
                            ObjectNode body = operation.putObject("requestBody");
                            body.put("required", true);
                            body.putObject("content")
                                    .putObject(multipart ? "multipart/form-data" : "application/json")
                                    .set("schema", ref(requestSchemaName));
                        }
                        if (!queryFields.isEmpty() || !headerFields.isEmpty() || !cookieFields.isEmpty()) {
                            if (parameters == null) {
                                parameters = operation.putArray("parameters");
                            }
                            for (FieldModel f : queryFields) {
                                emitParam(parameters, f, "query");
                            }
                            for (FieldModel f : headerFields) {
                                emitParam(parameters, f, "header");
                            }
                            for (FieldModel f : cookieFields) {
                                emitParam(parameters, f, "cookie");
                            }
                        }
                    }

                    ObjectNode responses = operation.putObject("responses");
                    ObjectNode ok = responses.putObject("200");
                    ok.put("description", "OK");
                    if (api.mapOut) {
                        if (responseSchemaName == null) {
                            responseSchemaName = unique(usedSchemaNames, base + "Response");
                        }
                        schemas.set(responseSchemaName,
                                schemaWithRoot(api.responseFields.values(), api.responseArrayDepth));
                        ok.putObject("content").putObject("application/json")
                                .set("schema", ref(responseSchemaName));
                    }
                }
            }
        }
        return root;
    }

    static final java.util.regex.Pattern PATH_VAR =
            java.util.regex.Pattern.compile("\\{([^}/]+)}");

    /** 可以声明成 OpenAPI 参数的非对象字段：嵌套对象和动态 key 无法用单一参数表达 */
    static boolean isSimpleParam(FieldModel field) {
        return !"object".equals(field.type) && !field.name.contains("*");
    }

    /** 输出一个非 body 参数；in 取 query / header / cookie */
    static void emitParam(ArrayNode parameters, FieldModel field, String in) {
        ObjectNode param = parameters.addObject();
        param.put("name", field.name);
        param.put("in", in);
        param.put("required", field.required);
        if (field.description != null) {
            param.put("description", field.description);
        }
        ObjectNode schema = param.putObject("schema");
        schema.put("type", field.type == null ? "string" : field.type);
        if (field.format != null) {
            schema.put("format", field.format);
        }
    }

    /** 提取路径模板变量，例如 /user/{id}/detail -> [id]；兼容 {id:\\d+} 这类正则约束 */
    static Set<String> pathVariables(String path) {
        Set<String> vars = new LinkedHashSet<>();
        if (path == null) {
            return vars;
        }
        java.util.regex.Matcher matcher = PATH_VAR.matcher(path);
        while (matcher.find()) {
            String name = matcher.group(1).trim();
            int colon = name.indexOf(':');
            if (colon > 0) {
                name = name.substring(0, colon).trim();
            }
            if (!name.isEmpty()) {
                vars.add(name);
            }
        }
        return vars;
    }

    /** OpenAPI 路径模板不支持正则约束，导出前统一去掉 {id:\\d+} 里的约束部分 */
    static String openApiPath(String path) {
        if (path == null) {
            return "";
        }
        return path.replaceAll("\\{([^}:]+):[^}]*}", "{$1}");
    }

    /** 声明路径参数；入参里已有同名字段时沿用其类型与说明 */
    static void emitPathParams(ArrayNode parameters, ApiModel api, Set<String> vars) {
        for (String var : vars) {
            FieldModel field = api.requestFields.get(var);
            ObjectNode param = parameters.addObject();
            param.put("name", var);
            param.put("in", "path");
            param.put("required", true);
            if (field != null && field.description != null) {
                param.put("description", field.description);
            }
            ObjectNode schema = param.putObject("schema");
            schema.put("type", field == null || field.type == null ? "string" : field.type);
            if (field != null && field.format != null) {
                schema.put("format", field.format);
            }
        }
    }

    /** 归档到 OpenAPI 合法的小写方法名；旧快照里的 REQUEST 等非法值按 GET 兜底 */
    static String openApiMethod(String method) {
        if (method == null) {
            return "get";
        }
        String lower = method.trim().toLowerCase(Locale.ROOT);
        return MapPeek.HTTP_METHODS.contains(lower.toUpperCase(Locale.ROOT)) ? lower : "get";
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
        // 与 IDE 预览共用同一套结构规则；[] 层数只在下面统一包裹，这里不参与类型判定
        String type = SchemaRules.resolveType(hasChildren, node.type);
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
            sb.append("## ").append(String.join("/", api.effectiveHttpMethods()))
                    .append(" `").append(api.path).append("`");
            if (api.summary != null) {
                sb.append(" — ").append(api.summary);
            }
            sb.append("\n\n");
            if (api.description != null) {
                sb.append(api.description).append("\n\n");
            }
            sb.append("来源：`").append(api.file).append(":").append(api.line).append("`\n\n");
            for (String note : api.notes) {
                sb.append("> 提示：").append(note).append("\n\n");
            }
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
        if ("binary".equals(f.format)) {
            return "file";
        }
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
        // 记录本次生成的 DTO 文件名，顺手清掉上一轮遗留、这次已不存在的类，避免旧字段永远留在目录里
        Set<String> generated = new HashSet<>();
        for (ApiModel api : report.apis) {
            String simple = simpleClassName(api.key);
            String method = capital(methodNameOf(api.key));
            if (api.mapIn) {
                List<FieldModel> bodyFields = dtoBodyFields(api);
                if (!bodyFields.isEmpty()) {
                    generated.add(emitDto(dir, used, simple + method + "Request", api, "入参",
                            bodyFields));
                }
            }
            if (api.mapOut) {
                generated.add(emitDto(dir, used, simple + method + "Response", api, "出参",
                        api.responseFields.values()));
            }
        }
        removeStaleDtos(dir, generated);
    }

    /** 请求 DTO 只保留 body 字段：路径变量与显式 query 参数不再混进 DTO */
    static List<FieldModel> dtoBodyFields(ApiModel api) {
        boolean hasBodyMethod = api.effectiveHttpMethods().stream()
                .anyMatch(Exporters::isBodyMethod);
        List<FieldModel> fields = new ArrayList<>();
        for (FieldModel field : api.requestFields.values()) {
            // 文件是 multipart 表单的一部分，无法用 Java 字段表达，不进入 JSON DTO
            if ("binary".equals(field.format)) {
                continue;
            }
            boolean explicitBody = "body".equals(field.paramIn);
            if (explicitBody || "form".equals(field.paramIn)
                    || (field.paramIn == null && hasBodyMethod)) {
                fields.add(field);
            }
        }
        return fields;
    }

    /** GET/HEAD/OPTIONS/DELETE 默认按 query 处理，其余方法默认按 body 处理 */
    static boolean isBodyMethod(String http) {
        String method = http == null ? "" : http.trim().toLowerCase(Locale.ROOT);
        return !("get".equals(method) || "delete".equals(method)
                || "head".equals(method) || "options".equals(method));
    }

    static void removeStaleDtos(Path dir, Set<String> generated) {
        try (java.util.stream.Stream<Path> files = Files.list(dir)) {
            files.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".java"))
                    .filter(p -> !generated.contains(p.getFileName().toString()))
                    // 只清理本工具生成的文件：目录被指向普通源码时不能误删用户代码
                    .filter(Exporters::isGeneratedDto)
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException ignored) {
                            // 单个文件删不掉不影响本次生成
                        }
                    });
        } catch (IOException ignored) {
            // 目录不可读时保持现状
        }
    }

    static boolean isGeneratedDto(Path file) {
        try {
            String text = Files.readString(file);
            return text.contains("package mappeek.generated;");
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }

    static String emitDto(Path dir, Set<String> used, String baseName, ApiModel api,
                          String roleLabel, Collection<FieldModel> fields) throws IOException {
        String className = baseName;
        int suffix = 2;
        while (!used.add(className)) {
            className = baseName + suffix++;
        }
        Node root = tree(fields);
        // 只导入实际用到的类型，避免生成一堆未使用 import 触发 IDE 告警
        Set<String> imports = new LinkedHashSet<>();
        collectDtoImports(root, imports);
        StringBuilder sb = new StringBuilder();
        sb.append("package mappeek.generated;\n\n");
        for (String imp : imports) {
            sb.append("import ").append(imp).append(";\n");
        }
        if (!imports.isEmpty()) {
            sb.append('\n');
        }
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
        return className + ".java";
    }

    /** 收集 DTO 真正需要的 import：只有 BigDecimal 与 List 两种，其余都是 java.lang */
    static void collectDtoImports(Node node, Set<String> imports) {
        for (Node child : node.children.values()) {
            String type = javaType(child);
            if (type.contains("List")) {
                imports.add("java.util.List");
            }
            if (type.contains("BigDecimal")) {
                imports.add("java.math.BigDecimal");
            }
            collectDtoImports(child, imports);
        }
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
        // 归一后可能撞名（user-name 与 userName 都变成 userName），同作用域内必须去重
        Set<String> fieldNames = new HashSet<>();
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
                    .append(unique(fieldNames, javaName(n.name))).append(";\n\n");
        }
        Set<String> classNames = new HashSet<>();
        for (Node n : parent.children.values()) {
            if (n.children.isEmpty()) {
                continue;
            }
            sb.append(indent).append("public static class ")
                    .append(unique(classNames, capital(javaName(n.name)))).append(" {\n\n");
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
        String right = hash >= 0 ? apiKey.substring(hash + 1) : apiKey;
        // apiKey 形如 Class#method(Type1,Type2)：命名时只取方法名，参数签名不参与
        int paren = right.indexOf('(');
        return paren >= 0 ? right.substring(0, paren) : right;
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
        String name = sb.toString();
        // class / default / null 这类关键字或字面量直接当字段名会让生成的 DTO 编译失败
        return JAVA_KEYWORDS.contains(name) ? name + "_" : name;
    }

    /** Java 关键字、字面量与保留标识符：归一后的字段名命中时必须加后缀 */
    private static final Set<String> JAVA_KEYWORDS = Set.of(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class",
            "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
            "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int",
            "interface", "long", "native", "new", "package", "private", "protected", "public",
            "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
            "throw", "throws", "transient", "try", "void", "volatile", "while",
            "true", "false", "null", "_", "var", "record", "sealed", "permits", "yield");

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
