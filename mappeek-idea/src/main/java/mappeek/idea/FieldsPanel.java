package mappeek.idea;

import com.intellij.icons.AllIcons;
import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileEditor.OpenFileDescriptor;
import com.intellij.openapi.ide.CopyPasteManager;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import org.jetbrains.annotations.NotNull;

import javax.swing.BorderFactory;
import javax.swing.DefaultCellEditor;
import javax.swing.DropMode;
import javax.swing.Icon;
import javax.swing.border.Border;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.RowSorter;
import javax.swing.SortOrder;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.TransferHandler;
import javax.swing.event.TableModelEvent;
import javax.swing.JTabbedPane;
import javax.swing.plaf.basic.BasicComboBoxEditor;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.DefaultTableModel;
import javax.swing.table.TableRowSorter;
import javax.swing.RowFilter;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.StringSelection;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * MapPeek 工具窗口：上方编辑字段说明，下方实时生成文档预览，支持一键复制。
 */
final class FieldsPanel extends JPanel {

    /** JSON Schema 允许的标量/容器类型，类型列只能从这里选，避免手输错误 */
    private static final String[] SCHEMA_TYPES =
            {"string", "integer", "number", "boolean", "array", "object"};

    /** 接口字段允许手工修改的 HTTP 方法 */
    private static final String[] HTTP_METHOD_OPTIONS =
            {"GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS"};
    private static final Set<String> HTTP_METHODS = Set.of(HTTP_METHOD_OPTIONS);

    private final Project project;
    private final JComboBox<String> targetCombo = new JComboBox<>();
    /** 当前接口的请求方式，固定下拉选择 */
    private final JComboBox<String> methodCombo = new JComboBox<>(HTTP_METHOD_OPTIONS);
    /** 当前接口：路径可直接输入，展开下拉可切换其他接口；内部仍用 apiKey 关联字段 */
    private final JComboBox<ApiItem> apiCombo = new JComboBox<>();
    private String activeApi;
    /** 当前接口标题，统一编辑后同步到该接口的所有参数行 */
    private final JTextField titleField = new JTextField();
    /** 参数表过滤关键字：只影响视图，不改动 CSV 与保存结果 */
    private final JTextField searchField = new JTextField();
    private final DefaultTableModel model;
    private final JTabbedPane tabs = new JTabbedPane();
    private final JTable requestTable;
    private final JTable responseTable;
    private final JTextArea preview = new JTextArea();
    private final JLabel statusLabel = new JLabel();
    private final Timer autoSaveTimer;
    private final Timer previewTimer;
    private TableRowSorter<DefaultTableModel> requestSorter;
    private TableRowSorter<DefaultTableModel> responseSorter;
    private JButton rescanButton;
    /** 参数区默认按树形展示，关闭后恢复完整路径平铺；仅影响视图，CSV 仍是扁平路径 */
    private final JCheckBox treeToggle = new JCheckBox(I18n.t("Tree", "树形"), true);
    private boolean treeMode = true;
    /** 已折叠的节点：direction|api|字段路径 */
    private final Set<String> collapsedFields = new HashSet<>();
    /** 存在子字段的路径，用于画展开/折叠图标 */
    private final Set<String> parentFields = new HashSet<>();

    private List<String[]> rows = new ArrayList<>();
    /** apiKey -> 接口的 HTTP 方法 + Mapping 路径，来自扫描结果 */
    private final Map<String, String> endpoints = new LinkedHashMap<>();
    /** 人工删除的扫描字段，保存时以 deleted=true 写回，防止下次扫描把它复活 */
    private final List<String[]> deletedRows = new ArrayList<>();
    /** 撤销栈：破坏性操作（删除/移动）前保存整表快照，最多保留 20 步 */
    private final java.util.ArrayDeque<UndoState> undoStack = new java.util.ArrayDeque<>();
    private final List<JButton> undoButtons = new ArrayList<>();

    private record UndoState(List<String[]> rows, List<String[]> deleted, Set<String> collapsed) {
    }
    private Path currentDir;
    private boolean loading;
    private boolean dirty;
    private boolean regenerating;
    private boolean regenPending;
    private boolean rescanning;
    private boolean copyWhenReady;
    /** 树序重建会改写 model，必须挪出 model 事件，事件里连续改写会让表格的行映射数组越界 */
    private boolean treeRebuildScheduled;

    FieldsPanel(Project project) {
        super(new BorderLayout());
        this.project = project;
        this.model = new DefaultTableModel(
                new String[]{I18n.t("API", "接口"), I18n.t("Title", "标题"), I18n.t("Dir", "方向"),
                        I18n.t("Field", "字段"), I18n.t("Type", "类型"),
                        I18n.t("Conf.", "置信度"), I18n.t("Description", "说明"),
                        I18n.t("Tree Order", "树序")}, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return column == 1 || column == 3 || column == 4 || column == 6;
            }
        };
        this.requestTable = createTable("request");
        this.responseTable = createTable("response");
        model.addTableModelListener(this::onModelChanged);
        // 编辑停下后自动落盘并重新生成文档，避免手动点保存
        this.autoSaveTimer = new Timer(900, e -> autoSave());
        autoSaveTimer.setRepeats(false);
        // 预览防抖：连续编辑时只重建一次，避免每个单元格变化都全量序列化当前接口
        this.previewTimer = new Timer(200, e -> {
            if (!isDisplayable()) {
                ((Timer) e.getSource()).stop();
                return;
            }
            updatePreview();
        });
        previewTimer.setRepeats(false);

        preview.setEditable(false);
        preview.setLineWrap(false);
        preview.setFont(new java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, 12));

        buildUi();
        refreshTargets();
    }

    private void buildUi() {
        JPanel top = new JPanel(new GridBagLayout());
        top.setBorder(BorderFactory.createEmptyBorder(4, 4, 2, 4));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(2, 4, 2, 4);
        gbc.anchor = GridBagConstraints.WEST;

        targetCombo.setPreferredSize(new Dimension(260, targetCombo.getPreferredSize().height));
        targetCombo.addActionListener(e -> {
            if (loading) {
                return;
            }
            Object selected = targetCombo.getSelectedItem();
            if (selected == null) {
                return;
            }
            Path target = baseDir().resolve(selected.toString());
            if (target.equals(currentDir)) {
                return;
            }
            // 切换目标前先把待保存的编辑落盘，避免自动保存窗口内的修改被静默丢弃
            if (dirty && currentDir != null) {
                autoSaveTimer.stop();
                if (!commitAndSave(false)) {
                    loading = true;
                    if (currentDir.getFileName() != null) {
                        targetCombo.setSelectedItem(currentDir.getFileName().toString());
                    }
                    loading = false;
                    return;
                }
            }
            loadRows(target);
        });
        addRow(top, gbc, 0, I18n.t("Target:", "目标："), targetCombo);

        // 接口 = 请求方式下拉 + 可编辑路径；路径输入框展开下拉还能切换其他接口
        methodCombo.setPreferredSize(new Dimension(96, methodCombo.getPreferredSize().height));
        methodCombo.setToolTipText(I18n.t("HTTP method of the current API",
                "当前接口的请求方式"));
        methodCombo.addActionListener(e -> onMethodChanged());
        apiCombo.setPreferredSize(new Dimension(300, apiCombo.getPreferredSize().height));
        apiCombo.setEditable(true);
        apiCombo.setEditor(new BasicComboBoxEditor() {
            @Override
            public void setItem(Object item) {
                // 编辑器里只显示路径，方法交给左侧下拉框
                super.setItem(item instanceof ApiItem apiItem ? pathOfEndpoint(apiItem.display()) : item);
            }
        });
        apiCombo.addActionListener(e -> onApiChanged());
        java.awt.Component editor = apiCombo.getEditor().getEditorComponent();
        if (editor instanceof JTextField apiEditor) {
            apiEditor.setToolTipText(I18n.t(
                    "Editable path, e.g. /api/user; use the arrow to switch APIs",
                    "路径可直接修改，例如 /api/user；点箭头可切换接口"));
            apiEditor.addActionListener(e -> commitApiEdit());
            apiEditor.addFocusListener(new FocusAdapter() {
                @Override
                public void focusLost(FocusEvent e) {
                    commitApiEdit();
                }
            });
        }
        JPanel apiRow = new JPanel(new BorderLayout(6, 0));
        apiRow.add(methodCombo, BorderLayout.WEST);
        apiRow.add(apiCombo, BorderLayout.CENTER);
        addRow(top, gbc, 1, I18n.t("API:", "接口："), apiRow);

        titleField.setToolTipText(I18n.t("Title of the current API, applied to all its parameters",
                "当前接口的标题，会同步到该接口的所有参数"));
        titleField.addActionListener(e -> applyTitle());
        titleField.addFocusListener(new FocusAdapter() {
            @Override
            public void focusLost(FocusEvent e) {
                applyTitle();
            }
        });
        addRow(top, gbc, 2, I18n.t("Title:", "标题："), titleField);

        JPanel actions = wrapBar(6, 0);
        JButton save = button(I18n.t("Save", "保存"), this::save);
        save.setToolTipText(I18n.t(
                "Saves the edits and regenerates the docs from the last scan result; "
                        + "source changes need \"Rescan\"",
                "保存编辑并按上次扫描的结构重生成文档；源码有改动请用「重新扫描」"));
        actions.add(save);
        JButton reload = new JButton(I18n.t("Reload", "重载"), AllIcons.Actions.Refresh);
        reload.setToolTipText(I18n.t(
                "Discards unsaved edits and reloads the saved result from disk; no scan, no doc changes",
                "丢弃界面上的未保存改动，重新读取磁盘上已保存的结果；不扫描源码、不改文档"));
        reload.addActionListener(e -> reload(currentDir));
        actions.add(reload);
        rescanButton = new JButton(I18n.t("Rescan", "重新扫描"), AllIcons.Actions.Execute);
        rescanButton.setToolTipText(I18n.t(
                "Rebuilds the fields from source: deleted fields come back, descriptions and titles are kept, "
                        + "and fields that no longer exist in source are dropped",
                "以源码为准重建字段：被删的参数会恢复，已填写的说明与标题保留，源码里已不存在的字段会被清除"));
        rescanButton.addActionListener(e -> rescan());
        actions.add(rescanButton);
        treeToggle.setToolTipText(I18n.t(
                "Show parameters as a tree; uncheck to show full field paths",
                "按层级树形展示参数；取消勾选后显示完整字段路径"));
        treeToggle.addActionListener(e -> applyTreeMode(treeToggle.isSelected()));
        actions.add(treeToggle);
        JLabel versionLabel = new JLabel(buildVersion());
        versionLabel.setForeground(Color.GRAY);
        actions.add(versionLabel);
        JButton reportButton = new JButton(I18n.t("Report", "报告"));
        reportButton.setToolTipText(I18n.t("Open the scan report for diagnostics",
                "打开扫描报告，排查未解析的调用链"));
        reportButton.addActionListener(e -> openReport());
        actions.add(reportButton);
        gbc.gridy = 3;
        gbc.gridx = 0;
        gbc.gridwidth = 2;
        gbc.weightx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        top.add(actions, gbc);
        gbc.gridwidth = 1;

        searchField.setToolTipText(I18n.t(
                "Filter the table by field name / type / description; press Esc to clear",
                "按字段名/类型/说明过滤参数表；按 Esc 清空"));
        searchField.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                refreshFilters();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                refreshFilters();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                refreshFilters();
            }
        });
        searchField.addKeyListener(new java.awt.event.KeyAdapter() {
            @Override
            public void keyPressed(java.awt.event.KeyEvent e) {
                if (e.getKeyCode() == java.awt.event.KeyEvent.VK_ESCAPE) {
                    searchField.setText("");
                }
            }
        });
        addRow(top, gbc, 4, I18n.t("Find:", "搜索："), searchField);

        JPanel previewHeader = wrapBar(6, 4);
        previewHeader.add(new JLabel(I18n.t("Preview", "预览")));
        previewHeader.add(button(I18n.t("Copy Document", "复制文档"), this::copyOpenApi));
        previewHeader.add(button(I18n.t("Copy Request", "复制入参"),
                () -> copy(buildSchema("request"),
                        I18n.t("Request JSON Schema copied", "入参 JSON Schema 已复制"))));
        JButton apifox = button(I18n.t("Copy Request (Apifox)", "复制入参(Apifox)"),
                () -> copyApifox("request"));
        apifox.setToolTipText(I18n.t("Copies the current API's request parameters as "
                        + "parameterName,type,required,example,constant,description "
                        + "lines for Apifox batch edit",
                "按 Apifox「批量编辑」逗号模式复制当前接口入参：参数名,类型,必需,示例值,固定参数值,说明"));
        previewHeader.add(apifox);
        JButton apifoxResponse = button(I18n.t("Copy Response (Apifox)", "复制出参(Apifox)"),
                () -> copyApifox("response"));
        apifoxResponse.setToolTipText(I18n.t("Copies the current API's response parameters in "
                        + "the same Apifox batch-edit format",
                "按 Apifox「批量编辑」逗号模式复制当前接口出参，格式与入参一致"));
        previewHeader.add(apifoxResponse);
        previewHeader.add(button(I18n.t("Copy Response", "复制出参"),
                () -> copy(buildSchema("response"),
                        I18n.t("Response JSON Schema copied", "出参 JSON Schema 已复制"))));
        statusLabel.setForeground(java.awt.Color.GRAY);
        previewHeader.add(statusLabel);

        JPanel previewPanel = new JPanel(new BorderLayout());
        previewPanel.add(previewHeader, BorderLayout.NORTH);
        previewPanel.add(new JScrollPane(preview), BorderLayout.CENTER);

        tabs.addTab(I18n.t("Request", "入参"), tablePanel(requestTable, "request"));
        tabs.addTab(I18n.t("Response", "出参"), tablePanel(responseTable, "response"));

        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT,
                tabs, previewPanel);
        split.setResizeWeight(0.55);
        split.setBorder(BorderFactory.createEmptyBorder());

        add(top, BorderLayout.NORTH);
        add(split, BorderLayout.CENTER);
    }

    /** 目标 / 接口 / 标题共用的两列表单：标签固定宽度，输入控件占满剩余空间 */
    private static void addRow(JPanel panel, GridBagConstraints gbc, int y, String label,
                               java.awt.Component field) {
        gbc.gridy = y;
        gbc.gridx = 0;
        gbc.gridwidth = 1;
        gbc.weightx = 0;
        gbc.fill = GridBagConstraints.NONE;
        panel.add(new JLabel(label), gbc);
        gbc.gridx = 1;
        gbc.weightx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        panel.add(field, gbc);
    }

    /** 共享一个 model，用 RowFilter 按方向 + 当前接口拆到两个表，编辑与保存只有一份数据 */
    private JTable createTable(String direction) {
        JTable t = new JTable(model);
        t.putClientProperty("terminateEditOnFocusLost", Boolean.TRUE);
        t.setRowHeight(24);
        // 接口与标题已经放到目标下方，表格里只留字段相关内容
        hideColumn(t, 0);
        hideColumn(t, 1);
        hideColumn(t, 2);
        hideColumn(t, 7);
        t.getColumnModel().getColumn(3).setPreferredWidth(190);
        t.getColumnModel().getColumn(4).setPreferredWidth(100);
        t.getColumnModel().getColumn(4).setCellEditor(new DefaultCellEditor(typeCombo()));
        t.getColumnModel().getColumn(5).setPreferredWidth(60);
        t.getColumnModel().getColumn(6).setPreferredWidth(300);
        t.getColumnModel().getColumn(3).setCellRenderer(new FieldTreeRenderer(direction));
        t.putClientProperty("mappeek.direction", direction);
        t.getTableHeader().setReorderingAllowed(false);
        installTreeMouse(t);
        // 参数行也支持直接拖到目标行上调整顺序
        t.setTransferHandler(new FieldReorderHandler(t));
        t.setDragEnabled(true);
        t.setDropMode(DropMode.INSERT_ROWS);
        TableRowSorter<DefaultTableModel> sorter = new TableRowSorter<>(model);
        sorter.setRowFilter(new DirectionApiFilter(direction));
        t.setRowSorter(sorter);
        for (int i = 0; i < t.getColumnCount(); i++) {
            sorter.setSortable(i, !treeMode);
        }
        if ("request".equals(direction)) {
            requestSorter = sorter;
        } else {
            responseSorter = sorter;
        }
        return t;
    }

    private static void hideColumn(JTable table, int index) {
        table.getColumnModel().getColumn(index).setMinWidth(0);
        table.getColumnModel().getColumn(index).setMaxWidth(0);
        table.getColumnModel().getColumn(index).setPreferredWidth(0);
    }

    /** 参数表按方向 + 当前接口过滤，接口为空时不显示任何行 */
    private final class DirectionApiFilter extends RowFilter<DefaultTableModel, Integer> {
        private final String direction;

        DirectionApiFilter(String direction) {
            this.direction = direction;
        }

        @Override
        public boolean include(Entry<? extends DefaultTableModel, ? extends Integer> entry) {
            Object dir = entry.getModel().getValueAt(entry.getIdentifier(), 2);
            if (dir == null || !direction.equalsIgnoreCase(dir.toString())) {
                return false;
            }
            String api = currentApi();
            if (api == null) {
                return false;
            }
            Object apiCell = entry.getModel().getValueAt(entry.getIdentifier(), 0);
            if (!api.equals(String.valueOf(apiCell))) {
                return false;
            }
            String keyword = searchField.getText().trim().toLowerCase(java.util.Locale.ROOT);
            if (!keyword.isEmpty() && !matchesKeyword(entry, keyword)) {
                return false;
            }
            if (!treeMode) {
                return true;
            }
            Object fieldCell = entry.getModel().getValueAt(entry.getIdentifier(), 3);
            return !isHiddenByCollapse(direction, api,
                    fieldCell == null ? "" : fieldCell.toString().trim());
        }

        /** 关键字命中字段名 / 类型 / 说明任意一列即保留该行 */
        private boolean matchesKeyword(Entry<? extends DefaultTableModel, ? extends Integer> entry,
                                       String keyword) {
            for (int column : new int[]{3, 4, 6}) {
                Object cell = entry.getModel().getValueAt(entry.getIdentifier(), column);
                if (cell != null && cell.toString().toLowerCase(java.util.Locale.ROOT).contains(keyword)) {
                    return true;
                }
            }
            return false;
        }
    }

    /** 切换树形/平铺：树形时关闭排序，保证父子顺序不被列排序打乱 */
    private void applyTreeMode(boolean enabled) {
        treeMode = enabled;
        collapsedFields.clear();
        applySortable(requestSorter, !enabled);
        applySortable(responseSorter, !enabled);
        rebuildTreeMeta();
        requestTable.repaint();
        responseTable.repaint();
        refreshFilters();
    }

    private static void applySortable(TableRowSorter<DefaultTableModel> sorter, boolean sortable) {
        if (sorter == null) {
            return;
        }
        for (int i = 0; i < sorter.getModel().getColumnCount(); i++) {
            sorter.setSortable(i, sortable);
        }
    }

    /** 插件版本，构建时由 build.ps1 同步自 project.properties 的 plugin.version */
    private static final String PLUGIN_VERSION = "0.1.7";

    /** 界面上显示插件版本，便于确认运行的是哪一次构建 */
    private static String buildVersion() {
        try {
            if (PLUGIN_VERSION != null && !PLUGIN_VERSION.isBlank()) {
                return "v" + PLUGIN_VERSION;
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        return "";
    }

    /** 打开最近一次扫描生成的报告，便于查看解析范围、解析失败和未归属调用链 */
    private void openReport() {
        if (currentDir == null) {
            statusLabel.setText(I18n.t("No scan result yet", "还没有扫描结果"));
            return;
        }
        Path report = currentDir.resolve("mappeek-report.md");
        if (!Files.isRegularFile(report)) {
            statusLabel.setText(I18n.t("Report not found: " + report, "未找到报告：" + report));
            return;
        }
        VirtualFile vf = LocalFileSystem.getInstance().findFileByNioFile(report);
        if (vf != null) {
            project.getService(FileEditorManager.class)
                    .openTextEditor(new OpenFileDescriptor(project, vf), true);
        }
    }

    private void refreshFilters() {
        applyFilter(requestSorter, "request");
        applyFilter(responseSorter, "response");
        resetStaleLead(requestTable);
        resetStaleLead(responseTable);
    }

    /**
     * 选中行为空时复位锚点/焦点行：clearSelection 不会清掉 lead，
     * 排序器下一次换算选中行会按旧的 lead 取到已过滤掉的空槽位而抛空指针。
     */
    private static void resetStaleLead(JTable table) {
        ListSelectionModel selection = table.getSelectionModel();
        if (selection.isSelectionEmpty() && selection.getLeadSelectionIndex() >= 0) {
            selection.setAnchorSelectionIndex(-1);
            selection.setLeadSelectionIndex(-1);
        }
    }

    private void applyFilter(TableRowSorter<DefaultTableModel> sorter, String direction) {
        if (sorter == null) {
            return;
        }
        sorter.setRowFilter(new DirectionApiFilter(direction));
        if (treeMode) {
            // 树形模式按隐藏的树序列排序，保证父节点在前、子孙紧跟父节点
            sorter.setSortKeys(java.util.Collections.singletonList(
                    new RowSorter.SortKey(7, SortOrder.ASCENDING)));
        } else {
            sorter.setSortKeys(null);
        }
    }

    /** 树形模式下点击父节点前的三角图标展开/折叠 */
    private void installTreeMouse(JTable table) {
        table.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                if (!treeMode || table.columnAtPoint(e.getPoint()) != 3) {
                    return;
                }
                int viewRow = table.rowAtPoint(e.getPoint());
                if (viewRow < 0) {
                    return;
                }
                int modelRow = table.convertRowIndexToModel(viewRow);
                if (modelRow < 0 || modelRow >= rows.size()) {
                    return;
                }
                String field = fieldAt(modelRow);
                if (!parentFields.contains(scopeKey(
                        String.valueOf(table.getClientProperty("mappeek.direction")),
                        currentApi(), field))) {
                    return;
                }
                Rectangle cell = table.getCellRect(viewRow, 3, false);
                int iconX = cell.x + treeDepth(field) * 12;
                if (e.getX() < iconX || e.getX() > iconX + 14) {
                    return;
                }
                String direction = String.valueOf(table.getClientProperty("mappeek.direction"));
                String key = scopeKey(direction, currentApi(), field);
                if (!collapsedFields.remove(key)) {
                    collapsedFields.add(key);
                }
                refreshFilters();
                table.repaint();
            }
        });
    }

    private static String scopeKey(String direction, String api, String field) {
        return direction + "|" + (api == null ? "" : api) + "|" + field;
    }

    private static int treeDepth(String field) {
        int depth = 0;
        for (int i = 0; field != null && i < field.length(); i++) {
            if (field.charAt(i) == '.') {
                depth++;
            }
        }
        return depth;
    }

    private static String treeLeaf(String field) {
        if (field == null) {
            return "";
        }
        int i = field.lastIndexOf('.');
        return i >= 0 ? field.substring(i + 1) : field;
    }

    /** 字段是否位于某个已折叠节点的子树下 */
    private boolean isHiddenByCollapse(String direction, String api, String field) {
        String scope = direction + "|" + (api == null ? "" : api) + "|";
        for (String key : collapsedFields) {
            if (!key.startsWith(scope)) {
                continue;
            }
            String path = key.substring(scope.length());
            if (field.startsWith(path + ".") || field.startsWith(path + "[].")
                    || field.startsWith(path + "[]")) {
                return true;
            }
        }
        return false;
    }

    /** 从扁平字段路径推导父节点，供树形渲染与展开/折叠使用；按接口+方向隔离 */
    private void rebuildTreeMeta() {
        parentFields.clear();
        Map<String, Set<String>> byScope = new LinkedHashMap<>();
        for (int i = 0; i < model.getRowCount(); i++) {
            String field = fieldAt(i);
            if (field.isEmpty()) {
                continue;
            }
            Object api = model.getValueAt(i, 0);
            Object dir = model.getValueAt(i, 2);
            String scope = scopeKey(dir == null ? "" : dir.toString(),
                    api == null ? "" : api.toString(), "");
            byScope.computeIfAbsent(scope, k -> new HashSet<>()).add(field);
        }
        for (Map.Entry<String, Set<String>> entry : byScope.entrySet()) {
            Set<String> allFields = entry.getValue();
            for (String field : allFields) {
                if (field.indexOf('.') < 0) {
                    continue;
                }
                String[] parts = field.split("\\.");
                String prefix = "";
                for (int j = 0; j < parts.length - 1; j++) {
                    prefix = prefix.isEmpty() ? parts[j] : prefix + "." + parts[j];
                    parentFields.add(entry.getKey() + prefix);
                    // rows[] 与 rows 两种写法都可能出现，只有真实存在对应行时才补图标
                    if (prefix.endsWith("[]")) {
                        String plain = prefix.substring(0, prefix.length() - 2);
                        if (allFields.contains(plain)) {
                            parentFields.add(entry.getKey() + plain);
                        }
                    } else if (allFields.contains(prefix + "[]")) {
                        parentFields.add(entry.getKey() + prefix + "[]");
                    }
                }
            }
        }
        updateTreeOrder();
    }

    /**
     * 生成隐藏的树序列：按接口+方向分别编号，父节点编号是子节点编号的前缀，
     * 排序后父节点在前，子孙节点紧跟父节点，同时保留同级字段首次出现的业务顺序。
     */
    private void updateTreeOrder() {
        Map<String, Map<String, Map<String, Integer>>> siblingRanks = new HashMap<>();
        Map<String, Integer> scopeRanks = new HashMap<>();
        boolean previousLoading = loading;
        loading = true;
        try {
            for (int i = 0; i < model.getRowCount(); i++) {
                String field = fieldAt(i).trim();
                if (field.isEmpty()) {
                    model.setValueAt("", i, 7);
                    continue;
                }
                Object apiCell = model.getValueAt(i, 0);
                Object dirCell = model.getValueAt(i, 2);
                String scope = (dirCell == null ? "" : dirCell.toString()) + "|"
                        + (apiCell == null ? "" : apiCell.toString());
                int scopeRank = scopeRanks.computeIfAbsent(scope, k -> scopeRanks.size());
                Map<String, Map<String, Integer>> byParent =
                        siblingRanks.computeIfAbsent(scope, k -> new HashMap<>());
                String parent = "";
                StringBuilder order = new StringBuilder(pad4(scopeRank));
                for (String segment : field.split("\\.")) {
                    if (segment.isEmpty()) {
                        continue;
                    }
                    Map<String, Integer> ranks =
                            byParent.computeIfAbsent(parent, k -> new LinkedHashMap<>());
                    Integer rank = ranks.get(segment);
                    if (rank == null) {
                        rank = ranks.size();
                        ranks.put(segment, rank);
                    }
                    order.append('.').append(pad4(rank));
                    parent = parent.isEmpty() ? segment : parent + "." + segment;
                }
                model.setValueAt(order.toString(), i, 7);
            }
        } finally {
            loading = previousLoading;
        }
    }

    /** 树形模式下字段列只显示叶子名并缩进；平铺模式保持完整路径 */
    private final class FieldTreeRenderer extends DefaultTableCellRenderer {
        private final String direction;

        FieldTreeRenderer(String direction) {
            this.direction = direction;
            setHorizontalAlignment(LEFT);
        }

        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected,
                                                       boolean hasFocus, int row, int column) {
            JLabel label = (JLabel) super.getTableCellRendererComponent(table, value, isSelected,
                    hasFocus, row, column);
            String full = value == null ? "" : value.toString();
            if (!treeMode) {
                label.setText(full);
                label.setIcon(null);
                label.setBorder(treeBorder(0));
                label.setToolTipText(null);
                return label;
            }
            int depth = treeDepth(full);
            boolean parent = parentFields.contains(scopeKey(direction, currentApi(), full));
            boolean collapsed = collapsedFields.contains(scopeKey(direction, currentApi(), full));
            label.setText(treeLeaf(full));
            label.setBorder(treeBorder(depth));
            // 复用静态图标与缩进边框：渲染器每次重绘都会被调用，避免每次都分配新对象
            label.setIcon(parent ? (collapsed ? COLLAPSED_ICON : EXPANDED_ICON) : BlankIcon.INSTANCE);
            label.setToolTipText(full);
            return label;
        }
    }

    private static final Icon EXPANDED_ICON = new ArrowIcon(true);
    private static final Icon COLLAPSED_ICON = new ArrowIcon(false);
    private static final Border[] DEPTH_BORDERS = new Border[16];

    /** 按层级复用缩进边框，避免渲染器每个单元格每次重绘都新建 Border */
    private static Border treeBorder(int depth) {
        int d = Math.max(0, Math.min(depth, DEPTH_BORDERS.length - 1));
        Border border = DEPTH_BORDERS[d];
        if (border == null) {
            border = BorderFactory.createEmptyBorder(0, d * 12, 0, 0);
            DEPTH_BORDERS[d] = border;
        }
        return border;
    }

    /** 展开/折叠三角图标 */
    private static final class ArrowIcon implements Icon {
        private final boolean expanded;

        ArrowIcon(boolean expanded) {
            this.expanded = expanded;
        }

        @Override
        public int getIconWidth() {
            return 12;
        }

        @Override
        public int getIconHeight() {
            return 12;
        }

        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(Color.GRAY);
            if (expanded) {
                g2.fillPolygon(new int[]{x + 2, x + 10, x + 6}, new int[]{y + 4, y + 4, y + 9}, 3);
            } else {
                g2.fillPolygon(new int[]{x + 4, x + 9, x + 4}, new int[]{y + 2, y + 6, y + 10}, 3);
            }
            g2.dispose();
        }
    }

    /** 叶子节点占位图标，保证同层级文字左对齐 */
    private static final class BlankIcon implements Icon {
        static final BlankIcon INSTANCE = new BlankIcon();

        @Override
        public int getIconWidth() {
            return 12;
        }

        @Override
        public int getIconHeight() {
            return 12;
        }

        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            // 不绘制
        }
    }

    /**
     * 按钮栏：工具窗口被拖窄时按钮自动折行，避免整排按钮被裁掉。
     * 宽度仍按单行上报，高度按当前可用宽度计算，宽度变化后重新校验父容器以生效。
     */
    private static JPanel wrapBar(int hgap, int vgap) {
        JPanel bar = new JPanel(new WrapLayout(FlowLayout.LEFT, hgap, vgap));
        bar.addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(ComponentEvent e) {
                // 换行后高度变了，父容器需要按新宽度重新分配空间
                bar.revalidate();
            }
        });
        return bar;
    }

    /** 会换行的 FlowLayout：折行只影响高度，首选宽度始终按单行计算，避免来回抖动 */
    private static final class WrapLayout extends FlowLayout {
        WrapLayout(int align, int hgap, int vgap) {
            super(align, hgap, vgap);
        }

        @Override
        public Dimension preferredLayoutSize(Container target) {
            return layoutSize(target);
        }

        private Dimension layoutSize(Container target) {
            synchronized (target.getTreeLock()) {
                Insets insets = target.getInsets();
                int hgap = getHgap();
                int vgap = getVgap();
                int rowLimit = availableWidth(target) - insets.left - insets.right - hgap * 2;
                int singleRow = 0;
                int rowWidth = 0;
                int rowHeight = 0;
                int totalHeight = 0;
                for (Component child : target.getComponents()) {
                    if (!child.isVisible()) {
                        continue;
                    }
                    Dimension size = child.getPreferredSize();
                    singleRow += (singleRow > 0 ? hgap : 0) + size.width;
                    if (rowWidth > 0 && rowWidth + hgap + size.width > rowLimit) {
                        totalHeight += (totalHeight > 0 ? vgap : 0) + rowHeight;
                        rowWidth = 0;
                        rowHeight = 0;
                    }
                    rowWidth += (rowWidth > 0 ? hgap : 0) + size.width;
                    rowHeight = Math.max(rowHeight, size.height);
                }
                if (rowWidth > 0) {
                    totalHeight += (totalHeight > 0 ? vgap : 0) + rowHeight;
                }
                return new Dimension(singleRow + insets.left + insets.right + hgap * 2,
                        totalHeight + insets.top + insets.bottom + vgap * 2);
            }
        }

        /** 已布局时用自身宽度，尚未布局时退回父容器宽度，都拿不到就当作不限宽 */
        private static int availableWidth(Component target) {
            int width = target.getWidth();
            if (width <= 0 && target.getParent() != null) {
                width = target.getParent().getWidth();
            }
            return width > 0 ? width : Integer.MAX_VALUE;
        }

        @Override
        public void layoutContainer(Container target) {
            synchronized (target.getTreeLock()) {
                Insets insets = target.getInsets();
                int hgap = getHgap();
                int vgap = getVgap();
                int startX = insets.left + hgap;
                int rightLimit = target.getWidth() - insets.right - hgap;
                int x = startX;
                int y = insets.top + vgap;
                int rowHeight = 0;
                for (Component child : target.getComponents()) {
                    if (!child.isVisible()) {
                        continue;
                    }
                    Dimension size = child.getPreferredSize();
                    if (x > startX && x + size.width > rightLimit) {
                        x = startX;
                        y += rowHeight + vgap;
                        rowHeight = 0;
                    }
                    child.setBounds(x, y, size.width, size.height);
                    x += size.width + hgap;
                    rowHeight = Math.max(rowHeight, size.height);
                }
            }
        }
    }

    /** 每个方向表格上方提供手动新增/删除/上移下移参数；删除需要先选中并二次确认 */
    private JPanel tablePanel(JTable table, String direction) {
        JButton add = new JButton(I18n.t("Add", "添加"), AllIcons.General.Add);
        add.setToolTipText(I18n.t("Adds a parameter to the current API; select a parameter first "
                        + "to add it as a sub-field of that parameter",
                "为当前接口添加参数；先选中某个参数，即可添加为该参数的子字段"));
        add.addActionListener(e -> addRow(direction, table));
        JButton up = new JButton(I18n.t("Up", "上移"), AllIcons.Actions.MoveUp);
        up.setToolTipText(I18n.t("Moves the selected parameter and its sub-fields one position up; "
                        + "rows can also be dragged directly",
                "把选中的参数（含子字段）上移一位，也可以直接拖动行调整顺序"));
        up.addActionListener(e -> moveField(table, -1));
        JButton down = new JButton(I18n.t("Down", "下移"), AllIcons.Actions.MoveDown);
        down.setToolTipText(I18n.t("Moves the selected parameter and its sub-fields one position down; "
                        + "rows can also be dragged directly",
                "把选中的参数（含子字段）下移一位，也可以直接拖动行调整顺序"));
        down.addActionListener(e -> moveField(table, 1));
        JButton undo = new JButton(I18n.t("Undo", "撤销"), AllIcons.Actions.Undo);
        undo.setEnabled(false);
        undo.setToolTipText(I18n.t("Restores the parameter list before the last delete or move",
                "恢复到上一次删除或移动之前的参数列表"));
        undo.addActionListener(e -> undoLast());
        undoButtons.add(undo);
        JButton delete = new JButton(I18n.t("Delete", "删除"), AllIcons.General.Remove);
        delete.setEnabled(false);
        delete.setToolTipText(I18n.t("Deletes the selected parameters; they can be restored with Rescan",
                "删除选中的参数，之后可用「重新扫描」恢复"));
        delete.addActionListener(e -> deleteRows(table));
        table.getSelectionModel().addListSelectionListener(e -> {
            if (e.getValueIsAdjusting()) {
                return;
            }
            int count = table.getSelectedRowCount();
            delete.setEnabled(count > 0);
            delete.setText(count > 1
                    ? I18n.t("Delete (" + count + ")", "删除 (" + count + ")")
                    : I18n.t("Delete", "删除"));
        });
        JPanel bar = new JPanel(new BorderLayout());
        JPanel addBar = wrapBar(6, 2);
        addBar.add(add);
        addBar.add(up);
        addBar.add(down);
        addBar.add(undo);
        JPanel deleteBar = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 2));
        deleteBar.add(delete);
        bar.add(deleteBar, BorderLayout.EAST);
        // 放在 CENTER 才能拿到「删除按钮之外的剩余宽度」，窗口变窄时这一排才会折行
        bar.add(addBar, BorderLayout.CENTER);
        JPanel panel = new JPanel(new BorderLayout());
        panel.add(bar, BorderLayout.NORTH);
        panel.add(new JScrollPane(table), BorderLayout.CENTER);
        return panel;
    }

    /**
     * 上移/下移当前参数：只在同一个接口、同一方向内调整同级字段的顺序，
     * 子字段随父节点整体移动，顺序会写回 CSV 并作为导出文档的字段顺序。
     */
    private void moveField(JTable table, int delta) {
        if (rescanning || currentDir == null) {
            return;
        }
        if (table.isEditing() && !table.getCellEditor().stopCellEditing()) {
            return;
        }
        int[] selected = table.getSelectedRows();
        if (selected.length == 0) {
            statusLabel.setText(I18n.t("Select a parameter to move first", "请先选中要移动的参数"));
            return;
        }
        int modelRow = table.convertRowIndexToModel(selected[0]);
        if (modelRow < 0 || modelRow >= model.getRowCount() || modelRow >= rows.size()) {
            return;
        }
        List<String[]> snapshot = snapshotRows();
        String api = snapshot.get(modelRow)[0];
        String dir = snapshot.get(modelRow)[1];
        String field = snapshot.get(modelRow)[2].trim();
        String parent = parentOf(field);
        LinkedHashMap<String, List<String>> children = fieldChildrenOf(snapshot, api, dir);
        List<String> siblings = children.get(parent);
        if (siblings == null || !siblings.contains(field)) {
            return;
        }
        int index = siblings.indexOf(field);
        int target = index + delta;
        if (target < 0 || target >= siblings.size()) {
            statusLabel.setText(delta < 0
                    ? I18n.t("Already the first parameter", "已经是第一个参数了")
                    : I18n.t("Already the last parameter", "已经是最后一个参数了"));
            return;
        }
        Collections.swap(siblings, index, target);
        pushUndo();
        applyFieldOrder(snapshot, api, dir, siblings, field);
    }

    /** 拖动参数行调整顺序：拖到目标行上，整块落到目标兄弟之前或之后 */
    private void moveFieldTo(JTable table, int fromModelRow, int dropViewRow) {
        if (rescanning || currentDir == null || fromModelRow < 0) {
            return;
        }
        if (table.isEditing() && !table.getCellEditor().stopCellEditing()) {
            return;
        }
        List<String[]> snapshot = snapshotRows();
        if (fromModelRow >= snapshot.size()) {
            return;
        }
        String api = snapshot.get(fromModelRow)[0];
        String dir = snapshot.get(fromModelRow)[1];
        String field = snapshot.get(fromModelRow)[2].trim();
        LinkedHashMap<String, List<String>> children = fieldChildrenOf(snapshot, api, dir);
        List<String> siblings = children.get(parentOf(field));
        if (siblings == null || !siblings.contains(field)) {
            return;
        }
        // 表格当前显示顺序，用于把拖放位置换算成同级字段
        List<Integer> viewOrder = new ArrayList<>();
        for (int viewRow = 0; viewRow < table.getRowCount(); viewRow++) {
            int modelRow = table.convertRowIndexToModel(viewRow);
            if (modelRow >= 0 && modelRow < snapshot.size()) {
                viewOrder.add(modelRow);
            }
        }
        int fromView = viewOrder.indexOf(fromModelRow);
        if (fromView < 0 || dropViewRow == fromView || dropViewRow == fromView + 1) {
            return; // 原位落下，不需要移动
        }
        List<String> order = new ArrayList<>(siblings);
        order.remove(field);
        int position = order.size();
        if (dropViewRow <= 0) {
            position = 0;
        } else if (dropViewRow < viewOrder.size()) {
            // 按同级字段在表格里的整块范围判断落点：落在块的上半部分放前面，下半部分放后面
            for (int i = 0; i < order.size(); i++) {
                String sibling = order.get(i);
                int start = -1;
                int end = -1;
                for (int viewRow = 0; viewRow < viewOrder.size(); viewRow++) {
                    String rowField = snapshot.get(viewOrder.get(viewRow))[2].trim();
                    if (isSelfOrDescendant(rowField, sibling)) {
                        if (start < 0) {
                            start = viewRow;
                        }
                        end = viewRow;
                    }
                }
                if (start < 0) {
                    continue;
                }
                if (dropViewRow <= start) {
                    position = i;
                    break;
                }
                if (dropViewRow <= end) {
                    position = i + (dropViewRow > start + (end - start) / 2 ? 1 : 0);
                    break;
                }
            }
        }
        if (position == siblings.indexOf(field)) {
            return;
        }
        order.add(position, field);
        pushUndo();
        applyFieldOrder(snapshot, api, dir, order, field);
    }

    /** 同名字段或它的子孙都属于同一个移动块 */
    private static boolean isSelfOrDescendant(String field, String parent) {
        return field.equals(parent) || isDescendantField(field, parent);
    }

    /**
     * 按新的同级顺序挪动被移动的子树：只把这一个字段及其子孙整块搬到目标同级位置，
     * 其余行（含父行缺失的手工字段）保持原位，避免移动一处就重排整个接口的行。
     */
    private void applyFieldOrder(List<String[]> snapshot, String api, String dir,
                                 List<String> order, String field) {
        int moveTo = Math.max(0, order.indexOf(field));
        List<Integer> groupIndexes = new ArrayList<>();
        List<Integer> blockIndexes = new ArrayList<>();
        for (int i = 0; i < snapshot.size(); i++) {
            String[] row = snapshot.get(i);
            if (!api.equals(row[0]) || !dir.equalsIgnoreCase(row[1])) {
                continue;
            }
            groupIndexes.add(i);
            if (isSelfOrDescendant(row[2].trim(), field)) {
                blockIndexes.add(i);
            }
        }
        if (blockIndexes.isEmpty()) {
            return;
        }
        List<String[]> block = new ArrayList<>();
        for (int index : blockIndexes) {
            block.add(snapshot.get(index));
        }
        List<String[]> rest = new ArrayList<>();
        for (int index : groupIndexes) {
            if (!blockIndexes.contains(index)) {
                rest.add(snapshot.get(index));
            }
        }
        // 有前一个同级字段就落在它整块之后，否则落在下一个同级字段整块之前
        String parent = parentOf(field);
        int at;
        if (moveTo > 0) {
            String previous = order.get(moveTo - 1);
            at = rest.size();
            for (int i = 0; i < rest.size(); i++) {
                if (isSelfOrDescendant(rest.get(i)[2].trim(), previous)) {
                    at = i + 1;
                }
            }
        } else {
            String next = order.size() > 1 ? order.get(1) : "";
            at = -1;
            for (int i = 0; i < rest.size() && !next.isEmpty(); i++) {
                if (isSelfOrDescendant(rest.get(i)[2].trim(), next)) {
                    at = i;
                    break;
                }
            }
            if (at < 0) {
                for (int i = 0; i < rest.size(); i++) {
                    if (parent.equals(parentOf(rest.get(i)[2].trim()))) {
                        at = i;
                        break;
                    }
                }
            }
            if (at < 0) {
                at = 0;
            }
        }
        rest.addAll(at, block);
        int next = 0;
        for (int i = 0; i < snapshot.size(); i++) {
            String[] row = snapshot.get(i);
            if (api.equals(row[0]) && dir.equalsIgnoreCase(row[1])) {
                snapshot.set(i, rest.get(next++));
            }
        }
        rows = snapshot;
        renderRows(field);
    }

    /** 参数行拖动排序：把行拖到目标位置后调整同级顺序，子字段随父节点整体移动 */
    private final class FieldReorderHandler extends TransferHandler {
        private final JTable table;

        FieldReorderHandler(JTable table) {
            this.table = table;
        }

        @Override
        public int getSourceActions(JComponent c) {
            return MOVE;
        }

        @Override
        protected Transferable createTransferable(JComponent c) {
            int viewRow = table.getSelectedRow();
            if (viewRow < 0 || rescanning || currentDir == null) {
                return null;
            }
            return new RowTransfer(table.convertRowIndexToModel(viewRow));
        }

        @Override
        public boolean canImport(TransferSupport support) {
            return support.isDrop() && support.getComponent() == table
                    && support.isDataFlavorSupported(RowTransfer.FLAVOR);
        }

        @Override
        public boolean importData(TransferSupport support) {
            if (!canImport(support)) {
                return false;
            }
            try {
                Object data = support.getTransferable().getTransferData(RowTransfer.FLAVOR);
                JTable.DropLocation location = (JTable.DropLocation) support.getDropLocation();
                moveFieldTo(table, (Integer) data, location.getRow());
                return true;
            } catch (UnsupportedFlavorException | IOException ex) {
                return false;
            }
        }
    }

    /** 拖动中的行号，只在工具窗口内部流转 */
    private static final class RowTransfer implements Transferable {
        static final DataFlavor FLAVOR = new DataFlavor(Integer.class, "MapPeek field row");

        private final int row;

        RowTransfer(int row) {
            this.row = row;
        }

        @Override
        public DataFlavor[] getTransferDataFlavors() {
            return new DataFlavor[]{FLAVOR};
        }

        @Override
        public boolean isDataFlavorSupported(DataFlavor flavor) {
            return FLAVOR.equals(flavor);
        }

        @Override
        public Object getTransferData(DataFlavor flavor) throws UnsupportedFlavorException {
            if (!isDataFlavorSupported(flavor)) {
                throw new UnsupportedFlavorException(flavor);
            }
            return row;
        }
    }

    /** 四位序号：树形排序键需要按字典序可比，这里手工补零，避免每行都走 String.format */
    private static String pad4(int value) {
        String digits = Integer.toString(value);
        if (digits.length() >= 4) {
            return digits;
        }
        StringBuilder sb = new StringBuilder(4);
        for (int i = digits.length(); i < 4; i++) {
            sb.append('0');
        }
        return sb.append(digits).toString();
    }

    /** 把界面上的编辑结果同步成一份新的字段行，供排序时使用 */
    private List<String[]> snapshotRows() {
        List<String[]> out = new ArrayList<>();
        for (int i = 0; i < model.getRowCount() && i < rows.size(); i++) {
            // 保留 13 个固定列之外的未知扩展列，否则上移/下移后保存会静默丢掉新版本插件写入的列
            String[] copy = Arrays.copyOf(rows.get(i), Math.max(13, rows.get(i).length));
            copy[2] = fieldAt(i);
            copy[3] = typeAt(i);
            Object desc = model.getValueAt(i, 6);
            copy[6] = desc == null ? "" : desc.toString().trim();
            out.add(copy);
        }
        return out;
    }

    /** 破坏性操作前压栈；栈满时丢弃最旧一步，避免长时间编辑占用过多内存 */
    private void pushUndo() {
        undoStack.push(new UndoState(snapshotRows(), copyRows(deletedRows),
                new LinkedHashSet<>(collapsedFields)));
        while (undoStack.size() > 20) {
            undoStack.removeLast();
        }
        updateUndoButtons();
    }

    /** 撤销上一步删除/移动：整表快照回填后重建表格、树序、接口下拉与预览 */
    private void undoLast() {
        UndoState state = undoStack.poll();
        if (state == null) {
            return;
        }
        rows = copyRows(state.rows());
        deletedRows.clear();
        deletedRows.addAll(copyRows(state.deleted()));
        collapsedFields.clear();
        collapsedFields.addAll(state.collapsed());
        renderRows(null);
        rebuildEndpoints();
        rebuildApiCombo();
        dirty = true;
        autoSaveTimer.restart();
        updateUndoButtons();
        statusLabel.setText(I18n.t("Undid the last parameter change", "已撤销上一步参数操作"));
    }

    private void updateUndoButtons() {
        boolean enabled = !undoStack.isEmpty();
        for (JButton button : undoButtons) {
            button.setEnabled(enabled);
        }
    }

    private static List<String[]> copyRows(List<String[]> source) {
        List<String[]> out = new ArrayList<>(source.size());
        for (String[] row : source) {
            out.add(Arrays.copyOf(row, Math.max(13, row.length)));
        }
        return out;
    }

    /** 字段的直接父路径：a.b -> a，a[].b -> a[]，顶层字段 -> 空串 */
    private static String parentOf(String field) {
        int i = field.lastIndexOf('.');
        return i > 0 ? field.substring(0, i) : "";
    }

    /** 该接口+方向的字段层级：父路径 -> 子字段名，子字段按首次出现顺序排列 */
    private static LinkedHashMap<String, List<String>> fieldChildrenOf(
            List<String[]> list, String api, String dir) {
        LinkedHashMap<String, List<String>> children = new LinkedHashMap<>();
        for (String[] row : list) {
            if (!api.equals(row[0]) || !dir.equalsIgnoreCase(row[1])) {
                continue;
            }
            String field = row[2] == null ? "" : row[2].trim();
            if (field.isEmpty()) {
                continue;
            }
            List<String> names = children.computeIfAbsent(parentOf(field), k -> new ArrayList<>());
            if (!names.contains(field)) {
                names.add(field);
            }
        }
        return children;
    }

    /** 用 rows 重建表格，并重新计算树序、过滤与预览；selectField 用于移动后保持选中 */
    private void renderRows(String selectField) {
        boolean previous = loading;
        loading = true;
        try {
            model.setRowCount(0);
            for (String[] r : rows) {
                model.addRow(new Object[]{r[0], r.length > 7 ? r[7] : "", r[1], r[2],
                        normalizeType(r[3], "string"), r[5], r[6], ""});
            }
        } finally {
            loading = previous;
        }
        rebuildTreeMeta();
        refreshFilters();
        updateTabTitles();
        updatePreview();
        if (selectField != null) {
            for (int i = 0; i < rows.size(); i++) {
                if (!selectField.equals(fieldAt(i))) {
                    continue;
                }
                for (JTable target : new JTable[]{requestTable, responseTable}) {
                    int index = target.convertRowIndexToView(i);
                    if (index >= 0) {
                        target.setRowSelectionInterval(index, index);
                        target.scrollRectToVisible(target.getCellRect(index, 3, true));
                        break;
                    }
                }
                break;
            }
        }
        dirty = true;
        statusLabel.setText(I18n.t("Pending save...", "待保存…"));
        autoSaveTimer.restart();
    }

    private void addRow(String direction, JTable table) {
        if (rescanning) {
            return;
        }
        if (currentDir == null) {
            notifyUser(I18n.t("Nothing to edit", "没有可编辑的字段"),
                    I18n.t("Run a scan in the project first.", "请先在项目里执行扫描。"),
                    NotificationType.WARNING);
            return;
        }
        if (table.isEditing() && !table.getCellEditor().stopCellEditing()) {
            return;
        }
        String apiKey = currentApi();
        if (apiKey == null) {
            apiKey = apiKeyFor(table);
        }
        if (apiKey == null) {
            notifyUser(I18n.t("Nothing to edit", "没有可编辑的字段"),
                    I18n.t("Run a scan in the project first.", "请先在项目里执行扫描。"),
                    NotificationType.WARNING);
            return;
        }
        // 选中某个参数时，新参数加在它下面，支持在任意深层级继续添加；未选中时加到该接口的一级参数末尾
        String anchor = selectedFieldOf(table, apiKey, direction);
        String field = uniqueFieldName(apiKey, direction, anchor);
        String summary = titleField.getText().trim();
        String[] row = new String[]{apiKey, direction, field, "string", "false", "manual",
                "", summary, "false", rootArrayFlag(rootArrayOf(apiKey, direction)),
                endpointOf(apiKey), "false", ""};
        int index = Math.min(fieldInsertIndex(apiKey, direction, anchor),
                Math.min(rows.size(), model.getRowCount()));
        rows.add(index, row);
        model.insertRow(index, new Object[]{apiKey, summary, direction, field,
                "string", "manual", "", ""});
        // 子字段加在折叠的父节点下时先展开，否则新行会被折叠隐藏
        collapsedFields.remove(scopeKey(direction, apiKey, anchor));
        markParentObject(apiKey, direction, anchor);
        // 树序重建会重排视图行号，等重建完成后再选中并进入编辑，避免编辑到别的行
        SwingUtilities.invokeLater(() -> {
            int view = table.convertRowIndexToView(index);
            if (view < 0) {
                return;
            }
            table.setRowSelectionInterval(view, view);
            table.scrollRectToVisible(table.getCellRect(view, 3, true));
            table.editCellAt(view, 3);
        });
    }

    /** 选中行对应的字段（限定当前接口 + 方向），作为新增参数的父级；未选中返回空串 */
    private String selectedFieldOf(JTable table, String apiKey, String direction) {
        int[] selected = table.getSelectedRows();
        if (selected.length == 0) {
            return "";
        }
        int modelRow = table.convertRowIndexToModel(selected[0]);
        if (modelRow < 0 || modelRow >= rows.size()) {
            return "";
        }
        String[] row = rows.get(modelRow);
        if (!apiKey.equals(row[0]) || !direction.equalsIgnoreCase(row[1])) {
            return "";
        }
        return fieldAt(modelRow);
    }

    /** 新参数的插入位置：父级子树最后一行的后面；没有父级时接在该接口 + 方向的末尾 */
    private int fieldInsertIndex(String apiKey, String direction, String anchor) {
        int end = -1;
        int afterAnchor = -1;
        for (int i = 0; i < model.getRowCount() && i < rows.size(); i++) {
            String[] row = rows.get(i);
            if (!apiKey.equals(row[0]) || !direction.equalsIgnoreCase(row[1])) {
                continue;
            }
            end = i;
            if (!anchor.isEmpty() && isSelfOrDescendant(fieldAt(i), anchor)) {
                afterAnchor = i;
            }
        }
        if (end < 0) {
            return rows.size();
        }
        return afterAnchor >= 0 ? afterAnchor + 1 : end + 1;
    }

    /** 加上子字段后把父级的标量类型改成 object，避免导出的父节点仍被标注成 string */
    private void markParentObject(String apiKey, String direction, String anchor) {
        if (anchor.isEmpty()) {
            return;
        }
        for (int i = 0; i < model.getRowCount() && i < rows.size(); i++) {
            String[] row = rows.get(i);
            if (!apiKey.equals(row[0]) || !direction.equalsIgnoreCase(row[1])
                    || !anchor.equals(fieldAt(i))) {
                continue;
            }
            Object cell = model.getValueAt(i, 4);
            String type = normalizeType(cell == null ? "" : cell.toString(), "string");
            if (!"object".equals(type) && !"array".equals(type)) {
                model.setValueAt("object", i, 4);
            }
            return;
        }
    }

    private void deleteRows(JTable table) {
        if (rescanning) {
            return;
        }
        if (table.isEditing() && !table.getCellEditor().stopCellEditing()) {
            return;
        }
        int[] selected = table.getSelectedRows();
        if (selected.length == 0) {
            statusLabel.setText(I18n.t("Select a row to delete first", "请先选中要删除的参数"));
            return;
        }
        // 树形模式下删除父节点时连带删除所有子孙，避免留下孤立字段
        Set<Integer> targets = new LinkedHashSet<>();
        for (int viewRow : selected) {
            int modelRow = table.convertRowIndexToModel(viewRow);
            if (modelRow < 0 || modelRow >= rows.size()) {
                continue;
            }
            targets.add(modelRow);
            if (!treeMode) {
                continue;
            }
            String api = rows.get(modelRow)[0];
            String dir = rows.get(modelRow)[1];
            String field = rows.get(modelRow)[2];
            for (int j = 0; j < rows.size(); j++) {
                String[] row = rows.get(j);
                if (api.equals(row[0]) && dir.equalsIgnoreCase(row[1])
                        && isDescendantField(row[2], field)) {
                    targets.add(j);
                }
            }
        }
        List<Integer> targetRows = new ArrayList<>(targets);
        targetRows.sort(Comparator.reverseOrder());
        int sure = Messages.showYesNoDialog(project,
                I18n.t("Delete the " + targetRows.size()
                                + " selected parameter(s)?\nScanned fields can be restored with \"Rescan\".",
                        "确定删除选中的 " + targetRows.size()
                                + " 个参数吗？\n扫描出来的字段可用「重新扫描」恢复。"),
                I18n.t("Delete Parameters", "删除参数"), Messages.getWarningIcon());
        if (sure != Messages.YES) {
            return;
        }
        pushUndo();
        for (int index : targetRows) {
            if (index < 0 || index >= rows.size()) {
                continue;
            }
            String[] origin = rows.remove(index);
            // 扫描出来的字段要留下删除标记；人工新增的字段直接移除即可
            if (!"manual".equalsIgnoreCase(origin[5])) {
                // 删除标记行同样保留扩展列
                String[] marker = Arrays.copyOf(origin, Math.max(13, origin.length));
                marker[8] = "true";
                deletedRows.add(marker);
            }
            model.removeRow(index);
        }
        statusLabel.setText(I18n.t("Parameter deleted", "已删除参数"));
    }

    /** child 是否是 parent 的子孙字段 */
    private static boolean isDescendantField(String child, String parent) {
        if (parent == null || parent.isEmpty() || child == null) {
            return false;
        }
        return child.startsWith(parent + ".")
                || child.startsWith(parent + "[].")
                || (!parent.endsWith("[]") && child.startsWith(parent + "[]"));
    }

    /** 新增行归属的接口：优先当前选中行，其次是当前表格第一行，最后取任意已有行 */
    private String apiKeyFor(JTable table) {
        int[] selected = table.getSelectedRows();
        if (selected.length > 0) {
            int index = table.convertRowIndexToModel(selected[0]);
            if (index >= 0 && index < rows.size()) {
                return rows.get(index)[0];
            }
        }
        if (table.getRowCount() > 0) {
            int index = table.convertRowIndexToModel(0);
            if (index >= 0 && index < rows.size()) {
                return rows.get(index)[0];
            }
        }
        return rows.isEmpty() ? null : rows.get(0)[0];
    }

    private String currentApi() {
        return activeApi;
    }

    private String endpointOf(String apiKey) {
        String endpoint = endpoints.get(apiKey);
        return endpoint == null ? "" : endpoint;
    }

    /** 界面展示用：优先显示 Mapping 的「方法 + 路径」，老数据回退到 Java 方法标识 */
    private String displayOf(String apiKey) {
        String endpoint = endpointOf(apiKey);
        return endpoint.isEmpty() ? apiKey : endpoint;
    }

    private void rebuildEndpoints() {
        endpoints.clear();
        for (String[] row : rows) {
            if (row.length > 10 && !row[10].isBlank()) {
                endpoints.putIfAbsent(row[0], row[10].trim());
            }
        }
        for (String[] row : deletedRows) {
            if (row.length > 10 && !row[10].isBlank()) {
                endpoints.putIfAbsent(row[0], row[10].trim());
            }
        }
    }

    /** 切换接口后刷新表格过滤、请求方式、标题框与页签计数 */
    private void onApiChanged() {
        if (loading) {
            return;
        }
        Object selected = apiCombo.getSelectedItem();
        if (selected instanceof ApiItem item) {
            if (!item.key().equals(activeApi)) {
                activeApi = item.key();
                applyApiFilter();
                syncApiFields();
                updateTabTitles();
            }
            return;
        }
        // 路径输入框里用户输入的内容
        if (selected instanceof String) {
            commitApiEdit();
        }
    }

    private void onMethodChanged() {
        if (loading || rescanning || activeApi == null) {
            return;
        }
        applyEndpoint(activeApi, selectedMethod(), currentPathOf(activeApi));
    }

    /** 提交路径输入框：请求方式取左侧下拉，路径取编辑框 */
    private void commitApiEdit() {
        if (loading || rescanning || activeApi == null) {
            return;
        }
        java.awt.Component editor = apiCombo.getEditor().getEditorComponent();
        String text = editor instanceof JTextField field ? field.getText() : "";
        applyEndpoint(activeApi, selectedMethod(), text);
        syncApiComboSelection();
    }

    private void applyEndpoint(String apiKey, String method, String rawPath) {
        String path = rawPath == null ? "" : rawPath.trim();
        if (path.isEmpty()) {
            return;
        }
        // 兼容直接粘贴「GET /api/x」的情况
        int space = path.indexOf(' ');
        if (space > 0) {
            String maybe = path.substring(0, space).trim().toUpperCase(java.util.Locale.ROOT);
            if (HTTP_METHODS.contains(maybe)) {
                method = maybe;
                path = path.substring(space + 1).trim();
            }
        }
        if (path.isEmpty()) {
            return;
        }
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        String normalizedMethod = method == null || method.isBlank() ? "GET" : method.trim();
        String endpoint = (normalizedMethod + " " + path).trim();
        if (endpoint.equals(endpointOf(apiKey))) {
            return;
        }
        endpoints.put(apiKey, endpoint);
        markEndpointEdited(rows, apiKey, endpoint);
        markEndpointEdited(deletedRows, apiKey, endpoint);
        dirty = true;
        statusLabel.setText(I18n.t("Pending save...", "待保存…"));
        schedulePreviewUpdate();
        rebuildApiCombo();
        autoSaveTimer.restart();
    }

    private String selectedMethod() {
        Object selected = methodCombo.getSelectedItem();
        return selected == null ? "GET" : selected.toString();
    }

    private String currentPathOf(String apiKey) {
        return pathOfEndpoint(endpointOf(apiKey));
    }

    private static String pathOfEndpoint(String endpoint) {
        String text = endpoint == null ? "" : endpoint.trim();
        int space = text.indexOf(' ');
        return space > 0 ? text.substring(space + 1).trim() : text;
    }

    private void markEndpointEdited(List<String[]> list, String apiKey, String endpoint) {
        for (int i = 0; i < list.size(); i++) {
            String[] row = list.get(i);
            if (!apiKey.equals(row[0])) {
                continue;
            }
            String[] updated = row.length > 12 ? row : Arrays.copyOf(row, 13);
            updated[10] = endpoint;
            updated[11] = "true";
            list.set(i, updated);
        }
    }

    private String methodOf(String apiKey) {
        String endpoint = endpointOf(apiKey);
        int space = endpoint.indexOf(' ');
        return space > 0 ? endpoint.substring(0, space).trim() : "GET";
    }

    private void syncApiComboSelection() {
        if (activeApi == null) {
            return;
        }
        loading = true;
        try {
            for (int i = 0; i < apiCombo.getItemCount(); i++) {
                if (apiCombo.getItemAt(i).key().equals(activeApi)) {
                    apiCombo.setSelectedIndex(i);
                    break;
                }
            }
        } finally {
            loading = false;
        }
    }

    private void applyApiFilter() {
        if (requestSorter != null) {
            requestSorter.setRowFilter(new DirectionApiFilter("request"));
        }
        if (responseSorter != null) {
            responseSorter.setRowFilter(new DirectionApiFilter("response"));
        }
    }

    /** 同步接口相关的控件：请求方式、标题和提示 */
    private void syncApiFields() {
        String api = currentApi();
        titleField.setEnabled(api != null);
        titleField.setText(api == null ? "" : titleOf(api));
        titleField.setCaretPosition(0);
        apiCombo.setToolTipText(api == null ? null : displayOf(api) + "  (" + api + ")");
        boolean previous = loading;
        loading = true;
        try {
            methodCombo.setSelectedItem(api == null ? null : methodOf(api));
        } finally {
            loading = previous;
        }
    }

    /** 标题统一按接口保存：同步到该接口的所有参数行，由自动保存落盘 */
    private void applyTitle() {
        String api = currentApi();
        if (loading || rescanning || api == null) {
            return;
        }
        String text = titleField.getText().trim();
        boolean changed = false;
        loading = true;
        try {
            for (int i = 0; i < model.getRowCount() && i < rows.size(); i++) {
                if (!api.equals(rows.get(i)[0])) {
                    continue;
                }
                Object old = model.getValueAt(i, 1);
                if (!text.equals(old == null ? "" : old.toString().trim())) {
                    model.setValueAt(text, i, 1);
                    changed = true;
                }
            }
        } finally {
            loading = false;
        }
        if (changed) {
            dirty = true;
            schedulePreviewUpdate();
            statusLabel.setText(I18n.t("Pending save...", "待保存…"));
            autoSaveTimer.restart();
        }
    }

    private void rebuildApiCombo() {
        Set<String> keys = new LinkedHashSet<>();
        for (String[] row : rows) {
            keys.add(row[0]);
        }
        // 全部参数被删除后接口仍然保留，方便继续手动补充字段
        for (String[] row : deletedRows) {
            keys.add(row[0]);
        }
        String previous = activeApi;
        loading = true;
        try {
            apiCombo.removeAllItems();
            List<ApiItem> items = new ArrayList<>();
            for (String key : keys) {
                items.add(new ApiItem(key, displayOf(key)));
            }
            for (ApiItem item : items) {
                apiCombo.addItem(item);
            }
            int index = -1;
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).key().equals(previous)) {
                    index = i;
                    break;
                }
            }
            if (index < 0 && !items.isEmpty()) {
                index = 0;
            }
            if (index >= 0) {
                activeApi = items.get(index).key();
                apiCombo.setSelectedIndex(index);
            } else {
                activeApi = null;
            }
        } finally {
            loading = false;
        }
        applyApiFilter();
        syncApiFields();
    }

    private String uniqueFieldName(String apiKey, String direction) {
        return uniqueFieldName(apiKey, direction, "");
    }

    /** 生成不冲突的字段路径；parent 非空时生成它的子字段（a[] -> a[].newField） */
    private String uniqueFieldName(String apiKey, String direction, String parent) {
        Set<String> used = new HashSet<>();
        for (String[] row : snapshotRows()) {
            if (row[0].equals(apiKey) && direction.equalsIgnoreCase(row[1])) {
                used.add(row[2]);
            }
        }
        String base = parent.isEmpty() ? "newField" : parent + ".newField";
        String name = base;
        int n = 1;
        while (used.contains(name)) {
            name = base + (++n);
        }
        return name;
    }

    private int rootArrayOf(String apiKey, String direction) {
        int depth = 0;
        for (String[] row : rows) {
            if (row[0].equals(apiKey) && direction.equalsIgnoreCase(row[1])) {
                depth = Math.max(depth, rootArrayDepth(row));
            }
        }
        return depth;
    }

    private static String rootArrayFlag(int depth) {
        return depth > 0 ? String.valueOf(depth) : "false";
    }

    /** 兼容旧值 true/false，新值直接写数组层数 */
    private static int rootArrayDepth(String[] row) {
        if (row.length <= 9) {
            return 0;
        }
        String value = row[9] == null ? "" : row[9].trim();
        if ("true".equalsIgnoreCase(value)) {
            return 1;
        }
        if ("false".equalsIgnoreCase(value) || value.isEmpty()) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(value));
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    /** 当前接口的标题：优先取表格里的值，参数全部删除后回退到删除标记里的标题 */
    private String titleOf(String apiKey) {
        boolean visible = false;
        for (int i = 0; i < model.getRowCount() && i < rows.size(); i++) {
            if (apiKey.equals(rows.get(i)[0])) {
                visible = true;
                Object title = model.getValueAt(i, 1);
                String text = title == null ? "" : title.toString().trim();
                if (!text.isEmpty()) {
                    return text;
                }
            }
        }
        if (visible) {
            return "";
        }
        for (String[] row : deletedRows) {
            if (apiKey.equals(row[0]) && row.length > 7 && !row[7].isBlank()) {
                return row[7].trim();
            }
        }
        return "";
    }

    private String fieldAt(int index) {
        Object cell = model.getValueAt(index, 3);
        return cell == null ? "" : cell.toString().trim();
    }

    /** 类型列的下拉编辑器：只能选 JSON Schema 支持的类型，从源头避免手输错误 */
    private static JComboBox<String> typeCombo() {
        JComboBox<String> combo = new JComboBox<String>(SCHEMA_TYPES) {
            @Override
            public void setSelectedItem(Object item) {
                super.setSelectedItem(normalizeType(item == null ? null : item.toString(), "string"));
            }
        };
        combo.setMaximumRowCount(SCHEMA_TYPES.length);
        combo.setToolTipText(I18n.t("JSON Schema type", "JSON Schema 类型"));
        return combo;
    }

    /** 类型列当前值归一后的结果，预览与保存共用 */
    private String typeAt(int index) {
        Object cell = model.getValueAt(index, 4);
        return normalizeType(cell == null ? "" : cell.toString(), "string");
    }

    /** 把 Java / 数据库类型归一成 JSON Schema 类型，规则与核心共用 TextRules，空值回退到扫描结果 */
    static String normalizeType(String raw, String fallback) {
        return mappeek.TextRules.normalizeType(raw, fallback);
    }

    private void updateTabTitles() {
        int req = 0;
        int resp = 0;
        String api = currentApi();
        for (String[] r : rows) {
            if (api != null && !api.equals(r[0])) {
                continue;
            }
            if ("request".equals(r[1])) {
                req++;
            } else {
                resp++;
            }
        }
        tabs.setTitleAt(0, I18n.t("Request", "入参") + " (" + req + ")");
        tabs.setTitleAt(1, I18n.t("Response", "出参") + " (" + resp + ")");
    }

    private JButton button(String text, Runnable action) {
        JButton b = new JButton(text);
        b.addActionListener(e -> action.run());
        return b;
    }

    // ==================== 数据加载 ====================

    private Path baseDir() {
        return Paths.get(project.getBasePath() == null ? "." : project.getBasePath()).resolve(".mappeek");
    }

    void reload(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return;
        }
        refreshTargets();
        loading = true;
        targetCombo.setSelectedItem(dir.getFileName().toString());
        loading = false;
        loadRows(dir);
    }

    void reloadLatest() {
        Path pending = ScanAction.pendingDir(project);
        if (pending != null && Files.isDirectory(pending)) {
            reload(pending);
            return;
        }
        Path latest = newestTarget();
        if (latest != null) {
            reload(latest);
        }
    }

    private Path newestTarget() {
        Path base = baseDir();
        if (!Files.isDirectory(base)) {
            return null;
        }
        try (Stream<Path> dirs = Files.list(base)) {
            return dirs.filter(Files::isDirectory)
                    .filter(d -> Files.isRegularFile(d.resolve("mappeek-edit.csv")))
                    .max(Comparator.comparingLong(this::lastModified))
                    .orElse(null);
        } catch (IOException ex) {
            return null;
        }
    }

    private long lastModified(Path dir) {
        try {
            return Files.getLastModifiedTime(dir.resolve("mappeek-edit.csv")).toMillis();
        } catch (IOException ex) {
            return 0L;
        }
    }

    private void refreshTargets() {
        Path base = baseDir();
        loading = true;
        targetCombo.removeAllItems();
        if (Files.isDirectory(base)) {
            try (Stream<Path> dirs = Files.list(base)) {
                dirs.filter(Files::isDirectory)
                        .filter(d -> Files.isRegularFile(d.resolve("mappeek-edit.csv")))
                        .sorted(Comparator.comparingLong(this::lastModified).reversed())
                        .forEach(d -> targetCombo.addItem(d.getFileName().toString()));
            } catch (IOException ignored) {
                // 目录不存在或不可读时保持空列表
            }
        }
        loading = false;
    }

    private void loadRows(Path dir) {
        if (currentDir != null && !currentDir.equals(dir)) {
            activeApi = null; // 切换目标后重新选择接口
        }
        currentDir = dir;
        autoSaveTimer.stop();
        dirty = false;
        statusLabel.setText("");
        List<String[]> all = FieldCsv.readRows(dir.resolve("mappeek-edit.csv"));
        rows = new ArrayList<>();
        deletedRows.clear();
        collapsedFields.clear();
        // 换目标或重扫后行已重建，旧快照不再有意义
        undoStack.clear();
        updateUndoButtons();
        loading = true;
        model.setRowCount(0);
        for (String[] r : all) {
            if (r.length > 8 && "true".equalsIgnoreCase(r[8])) {
                deletedRows.add(r);
                continue;
            }
            rows.add(r);
            model.addRow(new Object[]{r[0], r.length > 7 ? r[7] : "", r[1],
                    r[2], normalizeType(r[3], "string"), r[5], r[6], ""});
        }
        loading = false;
        rebuildTreeMeta();
        rebuildEndpoints();
        rebuildApiCombo();
        refreshFilters();
        updateTabTitles();
        updatePreview();
    }

    private void onModelChanged(TableModelEvent event) {
        if (loading) {
            return;
        }
        scheduleTreeRebuild();
        updateTabTitles();
        schedulePreviewUpdate();
        if (currentDir == null) {
            return;
        }
        dirty = true;
        statusLabel.setText(I18n.t("Pending save...", "待保存…"));
        autoSaveTimer.restart();
    }

    /**
     * 树序需要写回 model，但不能在 model 事件里同步写：
     * 插入行时行排序器的映射还没刷新完，此时再触发单元格更新会让 JTable 用旧的行数换算视图行号而越界。
     * 统一合并到本次事件处理结束之后再重建。
     */
    private void scheduleTreeRebuild() {
        if (treeRebuildScheduled) {
            return;
        }
        treeRebuildScheduled = true;
        SwingUtilities.invokeLater(() -> {
            treeRebuildScheduled = false;
            if (loading) {
                return;
            }
            // 逐个写树序会触发单元格更新，排序器此时仍在用旧的视图映射换算当前选中行会抛 NPE，
            // 先记住选中行、清空选中，重建并重新过滤后再按原字段选回去
            String keepRequest = selectedRowKey(requestTable);
            String keepResponse = selectedRowKey(responseTable);
            requestTable.clearSelection();
            responseTable.clearSelection();
            resetStaleLead(requestTable);
            resetStaleLead(responseTable);
            rebuildTreeMeta();
            // 树序变了要重新过滤排序，否则新增行会停在表格末尾
            refreshFilters();
            selectRowKey(requestTable, keepRequest);
            selectRowKey(responseTable, keepResponse);
            requestTable.repaint();
            responseTable.repaint();
        });
    }

    /** 选中行的稳定标识：接口|方向|字段路径，用于树序重建前后保持选中 */
    private String selectedRowKey(JTable table) {
        int viewRow = table.getSelectedRow();
        if (viewRow < 0) {
            return null;
        }
        int modelRow = table.convertRowIndexToModel(viewRow);
        if (modelRow < 0 || modelRow >= rows.size()) {
            return null;
        }
        String[] row = rows.get(modelRow);
        String field = fieldAt(modelRow);
        return field.isEmpty() ? null : row[0] + "|" + row[1] + "|" + field;
    }

    private void selectRowKey(JTable table, String key) {
        if (key == null) {
            return;
        }
        for (int i = 0; i < model.getRowCount() && i < rows.size(); i++) {
            String[] row = rows.get(i);
            String field = fieldAt(i);
            if (field.isEmpty() || !key.equals(row[0] + "|" + row[1] + "|" + field)) {
                continue;
            }
            int view = table.convertRowIndexToView(i);
            if (view >= 0) {
                table.setRowSelectionInterval(view, view);
            }
            return;
        }
    }

    // ==================== 保存与生成 ====================

    /** 保存按钮：立即落盘并重新生成文档 */
    private void save() {
        if (rescanning) {
            return;
        }
        autoSaveTimer.stop();
        if (!commitAndSave(true)) {
            return;
        }
        regenerateDocs(true);
    }

    /** 停止编辑后自动落盘；正在生成文档时先记下，等本轮结束再补一次 */
    private void autoSave() {
        if (currentDir == null || !dirty) {
            return;
        }
        if (requestTable.isEditing() || responseTable.isEditing()) {
            autoSaveTimer.restart();
            return;
        }
        if (regenerating) {
            return; // 本轮生成结束后 onRegenerated 会按 dirty 再补一次
        }
        if (rescanning) {
            return; // 重新扫描结束后会重新载入最新结果
        }
        if (!commitAndSave(false)) {
            return;
        }
        regenerateDocs(false);
    }

    /** 用扫描参数重新生成 mappeek-openapi.json / mappeek-api.md */
    private void regenerateDocs(boolean interactive) {
        if (currentDir == null) {
            return;
        }
        Map<String, String> props = readProps(currentDir.resolve("mappeek-target.properties"));
        if (props.get("src") == null) {
            if (interactive) {
                notifyUser(I18n.t("Saved", "已保存"),
                        I18n.t("Scan parameters are missing, so the docs were not regenerated. "
                                        + "Please run a scan again.",
                                "缺少扫描参数，未重新生成文档，请重新扫描一次。"),
                        NotificationType.WARNING);
            }
            return;
        }
        if (regenerating) {
            regenPending = true;
            return;
        }
        if (rescanning) {
            regenPending = true;
            return;
        }
        regenerating = true;
        statusLabel.setText(I18n.t("Updating docs...", "正在更新文档…"));
        final Path dir = currentDir;
        final String src = props.get("src");
        // 有结构快照时只重生成文档，不解析源码；老目录没有快照才回退到全量扫描
        final boolean docsOnly = Files.isRegularFile(dir.resolve("mappeek-model.json"));
        ProgressManager.getInstance().run(new Task.Backgroundable(project,
                I18n.t("MapPeek: Updating docs", "MapPeek：更新文档"), false) {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                indicator.setText(I18n.t("Regenerating docs with the latest fields",
                        "正在按最新字段更新文档"));
                indicator.setIndeterminate(true);
                try {
                    ScanAction.RunResult result = docsOnly
                            ? ScanAction.runDocs(project, src, dir)
                            : ScanAction.runRaw(project, src, resolveProp(props),
                                    props.get("only"), props.get("level"), dir);
                    ApplicationManager.getApplication().invokeLater(
                            () -> onRegenerated(dir, result, interactive));
                } catch (IOException | InterruptedException ex) {
                    ApplicationManager.getApplication().invokeLater(() -> {
                        regenerating = false;
                        statusLabel.setText(I18n.t("Doc update failed", "文档更新失败"));
                        notifyUser(I18n.t("Generation error", "生成异常"),
                                String.valueOf(ex.getMessage()), NotificationType.ERROR);
                    });
                }
            }
        });
    }

    private void onRegenerated(Path dir, ScanAction.RunResult result, boolean interactive) {
        regenerating = false;
        if (result.code() != 0) {
            copyWhenReady = false;
            statusLabel.setText(I18n.t("Doc update failed", "文档更新失败"));
            notifyUser(I18n.t("Doc generation failed (exit code " + result.code() + ")",
                            "生成文档失败（退出码 " + result.code() + "）"),
                    ScanAction.firstLines(result.output(), 8), NotificationType.ERROR);
        } else if (interactive) {
            // 用户可能在重生成期间切换了目标：只刷新仍是当前目标的那个目录
            if (dir.equals(currentDir)) {
                loadRows(dir);
            }
            notifyUser(I18n.t("Saved and docs updated", "已保存并更新文档"),
                    I18n.t("Regenerated mappeek-api.md and mappeek-openapi.json.",
                            "已重新生成 mappeek-api.md 和 mappeek-openapi.json。"),
                    NotificationType.INFORMATION);
        } else {
            statusLabel.setText(I18n.t("Auto-saved", "已自动保存") + " "
                    + java.time.LocalTime.now().withNano(0));
        }
        if (dirty || regenPending) {
            regenPending = false;
            autoSaveTimer.restart();
        } else if (copyWhenReady) {
            copyWhenReady = false;
            copyOpenApi();
        }
    }

    // ==================== 重新扫描 ====================

    /** 从源码重新扫描：以源码结果为准重建字段，保留已填写的说明与标题，丢弃源码里已不存在的旧字段 */
    private void rescan() {
        if (rescanning) {
            return;
        }
        if (currentDir == null) {
            notifyUser(I18n.t("Nothing to rescan", "没有可重新扫描的目标"),
                    I18n.t("Run a scan in the project first.", "请先在项目里执行扫描。"),
                    NotificationType.WARNING);
            return;
        }
        if (regenerating) {
            statusLabel.setText(I18n.t("Updating docs, please retry shortly",
                    "正在更新文档，请稍后再试"));
            return;
        }
        Map<String, String> props = readProps(currentDir.resolve("mappeek-target.properties"));
        String src = props.get("src");
        if (src == null || src.isBlank()) {
            notifyUser(I18n.t("Rescan not available", "无法重新扫描"),
                    I18n.t("Scan parameters are missing. Select the directory or class in the project tree "
                                    + "and run \"Scan & Edit Fields (MapPeek)\" again.",
                            "缺少扫描参数，请在项目树中重新选择目录或类并执行「扫描并编辑字段（MapPeek）」。"),
                    NotificationType.WARNING);
            return;
        }
        autoSaveTimer.stop();
        if (!commitAndSave(false)) {
            return;
        }
        // 删除标记只用于抑制扫描结果；重新扫描使用不含标记的副本，让源码里的字段全部回来
        Path cleanOverrides = currentDir.resolve("mappeek-edit-rescan.csv");
        try {
            FieldCsv.write(cleanOverrides, new ArrayList<>(rows));
        } catch (IOException ex) {
            notifyUser(I18n.t("Rescan failed", "重新扫描失败"),
                    String.valueOf(ex.getMessage()), NotificationType.ERROR);
            return;
        }
        String resolve = resolveProp(props);
        if (resolve == null || resolve.isBlank()) {
            resolve = src;
        }
        String level = props.get("level");
        if (level == null || level.isBlank()) {
            level = ScanAction.detectLevel(project);
        }
        final String only = props.getOrDefault("only", "");
        final String scanResolve = resolve;
        final String scanLevel = level;
        rescanning = true;
        setEditingEnabled(false);
        statusLabel.setText(I18n.t("Rescanning source...", "正在重新扫描源码…"));
        final Path dir = currentDir;
        ProgressManager.getInstance().run(new Task.Backgroundable(project,
                I18n.t("MapPeek: Rescanning", "MapPeek：重新扫描"), false) {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                indicator.setText(I18n.t("Reading endpoints from source again",
                        "正在从源码重新读取接口"));
                indicator.setIndeterminate(true);
                try {
                    ScanAction.RunResult result = ScanAction.runRaw(project, src, scanResolve,
                            only, scanLevel, dir, cleanOverrides, true);
                    ApplicationManager.getApplication().invokeLater(() -> onRescanned(dir, result));
                } catch (IOException | InterruptedException ex) {
                    ApplicationManager.getApplication().invokeLater(() -> {
                        rescanning = false;
                        setEditingEnabled(true);
                        statusLabel.setText(I18n.t("Rescan failed", "重新扫描失败"));
                        notifyUser(I18n.t("Rescan failed", "重新扫描失败"),
                                String.valueOf(ex.getMessage()), NotificationType.ERROR);
                    });
                } finally {
                    try {
                        Files.deleteIfExists(cleanOverrides);
                    } catch (IOException ignored) {
                        // 临时文件清理失败不影响扫描结果
                    }
                }
            }
        });
    }

    private void onRescanned(Path dir, ScanAction.RunResult result) {
        rescanning = false;
        regenPending = false;
        setEditingEnabled(true);
        if (result.code() != 0) {
            statusLabel.setText(I18n.t("Rescan failed", "重新扫描失败"));
            notifyUser(I18n.t("Rescan failed (exit code " + result.code() + ")",
                            "重新扫描失败（退出码 " + result.code() + "）"),
                    ScanAction.firstLines(result.output(), 8), NotificationType.ERROR);
            return;
        }
        loadRows(dir);
        statusLabel.setText(I18n.t("Rescanned", "已重新扫描"));
        notifyUser(I18n.t("Parameters reloaded from source", "已从源码重新获取参数"),
                I18n.t("Deleted fields are back, descriptions and titles are kept, "
                                + "and fields no longer present in source were dropped.",
                        "已删除的参数已恢复，说明与标题保持不变，源码里已不存在的字段已清除。"),
                NotificationType.INFORMATION);
    }

    private void setEditingEnabled(boolean enabled) {
        if (rescanButton != null) {
            rescanButton.setEnabled(enabled);
        }
        requestTable.setEnabled(enabled);
        responseTable.setEnabled(enabled);
        apiCombo.setEnabled(enabled);
        methodCombo.setEnabled(enabled);
        titleField.setEnabled(enabled && currentApi() != null);
    }

    private boolean commitAndSave(boolean interactive) {
        if (currentDir == null) {
            if (interactive) {
                notifyUser(I18n.t("Nothing to save", "没有可保存的字段"),
                        I18n.t("Run a scan in the project first.", "请先在项目里执行扫描。"),
                        NotificationType.WARNING);
            }
            return false;
        }
        if ((requestTable.isEditing() && !requestTable.getCellEditor().stopCellEditing())
                || (responseTable.isEditing() && !responseTable.getCellEditor().stopCellEditing())) {
            if (interactive) {
                Messages.showWarningDialog(project,
                        I18n.t("Finish editing the current cell before saving.",
                                "请先完成当前单元格的编辑再保存。"), "MapPeek");
            }
            return false;
        }
        LinkedHashMap<String, String> summaries = new LinkedHashMap<>();
        for (int i = 0; i < model.getRowCount(); i++) {
            if (i >= rows.size()) {
                break;
            }
            Object title = model.getValueAt(i, 1);
            String text = title == null ? "" : title.toString().trim();
            if (!text.isEmpty()) {
                summaries.putIfAbsent(rows.get(i)[0], text);
            }
        }
        List<String[]> out = new ArrayList<>();
        Set<String> visibleKeys = new HashSet<>();
        for (int i = 0; i < model.getRowCount(); i++) {
            if (i >= rows.size()) {
                break;
            }
            String[] origin = rows.get(i);
            String field = fieldAt(i);
            if (field.isEmpty()) {
                if (interactive) {
                    Messages.showWarningDialog(project,
                            I18n.t("Field name cannot be empty.", "字段名不能为空。"), "MapPeek");
                } else {
                    statusLabel.setText(I18n.t("Field name cannot be empty", "字段名不能为空"));
                }
                return false;
            }
            Object desc = model.getValueAt(i, 6);
            Object typeCell = model.getValueAt(i, 4);
            String type = normalizeType(typeCell == null ? "" : typeCell.toString(), origin[3]);
            String summary = summaries.get(origin[0]);
            out.add(withExtras(new String[]{origin[0], origin[1], field, type, origin[4], origin[5],
                    desc == null ? "" : desc.toString().trim(),
                    summary == null ? "" : summary, "false",
                    origin.length > 9 ? origin[9] : "false",
                    origin.length > 10 ? origin[10] : endpointOf(origin[0]),
                    origin.length > 11 ? origin[11] : "false",
                    origin.length > 12 ? origin[12] : ""}, origin));
            visibleKeys.add(origin[0] + "|" + origin[1] + "|" + field);
        }
        List<String[]> write = new ArrayList<>(out);
        List<String[]> keepDeleted = new ArrayList<>();
        for (String[] deleted : deletedRows) {
            String key = deleted[0] + "|" + deleted[1] + "|" + deleted[2];
            if (visibleKeys.contains(key)) {
                continue; // 又被手动加回来了，删除标记失效
            }
            // 固定列之外的扩展列一并复制，避免删除标记行把未知列丢掉
            String[] marker = Arrays.copyOf(deleted, Math.max(13, deleted.length));
            marker[8] = "true";
            write.add(marker);
            keepDeleted.add(marker);
        }
        try {
            FieldCsv.write(currentDir.resolve("mappeek-edit.csv"), write);
            rows = out;
            deletedRows.clear();
            deletedRows.addAll(keepDeleted);
            dirty = false;
            return true;
        } catch (IOException ex) {
            if (interactive) {
                Messages.showErrorDialog(project, String.valueOf(ex.getMessage()),
                        I18n.t("Save failed", "保存失败"));
            } else {
                statusLabel.setText(I18n.t("Auto-save failed", "自动保存失败"));
                notifyUser(I18n.t("Auto-save failed", "自动保存失败"),
                        String.valueOf(ex.getMessage()), NotificationType.ERROR);
            }
            return false;
        }
    }

    /** 把来源行里固定 13 列之外的扩展列追加到新行，保证保存流程不丢未知列 */
    private static String[] withExtras(String[] row, String[] origin) {
        if (origin == null || origin.length <= row.length) {
            return row;
        }
        String[] merged = Arrays.copyOf(row, origin.length);
        System.arraycopy(origin, row.length, merged, row.length, origin.length - row.length);
        return merged;
    }

    private Map<String, String> readProps(Path file) {
        Map<String, String> map = new LinkedHashMap<>();
        if (!Files.isRegularFile(file)) {
            return map;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                int i = line.indexOf('=');
                if (i > 0) {
                    map.put(line.substring(0, i).trim(), line.substring(i + 1).trim());
                }
            }
        } catch (IOException ignored) {
            // 缺少参数时由调用方提示
        }
        return map;
    }

    /** 解析范围：新版本核心写 resolveRoots（'|' 分隔），老目录只有 resolve 一个路径 */
    private static String resolveProp(Map<String, String> props) {
        String roots = props.get("resolveRoots");
        return roots == null || roots.isBlank() ? props.get("resolve") : roots;
    }

    // ==================== 预览生成 ====================

    /** 预览防抖入口：编辑过程中只重置计时器，停下后再重建一次预览文本 */
    private void schedulePreviewUpdate() {
        previewTimer.restart();
    }

    private void updatePreview() {
        preview.setText(buildDocument());
        preview.setCaretPosition(0);
    }

    private String buildDocument() {
        LinkedHashMap<String, LinkedHashMap<String, Node>> data = collectTree();
        LinkedHashMap<String, String> titles = new LinkedHashMap<>();
        for (int i = 0; i < model.getRowCount() && i < rows.size(); i++) {
            Object title = model.getValueAt(i, 1);
            String text = title == null ? "" : title.toString().trim();
            if (!text.isEmpty()) {
                titles.putIfAbsent(rows.get(i)[0], text);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, LinkedHashMap<String, Node>> api : data.entrySet()) {
            sb.append("## ").append(displayOf(api.getKey()));
            String title = titles.get(api.getKey());
            if (title != null) {
                sb.append(" — ").append(title);
            }
            sb.append("\n\n");
            for (Map.Entry<String, Node> dir : api.getValue().entrySet()) {
                sb.append("### ").append(dir.getKey()).append("\n\n```json\n");
                sb.append(renderRoot(dir.getValue())).append("\n```\n\n");
            }
        }
        return sb.toString().trim();
    }

    private static String directionOf(String raw) {
        return "request".equals(raw) ? I18n.t("Request", "入参") : I18n.t("Response", "出参");
    }

    private LinkedHashMap<String, LinkedHashMap<String, Node>> collectTree() {
        LinkedHashMap<String, LinkedHashMap<String, Node>> data = new LinkedHashMap<>();
        for (int i = 0; i < model.getRowCount() && i < rows.size(); i++) {
            String[] origin = rows.get(i);
            String field = fieldAt(i);
            if (field.isEmpty()) {
                continue;
            }
            String direction = directionOf(origin[1]);
            Object desc = model.getValueAt(i, 6);
            Node root = data.computeIfAbsent(origin[0], k -> new LinkedHashMap<>())
                    .computeIfAbsent(direction, k -> new Node());
            root.rootArray = Math.max(root.rootArray, rootArrayDepth(origin));
            root.insert(field, typeAt(i), desc == null ? "" : desc.toString().trim(),
                    "true".equalsIgnoreCase(origin[4]),
                    origin.length > 12 ? origin[12].trim() : "");
        }
        return data;
    }

    /** direction 为 request / response 时只导出该方向的 JSON Schema，null 表示入参 + 出参 */
    private String buildSchema(String directionFilter) {
        LinkedHashMap<String, Node> sections = collectSections(directionFilter);
        if (sections.isEmpty()) {
            return "";
        }
        if (sections.size() == 1) {
            return schemaOf(sections.values().iterator().next(), 0);
        }
        StringBuilder sb = new StringBuilder("{\n");
        int index = 0;
        for (Map.Entry<String, Node> entry : sections.entrySet()) {
            index++;
            sb.append(pad(1)).append(jsonStr(entry.getKey())).append(": ")
                    .append(schemaOf(entry.getValue(), 1));
            if (index < sections.size()) {
                sb.append(',');
            }
            sb.append('\n');
        }
        sb.append('}');
        return sb.toString();
    }

    /** 复制核心生成的 OpenAPI 文档；有未落盘的编辑时先保存并等文档更新完再复制 */
    private void copyOpenApi() {
        if (currentDir == null) {
            notifyUser(I18n.t("Nothing to copy", "没有可复制的文档"),
                    I18n.t("Run a scan in the project first.", "请先在项目里执行扫描。"),
                    NotificationType.WARNING);
            return;
        }
        if (dirty) {
            autoSaveTimer.stop();
            if (!commitAndSave(false)) {
                return;
            }
            regenerateDocs(false);
        }
        if (regenerating) {
            copyWhenReady = true;
            notifyUser(I18n.t("Updating docs", "正在更新文档"),
                    I18n.t("The document will be copied to the clipboard as soon as it is up to date.",
                            "文档更新完成后会自动复制到剪贴板。"),
                    NotificationType.INFORMATION);
            return;
        }
        Path file = currentDir.resolve("mappeek-openapi.json");
        if (!Files.isRegularFile(file)) {
            notifyUser(I18n.t("OpenAPI file not found", "未找到 OpenAPI 文件"),
                    I18n.t("Run a scan again to generate mappeek-openapi.json.",
                            "请重新扫描一次以生成 mappeek-openapi.json。"),
                    NotificationType.WARNING);
            return;
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            CopyPasteManager.getInstance().setContents(new StringSelection(text));
            notifyUser(I18n.t("OpenAPI copied", "OpenAPI 文档已复制"),
                    I18n.t("Save it as .json and import into Apifox, or paste it into an existing OpenAPI file.",
                            "保存为 .json 即可导入 Apifox，或粘贴进已有的 OpenAPI 文件。"),
                    NotificationType.INFORMATION);
        } catch (IOException ex) {
            notifyUser(I18n.t("Failed to read OpenAPI", "读取 OpenAPI 失败"),
                    String.valueOf(ex.getMessage()), NotificationType.ERROR);
        }
    }

    /** direction 为 request / response 时只收集该方向，null 表示全部；不受表格选中行影响 */
    private LinkedHashMap<String, Node> collectSections(String directionFilter) {
        LinkedHashMap<String, Node> sections = new LinkedHashMap<>();
        for (int i = 0; i < model.getRowCount() && i < rows.size(); i++) {
            String[] origin = rows.get(i);
            if (directionFilter != null && !directionFilter.equals(origin[1])) {
                continue;
            }
            String field = fieldAt(i);
            if (field.isEmpty()) {
                continue;
            }
            String direction = directionOf(origin[1]);
            Object desc = model.getValueAt(i, 6);
            Node root = sections.computeIfAbsent(displayOf(origin[0]) + " " + direction, k -> new Node());
            root.rootArray = Math.max(root.rootArray, rootArrayDepth(origin));
            root.insert(field, typeAt(i), desc == null ? "" : desc.toString().trim(),
                    "true".equalsIgnoreCase(origin[4]),
                    origin.length > 12 ? origin[12].trim() : "");
        }
        return sections;
    }

    private static String schemaOf(Node node, int indent) {
        String current = schemaObject(node, indent + node.rootArray);
        for (int i = node.rootArray - 1; i >= 0; i--) {
            current = "{\n" + pad(indent + i + 1) + jsonStr("type") + ": " + jsonStr("array") + ",\n"
                    + pad(indent + i + 1) + jsonStr("items") + ": " + current
                    + "\n" + pad(indent + i) + "}";
        }
        return current;
    }

    private static String schemaObject(Node node, int indent) {
        List<String> parts = new ArrayList<>();
        parts.add(jsonStr("type") + ": " + jsonStr("object"));
        if (!node.desc.isEmpty()) {
            parts.add(jsonStr("description") + ": " + jsonStr(node.desc));
        }
        List<String> required = new ArrayList<>();
        for (Map.Entry<String, Node> entry : node.children.entrySet()) {
            if (entry.getValue().required) {
                required.add(jsonStr(entry.getKey()));
            }
        }
        if (!required.isEmpty()) {
            parts.add(jsonStr("required") + ": [" + String.join(", ", required) + "]");
        }
        List<String> props = new ArrayList<>();
        for (Map.Entry<String, Node> entry : node.children.entrySet()) {
            props.add(pad(indent + 2) + jsonStr(entry.getKey()) + ": "
                    + valueOf(entry.getValue(), indent + 2));
        }
        if (props.isEmpty()) {
            parts.add(jsonStr("properties") + ": {}");
        } else {
            parts.add(jsonStr("properties") + ": {\n" + String.join(",\n", props) + "\n"
                    + pad(indent + 1) + "}");
        }
        if (node.wildcard != null) {
            parts.add(jsonStr("additionalProperties") + ": " + valueOf(node.wildcard, indent + 1));
        }
        return "{\n" + pad(indent + 1) + String.join(",\n" + pad(indent + 1), parts)
                + "\n" + pad(indent) + "}";
    }

    private static String valueOf(Node node, int indent) {
        if (!node.children.isEmpty() || node.wildcard != null) {
            if (node.array) {
                return "{\n" + pad(indent + 1) + jsonStr("type") + ": " + jsonStr("array") + ",\n"
                        + pad(indent + 1) + jsonStr("items") + ": "
                        + schemaObject(node, indent + 1) + "\n" + pad(indent) + "}";
            }
            return schemaObject(node, indent);
        }
        // 类型判定与核心导出共用 SchemaRules；[] 只在外层统一包一层 array，避免 string 上挂 items
        String type = mappeek.SchemaRules.resolveType(false, node.type);
        StringBuilder sb = new StringBuilder("{\n").append(pad(indent + 1))
                .append(jsonStr("type")).append(": ").append(jsonStr(type));
        if ("array".equals(type)) {
            sb.append(",\n").append(pad(indent + 1)).append(jsonStr("items")).append(": {")
                    .append(jsonStr("type")).append(": ").append(jsonStr("string")).append('}');
        }
        // 非 body 来源（header/cookie/file/path/query）显式标注，避免被当成请求体字段
        if (!node.in.isEmpty() && !"body".equals(node.in)) {
            sb.append(",\n").append(pad(indent + 1)).append(jsonStr("x-in")).append(": ")
                    .append(jsonStr(node.in));
        }
        if (!node.desc.isEmpty()) {
            sb.append(",\n").append(pad(indent + 1)).append(jsonStr("description")).append(": ")
                    .append(jsonStr(node.desc));
        }
        sb.append('\n').append(pad(indent)).append('}');
        if (!node.array) {
            return sb.toString();
        }
        return "{\n" + pad(indent + 1) + jsonStr("type") + ": " + jsonStr("array") + ",\n"
                + pad(indent + 1) + jsonStr("items") + ": " + sb + "\n" + pad(indent) + "}";
    }

    private static String jsonStr(String value) {
        return "\"" + escape(value) + "\"";
    }

    /**
     * 复制当前接口的入参，格式与 Apifox「批量编辑」的逗号模式一致：
     * 参数名,类型,必需,示例值,固定参数值,说明（示例值与固定参数值留空，说明含逗号时按 CSV 规范加引号）。
     */
    /** 按 Apifox「批量编辑」逗号模式复制当前接口的参数，direction 为 request / response */
    private void copyApifox(String direction) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < model.getRowCount() && i < rows.size(); i++) {
            String[] origin = rows.get(i);
            if (!direction.equalsIgnoreCase(origin[1])) {
                continue;
            }
            if (activeApi != null && !activeApi.equals(origin[0])) {
                continue;
            }
            String field = fieldAt(i);
            if (field.isEmpty()) {
                continue;
            }
            Object desc = model.getValueAt(i, 6);
            // 文件参数在 Apifox 里是 file 类型，不能按 string 粘贴
            String in = origin.length > 12 ? origin[12].trim() : "";
            String apifoxType = "file".equalsIgnoreCase(in) ? "file" : typeAt(i);
            sb.append(FieldCsv.quote(field)).append(',')
                    .append(apifoxType).append(',')
                    .append("true".equalsIgnoreCase(origin[4]) ? "true" : "false").append(',')
                    .append(',')
                    .append(',')
                    .append(FieldCsv.quote(desc == null ? "" : desc.toString().trim()))
                    .append('\n');
        }
        if (sb.length() == 0) {
            notifyUser(I18n.t("Nothing to copy", "没有可复制的参数"),
                    I18n.t("Select an API with parameters first.", "请先选择一个有参数的接口。"),
                    NotificationType.WARNING);
            return;
        }
        boolean request = "request".equalsIgnoreCase(direction);
        copy(sb.toString(),
                request ? I18n.t("Request parameters copied in Apifox batch-edit format",
                                "入参已按 Apifox 批量编辑格式复制")
                        : I18n.t("Response parameters copied in Apifox batch-edit format",
                                "出参已按 Apifox 批量编辑格式复制"),
                I18n.t("Paste the lines into Apifox's batch edit box (comma mode).",
                        "可直接粘贴到 Apifox 参数「批量编辑」的逗号模式输入框。"));
    }

    private void copy(String text, String message) {
        copy(text, message, I18n.t("Copied to clipboard; paste it into Apifox or any JSON Schema importer.",
                "已复制到剪贴板，可直接导入 Apifox 等工具的 JSON Schema。"));
    }

    private void copy(String text, String message, String detail) {
        if (text == null || text.isEmpty()) {
            notifyUser(I18n.t("Nothing to copy", "没有可复制的内容"),
                    I18n.t("Run a scan or add field descriptions first.",
                            "先扫描或补充字段说明。"), NotificationType.WARNING);
            return;
        }
        CopyPasteManager.getInstance().setContents(new StringSelection(text));
        notifyUser(message, detail, NotificationType.INFORMATION);
    }

    private void notifyUser(String title, String content, NotificationType type) {
        NotificationGroupManager.getInstance()
                .getNotificationGroup("MapPeek")
                .createNotification(title, content, type)
                .notify(project);
    }

    // ==================== 结构树 ====================

    /** 接口下拉项：key 为稳定标识（扫描时的类#方法），display 为「HTTP 方法 + 路径」 */
    private record ApiItem(String key, String display) {
        @Override
        public String toString() {
            return display;
        }
    }

    private static final class Node {
        final LinkedHashMap<String, Node> children = new LinkedHashMap<>();
        Node wildcard;
        String type = "";
        String desc = "";
        /** 字段来源（path/query/body/header/cookie/file），预览里用 x-in 标注，避免和 body 混淆 */
        String in = "";
        boolean required;
        boolean array;
        int rootArray;

        void insert(String path, String type, String desc, boolean required, String in) {
            Node cur = this;
            for (String part : path.split("\\.")) {
                boolean isArray = part.endsWith("[]");
                String name = isArray ? part.substring(0, part.length() - 2) : part;
                while (name.endsWith("[]")) {
                    name = name.substring(0, name.length() - 2);
                }
                Node child;
                if ("*".equals(name)) {
                    if (cur.wildcard == null) {
                        cur.wildcard = new Node();
                    }
                    child = cur.wildcard;
                } else {
                    child = cur.children.computeIfAbsent(name, k -> new Node());
                }
                child.array = child.array || isArray;
                cur = child;
            }
            cur.type = type;
            cur.desc = desc;
            cur.required = required;
            cur.in = in == null ? "" : in;
        }
    }

    private static String renderRoot(Node root) {
        List<String> lines = new ArrayList<>();
        if (root.rootArray > 0) {
            for (int i = 0; i < root.rootArray; i++) {
                lines.add(pad(i) + "[");
            }
            lines.add(pad(root.rootArray) + "{");
            renderChildren(root, root.rootArray + 1, lines);
            lines.add(pad(root.rootArray) + "}");
            for (int i = root.rootArray - 1; i >= 0; i--) {
                lines.add(pad(i) + "]");
            }
            return String.join("\n", lines);
        }
        lines.add("{");
        renderChildren(root, 1, lines);
        lines.add("}");
        return String.join("\n", lines);
    }

    private static void renderChildren(Node parent, int indent, List<String> out) {
        int count = parent.children.size() + (parent.wildcard == null ? 0 : 1);
        int index = 0;
        for (Map.Entry<String, Node> entry : parent.children.entrySet()) {
            index++;
            renderEntry(entry.getKey(), entry.getValue(), indent, index == count, out);
        }
        if (parent.wildcard != null) {
            index++;
            renderEntry("*", parent.wildcard, indent, index == count, out);
        }
    }

    private static void renderEntry(String name, Node node, int indent, boolean last,
                                    List<String> out) {
        String prefix = pad(indent) + "\"" + escape(name) + "\": ";
        String comment = commentOf(node);
        if (node.children.isEmpty() && node.wildcard == null) {
            out.add(prefix + "\"" + escape(node.desc) + "\"" + (last ? "" : ",") + comment);
        } else if (node.array) {
            out.add(prefix + "[" + comment);
            out.add(pad(indent + 1) + "{");
            renderChildren(node, indent + 2, out);
            out.add(pad(indent + 1) + "}");
            out.add(pad(indent) + "]" + (last ? "" : ","));
        } else {
            out.add(prefix + "{" + comment);
            renderChildren(node, indent + 1, out);
            out.add(pad(indent) + "}" + (last ? "" : ","));
        }
    }

    private static String commentOf(Node node) {
        String type = node.type == null ? "" : node.type;
        if (type.isEmpty()) {
            return "";
        }
        return "  // " + type + (node.required ? I18n.t(" required", " 必填") : "");
    }

    private static String pad(int indent) {
        return "  ".repeat(Math.max(0, indent));
    }

    private static String escape(String text) {
        return text == null ? "" : text.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
