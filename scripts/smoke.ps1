#requires -Version 5.1
<#
    MapPeek smoke test (regression gate).

    Covers: version, first scan, docs-only regeneration with edited CSV
    (manual field + custom order + deleted field), rescan with overrides/prune,
    invalid source exit code, unknown --format warning.

    Usage:
        powershell -ExecutionPolicy Bypass -File scripts\smoke.ps1 [-Jar <mappeek.jar>] [-Work <dir>]

    Exit code 0 means every check passed.
#>
param(
    [string]$Jar,
    [string]$Work,
    [string]$Java
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
if (-not $Jar) { $Jar = Join-Path $repo 'mappeek-idea\dist\mappeek-idea\lib\mappeek.jar' }
if (-not (Test-Path $Jar)) { Write-Host "[FAIL] mappeek.jar not found: $Jar" -ForegroundColor Red; exit 1 }

$java = $null
$candidates = @()
if ($Java) { $candidates += $Java }
# 优先选择 17 及以上的 JDK，再退到 IDEA 自带 JBR；不使用 PATH 里的 java（可能是 JDK 8）
Get-ChildItem 'D:\Java' -Directory -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -match 'jdk-(1[7-9]|2\d)' } |
    Sort-Object Name -Descending |
    ForEach-Object { $candidates += (Join-Path $_.FullName 'bin\java.exe') }
$candidates += 'D:\JetBrains\IntelliJ IDEA 2026.1.3\jbr\bin\java.exe'
if ($env:JAVA_HOME) { $candidates += (Join-Path $env:JAVA_HOME 'bin\java.exe') }
foreach ($candidate in $candidates) {
    if (Test-Path $candidate) {
        $java = $candidate
        break
    }
}
if (-not $java) {
    Write-Host '[FAIL] no Java 17+ runtime found; pass -Java <java.exe> or set JAVA_HOME' -ForegroundColor Red
    Write-Host ('       tried: ' + ($candidates -join ', '))
    exit 1
}

if (-not $Work) { $Work = Join-Path $env:TEMP ('mappeek-smoke-' + [guid]::NewGuid().ToString('N')) }
$src = Join-Path $Work 'src'
$out = Join-Path $Work 'out'
New-Item -ItemType Directory -Force -Path (Join-Path $src 'demo') | Out-Null

$script:failed = 0
function Check([bool]$cond, [string]$name, [string]$detail) {
    if ($cond) {
        Write-Host "[ OK ] $name"
    } else {
        Write-Host "[FAIL] $name $detail" -ForegroundColor Red
        $script:failed++
    }
}

function Invoke-Core([string[]]$coreArgs) {
    # 核心会把错误写到 stderr，PowerShell 5 在 Stop 模式下会当成终止错误，这里临时放宽
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $text = & $java '-Dfile.encoding=UTF-8' -jar $Jar @coreArgs 2>&1 | Out-String
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previous
    }
    return @{ Code = $code; Text = $text }
}

# ---------- fixture ----------
$controller = @'
package demo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/order")
public class OrderController {

    @Operation(summary = "order detail", description = "line1\nline2")
    @PostMapping("/detail")
    public Map<String, Object> detail(Map<String, Object> params) {
        String orderId = (String) params.get("orderId");
        Integer pageNum = params.get("pageNum") == null ? 1 : Integer.parseInt(params.get("pageNum").toString());
        Map<String, Object> result = new HashMap<>();
        result.put("orderId", orderId);
        result.put("amount", 12.5);
        Map<String, Object> user = new HashMap<>();
        user.put("name", "n");
        user.put("age", 18);
        result.put("user", user);
        List<Map<String, Object>> items = new ArrayList<>();
        Map<String, Object> item = new HashMap<>();
        item.put("sku", "A-1");
        items.add(item);
        result.put("items", items);
        result.put("pageNum", pageNum);
        return result;
    }
}
'@
$annotations = @'
package demo;

public class Annotations {
    @interface RestController {}
    @interface RequestMapping { String value() default ""; }
    @interface PostMapping { String value() default ""; }
    @interface Operation { String summary() default ""; String description() default ""; }
}
'@
[System.IO.File]::WriteAllText((Join-Path $src 'demo\OrderController.java'), $controller, (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $src 'demo\Annotations.java'), $annotations, (New-Object System.Text.UTF8Encoding($false)))

Write-Host "jar : $Jar"
Write-Host "work: $Work"
Write-Host ''

# ---------- 1. version ----------
$r = Invoke-Core @('--version')
Check ($r.Code -eq 0) 'version exit code is 0' "actual=$($r.Code)"
Check ($r.Text -match 'mappeek \d+\.\d+\.\d+') 'version prints mappeek x.y.z' $r.Text.Trim()

# ---------- 2. first scan ----------
$r = Invoke-Core @('--src', $src, '--out', $out, '--format', 'all')
Check ($r.Code -eq 0) 'scan exit code is 0' "actual=$($r.Code) $($r.Text)"
$csv = Join-Path $out 'mappeek-edit.csv'
Check (Test-Path $csv) 'scan writes mappeek-edit.csv'
$model = Join-Path $out 'mappeek-model.json'
Check (Test-Path $model) 'scan writes mappeek-model.json'
Check (Test-Path (Join-Path $out 'mappeek-target.properties')) 'scan writes target metadata'
$modelText = Get-Content $model -Raw -Encoding UTF8
Check ($modelText -match '"schemaVersion"') 'snapshot has schemaVersion'
Check ($modelText -match '"toolVersion"') 'snapshot has toolVersion'
$csvText = Get-Content $csv -Raw -Encoding UTF8
Check ($csvText -match 'orderId') 'scan detects params.get fields'
# A description containing newlines must be folded into one CSV record,
# otherwise the line-based reader splits the row and the text is lost.
Check (-not ($csvText -match '(?m)^line2')) 'csv folds multiline description into one row'
Check (($csvText -split "`n" | Where-Object { $_ -match '^demo\.OrderController#detail,response,user,' }).Count -eq 1) 'csv keeps one row per field'

# ---------- 3. edited CSV: manual field + custom order + deleted field ----------
$edited = @'
apiKey,direction,field,type,required,confidence,description,summary,deleted,rootArray,endpoint,endpointEdited
demo.OrderController#detail,request,pageNum,string,false,low,page number,order detail,false,0,POST /order/detail,false
demo.OrderController#detail,request,orderId,string,false,medium,order id,order detail,false,0,POST /order/detail,false
demo.OrderController#detail,request,remark,string,false,manual,manual note,order detail,false,0,POST /order/detail,false
demo.OrderController#detail,response,orderId,string,false,medium,,order detail,false,0,POST /order/detail,false
demo.OrderController#detail,response,amount,number,false,high,,order detail,false,0,POST /order/detail,false
demo.OrderController#detail,response,user,object,false,medium,,order detail,false,0,POST /order/detail,false
demo.OrderController#detail,response,user.name,string,false,high,,order detail,false,0,POST /order/detail,false
demo.OrderController#detail,response,pageNum,integer,false,medium,,order detail,false,0,POST /order/detail,false
demo.OrderController#detail,response,items[],array,false,medium,,order detail,true,0,POST /order/detail,false
demo.OrderController#detail,response,items[].sku,string,false,high,,order detail,true,0,POST /order/detail,false
'@
[System.IO.File]::WriteAllText($csv, $edited, (New-Object System.Text.UTF8Encoding($true)))

$r = Invoke-Core @('--docs', '--out', $out, '--format', 'openapi,md')
Check ($r.Code -eq 0) 'docs exit code is 0' "actual=$($r.Code) $($r.Text)"
$spec = Get-Content (Join-Path $out 'mappeek-openapi.json') -Raw -Encoding UTF8 | ConvertFrom-Json
$schema = $spec.components.schemas.OrderControllerDetailRequest
$props = ($schema.properties.PSObject.Properties.Name) -join ','
Check ($props -eq 'pageNum,orderId,remark') 'docs keeps edited order and manual field' "actual=$props"
Check ($schema.properties.remark.description -eq 'manual note') 'docs keeps manual description'
$md = Get-Content (Join-Path $out 'mappeek-api.md') -Raw -Encoding UTF8
Check (-not ($md -match 'items\[\]')) 'docs hides deleted field'

# ---------- 4. rescan with overrides + prune ----------
$r = Invoke-Core @('--src', $src, '--out', $out, '--overrides', $csv, '--prune', '--format', 'all')
Check ($r.Code -eq 0) 'rescan exit code is 0' "actual=$($r.Code) $($r.Text)"
$md = Get-Content (Join-Path $out 'mappeek-api.md') -Raw -Encoding UTF8
Check ($md -match 'manual note') 'rescan keeps manual field'
Check (-not ($md -match 'items\[\]')) 'rescan keeps deleted field suppressed'
$csvAfter = Get-Content $csv -Raw -Encoding UTF8
Check ($csvAfter -match 'demo.OrderController#detail,response,items\[\],array[^\r\n]*,true') 'rescan persists deleted marker'

# ---------- 4.1 unknown CSV columns survive a rescan ----------
$lines = [System.IO.File]::ReadAllLines($csv, [System.Text.Encoding]::UTF8)
$withExtra = New-Object System.Collections.Generic.List[string]
for ($i = 0; $i -lt $lines.Length; $i++) {
    if ($i -eq 0) {
        $withExtra.Add($lines[$i] + ',custom')
    } elseif ($lines[$i] -like 'demo.OrderController#detail,request,pageNum,*') {
        $withExtra.Add($lines[$i] + ',keep-me')
    } else {
        $withExtra.Add($lines[$i] + ',')
    }
}
[System.IO.File]::WriteAllLines($csv, $withExtra, (New-Object System.Text.UTF8Encoding($true)))
$r = Invoke-Core @('--src', $src, '--out', $out, '--overrides', $csv, '--prune', '--format', 'all')
Check ($r.Code -eq 0) 'rescan with extra column exit code is 0' "actual=$($r.Code) $($r.Text)"
$csvExtra = Get-Content $csv -Raw -Encoding UTF8
Check ($csvExtra -match 'endpointEdited,custom') 'extra column header survives rescan'
Check ($csvExtra -match 'request,pageNum,[^\r\n]*keep-me') 'extra column value survives rescan'

# ---------- 5. machine-readable result ----------
$r = Invoke-Core @('--src', $src, '--out', (Join-Path $Work 'out-json'), '--json')
Check ($r.Code -eq 0) 'json mode exit code is 0' "actual=$($r.Code) $($r.Text)"
Check ($r.Text.Trim() -match '^\{\s*"ok"\s*:\s*true') 'json mode prints machine-readable result' $r.Text.Trim()
Check ($r.Text -match '"parseFailures"') 'json mode reports parseFailures' $r.Text.Trim()

# ---------- 5.1 --only without a match must fail loudly ----------
$r = Invoke-Core @('--src', $src, '--out', (Join-Path $Work 'out-only'), '--only', 'NoSuchController#none')
Check ($r.Code -eq 2) '--only miss returns exit code 2' "actual=$($r.Code)"
Check ($r.Text -match '--only') '--only miss message mentions the option' $r.Text.Trim()

# ---------- 6. invalid source exit code ----------
$r = Invoke-Core @('--src', (Join-Path $Work 'missing'), '--out', (Join-Path $Work 'out2'))
Check ($r.Code -eq 3) 'missing --src returns exit code 3' "actual=$($r.Code)"

# ---------- 6. unknown --format warning ----------
$r = Invoke-Core @('--src', $src, '--out', (Join-Path $Work 'out3'), '--format', 'openap')
Check ($r.Code -eq 0) 'unknown format keeps exit code 0' "actual=$($r.Code)"
Check ($r.Text -match 'openap') 'unknown format is reported' $r.Text.Trim()

Write-Host ''
if ($script:failed -gt 0) {
    Write-Host "$($script:failed) check(s) failed. Work dir: $Work" -ForegroundColor Red
    exit 1
}
Write-Host 'All smoke checks passed.' -ForegroundColor Green
Write-Host "Work dir (safe to delete): $Work"
exit 0
