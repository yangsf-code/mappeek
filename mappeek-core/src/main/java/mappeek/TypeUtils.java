package mappeek;

import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Java 类型字符串的解析与判定：拆泛型、识别 Map/List/数组、还原简单类名等。
 *
 * 全部为无状态静态方法，原为 Analyzer 的内部实现，拆分后独立成文件；判定规则未改动。
 */
final class TypeUtils {
    static String rawType(String type) {
        if (type == null) {
            return "";
        }
        String s = type.trim();
        // 手工去掉泛型参数，避免在热路径（每个字段都会调用）反复编译 replaceAll 正则
        int open = s.indexOf('<');
        if (open >= 0) {
            int close = s.lastIndexOf('>');
            if (close > open) {
                s = (s.substring(0, open) + s.substring(close + 1)).trim();
            }
        }
        while (s.endsWith("[]")) {
            s = s.substring(0, s.length() - 2).trim();
        }
        int dot = s.lastIndexOf('.');
        return dot >= 0 ? s.substring(dot + 1) : s;
    }

    static boolean isArrayType(String type) {
        return type != null && type.trim().endsWith("[]");
    }

    static boolean isMapType(String type) {
        return MAP_TYPE_NAMES.contains(rawType(type));
    }

    static boolean isListType(String type) {
        return isArrayType(type) || LIST_TYPE_NAMES.contains(rawType(type));
    }

    /** 泛型参数或数组元素里是否包含 Map，用于 Result<Map> / List<Map> 这类包装类型 */
    static boolean containsMapType(String type) {
        if (type == null) {
            return false;
        }
        if (isMapType(type)) {
            return true;
        }
        if (isArrayType(type)) {
            return containsMapType(listElementType(type));
        }
        for (String arg : genericArgs(type)) {
            if (containsMapType(arg)) {
                return true;
            }
        }
        return false;
    }

    /** 在返回类型及其泛型参数里找 Map，用于 Result<Map<...>> / List<Map<...>> */
    static String findMapType(String type) {
        if (type == null) {
            return null;
        }
        if (isMapType(type)) {
            return type;
        }
        for (String arg : genericArgs(type)) {
            String found = findMapType(arg);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    static List<String> genericArgs(String type) {
        if (type == null) {
            return List.of();
        }
        int open = type.indexOf('<');
        int close = type.lastIndexOf('>');
        if (open < 0 || close <= open) {
            return List.of();
        }
        return splitGenerics(type.substring(open + 1, close));
    }

    static String mapValueType(String type) {
        List<String> args = genericArgs(type);
        return args.size() >= 2 ? stripWildcard(args.get(1)) : null;
    }

    static String listElementType(String type) {
        if (type == null) {
            return null;
        }
        if (isArrayType(type)) {
            String t = type.trim();
            return stripWildcard(t.substring(0, t.length() - 2).trim());
        }
        List<String> args = genericArgs(type);
        return args.isEmpty() ? null : stripWildcard(args.get(0));
    }

    /** 去掉泛型通配符：? extends Order / ? super Order / ? 都还原成可展开的类型 */
    static String stripWildcard(String type) {
        if (type == null) {
            return null;
        }
        String t = type.trim();
        if (!t.startsWith("?")) {
            return type;
        }
        String rest = t.substring(1).trim();
        if (rest.startsWith("extends")) {
            return rest.substring("extends".length()).trim();
        }
        if (rest.startsWith("super")) {
            return rest.substring("super".length()).trim();
        }
        return "Object";
    }

    static boolean isListOfCall(MethodCallExpr mc) {
        String scope = mc.getScope().map(Object::toString).orElse("");
        String name = mc.getNameAsString();
        return (isListType(scope) || scope.equals("Arrays") || scope.equals("Collections"))
                && (name.equals("of") || name.equals("asList") || name.equals("singletonList"));
    }

    /** 去掉泛型、包名与数组后缀，只留类名 */
    static String simpleType(String type) {
        return rawType(type);
    }

    /** 透明包装类型：字段是 Optional<Order> 时直接展开 Order，而不是只给 object */
    static final Set<String> TRANSPARENT_WRAPPERS = Set.of("Optional", "ResponseEntity",
            "HttpEntity", "Callable", "CompletionStage", "CompletableFuture", "Future");

    /** 字段类型是否直接或通过 List/Map/数组引用指定实体 */
    static boolean referencesType(String type, String typeName) {
        if (type == null || typeName == null) {
            return false;
        }
        String simple = simpleType(type);
        if (simple.equals(typeName)) {
            return true;
        }
        if (isArrayType(type)) {
            return referencesType(listElementType(type), typeName);
        }
        for (String arg : genericArgs(type)) {
            if (referencesType(arg, typeName)) {
                return true;
            }
        }
        return false;
    }

    static String unwrapTransparentType(String type) {
        if (type == null || !TRANSPARENT_WRAPPERS.contains(simpleType(type))) {
            return null;
        }
        return genericInnerRaw(type);
    }

    /** 取泛型内部类型，保留嵌套泛型，例如 Optional<Page<Order>> -> Page<Order> */
    static String genericInnerRaw(String type) {
        if (type == null) {
            return null;
        }
        int open = type.indexOf('<');
        int close = type.lastIndexOf('>');
        if (open < 0 || close <= open) {
            return null;
        }
        return type.substring(open + 1, close).trim();
    }

    static String genericInner(String type) {
        if (type == null) {
            return null;
        }
        int open = type.indexOf('<');
        int close = type.lastIndexOf('>');
        if (open < 0 || close <= open) {
            return null;
        }
        return simpleType(type.substring(open + 1, close));
    }

    /** 按顶层逗号切分泛型参数列表，忽略嵌套尖括号里的逗号 */
    static List<String> splitGenerics(String text) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '<') {
                depth++;
            } else if (c == '>') {
                depth--;
            } else if (c == ',' && depth == 0) {
                out.add(text.substring(start, i).trim());
                start = i + 1;
            }
        }
        out.add(text.substring(start).trim());
        return out;
    }

    /** 视为 Map 的类型名，判断时只看简单类名 */
    static final Set<String> MAP_TYPE_NAMES = Set.of(
            "Map", "HashMap", "LinkedHashMap", "TreeMap", "Hashtable", "Properties",
            "ConcurrentMap", "ConcurrentHashMap", "SortedMap", "NavigableMap",
            "JSONObject", "ModelMap");
    /** 视为集合/列表的类型名，判断时只看简单类名 */
    static final Set<String> LIST_TYPE_NAMES = Set.of(
            "List", "ArrayList", "LinkedList", "Vector", "Stack",
            "Set", "HashSet", "LinkedHashSet", "TreeSet", "SortedSet", "NavigableSet",
            "Collection", "Iterable", "CopyOnWriteArrayList", "CopyOnWriteArraySet",
            "Queue", "Deque", "ArrayDeque", "PriorityQueue");
}
