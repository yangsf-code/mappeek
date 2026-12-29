package mappeek;

/**
 * 扫描过程中记录到的一个字段值（来自 map.put / 变量赋值等）。
 *
 * 原为 MapPeek 内嵌类，拆分后独立成文件；字段含义与可见性保持不变。
 */
final class FieldVal {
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
