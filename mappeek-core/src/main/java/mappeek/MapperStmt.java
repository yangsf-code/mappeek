package mappeek;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 一条 MyBatis 语句（select/insert/update/delete）及其入参占位符信息。
 *
 * 原为 MapPeek 内嵌类，拆分后独立成文件，供 Mapper XML 解析与调用链归属共用。
 */
final class MapperStmt {
    String namespace;
    String id;
    String file;
    List<String> fields = new ArrayList<>();
    boolean unknown;
    String reason;
    boolean attributed;
    /** SQL 中 #{} 引用的入参路径，形如 carNo / p.carNo */
    List<String> inputRefs = new ArrayList<>();
    /** <if test> / <when test> 里引用到的根 key，属于条件入参 */
    Set<String> conditionalKeys = new LinkedHashSet<>();
    /** 只出现在 test 条件里、没有落到 #{} 的 key，置信度更低 */
    Set<String> testOnlyKeys = new LinkedHashSet<>();
    /** 存在 ${}、OGNL 或隐式集合等无法静态枚举的占位符 */
    boolean dynamicInput;
}
