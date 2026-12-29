package mappeek;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * mappeek-edit.csv 里人工填写的内容：字段说明按 接口|方向|字段 定位，标题按接口定位。
 *
 * 独立成顶层类后，扫描回填逻辑（MapPeek.applyOverrides）与 CSV 解析共用同一份结构定义。
 */
final class Overrides {
    final Map<String, String> descriptions = new LinkedHashMap<>();
    final Map<String, String> summaries = new LinkedHashMap<>();
    final Map<String, String> types = new LinkedHashMap<>();
    /** 人工删除的字段，key 为 接口|方向|字段 */
    final Set<String> deleted = new LinkedHashSet<>();
    /** 人工修改过的接口方法+路径，key 为 apiKey */
    final Map<String, String> endpoints = new LinkedHashMap<>();
    /** CSV 中声明的字段，key 为 接口|方向；扫描结果里没有的会被当作人工新增 */
    final Map<String, List<ManualField>> declared = new LinkedHashMap<>();

    boolean isEmpty() {
        return descriptions.isEmpty() && summaries.isEmpty() && types.isEmpty()
                && deleted.isEmpty() && endpoints.isEmpty() && declared.isEmpty();
    }
}
