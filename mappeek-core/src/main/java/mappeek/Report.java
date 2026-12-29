package mappeek;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 一次扫描的结果汇总：统计信息、接口列表、Mapper 语句与诊断信息。
 *
 * 原为 MapPeek 内嵌类，拆分后独立成文件，供 Analyzer 产出、Reporter 与 Exporters 消费。
 */
final class Report {
    int javaFiles;
    int resolvedFiles;
    int parseFailures;
    List<String> resolveRoots = new ArrayList<>();
    int controllers;
    int mappingMethods;
    int mapApis;
    int mapInApis;
    int mapOutApis;
    List<ApiModel> apis = new ArrayList<>();
    List<MapperStmt> mappers = new ArrayList<>();
    List<String> diagnostics = new ArrayList<>();
    int unattributedMethods;
    int unattributedKeys;
    List<String> unattributedSamples = new ArrayList<>();
    int distinctFields;

    void printConsole(Path outDir) {
        System.out.println();
        System.out.println("==== MapPeek 扫描结果 ====");
        System.out.printf("Java 文件(分析范围): %d（解析范围 %d，解析失败 %d）%n",
                javaFiles, resolvedFiles, parseFailures);
        System.out.printf("Controller         : %d（映射方法 %d）%n", controllers, mappingMethods);
        System.out.printf("可导出字段的接口    : %d（入参 %d / 出参 %d）%n", mapApis, mapInApis, mapOutApis);
        System.out.printf("自动识别字段        : %d（去重后 %d）%n", countFields(), distinctFields);
        System.out.printf("未归属字段          : %d（来自 %d 个方法）%n", unattributedKeys, unattributedMethods);
        System.out.printf("MyBatis 语句        : %d%n", mappers.size());
        System.out.println();
        System.out.println("可编辑字段清单: " + outDir.resolve("mappeek-edit.csv"));
    }

    int countFields() {
        int n = 0;
        for (ApiModel a : apis) {
            n += a.fields.size();
        }
        return n;
    }
}
