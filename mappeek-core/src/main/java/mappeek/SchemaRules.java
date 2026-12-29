package mappeek;

/**
 * 预览与导出共用的 Schema 结构规则。
 * 之前 IDE 预览与 OpenAPI 导出各写一套「什么时候是 object / array」的判断，
 * 曾导致“预览里是数组、导出成空对象”的不一致，这里收敛成唯一实现。
 */
public final class SchemaRules {

    private SchemaRules() {
    }

    /**
     * 计算一个字段最终输出的 JSON Schema 类型。
     *
     * @param hasChildren 是否有子字段（有子字段时必然是 object，数组层级在外层再包）
     * @param arrayDepth  字段名里的 [] 层数（rows[][] 记为 2）
     * @param type        归一后的字段类型
     */
    public static String resolveType(boolean hasChildren, int arrayDepth, String type) {
        if (hasChildren) {
            return "object";
        }
        if (arrayDepth == 0 && "array".equals(type)) {
            // 手工新增的字段名不带 []，类型选了 array 就按字符串数组输出
            return "array";
        }
        if (type == null || "array".equals(type)) {
            // 带 [] 但不是数组、或类型未知的父节点，统一按对象展开
            return "object";
        }
        return type;
    }
}
