package mappeek;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * 一个接口的完整模型：路由信息、标题/说明、以及入参出参字段集合。
 *
 * 原为 MapPeek 内嵌类，拆分后独立成文件；字段顺序依赖 LinkedHashMap，保持原有输出顺序。
 */
final class ApiModel {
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
