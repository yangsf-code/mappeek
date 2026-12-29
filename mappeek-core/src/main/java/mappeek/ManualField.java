package mappeek;

/**
 * mappeek-edit.csv 中人工新增的一行字段。
 *
 * 独立成顶层类，供 Overrides 携带并在 applyOverrides 时并入接口字段。
 */
final class ManualField {
    String name;
    String type;
    String confidence;
    String description;
    boolean required;
}
