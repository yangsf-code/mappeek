package mappeek;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 一个接口的完整模型：路由信息、标题/说明、以及入参出参字段集合。
 *
 * 原为 MapPeek 内嵌类，拆分后独立成文件；字段顺序依赖 LinkedHashMap，保持原有输出顺序。
 */
final class ApiModel {
    String key;
    String httpMethod;
    /** 一个方法可同时声明多个 HTTP 方法，例如 @RequestMapping(method = {GET, POST}) */
    List<String> httpMethods = new ArrayList<>();
    /** Mapping 上的 params/headers/consumes/produces 条件，用于避免把可共存的映射误判为冲突 */
    String mappingConditions = "";
    String path;
    /** 同一方法声明的其余路径（@RequestMapping({"/a","/b"})），OpenAPI 要逐个导出 */
    List<String> extraPaths = new ArrayList<>();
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

    /** 实际要导出的 HTTP 方法：多方法声明优先，否则回落到单一方法；空值按 GET 兜底 */
    List<String> effectiveHttpMethods() {
        if (httpMethods != null && !httpMethods.isEmpty()) {
            return httpMethods;
        }
        return List.of(httpMethod == null || httpMethod.isBlank() ? "GET" : httpMethod);
    }

    /** 该接口需要导出的全部路径：主路径在前，其余按声明顺序，去重且跳过空值 */
    List<String> allPaths() {
        LinkedHashSet<String> all = new LinkedHashSet<>();
        if (path != null && !path.isBlank()) {
            all.add(path);
        }
        if (extraPaths != null) {
            for (String extra : extraPaths) {
                if (extra != null && !extra.isBlank()) {
                    all.add(extra);
                }
            }
        }
        if (all.isEmpty()) {
            all.add("/");
        }
        return new ArrayList<>(all);
    }
}
