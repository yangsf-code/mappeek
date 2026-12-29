param(
    [string]$IdeaHome = "D:\JetBrains\IntelliJ IDEA 2026.1.3",
    [string]$JdkHome = "D:\Java\jdk-21.0.11",
    # Maven 可执行文件路径（build.bat 会传入 MAPEEK_MVN）；留空则依次尝试 MAPEEK_MVN 环境变量与 PATH
    [string]$Mvn = "",
    # 无网络环境可加 -Offline，复用本地 Maven 仓库（首次构建仍需先联网拉依赖）
    [switch]$Offline,
    # 已手工构建过 mappeek.jar 时可加 -SkipCoreBuild 跳过 mvn，脚本仍会校验版本是否一致
    [switch]$SkipCoreBuild
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$javac = Join-Path $JdkHome "bin\javac.exe"
$jarTool = Join-Path $JdkHome "bin\jar.exe"

if (-not (Test-Path $javac)) { throw "找不到 javac: $javac" }
if (-not (Test-Path (Join-Path $IdeaHome "lib"))) { throw "找不到 IDEA 安装目录: $IdeaHome" }

$toolJar = Join-Path $root "..\mappeek-core\target\mappeek.jar"
$javap = Join-Path $JdkHome "bin\javap.exe"

$classes = Join-Path $root "build\classes"
$stage = Join-Path $root "build\plugin"
Remove-Item -Recurse -Force $classes, $stage, (Join-Path $root "dist") -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force $classes | Out-Null
New-Item -ItemType Directory -Force (Join-Path $stage "META-INF") | Out-Null

# 统一配置：只改 project.properties，下面会把配置同步到 plugin.xml、RELEASE_NOTES.md、两个 README、
# mappeek-core 的 pom.xml 与 VERSION 常量，以及 Marketplace 素材
$propsPath = Join-Path $root "project.properties"
if (-not (Test-Path $propsPath)) { throw "缺少 project.properties" }
$props = @{}
foreach ($line in [System.IO.File]::ReadAllLines($propsPath, [System.Text.Encoding]::UTF8)) {
    $text = $line.Trim()
    if ($text -eq "" -or $text.StartsWith("#") -or $text.IndexOf("=") -lt 0) { continue }
    $i = $text.IndexOf("=")
    $props[$text.Substring(0, $i).Trim()] = $text.Substring($i + 1).Trim()
}
foreach ($key in @("plugin.name", "plugin.version", "plugin.since-build", "plugin.java-release", "author.name", "author.email")) {
    if (-not $props[$key]) { throw "project.properties 缺少 $key" }
}
$pluginName = $props["plugin.name"]
$pluginVersion = $props["plugin.version"]
$sinceBuild = $props["plugin.since-build"]
$javaRelease = $props["plugin.java-release"]
$marketplaceId = $props["marketplace.id"]
$authorName = $props["author.name"]
$authorEmail = $props["author.email"]
$authorUrl = $props["author.url"]

# 收集 changelog 条目：changelog.{lang}.1, changelog.{lang}.2... 按顺序直到不存在
function Get-ChangelogEntries {
    param([string]$Prefix)
    $list = @()
    $i = 1
    while ($props.ContainsKey("$Prefix.$i")) {
        $list += $props["$Prefix.$i"]
        $i++
    }
    return $list
}
# changelog 标题里的版本号始终取 plugin.version：
# 支持 {version} 占位符；结尾已写死的版本号会被覆盖；完全没有版本号时自动追加
function Resolve-ChangeTitle {
    param([string]$Title)
    if (-not $Title) { return "$pluginName $pluginVersion" }
    if ($Title.Contains("{version}")) { return $Title.Replace("{version}", $pluginVersion) }
    if ($Title -match '^(.*?)(\s*)\d+(?:\.\d+)+\s*$') {
        return ($Matches[1] + $Matches[2] + $pluginVersion).Trim()
    }
    return "$Title $pluginVersion"
}
$zhTitle     = Resolve-ChangeTitle $props["changelog.zh.title"]
$zhEntries   = Get-ChangelogEntries "changelog.zh"
$enTitle     = Resolve-ChangeTitle $props["changelog.en.title"]
$enEntries   = Get-ChangelogEntries "changelog.en"
$releaseDate = $props["release.date"]
# release.date=auto 或留空时取打包当天日期；写死日期则以配置为准
if (-not $releaseDate -or $releaseDate -eq "auto") {
    $releaseDate = Get-Date -Format "yyyy-MM-dd"
}

$utf8 = New-Object System.Text.UTF8Encoding($false)
$singleline = [System.Text.RegularExpressions.RegexOptions]::Singleline

# plugin.xml：名称、版本、兼容版本、change-notes 版本号、作者
$vendor = if ($authorUrl) { "<vendor url=`"$authorUrl`" email=`"$authorEmail`">$authorName</vendor>" } else { "<vendor email=`"$authorEmail`">$authorName</vendor>" }
$pluginXmlPath = Join-Path $root "src\main\resources\META-INF\plugin.xml"
$xmlText = [System.IO.File]::ReadAllText($pluginXmlPath, [System.Text.Encoding]::UTF8)
$xmlText = [regex]::Replace($xmlText, "<name>.*?</name>", "<name>$pluginName</name>", $singleline)
$xmlText = [regex]::Replace($xmlText, "<version>.*?</version>", "<version>$pluginVersion</version>", $singleline)
$xmlText = [regex]::Replace($xmlText, "<idea-version[^>]*/>", "<idea-version since-build=`"$sinceBuild`"/>", $singleline)
$xmlText = [regex]::Replace($xmlText, "<b>\d+(?:\.\d+)+</b>", "<b>$pluginVersion</b>", $singleline)
$xmlText = [regex]::Replace($xmlText, "<vendor[^>]*>.*?</vendor>", $vendor, $singleline)

# plugin.xml：change-notes 整块替换（含中英文条目列表）
$zhLi = ($zhEntries | ForEach-Object { "            <li>$_</li>" }) -join "`n"
$enLi = ($enEntries | ForEach-Object { "            <li>$_</li>" }) -join "`n"
$changelogBlock = "        <!-- changelog:begin -->`n        $zhTitle`n        <ul>`n$zhLi`n        </ul>`n        <p><b>English</b></p>`n        $enTitle`n        <ul>`n$enLi`n        </ul>`n        <!-- changelog:end -->"
$xmlText = [regex]::Replace($xmlText, "(?s)<!-- changelog:begin -->.*?<!-- changelog:end -->", [System.Text.RegularExpressions.MatchEvaluator]{ param($m) $changelogBlock })

[System.IO.File]::WriteAllText($pluginXmlPath, $xmlText, $utf8)

# FieldsPanel.java：同步版本号常量，避免运行时通过 internal API 获取版本
$fieldsPanelPath = Join-Path $root "src\main\java\mappeek\idea\FieldsPanel.java"
$fieldsPanelText = [System.IO.File]::ReadAllText($fieldsPanelPath, [System.Text.Encoding]::UTF8)
$fieldsPanelText = [regex]::Replace($fieldsPanelText, 'PLUGIN_VERSION = ".*?"', "PLUGIN_VERSION = `"$pluginVersion`"")
[System.IO.File]::WriteAllText($fieldsPanelPath, $fieldsPanelText, $utf8)

# mappeek-core：pom.xml 的 mappeek 版本与 CLI 的 VERSION 常量，避免与插件版本漂移
$coreRoot = Join-Path $root "..\mappeek-core"
$corePomPath = Join-Path $coreRoot "pom.xml"
$corePomText = [System.IO.File]::ReadAllText($corePomPath, [System.Text.Encoding]::UTF8)
$corePomText = [regex]::Replace($corePomText, "(<artifactId>mappeek</artifactId>\s*<version>)[^<]*(</version>)", [System.Text.RegularExpressions.MatchEvaluator]{ param($m) $m.Groups[1].Value + $pluginVersion + $m.Groups[2].Value })
[System.IO.File]::WriteAllText($corePomPath, $corePomText, $utf8)

$toolSrcPath = Join-Path $coreRoot "src\main\java\mappeek\MapPeek.java"
$toolSrcText = [System.IO.File]::ReadAllText($toolSrcPath, [System.Text.Encoding]::UTF8)
$toolSrcText = [regex]::Replace($toolSrcText, 'static final String VERSION = ".*?"', [System.Text.RegularExpressions.MatchEvaluator]{ param($m) 'static final String VERSION = "' + $pluginVersion + '"' })
[System.IO.File]::WriteAllText($toolSrcPath, $toolSrcText, $utf8)

# Marketplace 素材：版本行与 What's new 段（单段文字来自 marketplace.whatsnew.*）
$marketplacePath = Join-Path $root "marketplace\marketplace-description.md"
$marketplaceText = [System.IO.File]::ReadAllText($marketplacePath, [System.Text.Encoding]::UTF8)
$marketplaceText = [regex]::Replace($marketplaceText, "(\|\s*版本\s*\|\s*)[^|]*(\|)", [System.Text.RegularExpressions.MatchEvaluator]{ param($m) $m.Groups[1].Value + $pluginVersion + " " + $m.Groups[2].Value })
$whatsZh = $props["marketplace.whatsnew.zh"]
$whatsEn = $props["marketplace.whatsnew.en"]
if ($whatsZh) {
    $marketplaceText = [regex]::Replace($marketplaceText, '(?s)(<!-- whatsnew:zh:begin -->\s*```text\r?\n).*?(\r?\n```\s*<!-- whatsnew:zh:end -->)', [System.Text.RegularExpressions.MatchEvaluator]{ param($m) $m.Groups[1].Value + $whatsZh + $m.Groups[2].Value })
}
if ($whatsEn) {
    $marketplaceText = [regex]::Replace($marketplaceText, '(?s)(<!-- whatsnew:en:begin -->\s*```text\r?\n).*?(\r?\n```\s*<!-- whatsnew:en:end -->)', [System.Text.RegularExpressions.MatchEvaluator]{ param($m) $m.Groups[1].Value + $whatsEn + $m.Groups[2].Value })
}
[System.IO.File]::WriteAllText($marketplacePath, $marketplaceText, $utf8)

# RELEASE_NOTES.md：用 HTML 注释标记版本号，页面上不显示注释
$notesPath = Join-Path $root "RELEASE_NOTES.md"
$notes = [System.IO.File]::ReadAllText($notesPath, [System.Text.Encoding]::UTF8)
$notes = [regex]::Replace($notes, "(?s)<!-- version:begin -->.*?<!-- version:end -->", "<!-- version:begin -->$pluginVersion<!-- version:end -->")

# RELEASE_NOTES.md：Marketplace 粘贴段整块替换（Markdown 列表）
$zhMd = ($zhEntries | ForEach-Object { "- $_" }) -join "`n"
$enMd = ($enEntries | ForEach-Object { "- $_" }) -join "`n"
$marketplaceBlock = "<!-- changelog:marketplace:begin -->`n**中文**`n`n$zhMd`n`n**English**`n`n$enMd`n<!-- changelog:marketplace:end -->"
$notes = [regex]::Replace($notes, "(?s)<!-- changelog:marketplace:begin -->.*?<!-- changelog:marketplace:end -->", [System.Text.RegularExpressions.MatchEvaluator]{ param($m) $marketplaceBlock })

# RELEASE_NOTES.md：中英文升级说明段整块替换（与 plugin.xml change-notes 同一来源）
$zhUpgradeBlock = "<!-- upgrade:zh:begin -->`n$zhMd`n<!-- upgrade:zh:end -->"
$enUpgradeBlock = "<!-- upgrade:en:begin -->`n$enMd`n<!-- upgrade:en:end -->"
$notes = [regex]::Replace($notes, "(?s)<!-- upgrade:zh:begin -->.*?<!-- upgrade:zh:end -->", [System.Text.RegularExpressions.MatchEvaluator]{ param($m) $zhUpgradeBlock })
$notes = [regex]::Replace($notes, "(?s)<!-- upgrade:en:begin -->.*?<!-- upgrade:en:end -->", [System.Text.RegularExpressions.MatchEvaluator]{ param($m) $enUpgradeBlock })

# RELEASE_NOTES.md：同步发布日期（中英文两行）
if ($releaseDate) {
    $notes = [regex]::Replace($notes, "(\*\*发布日期\*\*：\s*)\d{4}-\d{2}-\d{2}", [System.Text.RegularExpressions.MatchEvaluator]{ param($m) return $m.Groups[1].Value + $releaseDate })
    $notes = [regex]::Replace($notes, "(\*\*Released\*\*:\s*)\d{4}-\d{2}-\d{2}", [System.Text.RegularExpressions.MatchEvaluator]{ param($m) return $m.Groups[1].Value + $releaseDate })
}

[System.IO.File]::WriteAllText($notesPath, $notes, $utf8)

# README：作者段，以及 Marketplace 插件 ID
$readmes = @(
    @{ Path = (Join-Path $root "README.md");    Line = "**$authorName**　邮箱：$authorEmail" },
    @{ Path = (Join-Path $root "README.en.md"); Line = "**$authorName** · $authorEmail" }
)
foreach ($readme in $readmes) {
    $md = [System.IO.File]::ReadAllText($readme.Path, [System.Text.Encoding]::UTF8)
    if ($md -notmatch "<!-- author:begin -->") { throw "README 缺少 author:begin 标记: $($readme.Path)" }
    $block = "<!-- author:begin -->`r`n$($readme.Line)`r`n<!-- author:end -->"
    $md = [regex]::Replace($md, "<!-- author:begin -->.*?<!-- author:end -->", $block, $singleline)
    if ($marketplaceId) {
        $md = $md.Replace("PLUGIN_ID", $marketplaceId)
        # 已有数字 ID 时也按配置重写，保证 marketplace.id 始终是唯一来源
        $md = [regex]::Replace($md, '(img\.shields\.io/jetbrains/plugin/[vd]/)\d+', [System.Text.RegularExpressions.MatchEvaluator]{ param($m) $m.Groups[1].Value + $marketplaceId })
        $md = [regex]::Replace($md, '(plugins\.jetbrains\.com/plugin/)\d+(?=-mappeek)', [System.Text.RegularExpressions.MatchEvaluator]{ param($m) $m.Groups[1].Value + $marketplaceId })
    }
    [System.IO.File]::WriteAllText($readme.Path, $md, $utf8)
}
if (-not $marketplaceId) { Write-Host "提示：marketplace.id 未配置，README 徽章保留 PLUGIN_ID 占位符" }

# ---- 构建顺序：元数据同步完成后，先重建 core jar，再编译插件，最后校验版本一致 ----
# 这样改完 project.properties 只需执行一次 build.ps1，产物里不会残留上一版版本号
if (-not $SkipCoreBuild) {
    $mvnExe = $Mvn
    if (-not $mvnExe) { $mvnExe = $env:MAPEEK_MVN }
    if (-not $mvnExe) {
        $cmd = Get-Command mvn -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($cmd) { $mvnExe = $cmd.Source }
    }
    if (-not $mvnExe) {
        throw "找不到 mvn：请用 -Mvn 指定 mvn 路径、设置 MAPEEK_MVN 环境变量，或先手工构建 mappeek-core 后加 -SkipCoreBuild"
    }
    $oldJavaHome = $env:JAVA_HOME
    $oldPath = $env:PATH
    try {
        $env:JAVA_HOME = $JdkHome
        $env:PATH = (Join-Path $JdkHome "bin") + ";" + $env:PATH
        Write-Host "构建 mappeek-core（$pluginVersion）..."
        $mvnArgs = @("-B", "-q", "-f", (Join-Path $coreRoot "pom.xml"), "clean", "package", "-DskipTests")
        if ($Offline) { $mvnArgs = @("-o") + $mvnArgs }
        & $mvnExe @mvnArgs
        if ($LASTEXITCODE -ne 0) { throw "mappeek-core 构建失败（退出码 $LASTEXITCODE）" }
    } finally {
        $env:JAVA_HOME = $oldJavaHome
        $env:PATH = $oldPath
    }
}
if (-not (Test-Path $toolJar)) { throw "缺少 mappeek.jar：请执行 mvn -f mappeek-core\pom.xml package" }

# 编译插件源码：必须放在 FieldsPanel / plugin.xml 同步之后，否则内嵌版本号会落后一轮
& $javac -encoding UTF-8 --release $javaRelease -cp "$toolJar;$IdeaHome\lib\*;$IdeaHome\plugins\java\lib\*" -d $classes (Get-ChildItem (Join-Path $root "src\main\java") -Recurse -Filter *.java | ForEach-Object { $_.FullName })
if ($LASTEXITCODE -ne 0) { throw "编译失败" }

# 版本校验：jar 内 CLI 版本必须等于本次发版版本，防止漏跑 mvn 时把旧 jar 打进插件
$versionMatch = [regex]::Match((& $javap -p -constants -cp $toolJar mappeek.MapPeek 2>&1 | Out-String), 'VERSION = "([^"]+)"')
if (-not $versionMatch.Success) { throw "无法读取 mappeek.jar 内的 VERSION 常量，请检查 jar 是否完整" }
if ($versionMatch.Groups[1].Value -ne $pluginVersion) {
    throw "mappeek.jar 内 VERSION=$($versionMatch.Groups[1].Value)，与 plugin.version=$pluginVersion 不一致；请去掉 -SkipCoreBuild 重新构建"
}

Copy-Item -Recurse (Join-Path $classes "*") $stage
Copy-Item (Join-Path $root "src\main\resources\META-INF\*") (Join-Path $stage "META-INF") -Recurse

$libDir = Join-Path $root "dist\mappeek-idea\lib"
New-Item -ItemType Directory -Force $libDir | Out-Null
& $jarTool cf (Join-Path $libDir "mappeek-idea.jar") -C $stage .
Copy-Item $toolJar $libDir

# 用 jar 打包而不是 Compress-Archive：PowerShell 5 的 Compress-Archive 会把路径写成反斜杠，
# IDEA 读取时会认为压缩包没有有效条目（Corrupted archive / no file entries）。
$zip = Join-Path $root "dist\mappeek-idea.zip"
Remove-Item $zip -Force -ErrorAction SilentlyContinue
& $jarTool cMf $zip -C (Join-Path $root "dist") mappeek-idea
$zipSize = (Get-Item $zip).Length
$zipHash = (Get-FileHash $zip -Algorithm SHA256).Hash
Write-Host ("构建完成: dist\mappeek-idea.zip（{0:N0} 字节）" -f $zipSize)
Write-Host "SHA-256: $zipHash"
