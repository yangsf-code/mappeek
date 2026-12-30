package mappeek;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * 命令行参数模型。
 *
 * 原本以内嵌类形式放在 MapPeek 里，拆分后独立成文件，便于 IDE 插件与核心共用同一套参数语义。
 * 解析规则保持不变：--resolve / --mapper 缺省时回落到 --src，未知参数只提示不中断。
 */
final class Args {
    /** 分析范围：只报告这个目录或文件里的接口 */
    Path srcDir;
    /** 解析范围：方法索引与常量索引的建立范围，默认同 srcDir；可重复传入多个根目录 */
    List<Path> resolveDirs = new ArrayList<>();
    List<Path> mapperDirs = new ArrayList<>();
    Path outDir = Paths.get("mappeek-out");
    Path verifyFile;
    /** 只处理某个接口，格式 Class#method 或全限定名#method */
    String only;
    /** 额外导出格式：openapi,md,dto,json,report，可逗号组合，all 表示全部 */
    String format = "openapi,md";
    /** 人工编辑后的说明文件，扫描时回填 */
    Path overrides;
    /** 重新扫描模式：以源码结果为准，丢弃源码里已不存在且非人工新增的字段 */
    boolean prune;
    /** 只按上次扫描的结构快照重生成文档，不解析源码（IDE「保存」用） */
    boolean docsOnly;
    String level = "17";
    /** 只打印版本号后退出，供 IDE 插件校验核心 jar 版本是否匹配 */
    boolean version;
    /** 只输出一行 JSON 结果（ok/mode/out/apis/fields），供第三方 IDE 集成解析 */
    boolean jsonOutput;
    /** 额外识别为接口标题的注解，格式 注解名#成员名，例如 com.foo.DocApi#name */
    List<String[]> titleAnnotations = new ArrayList<>();
    /** --verify 的 CI 门禁：最低召回率（百分比），未达标时返回非 0 退出码 */
    Double minRecall;
    /** --verify 的 CI 门禁：最高字段名错误率（百分比），超限时返回非 0 退出码 */
    Double maxWrong;

    /**
     * 解析命令行；返回 null 表示用户请求帮助（-h/--help），由调用方打印用法。
     */
    static Args parse(String[] argv) {
        Args r = new Args();
        for (int i = 0; i < argv.length; i++) {
            String k = argv[i];
            switch (k) {
                case "--src" -> r.srcDir = Paths.get(next(argv, ++i, k));
                case "--resolve" -> r.resolveDirs.add(Paths.get(next(argv, ++i, k)));
                case "--mapper" -> r.mapperDirs.add(Paths.get(next(argv, ++i, k)));
                case "--out" -> r.outDir = Paths.get(next(argv, ++i, k));
                case "--verify" -> r.verifyFile = Paths.get(next(argv, ++i, k));
                case "--min-recall" -> r.minRecall = parsePercent(next(argv, ++i, k), k);
                case "--max-wrong" -> r.maxWrong = parsePercent(next(argv, ++i, k), k);
                case "--only" -> r.only = next(argv, ++i, k);
                case "--format" -> r.format = next(argv, ++i, k);
                case "--overrides" -> r.overrides = Paths.get(next(argv, ++i, k));
                case "--prune" -> r.prune = true;
                case "--docs" -> r.docsOnly = true;
                case "--title-annotations" -> r.titleAnnotations.addAll(parseTitleAnnotations(next(argv, ++i, k)));
                case "--level" -> r.level = next(argv, ++i, k);
                case "--version" -> r.version = true;
                case "--json" -> r.jsonOutput = true;
                case "-h", "--help" -> {
                    return null;
                }
                default -> System.err.println("忽略未知参数: " + k);
            }
        }
        // --docs/--version 不要求 --src，避免把 null 塞进解析目录列表
        if (r.resolveDirs.isEmpty() && r.srcDir != null) {
            r.resolveDirs.add(r.srcDir);
        }
        if (r.mapperDirs.isEmpty()) {
            r.mapperDirs.addAll(r.resolveDirs);
        }
        return r;
    }

    /** 解析 注解名#成员名 列表，未写成员名时默认 value */
    static List<String[]> parseTitleAnnotations(String raw) {
        List<String[]> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        for (String part : raw.split(",")) {
            String t = part.trim();
            if (t.isEmpty()) {
                continue;
            }
            int i = t.indexOf('#');
            String name = (i >= 0 ? t.substring(0, i) : t).trim();
            String member = (i >= 0 ? t.substring(i + 1) : "value").trim();
            if (!name.isEmpty()) {
                out.add(new String[]{name, member.isEmpty() ? "value" : member});
            }
        }
        return out;
    }

    /** 解析百分比阈值，允许写 75 或 75.5；无法解析时按参数错误抛出 */
    static Double parsePercent(String raw, String key) {
        try {
            double value = Double.parseDouble(raw.trim());
            if (value < 0 || value > 100) {
                throw new IllegalArgumentException("参数 " + key + " 需在 0-100 之间: " + raw);
            }
            return value;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("参数 " + key + " 需要数字: " + raw);
        }
    }

    static String next(String[] argv, int i, String key) {
        // 下一个 token 已经是另一个参数时按“缺取值”处理，避免把 --out 之类误当成路径
        if (i >= argv.length || argv[i].startsWith("--")) {
            throw new IllegalArgumentException("参数 " + key + " 缺少取值");
        }
        return argv[i];
    }
}
