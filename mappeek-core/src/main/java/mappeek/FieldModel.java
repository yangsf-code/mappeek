package mappeek;

/**
 * 导出到文档的字段模型：一个接口某个方向（入参/出参）下的一行字段。
 *
 * 原为 MapPeek 内嵌类，拆分后独立成文件，供 Exporters、Overrides 回填与 IDE 插件读取共用。
 */
final class FieldModel {
    String name;
    String origin;
    /** 入参来源：path/query 等显式声明；null 表示按所在 HTTP 方法兜底（body 或 query） */
    String paramIn;
    String file;
    String via;
    int line;
    String type;
    String format;
    String description;
    String confidence;
    boolean required;
}
