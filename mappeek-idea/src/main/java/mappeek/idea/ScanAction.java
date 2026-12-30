package mappeek.idea;

import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.PathManager;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectUtil;
import com.intellij.openapi.projectRoots.Sdk;
import com.intellij.openapi.roots.ProjectRootManager;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowManager;
import com.intellij.ui.content.ContentManager;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiMethod;
import com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.annotations.NotNull;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 右键项目/目录或在 Tools 菜单触发，对选中目录跑一遍 MapPeek M0 扫描，并把报告直接打开。
 */
public class ScanAction extends AnAction {

    private static final Pattern NUM = Pattern.compile("(\\d+)");

    /** 核心进程最长执行时间：超大工程也远小于该值，超时视为异常并强杀，避免后台任务永久卡住 */
    private static final long PROCESS_TIMEOUT_MINUTES = 30;

    public ScanAction() {
        getTemplatePresentation().setText(
                I18n.t("Scan & Edit Fields (MapPeek)", "扫描并编辑字段（MapPeek）"));
        getTemplatePresentation().setDescription(I18n.t(
                "Scans Map fields, opens the editor, and regenerates docs on save",
                "扫描 Map 字段后直接弹出编辑页，保存即生成文档"));
    }

    @Override
    public void actionPerformed(@NotNull AnActionEvent event) {
        Project project = event.getProject();
        if (project == null) {
            return;
        }
        Target target = resolveTarget(event, project);
        if (target == null) {
            notifyUser(project, I18n.t("Nothing to scan", "没有可分析的目标"),
                    I18n.t("Select a directory, package or class in the project tree, "
                                    + "or place the caret inside an endpoint method.",
                            "请在项目树中选择目录、包或类，或把光标放在某个接口方法里再执行。"),
                    NotificationType.WARNING);
            return;
        }
        String level = detectLevel(project);

        ProgressManager.getInstance().run(new Task.Backgroundable(project,
                I18n.t("MapPeek: Scanning Map fields", "MapPeek：扫描 Map 字段"), true) {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                indicator.setText(I18n.t("Scanning", "正在扫描") + " " + target.label());
                indicator.setIndeterminate(true);
                RunResult result;
                try {
                    result = runScan(project, target, level);
                } catch (IOException | InterruptedException ex) {
                    notifyUser(project, I18n.t("Scan error", "扫描异常"),
                            String.valueOf(ex.getMessage()), NotificationType.ERROR);
                    return;
                }
                ApplicationManager.getApplication().invokeLater(() -> afterScan(project, target, result));
            }
        });
    }

    /** 扫描完成后打开工具窗口，在页面上直接编辑说明与复制文档 */
    static void afterScan(Project project, Target target, RunResult result) {
        if (result.code != 0) {
            notifyUser(project, I18n.t("Scan failed (exit code " + result.code + ")",
                            "扫描失败（退出码 " + result.code + "）"),
                    firstLines(result.output, 8), NotificationType.ERROR);
            return;
        }
        openToolWindow(project, result.outDir);
        long apiCount = FieldCsv.readRows(result.outDir.resolve("mappeek-edit.csv")).stream()
                .map(r -> r[0]).distinct().count();
        notifyUser(project, I18n.t("Map field scan finished", "Map 字段扫描完成"),
                I18n.t(apiCount + " endpoints found; opened in the MapPeek window, "
                                + "where you can edit descriptions and copy the docs.",
                        "共 " + apiCount + " 个接口，已在 MapPeek 窗口打开，可编辑说明并复制文档。"),
                NotificationType.INFORMATION);
    }

    private static final Map<Project, Path> PENDING =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    static Path pendingDir(Project project) {
        return PENDING.get(project);
    }

    static void openToolWindow(Project project, Path outDir) {
        if (outDir != null) {
            PENDING.put(project, outDir);
        }
        ToolWindow window = project.getService(ToolWindowManager.class).getToolWindow("MapPeek");
        if (window == null) {
            return;
        }
        window.activate(null);
        ApplicationManager.getApplication().invokeLater(() -> {
            ContentManager manager = window.getContentManager();
            if (manager.getContentCount() > 0) {
                java.awt.Component component = manager.getContent(0).getComponent();
                if (component instanceof FieldsPanel panel && outDir != null) {
                    panel.reload(outDir);
                }
            }
        });
    }

    record RunResult(int code, String output, Path outDir) {
    }

    /** 核心进程失败时把输出落盘到 .mappeek/<target>/last-error.log，并在结果里附带路径，便于用户反馈问题 */
    private static RunResult failedLog(Path outDir, RunResult result) {
        if (result.code() == 0) {
            return result;
        }
        Path log = outDir.resolve("last-error.log");
        String head = "time=" + java.time.LocalDateTime.now().withNano(0)
                + System.lineSeparator() + "exitCode=" + result.code() + System.lineSeparator();
        try {
            Files.createDirectories(outDir);
            Files.writeString(log, head + System.lineSeparator() + result.output(),
                    StandardCharsets.UTF_8);
            return new RunResult(result.code(), result.output()
                    + System.lineSeparator() + I18n.t("Error log: ", "错误日志：") + log, outDir);
        } catch (IOException ex) {
            return result;
        }
    }

    static RunResult runScan(Project project, Target target, String level)
            throws IOException, InterruptedException {
        Path outDir = Paths.get(project.getBasePath() == null ? target.root() : project.getBasePath())
                .resolve(".mappeek").resolve(sanitize(target.label()));
        // 扫描参数由核心自己写回 mappeek-target.properties，插件不再维护私有副本
        return runRaw(project, target.path(), target.root(), target.only(), level, outDir);
    }

    /** 按显式参数执行一次扫描，供工具窗口重新生成时复用 */
    static RunResult runRaw(Project project, String src, String resolve, String only,
                            String level, Path outDir) throws IOException, InterruptedException {
        return runRaw(project, src, resolve, only, level, outDir,
                outDir.resolve("mappeek-edit.csv"), false);
    }

    /** 指定 overrides 文件的扫描：重新获取参数时用一份去掉删除标记的副本，让扫描结果复活被删字段 */
    static RunResult runRaw(Project project, String src, String resolve, String only,
                            String level, Path outDir, Path overrides)
            throws IOException, InterruptedException {
        return runRaw(project, src, resolve, only, level, outDir, overrides, false);
    }

    /**
     * 「保存」专用：只按上次扫描的结构快照 + 最新 mappeek-edit.csv 重生成文档，不解析源码。
     * 源码有改动时不走这里，由「重新扫描」负责。
     */
    static RunResult runDocs(Project project, String src, Path outDir)
            throws IOException, InterruptedException {
        Path jar = locateJar();
        if (jar == null) {
            throw new IOException(I18n.t("lib/mappeek.jar is missing from the plugin directory; "
                    + "please reinstall the plugin",
                    "插件安装目录下缺少 lib/mappeek.jar，请重新安装插件"));
        }
        String javaExe = javaExecutable();
        if (javaExe == null) {
            throw new IOException(I18n.t("Cannot locate the JBR java executable",
                    "无法定位 JBR 的 java 可执行文件"));
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(javaExe);
        cmd.add("-Dfile.encoding=UTF-8");
        // 大仓库解析需要比 JBR 默认更大的堆；显式设置避免扫描中途 OOM
        cmd.add("-Xmx2g");
        cmd.add("-jar");
        cmd.add(jar.toString());
        cmd.add("--docs");
        cmd.add("--out");
        cmd.add(outDir.toString());
        cmd.add("--format");
        cmd.add(src != null && src.endsWith(".java") ? "openapi,md,dto" : "openapi,md");
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        return runProcess(process, outDir);
    }

    /**
     * 运行核心进程并收集输出：读输出放到独立线程，主线程带超时等待，
     * 避免核心异常挂起时 IDE 后台任务永久占用。
     */
    static RunResult runProcess(Process process, Path outDir) throws InterruptedException {
        // 读取线程与主线程可能并发访问（join 超时时），必须用 StringBuffer 而不是 StringBuilder
        StringBuffer buffer = new StringBuffer();
        Thread reader = new Thread(() -> {
            try {
                buffer.append(readAll(process));
            } catch (IOException ignored) {
                // 进程被强制结束时流已关闭，属于预期情况
            }
        }, "mappeek-core-reader");
        reader.setDaemon(true);
        reader.start();
        boolean finished;
        try {
            finished = process.waitFor(PROCESS_TIMEOUT_MINUTES, java.util.concurrent.TimeUnit.MINUTES);
        } catch (InterruptedException ex) {
            // 后台任务被取消时一并结束核心进程，避免留下孤儿进程
            process.destroyForcibly();
            throw ex;
        }
        if (!finished) {
            process.destroyForcibly();
            process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
        }
        reader.join(finished ? 5000 : 2000);
        int code = finished ? process.exitValue() : 124;
        String output = buffer.toString();
        if (!finished) {
            output += System.lineSeparator() + I18n.t(
                    "MapPeek core exceeded the " + PROCESS_TIMEOUT_MINUTES
                            + "-minute limit and was terminated.",
                    "MapPeek 核心执行超过 " + PROCESS_TIMEOUT_MINUTES + " 分钟，已强制终止。");
        }
        return failedLog(outDir, new RunResult(code, output, outDir));
    }

    /**
     * 解析范围除了项目根，还加入项目根之外的模块内容根和当前打开文件所在目录，
     * 避免 service 实现位于关联模块/外部目录时扫描不到。
     */
    private static List<String> resolveRoots(Project project, String base) {
        java.util.LinkedHashSet<String> roots = new java.util.LinkedHashSet<>();
        // 核心写回的解析根可能是多个，用 '|' 分隔（路径本身不会包含该字符）
        java.util.List<String> explicit = new java.util.ArrayList<>();
        if (base != null) {
            for (String part : base.split("\\|")) {
                if (!part.isBlank()) {
                    explicit.add(part.trim());
                }
            }
        }
        roots.addAll(explicit);
        String anchor = explicit.isEmpty() ? null : explicit.get(0);
        try {
            for (VirtualFile root : project.getService(ProjectRootManager.class).getContentRoots()) {
                addResolveRoot(roots, root, anchor);
            }
            for (VirtualFile file : project.getService(FileEditorManager.class).getOpenFiles()) {
                addResolveRoot(roots, file.isDirectory() ? file : file.getParent(), anchor);
            }
        } catch (Throwable ignored) {
            // 项目未初始化完整时保持已有解析根即可
        }
        return new ArrayList<>(roots);
    }

    private static void addResolveRoot(java.util.Set<String> roots, VirtualFile vf, String base) {
        if (vf == null || !vf.isInLocalFileSystem()) {
            return;
        }
        String path = vf.getPath();
        if (path == null || path.isBlank()) {
            return;
        }
        if (base != null && !base.isBlank()) {
            Path b = Paths.get(base).toAbsolutePath().normalize();
            Path p = Paths.get(path).toAbsolutePath().normalize();
            if (p.startsWith(b)) {
                return;
            }
        }
        roots.add(path);
    }

    /**
     * prune=true 用于「重新扫描」：以源码结果为准，上一轮遗留、源码里已不存在的字段直接丢弃，
     * 避免误归属的历史行被当成人工新增字段补回来。
     */
    static RunResult runRaw(Project project, String src, String resolve, String only,
                            String level, Path outDir, Path overrides, boolean prune)
            throws IOException, InterruptedException {
        Path jar = locateJar();
        if (jar == null) {
            throw new IOException(I18n.t("lib/mappeek.jar is missing from the plugin directory; "
                    + "please reinstall the plugin",
                    "插件安装目录下缺少 lib/mappeek.jar，请重新安装插件"));
        }
        String javaExe = javaExecutable();
        if (javaExe == null) {
            throw new IOException(I18n.t("Cannot locate the JBR java executable",
                    "无法定位 JBR 的 java 可执行文件"));
        }
        Files.createDirectories(outDir);

        List<String> cmd = new ArrayList<>();
        cmd.add(javaExe);
        cmd.add("-Dfile.encoding=UTF-8");
        // 大仓库解析需要比 JBR 默认更大的堆；显式设置避免扫描中途 OOM
        cmd.add("-Xmx2g");
        cmd.add("-jar");
        cmd.add(jar.toString());
        cmd.add("--src");
        cmd.add(src);
        for (String root : resolveRoots(project, resolve)) {
            cmd.add("--resolve");
            cmd.add(root);
        }
        cmd.add("--out");
        cmd.add(outDir.toString());
        cmd.add("--level");
        cmd.add(level);
        cmd.add("--format");
        cmd.add(src.endsWith(".java") ? "openapi,md,dto,report" : "openapi,md,report");
        if (only != null && !only.isBlank()) {
            cmd.add("--only");
            cmd.add(only);
        }
        Path overridesFile = overrides;
        if (overridesFile != null && Files.isRegularFile(overridesFile)) {
            cmd.add("--overrides");
            cmd.add(overridesFile.toString());
            if (prune) {
                cmd.add("--prune");
            }
        }
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        return runProcess(process, outDir);
    }

    record Target(String path, String root, String only, String label) {
    }

    /**
     * 解析当前操作的目标：
     * 项目树选中目录/包 -> 只分析该目录；选中类 -> 只分析该类；
     * 光标在方法内 -> 只分析该接口；什么都没选 -> 整个项目。
     */
    private static Target resolveTarget(AnActionEvent event, Project project) {
        VirtualFile vf = firstSelected(event);
        if (vf == null) {
            vf = ProjectUtil.guessProjectDir(project);
        }
        if (vf == null) {
            return null;
        }
        String only = methodAtCaret(event);
        String root = contentRootOf(project, vf);
        return new Target(vf.getPath(), root, only, labelOf(vf, only));
    }

    private static VirtualFile firstSelected(AnActionEvent event) {
        VirtualFile[] files = event.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY);
        if (files != null && files.length > 0) {
            return files[0];
        }
        PsiFile psiFile = event.getData(CommonDataKeys.PSI_FILE);
        if (psiFile != null) {
            return psiFile.getVirtualFile();
        }
        return event.getData(CommonDataKeys.VIRTUAL_FILE);
    }

    /** 用项目根作为解析范围，保证能找到其它模块里的 DTO / VO；范围外的接口不会被扫描 */
    private static String contentRootOf(Project project, VirtualFile vf) {
        String base = project.getBasePath();
        if (base != null) {
            return base;
        }
        try {
            VirtualFile root = project.getService(ProjectRootManager.class).getFileIndex().getContentRootForFile(vf);
            if (root != null) {
                return root.getPath();
            }
        } catch (Throwable ignored) {
            // 回退到选中路径
        }
        return vf.getPath();
    }

    private static String methodAtCaret(AnActionEvent event) {
        try {
            PsiFile psiFile = event.getData(CommonDataKeys.PSI_FILE);
            Editor editor = event.getData(CommonDataKeys.EDITOR);
            if (psiFile == null || editor == null) {
                return null;
            }
            PsiElement element = psiFile.findElementAt(editor.getCaretModel().getOffset());
            PsiMethod method = PsiTreeUtil.getParentOfType(element, PsiMethod.class);
            PsiClass psiClass = PsiTreeUtil.getParentOfType(element, PsiClass.class);
            if (method == null || psiClass == null || psiClass.getQualifiedName() == null) {
                return null;
            }
            return psiClass.getQualifiedName() + "#" + method.getName();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String labelOf(VirtualFile vf, String only) {
        String name = vf.getName().replaceAll("\\.java$", "");
        if (only == null) {
            return name;
        }
        int i = only.lastIndexOf('#');
        return name + "-" + (i >= 0 ? only.substring(i + 1) : only);
    }

    static Path locateJar() {
        // 方式1：从当前类自身所在位置向上查找插件目录下的 mappeek.jar
        Path fromSelf = jarFromCodeSource();
        if (fromSelf != null) {
            return fromSelf;
        }
        // 方式2：在 IDE 插件目录下查找（兼容插件目录名不同或安装位置自定义的情况）
        for (Path pluginsRoot : pluginRoots()) {
            Path expected = pluginsRoot.resolve("mappeek-idea").resolve("lib").resolve("mappeek.jar");
            if (Files.isRegularFile(expected)) {
                return expected;
            }
            Path found = searchJar(pluginsRoot, 3);
            if (found != null) {
                return found;
            }
        }
        // 方式3：仅允许开发环境显式指定（MAPPEEK_JAR），不再从 user.dir 自动执行相对路径的 jar
        String explicit = System.getenv("MAPPEEK_JAR");
        if (explicit != null && !explicit.isBlank()) {
            try {
                Path jar = Paths.get(explicit);
                if (Files.isRegularFile(jar)) {
                    return jar;
                }
            } catch (Throwable ignored) {
                // 环境变量非法时忽略
            }
        }
        return null;
    }

    /** 自身 jar 的上一级或上上级目录中是否带有 mappeek.jar；分发包内嵌时先解压到临时目录 */
    private static Path jarFromCodeSource() {
        try {
            java.security.CodeSource source = ScanAction.class.getProtectionDomain().getCodeSource();
            if (source == null || source.getLocation() == null) {
                return null;
            }
            String spec = source.getLocation().toString();
            int bang = spec.indexOf("!/");
            if (bang >= 0) {
                // 插件以 zip 分发包形式加载：jar:file:/.../mappeek-idea.zip!/mappeek-idea/lib/mappeek-idea.jar
                return extractFromDistribution(spec.substring(0, bang), spec.substring(bang + 2));
            }
            if (!spec.startsWith("file:")) {
                return null;
            }
            Path self = Paths.get(java.net.URI.create(spec));
            Path dir = Files.isDirectory(self) ? self : self.getParent();
            for (int i = 0; i < 4 && dir != null; i++) {
                Path jar = jarUnder(dir);
                if (jar != null) {
                    return jar;
                }
                dir = dir.getParent();
            }
        } catch (Throwable ignored) {
            // 取不到自身位置时继续走插件目录查找
        }
        return null;
    }

    private static Path jarUnder(Path dir) {
        Path direct = dir.resolve("mappeek.jar");
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        Path inLib = dir.resolve("lib").resolve("mappeek.jar");
        if (Files.isRegularFile(inLib)) {
            return inLib;
        }
        return null;
    }

    /** IDE 插件目录：优先系统属性，其次平台 API */
    private static List<Path> pluginRoots() {
        List<Path> roots = new ArrayList<>();
        try {
            String plugins = System.getProperty("idea.plugins.path");
            if (plugins != null && !plugins.isBlank()) {
                roots.add(Paths.get(plugins));
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        try {
            String plugins = PathManager.getPluginsPath();
            if (plugins != null && !plugins.isBlank()) {
                Path path = Paths.get(plugins);
                if (roots.stream().noneMatch(path::equals)) {
                    roots.add(path);
                }
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        return roots;
    }

    /** 在插件根目录下有限深度查找 lib/mappeek.jar，避免遍历无关文件 */
    private static Path searchJar(Path root, int depth) {
        if (root == null || depth < 0 || !Files.isDirectory(root)) {
            return null;
        }
        Path jar = jarUnder(root);
        if (jar != null) {
            return jar;
        }
        try (java.util.stream.Stream<Path> children = Files.list(root)) {
            for (Path child : (Iterable<Path>) children.filter(Files::isDirectory)::iterator) {
                Path found = searchJar(child, depth - 1);
                if (found != null) {
                    return found;
                }
            }
        } catch (IOException ignored) {
            // 无权限或已删除时跳过
        }
        return null;
    }

    /** 插件以 zip 分发包加载时，把包内的 lib/mappeek.jar 提取到临时目录 */
    private static Path extractFromDistribution(String outer, String innerPath) {
        try {
            String fileSpec = outer.startsWith("jar:") ? outer.substring(4) : outer;
            if (!fileSpec.startsWith("file:")) {
                return null;
            }
            Path zip = Paths.get(java.net.URI.create(fileSpec));
            if (!Files.isRegularFile(zip)) {
                return null;
            }
            try (java.util.zip.ZipFile zipFile = new java.util.zip.ZipFile(zip.toFile())) {
                java.util.zip.ZipEntry entry = null;
                java.util.Enumeration<? extends java.util.zip.ZipEntry> entries = zipFile.entries();
                while (entries.hasMoreElements()) {
                    java.util.zip.ZipEntry candidate = entries.nextElement();
                    String name = candidate.getName();
                    if (!candidate.isDirectory() && name.endsWith("/lib/mappeek.jar")) {
                        entry = candidate;
                        break;
                    }
                }
                if (entry == null) {
                    return null;
                }
                Path target = Paths.get(System.getProperty("java.io.tmpdir", "."))
                        .resolve("mappeek-core").resolve("mappeek.jar");
                Files.createDirectories(target.getParent());
                try (java.io.InputStream in = zipFile.getInputStream(entry)) {
                    Files.copy(in, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                return Files.isRegularFile(target) ? target : null;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String javaExecutable() {
        String home = System.getProperty("java.home");
        if (home == null) {
            return null;
        }
        Path exe = Paths.get(home, "bin", isWindows() ? "java.exe" : "java");
        return Files.isExecutable(exe) ? exe.toString() : null;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    static String detectLevel(Project project) {
        try {
            Sdk sdk = project.getService(ProjectRootManager.class).getProjectSdk();
            if (sdk != null) {
                String mapped = majorOf(sdk.getVersionString());
                if (mapped != null) {
                    return mapped;
                }
            }
        } catch (Throwable ignored) {
            // 忽略，走默认值
        }
        return "17";
    }

    private static String majorOf(String version) {
        if (version == null) {
            return null;
        }
        if (version.startsWith("1.8") || version.startsWith("1.7")) {
            return "8";
        }
        Matcher m = NUM.matcher(version);
        if (m.find()) {
            int major = Integer.parseInt(m.group(1));
            if (major >= 8 && major <= 99) {
                return String.valueOf(major);
            }
        }
        return null;
    }

    static String summarize(Path outDir) {
        try {
            Path gt = outDir.resolve("mappeek-groundtruth.csv");
            Path fields = outDir.resolve("mappeek-fields.csv");
            long apis = Files.isRegularFile(gt) ? Math.max(0, Files.readAllLines(gt, StandardCharsets.UTF_8).size() - 1) : 0;
            long fieldCount = Files.isRegularFile(fields)
                    ? Math.max(0, Files.readAllLines(fields, StandardCharsets.UTF_8).size() - 1) : 0;
            return apis + " Map endpoints, " + fieldCount + " fields";
        } catch (IOException e) {
            return "Scan finished";
        }
    }

    static String readAll(Process process) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    static String firstLines(String text, int count) {
        String[] lines = text.split("\\R");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(count, lines.length); i++) {
            if (!lines[i].isBlank()) {
                sb.append(lines[i]).append('\n');
            }
        }
        return sb.toString();
    }

    static void openFile(Project project, Path path) {
        if (!Files.isRegularFile(path)) {
            return;
        }
        VirtualFile vf = LocalFileSystem.getInstance().refreshAndFindFileByPath(path.toString());
        if (vf != null) {
            project.getService(FileEditorManager.class).openFile(vf, true);
        }
    }

    static String sanitize(String name) {
        return name == null ? "project" : name.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    static void notifyUser(Project project, String title, String content, NotificationType type) {
        NotificationGroupManager.getInstance()
                .getNotificationGroup("MapPeek")
                .createNotification(title, content, type)
                .notify(project);
    }
}
