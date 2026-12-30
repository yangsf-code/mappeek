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
     * 计算一个字段自身的 JSON Schema 类型（不含字段名里的 [] 包装）。
     *
     * <p>「[] 包装」统一由调用方按数组层数在外层逐层包裹，这里只决定最内层的类型，
     * 避免预览和导出各自把 [] 算进来后得到 array&lt;array&lt;...&gt;&gt; 或 string 带 items 这类不一致。</p>
     *
     * @param hasChildren 是否有子字段（有子字段时必然是 object）
     * @param type        归一后的字段类型；array 表示“未知元素类型的数组”，按字符串数组输出最内层
     */
    public static String resolveType(boolean hasChildren, String type) {
        if (hasChildren) {
            return "object";
        }
        if ("array".equals(type)) {
            // 元素类型未知的数组：最内层按字符串数组输出，[] 层数由调用方在外层继续包
            return "array";
        }
        if (type == null) {
            return "object";
        }
        return type;
    }
}
