package mappeek;

/**
 * 导出到文档的字段模型：一个接口某个方向（入参/出参）下的一行字段。
 *
 * 原为 MapPeek 内嵌类，拆分后独立成文件，供 Exporters、Overrides 回填与 IDE 插件读取共用。
 */
final class FieldModel {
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
