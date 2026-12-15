# MapPeek <!-- version:begin -->0.1.5<!-- version:end --> 发布说明 / Release Notes

## 中文

**版本**：<!-- version:begin -->0.1.5<!-- version:end -->　**发布日期**：2026-12-15　**兼容**：IntelliJ IDEA 2023.3 (233) 及以上

### 一句话

把 Java 接口里 `Map<String, Object>` 的入参、出参字段从源码里捞出来，在 IDE 内确认后一键导出
JSON Schema 或 OpenAPI 3.0。

### 本次升级

<!-- upgrade:zh:begin -->
- 入参识别重做：解析 MyBatis XML 与 @Select 的 #{} 占位符，覆盖 select / insert / update / delete、include 片段、if 条件与 foreach 集合
- 调用链按「实参 → 形参」追踪，Service 参数改名、接口 + 实现、多层传递都不再断链
- 识别服务端补全字段（tenantId、createTime 等）并从入参文档中剔除，避免把内部字段交给前端
- 支持 BeanUtil.copyProperties / toBean 把 Map 转 DTO 的写法，入参按 DTO 字段输出
- forEach / keySet / entrySet 等动态读取按开放对象输出（additionalProperties），并在报告中提示
<!-- upgrade:zh:end -->

### 功能总览

- **Map 字段识别**：支持 `map.put` 字面量、常量 key、`Map.of`，可识别嵌套 Map 与 `List<Map>`
- **MyBatis 支持**：出参解析 `@Select` 与 XML mapper 的列别名（含 `<resultMap>` property）；入参解析 `#{}` 占位符，覆盖 select / insert / update / delete、`<include>` 片段、`<if>` 条件与 `<foreach>` 集合
- **实体 / DTO / VO / record 支持**：入参与返回值是源码中的类时自动展开字段，兼容嵌套对象、集合与泛型包装，说明取自 `@Schema`、`@ApiModelProperty`、JavaDoc 与 getter 注解，校验注解标记必填；`String` 参数经 `parseObject` / `readValue` / `toBean` / `TypeReference` 转换、以及 `R<LoginVo>` 这类源码外包装也能识别；解析范围用项目根，跨模块 DTO 同样可展开
- **接口标题与分组**：识别 `@Operation`、`@ApiOperation`、`@Tag` 与自定义注解，类与方法 JavaDoc 作为兜底；标题可在工具窗口直接修改
- **对象值展开**：value 为对象时展开其字段，并读取 JavaDoc 作为字段说明
- **入参与出参分离**：出参看方法内构建的 Map；入参来自 `get` / `containsKey` / `MapUtils` 读取、Mapper 的 SQL 占位符与 DTO 转换，两侧结果互不混用
- **调用链追踪**：按「实参 → 形参」跟随 Map 参数，支持变量改名、接口 + 实现与最多 4 层传递
- **服务端补全字段**：`tenantId`、`createTime` 这类由代码补进 Map 的 key 会被标注并从入参文档中剔除
- **Map 转 DTO**：`BeanUtil.copyProperties` / `toBean` / `convertValue` 转换后按 DTO 字段输出入参
- **动态 key**：`forEach` / `keySet` / `entrySet` 等动态读取输出 `additionalProperties` 开放对象，不再当作空对象
- **工具窗口**：字段表格可直接编辑说明与标题，实时预览，保存后立即重新生成 OpenAPI 与 Markdown；可分别复制入参、出参或两者合并的 JSON Schema
- **五种扫描粒度**：项目、模块、目录或包、类、单个方法，均在右键菜单与 `Tools` 菜单中触发
- **一键导出**：复制标准 JSON Schema（贴进 Apifox 字段定义）或整份 OpenAPI 3.0 文档
- **产物集中存放**：统一写入项目根目录的 `.mappeek/<目标名>/`，不碰业务代码

### 安装

在 `Settings` → `Plugins` 中搜索 **MapPeek** 在线安装，或从 Marketplace 下载 zip 后
`Install Plugin from Disk...`，重启 IDE 生效。

### 环境要求

- IntelliJ IDEA 2023.3 及以上
- 被扫描项目为 Java 项目，语言级别 8 / 11 / 17 / 21
- 无需编译项目，也无需启动 Spring 容器

### 已知限制

- 动态 key（`put(prefix + i, ...)`）无法给出具体字段名，输出为 `additionalProperties` 开放对象，不做猜测
- 调用链最多跟随 4 层，且以解析范围为界，模块外源码不追踪
- 由 `BeanUtil.beanToMap`、`JSON.parseObject`、`convertValue` 等转换生成的 Map 本身仍不可见（Map → DTO 方向已支持）
- SQL 占位符与部分动态写法无法给出字段类型，统一降级为 `string` 并标记 `low`，导入后建议人工确认

---

## English

**Version**: <!-- version:begin -->0.1.5<!-- version:end -->　**Released**: 2026-12-15　**Requires**: IntelliJ IDEA 2023.3 (233) or later

### In one sentence

Extract the request and response fields of `Map<String, Object>` endpoints from source code, confirm them
inside the IDE, and export JSON Schema or OpenAPI 3.0 in one click.

### What's changed in <!-- version:begin -->0.1.5<!-- version:end -->

<!-- upgrade:en:begin -->
- Reworked request-field inference: parses #{} placeholders in MyBatis XML and @Select SQL, covering select / insert / update / delete, include fragments, if conditions and foreach collections
- Call chains are traced by argument-to-parameter binding, so renamed Service parameters, interface + implementation pairs and multi-level delegation no longer break inference
- Server-filled keys such as tenantId and createTime are detected and excluded from the request contract
- Handles Map-to-DTO conversions via BeanUtil.copyProperties / toBean and documents the DTO fields as the request
- Dynamic reads such as forEach / keySet / entrySet are emitted as open objects (additionalProperties) with a report note
<!-- upgrade:en:end -->

### Feature overview

- **Map field detection**: `map.put` literals, constant keys and `Map.of`, including nested Maps and `List<Map>`
- **MyBatis support**: resolves column aliases from `@Select` annotations and XML mappers (including `<resultMap>` properties) for responses; parses `#{}` placeholders for requests across select / insert / update / delete, `<include>` fragments, `<if>` conditions and `<foreach>` collections
- **Entity / DTO / VO / record support**: expands fields when parameters or return types are classes in the source tree, including nested objects, collections and generic wrappers; descriptions come from `@Schema`, `@ApiModelProperty`, JavaDoc and getter annotations, validation annotations mark required fields; also handles `String` parameters converted via `parseObject` / `readValue` / `toBean` / `TypeReference` and unwraps external wrappers like `R<LoginVo>`; resolves across modules by using the project root as the scan scope
- **Endpoint titles and groups**: reads `@Operation`, `@ApiOperation`, `@Tag` and custom annotations, falling back to class/method JavaDoc; titles can be edited in the tool window
- **Object value expansion**: expands object-typed values and reads JavaDoc as field descriptions
- **Separate request and response inference**: response from Maps built inside the method; request from `get` / `containsKey` / `MapUtils` reads, Mapper SQL placeholders and DTO conversions
- **Call-chain tracing**: follows Map parameters by argument-to-parameter binding, including renamed variables, interface + implementation pairs and up to 4 levels of delegation
- **Server-filled fields**: keys injected by code (`tenantId`, `createTime`, ...) are flagged and excluded from the request documentation
- **Map to DTO**: documents DTO fields as the request after `BeanUtil.copyProperties` / `toBean` / `convertValue`
- **Dynamic keys**: dynamic reads such as `forEach` / `keySet` / `entrySet` emit `additionalProperties` instead of an empty object
- **Tool window**: edit field descriptions and titles directly in the table with live preview; saving regenerates OpenAPI and Markdown immediately; copy request, response or combined JSON Schema separately
- **Five scan scopes**: project, module, directory or package, class, single method, available from the context menu and `Tools` menu
- **One-click export**: copy standard JSON Schema (for Apifox field definitions) or a complete OpenAPI 3.0 document
- **Centralized output**: everything is written to `.mappeek/<target name>/` in the project root; business code is never touched

### Installation

Search for **MapPeek** in `Settings` → `Plugins`, or download the zip from the Marketplace and use
`Install Plugin from Disk...`; restart the IDE afterwards.

### Requirements

- IntelliJ IDEA 2023.3 or later
- The scanned project must be a Java project with language level 8 / 11 / 17 / 21
- No compilation and no Spring container required

### Known limitations

- Dynamic keys (`put(prefix + i, ...)`) cannot be enumerated; they are emitted as `additionalProperties` with no guessing
- Call chains are followed up to 4 levels and stay inside the resolve scope; sources outside the modules are not traced
- Maps produced by `BeanUtil.beanToMap`, `JSON.parseObject`, `convertValue` remain invisible (the Map-to-DTO direction is supported)
- SQL placeholders and some dynamic patterns cannot provide field types; they fall back to `string` with `low` confidence

---

## Marketplace 更新说明（可直接粘贴） / Marketplace changelog (ready to paste)

<!-- changelog:marketplace:begin -->
**中文**

- 入参识别重做：解析 MyBatis XML 与 @Select 的 #{} 占位符，覆盖 select / insert / update / delete、include 片段、if 条件与 foreach 集合
- 调用链按「实参 → 形参」追踪，Service 参数改名、接口 + 实现、多层传递都不再断链
- 识别服务端补全字段（tenantId、createTime 等）并从入参文档中剔除，避免把内部字段交给前端
- 支持 BeanUtil.copyProperties / toBean 把 Map 转 DTO 的写法，入参按 DTO 字段输出
- forEach / keySet / entrySet 等动态读取按开放对象输出（additionalProperties），并在报告中提示

**English**

- Reworked request-field inference: parses #{} placeholders in MyBatis XML and @Select SQL, covering select / insert / update / delete, include fragments, if conditions and foreach collections
- Call chains are traced by argument-to-parameter binding, so renamed Service parameters, interface + implementation pairs and multi-level delegation no longer break inference
- Server-filled keys such as tenantId and createTime are detected and excluded from the request contract
- Handles Map-to-DTO conversions via BeanUtil.copyProperties / toBean and documents the DTO fields as the request
- Dynamic reads such as forEach / keySet / entrySet are emitted as open objects (additionalProperties) with a report note
<!-- changelog:marketplace:end -->
