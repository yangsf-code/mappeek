#requires -Version 5.1
<#
    MapPeek smoke test (regression gate).

    Covers: version, first scan, docs-only regeneration with edited CSV
    (manual field + custom order + deleted field), rescan with overrides/prune,
    invalid source exit code, unknown --format warning, parameter source split,
    multi-method mapping, path variables, endpoint conflicts, BOM snapshot,
    language level clamping and missing option value.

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
Check (($csvText -split "`n" | Where-Object { $_ -match '^demo\.OrderController#detail(?:\([^)]*\))?,response,user,' }).Count -eq 1) 'csv keeps one row per field'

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
Check ($csvAfter -match 'demo.OrderController#detail(?:\([^)]*\))?,response,items\[\],array[^\r\n]*,true') 'rescan persists deleted marker'

# ---------- 4.1 unknown CSV columns survive a rescan ----------
$lines = [System.IO.File]::ReadAllLines($csv, [System.Text.Encoding]::UTF8)
$withExtra = New-Object System.Collections.Generic.List[string]
for ($i = 0; $i -lt $lines.Length; $i++) {
    if ($i -eq 0) {
        $withExtra.Add($lines[$i] + ',custom')
    } elseif ($lines[$i] -like 'demo.OrderController#detail*,request,pageNum,*') {
        $withExtra.Add($lines[$i] + ',keep-me')
    } else {
        $withExtra.Add($lines[$i] + ',')
    }
}
[System.IO.File]::WriteAllLines($csv, $withExtra, (New-Object System.Text.UTF8Encoding($true)))
# 旧版 4 列 groundtruth：重扫时应自动迁移为按方向拆分的模板，人工字段不丢失
[System.IO.File]::WriteAllText((Join-Path $out 'mappeek-groundtruth.csv'), "apiKey,role,detected,expected`ndemo.OrderController#detail,out,items[],manualOnly|items[]`n", (New-Object System.Text.UTF8Encoding($false)))
$r = Invoke-Core @('--src', $src, '--out', $out, '--overrides', $csv, '--prune', '--format', 'all')
Check ($r.Code -eq 0) 'rescan with extra column exit code is 0' "actual=$($r.Code) $($r.Text)"
$csvExtra = Get-Content $csv -Raw -Encoding UTF8
Check ($csvExtra -match 'endpointEdited,in,custom') 'extra column header survives rescan'
Check ($csvExtra -match 'request,pageNum,[^\r\n]*keep-me') 'extra column value survives rescan'
$gtMigrated = Get-Content (Join-Path $out 'mappeek-groundtruth.csv') -Encoding UTF8
Check ((($gtMigrated -join "`n") -match 'direction')) 'old groundtruth migrates to direction template'
$detailReqRow = $gtMigrated | Where-Object { $_ -match 'OrderController#detail(?:\([^)]*\))?,[^,]+,request,' }
Check ($null -ne $detailReqRow -and $detailReqRow -match 'manualOnly') `
    'old groundtruth expectations move into the request row' ($gtMigrated -join ' / ')

# ---------- 4.2 dto imports are emitted on demand ----------
$dtoOut = Join-Path $Work 'out-dto'
$r = Invoke-Core @('--src', $src, '--out', $dtoOut, '--format', 'dto')
Check ($r.Code -eq 0) 'dto-only scan exit code is 0' "actual=$($r.Code) $($r.Text)"
$orderResp = Get-Content (Join-Path $dtoOut 'dto\OrderControllerDetailResponse.java') -Raw -Encoding UTF8
Check ($orderResp -match 'import java\.util\.List;') 'dto imports List when arrays are present'
Check ($orderResp -match 'import java\.math\.BigDecimal;') 'dto imports BigDecimal when number fields are present'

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

# ---------- 6.1 malformed override rows are reported instead of dropped ----------
$badEdit = Join-Path $Work 'bad-edit.csv'
[System.IO.File]::WriteAllText($badEdit, "apiKey,direction,field`nbroken,row",
    (New-Object System.Text.UTF8Encoding($false)))
$r = Invoke-Core @('--src', $src, '--out', (Join-Path $Work 'out-bad'), '--overrides', $badEdit, '--json')
Check ($r.Code -eq 0) 'malformed override row keeps exit code 0' "actual=$($r.Code)"
Check ($r.Text -match 'mappeek-edit.csv') 'malformed override row is reported' $r.Text.Trim()
Check ($r.Text -match '"diagnostics":1') 'malformed override row is counted in diagnostics' $r.Text.Trim()
Check ($r.Text -match '"diagnosticList":\[[^\]]*mappeek-edit.csv') `
    'json output carries diagnostic messages' $r.Text.Trim()

# ---------- 6.2 json mode reports failures as a structured object ----------
$r = Invoke-Core @('--src', (Join-Path $Work 'missing'), '--out', (Join-Path $Work 'out2-json'), '--json')
Check ($r.Code -eq 3) 'missing source with json returns exit code 3' "actual=$($r.Code)"
Check ($r.Text -match '"ok":false' -and $r.Text -match '"code":3') `
    'missing source emits structured json error' $r.Text.Trim()

# ---------- 7. parameter sources / multi-method / path vars / conflicts ----------
$featSrc = Join-Path $Work 'feat-src'
$featOut = Join-Path $Work 'feat-out'
New-Item -ItemType Directory -Force -Path (Join-Path $featSrc 'demo') | Out-Null
$feature = @'
package demo;

import java.util.HashMap;
import java.util.Map;

@RestController
@RequestMapping("/feat")
public class FeatController {
    @RequestMapping(value = "/multi", method = {RequestMethod.GET, RequestMethod.POST})
    public Map<String, Object> multi(Map<String, Object> p) {
        Map<String, Object> r = new HashMap<>();
        r.put("ok", p.get("flag"));
        return r;
    }

    @GetMapping("/detail/{id:\\d+}")
    public Map<String, Object> detail(@PathVariable String id, Map<String, Object> p) {
        Map<String, Object> r = new HashMap<>();
        r.put("name", p.get("page"));
        return r;
    }

    @GetMapping("/norm/{id}")
    public Map<String, Object> norm(Map<String, Object> p) {
        Map<String, Object> r = new HashMap<>();
        r.put("norm", p.get("page"));
        return r;
    }

    @GetMapping(value = "/cond", params = "type=a")
    public Map<String, Object> condA(Map<String, Object> p) {
        Map<String, Object> r = new HashMap<>();
        r.put("a", p.get("page"));
        return r;
    }

    @GetMapping(value = "/cond", params = "type=b")
    public Map<String, Object> condB(Map<String, Object> p) {
        Map<String, Object> r = new HashMap<>();
        r.put("b", p.get("page"));
        return r;
    }

    @PostMapping("/search")
    public Map<String, Object> search(@RequestParam String keyword, Map<String, Object> p) {
        Map<String, Object> r = new HashMap<>();
        r.put("hit", p.get("page"));
        return r;
    }

    @PostMapping("/profile")
    public Map<String, Object> profile(@RequestHeader("X-Token") String token,
            @CookieValue("sid") String sid, Map<String, Object> p) {
        Map<String, Object> r = new HashMap<>();
        r.put("token", p.get("page"));
        return r;
    }

    @PostMapping("/upload")
    public Map<String, Object> upload(@RequestPart("file") MultipartFile file,
            @RequestPart("attachments") MultipartFile[] attachments,
            @RequestPart("meta") ConvertDto meta,
            Map<String, Object> p) {
        Map<String, Object> r = new HashMap<>();
        r.put("uploaded", p.get("page"));
        return r;
    }

    @PostMapping("/deep")
    public Map<String, Object> deep(Map<String, Object> p) {
        Map<String, Object> r = new HashMap<>();
        r.put("deep", DeepService.s1(p));
        return r;
    }

    private OrderMapper orderMapper;

    @PostMapping("/orders")
    public Map<String, Object> orders(Map<String, Object> p) {
        Map<String, Object> r = new HashMap<>();
        r.put("orders", orderMapper.selectByQuery(p));
        return r;
    }

    @PostMapping("/orders/create")
    public Map<String, Object> createOrder(Map<String, Object> p) {
        orderMapper.insertOrder(p);
        Map<String, Object> r = new HashMap<>();
        r.put("created", p.get("orderId"));
        return r;
    }

    @PostMapping("/orders/annotated")
    public Map<String, Object> annotatedOrders(Map<String, Object> p) {
        Map<String, Object> r = new HashMap<>();
        r.put("rows", orderMapper.selectAnnotated(p));
        return r;
    }

    @PostMapping("/convert")
    public Map<String, Object> convert(Map<String, Object> p) {
        ConvertDto dto = new ConvertDto();
        BeanUtil.copyProperties(p, dto);
        Map<String, Object> r = new HashMap<>();
        r.put("name", dto.getName());
        return r;
    }

    @PostMapping("/nested")
    public Map<String, Object> nested(Map<String, Object> p) {
        Map<String, Object> user = (Map<String, Object>) p.get("user");
        Map<String, Object> r = new HashMap<>();
        r.put("phone", user.get("phone"));
        return r;
    }

    @PostMapping("/inherit")
    public Result<Page<OrderDto>> inherit(@RequestBody OrderDto dto) {
        Map<String, Object> r = new HashMap<>();
        r.put("orderNo", dto.getOrderNo());
        return null;
    }

    @GetMapping("/scalars/{code}")
    public Map<String, Object> scalars(@PathVariable("code") String code,
            @Parameter(description = "page size") @RequestParam(value = "size", required = false) Integer size) {
        Map<String, Object> r = new HashMap<>();
        r.put("ok", code);
        return r;
    }

    @GetMapping("/legacy-query")
    public Map<String, Object> legacyQuery(HttpServletRequest request) {
        String q = request.getParameter("q");
        String trace = request.getHeader("X-Trace");
        Map<String, Object> r = new HashMap<>();
        r.put("q", q);
        r.put("trace", trace);
        return r;
    }
}
'@
$duplicate = @'
package demo;

import java.util.HashMap;
import java.util.Map;

@RestController
@RequestMapping("/feat")
public class DuplicateController {
    @PostMapping("/search")
    public Map<String, Object> search(Map<String, Object> p) {
        Map<String, Object> r = new HashMap<>();
        r.put("dup", p.get("x"));
        return r;
    }
}
'@
$idVariant = @'
package demo;

import java.util.HashMap;
import java.util.Map;

@RestController
@RequestMapping("/feat")
public class IdVariantController {
    @GetMapping("/norm/{userId}")
    public Map<String, Object> norm(Map<String, Object> p) {
        Map<String, Object> r = new HashMap<>();
        r.put("variant", p.get("page"));
        return r;
    }
}
'@
$featureAnnotations = @'
package demo;

public class FeatureAnnotations {
    @interface RestController {}
    @interface RequestMapping { String value() default ""; RequestMethod[] method() default {}; }
    @interface GetMapping { String value() default ""; }
    @interface PostMapping { String value() default ""; }
    @interface PathVariable {}
    @interface RequestParam {}
    @interface RequestHeader { String value() default ""; }
    @interface CookieValue { String value() default ""; }
    @interface RequestPart { String value() default ""; }
}
'@
$multipartType = @'
package demo;

public class MultipartFile {}
'@
$deepService = @'
package demo;

import java.util.Map;

public class DeepService {
    static Object s1(Map<String, Object> p) { return s2(p); }
    static Object s2(Map<String, Object> p) { return s3(p); }
    static Object s3(Map<String, Object> p) { return s4(p); }
    static Object s4(Map<String, Object> p) { return s5(p); }
    static Object s5(Map<String, Object> p) { return p.get("deepKeyX"); }
}
'@
$mapperInterface = @'
package demo;

import java.util.Map;

public interface OrderMapper {
    Map<String, Object> selectByQuery(Map<String, Object> params);
    int insertOrder(Map<String, Object> params);

    @Select({"<script>",
            "SELECT <include refid=\"demo.CommonSql.annotatedColumns\"/>",
            "FROM orders o",
            "<where>",
            "<if test=\"params.keyword != null\">AND o.name LIKE #{params.keyword}</if>",
            "</where>",
            "<if test=\"params.ids != null\">",
            "AND o.id IN",
            "<foreach collection=\"params.ids\" item=\"aid\" open=\"(\" separator=\",\" close=\")\">#{aid}</foreach>",
            "</if>",
            "</script>"})
    Map<String, Object> selectAnnotated(Map<String, Object> params);
}
'@
$mapperXml = @'
<?xml version="1.0" encoding="UTF-8"?>
<mapper namespace="demo.OrderMapper">
    <sql id="baseColumns">${cols}</sql>

    <sql id="dynamicWhere">
        <where>
            <if test="params.keyword != null and params.keyword != ''">
                AND o.name LIKE CONCAT('%', #{params.keyword}, '%')
            </if>
            <if test="params.status != null">
                AND o.status = #{params.status}
            </if>
        </where>
    </sql>

    <select id="selectByQuery" resultType="map">
        WITH recent AS (
            SELECT id, name FROM orders WHERE created_at &gt; #{params.since}
        )
        SELECT
        <include refid="baseColumns">
            <property name="cols" value="o.id AS orderId, o.amount AS amount, o.status AS status"/>
        </include>
        FROM orders o
        <include refid="dynamicWhere"/>
        <if test="params.ids != null">
            AND o.id IN
            <foreach collection="params.ids" item="id" open="(" separator="," close=")">
                #{id}
            </foreach>
        </if>
        <if test="params.groups != null">
            AND
            <foreach collection="params.groups" item="g" open="(" separator=" OR " close=")">
                (o.group_id = #{g.groupId}
                AND o.tag IN
                <foreach collection="g.tags" item="tag" open="(" separator="," close=")">
                    #{tag}
                </foreach>
                )
            </foreach>
        </if>
        <bind name="pattern" value="'%' + params.keyword + '%'"/>
        <if test="pattern != null">
            AND o.remark LIKE #{pattern}
        </if>
    </select>

    <insert id="insertOrder">
        INSERT INTO orders (id, amount) VALUES (#{params.orderId}, #{params.amount})
    </insert>
</mapper>
'@
$commonSqlXml = @'
<?xml version="1.0" encoding="UTF-8"?>
<mapper namespace="demo.CommonSql">
    <sql id="annotatedColumns">o.id AS orderId, o.amount AS amount</sql>
</mapper>
'@
$convertDto = @'
package demo;

public class ConvertDto {
    private String name;
    private Integer age;

    public String getName() { return name; }
    public Integer getAge() { return age; }
}
'@
$baseDto = @'
package demo;

public class BaseDto {
    private Long id;
    private String tenantCode;

    public Long getId() { return id; }
    public String getTenantCode() { return tenantCode; }
}
'@
$orderDto = @'
package demo;

import java.math.BigDecimal;

public class OrderDto extends BaseDto {
    private String orderNo;
    private BigDecimal amount;

    public String getOrderNo() { return orderNo; }
    public BigDecimal getAmount() { return amount; }
}
'@
$resultType = @'
package demo;

public class Result<T> {
    private int code;
    private T data;

    public int getCode() { return code; }
    public T getData() { return data; }
}
'@
$pageType = @'
package demo;

import java.util.List;

public class Page<T> {
    private List<T> records;
    private long total;

    public List<T> getRecords() { return records; }
    public long getTotal() { return total; }
}
'@
$overloadApi = @'
package demo;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;

@RequestMapping("/api/overload")
public interface OverloadApi {
    @GetMapping("/by-name")
    Map<String, Object> find(String name);

    @GetMapping("/by-no")
    Map<String, Object> find(Long no);
}
'@
$overloadController = @'
package demo;

import java.util.HashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class OverloadController implements OverloadApi {
    @Override
    public Map<String, Object> find(String name) {
        Map<String, Object> r = new HashMap<>();
        r.put("name", name);
        return r;
    }

    @Override
    public Map<String, Object> find(Long no) {
        Map<String, Object> r = new HashMap<>();
        r.put("no", no);
        return r;
    }
}
'@
$legacyApi = @'
package demo;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

@RequestMapping("/api/legacy")
public interface LegacyApi {
    @GetMapping("/by-id")
    Map<String, Object> byId(@RequestParam("id") Long id);

    @GetMapping("/{code}")
    Map<String, Object> byCode(@PathVariable("code") String code);
}
'@
$legacyController = @'
package demo;

import java.util.HashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class LegacyController implements LegacyApi {
    @Override
    public Map<String, Object> byId(Long id) {
        Map<String, Object> r = new HashMap<>();
        r.put("name", "x");
        return r;
    }

    @Override
    public Map<String, Object> byCode(String code) {
        Map<String, Object> r = new HashMap<>();
        r.put("code", code);
        return r;
    }
}
'@
[System.IO.File]::WriteAllText((Join-Path $featSrc 'demo\FeatController.java'), $feature, (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $featSrc 'demo\DuplicateController.java'), $duplicate, (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $featSrc 'demo\IdVariantController.java'), $idVariant, (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $featSrc 'demo\FeatureAnnotations.java'), $featureAnnotations, (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $featSrc 'demo\MultipartFile.java'), $multipartType, (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $featSrc 'demo\DeepService.java'), $deepService, (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $featSrc 'demo\OrderMapper.java'), $mapperInterface, (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $featSrc 'demo\OrderMapper.xml'), $mapperXml, (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $featSrc 'demo\CommonSql.xml'), $commonSqlXml, (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $featSrc 'demo\ConvertDto.java'), $convertDto, (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $featSrc 'demo\BaseDto.java'), $baseDto, (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $featSrc 'demo\OrderDto.java'), $orderDto, (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $featSrc 'demo\Result.java'), $resultType, (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $featSrc 'demo\Page.java'), $pageType, (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $featSrc 'demo\LegacyApi.java'), $legacyApi, (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $featSrc 'demo\LegacyController.java'), $legacyController, (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $featSrc 'demo\OverloadApi.java'), $overloadApi, (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $featSrc 'demo\OverloadController.java'), $overloadController, (New-Object System.Text.UTF8Encoding($false)))

$r = Invoke-Core @('--src', $featSrc, '--out', $featOut, '--format', 'all')
Check ($r.Code -eq 0) 'feature scan exit code is 0' "actual=$($r.Code) $($r.Text)"
$featSpec = Get-Content (Join-Path $featOut 'mappeek-openapi.json') -Raw -Encoding UTF8 | ConvertFrom-Json
$multiMethods = $featSpec.paths.'/feat/multi'.PSObject.Properties.Name
Check (($multiMethods -contains 'get') -and ($multiMethods -contains 'post')) `
    'multi-method mapping exports both operations' (($multiMethods -join ','))

$idParam = $featSpec.paths.'/feat/detail/{id}'.get.parameters |
    Where-Object { $_.name -eq 'id' } | Select-Object -First 1
Check ($null -ne $idParam -and $idParam.in -eq 'path' -and $idParam.required) `
    'path variable is exported as in=path' "actual=$($idParam.in)"
$regexPath = @($featSpec.paths.PSObject.Properties.Name | Where-Object { $_ -match '\{id:' })
Check ($regexPath.Count -eq 0) 'path variable regex constraint is stripped from openapi path' `
    "actual=$($regexPath -join ',')"

$searchSchema = $featSpec.components.schemas.FeatControllerSearchRequest
$searchProps = if ($searchSchema) { $searchSchema.properties.PSObject.Properties.Name } else { @() }
Check (-not ($searchProps -contains 'keyword')) `
    'request param is not mixed into request body schema' "actual=$($searchProps -join ',')"
$keywordParam = $featSpec.paths.'/feat/search'.post.parameters |
    Where-Object { $_.name -eq 'keyword' -and $_.in -eq 'query' }
Check (@($keywordParam).Count -eq 1) 'request param is exported as query parameter'

$profileParams = $featSpec.paths.'/feat/profile'.post.parameters
$headerParam = $profileParams | Where-Object { $_.name -eq 'X-Token' -and $_.in -eq 'header' }
$cookieParam = $profileParams | Where-Object { $_.name -eq 'sid' -and $_.in -eq 'cookie' }
Check (@($headerParam).Count -eq 1) 'request header is exported as in=header'
Check (@($cookieParam).Count -eq 1) 'cookie value is exported as in=cookie'
$profileSchema = $featSpec.components.schemas.FeatControllerProfileRequest
$profileProps = if ($profileSchema) { $profileSchema.properties.PSObject.Properties.Name } else { @() }
Check (-not ($profileProps -contains 'X-Token') -and -not ($profileProps -contains 'sid')) `
    'header and cookie params stay out of the body schema' "actual=$($profileProps -join ',')"

$uploadOp = $featSpec.paths.'/feat/upload'.post
$uploadMedia = $uploadOp.requestBody.content.PSObject.Properties.Name
Check ($uploadMedia -contains 'multipart/form-data') 'file upload uses multipart/form-data' ($uploadMedia -join ',')
Check (-not ($uploadMedia -contains 'application/json')) 'file upload is not declared as json'
$uploadSchema = $featSpec.components.schemas.FeatControllerUploadRequest
$uploadProps = if ($uploadSchema) { $uploadSchema.properties } else { $null }
Check ($null -ne $uploadProps) 'multipart request schema is exported'
if ($null -ne $uploadProps) {
    Check ($uploadProps.file.type -eq 'string' -and $uploadProps.file.format -eq 'binary') `
        'single file part is a binary string' "actual=$($uploadProps.file.type)/$($uploadProps.file.format)"
    Check ($uploadProps.attachments.type -eq 'array' -and $uploadProps.attachments.items.format -eq 'binary') `
        'file array part is an array of binary' "actual=$($uploadProps.attachments.type)"
    $uploadPropNames = $uploadProps.PSObject.Properties.Name
    Check (($uploadPropNames -contains 'name') -and ($uploadPropNames -contains 'age')) `
        'request part dto fields join the multipart schema' ($uploadPropNames -join ',')
}

$featJson = Get-Content (Join-Path $featOut 'mappeek-api.json') -Raw -Encoding UTF8 | ConvertFrom-Json
$conflictText = @($featJson.endpointConflicts) -join "`n"
Check (@($featJson.endpointConflicts).Count -ge 1) 'endpoint conflicts are reported in api.json'
Check ($conflictText -match 'FeatController#search' -and $conflictText -match 'DuplicateController#search') `
    'duplicate endpoint lists both owners'
Check ($conflictText -match 'GET /feat/norm/') 'path variable name variants are treated as the same endpoint'
$condEntry = @($featJson.endpointConflicts) | Where-Object { $_ -match 'GET /feat/cond' }
Check ($null -ne $condEntry -and $condEntry -match 'params=type=a' -and $condEntry -match 'params=type=b') `
    'mapping params conditions are part of endpoint diagnostics'
Check ($r.Text -match 'POST /feat/search') 'endpoint conflicts are printed on console'

$deepApi = $featJson.apis | Where-Object { $_.path -eq '/feat/deep' }
Check ($null -ne $deepApi) 'deep call chain endpoint is exported'
$deepNote = if ($deepApi) { @($deepApi.notes)[0] } else { $null }
Check ($null -ne $deepNote -and $deepNote -match '4') `
    'depth truncation is noted in api.json' "actual=$deepNote"
$deepFields = if ($deepApi -and $deepApi.request) { @($deepApi.request.fields | ForEach-Object { $_.name }) -join ',' } else { '' }
Check (-not ($deepFields -match 'deepKeyX')) 'fields beyond the depth limit are not reported' $deepFields

# MyBatis dynamic SQL: cte + include property + if/foreach/nested foreach/bind
$ordersApi = $featJson.apis | Where-Object { $_.path -eq '/feat/orders' }
Check ($null -ne $ordersApi) 'mapper backed endpoint is exported'
$orderReq = if ($ordersApi) { @($ordersApi.request.fields | ForEach-Object { $_.name }) } else { @() }
$orderReqText = $orderReq -join ','
Check (($orderReq -contains 'keyword') -and ($orderReq -contains 'status') `
        -and ($orderReq -contains 'since') -and ($orderReq -contains 'ids') `
        -and ($orderReq -contains 'groups')) `
    'mybatis if/foreach/cte params are collected' $orderReqText
Check (-not ($orderReq -contains 'g') -and -not ($orderReq -contains 'g.tags') `
        -and -not ($orderReq -contains 'id') -and -not ($orderReq -contains 'tag') `
        -and -not ($orderReq -contains 'pattern') -and -not ($orderReq -contains 'cols')) `
    'nested foreach / bind / include vars stay out of request fields' $orderReqText
$orderRespText = if ($ordersApi -and $ordersApi.response) {
    @($ordersApi.response.fields | ForEach-Object { $_.name }) -join ','
} else { '' }
Check (($orderRespText -match 'orderId') -and ($orderRespText -match 'amount') `
        -and ($orderRespText -match 'status')) `
    'cte main query aliases become response fields' $orderRespText
Check (-not ($orderRespText -match '(^|[,.])name($|[,])') -and -not ($orderRespText -match '(^|[,.])id($|[,])')) `
    'cte inner select columns are not treated as response fields' $orderRespText

$createApi = $featJson.apis | Where-Object { $_.path -eq '/feat/orders/create' }
$createReq = if ($createApi) { @($createApi.request.fields | ForEach-Object { $_.name }) } else { @() }
Check (($createReq -contains 'orderId') -and ($createReq -contains 'amount')) `
    'insert statement params are attributed' ($createReq -join ',')

# MyBatis annotated script SQL: array value + <script> if/foreach
$annotatedApi = $featJson.apis | Where-Object { $_.path -eq '/feat/orders/annotated' }
Check ($null -ne $annotatedApi) 'annotated script select is exported'
$annReq = if ($annotatedApi) { @($annotatedApi.request.fields | ForEach-Object { $_.name }) } else { @() }
Check (($annReq -contains 'keyword') -and ($annReq -contains 'ids')) `
    'annotated script collects if/foreach params' ($annReq -join ',')
Check (-not ($annReq -contains 'aid')) `
    'annotated script loop variable stays out of request fields' ($annReq -join ',')
$annResp = if ($annotatedApi -and $annotatedApi.response) {
    @($annotatedApi.response.fields | ForEach-Object { $_.name }) -join ','
} else { '' }
Check (($annResp -match 'orderId') -and ($annResp -match 'amount')) `
    'annotated script aliases become response fields' $annResp

# BeanUtil.copyProperties 转换的 DTO 字段，以及局部 Map 别名的嵌套取值
$convertApi = $null
foreach ($cand in $featJson.apis) {
    if ($cand.path -eq '/feat/convert') {
        $convertApi = $cand
    }
}
$copyFields = if ($convertApi) {
    @($convertApi.request.fields | Where-Object { $_.origin -eq 'copy' } | ForEach-Object { $_.name })
} else { @() }
Check (($copyFields -contains 'name') -and ($copyFields -contains 'age')) `
    'copyProperties dto fields become request fields' ($copyFields -join ',')
$nestedApi = $featJson.apis | Where-Object { $_.path -eq '/feat/nested' }
$nestedReq = if ($nestedApi) { @($nestedApi.request.fields | ForEach-Object { $_.name }) } else { @() }
Check (($nestedReq -contains 'user') -and ($nestedReq -contains 'user.phone')) `
    'nested map read keeps the parent prefix' ($nestedReq -join ',')

# DTO 继承字段 + Result<Page<Dto>> 泛型包装
$inheritApi = $featJson.apis | Where-Object { $_.path -eq '/feat/inherit' }
$inheritReq = if ($inheritApi) { @($inheritApi.request.fields | ForEach-Object { $_.name }) } else { @() }
Check ((@('orderNo', 'amount', 'id', 'tenantCode') | Where-Object { $inheritReq -notcontains $_ }).Count -eq 0) `
    'dto inherited fields are expanded' ($inheritReq -join ',')
$inheritResp = if ($inheritApi -and $inheritApi.response) {
    @($inheritApi.response.fields | ForEach-Object { $_.name }) -join ','
} else { '' }
Check (($inheritResp -match 'data\.records\[\]\.orderNo') -and ($inheritResp -match 'data\.total')) `
    'generic wrapper result binds nested element fields' $inheritResp

# 接口声明映射注解（Swagger 风格），实现类只做实现
$legacyEndpoint = $null
foreach ($cand in $featJson.apis) {
    if ($cand.path -eq '/api/legacy/by-id') {
        $legacyEndpoint = $cand
    }
}
Check ($null -ne $legacyEndpoint) 'mapping declared on interface is picked up' `
    (@($featJson.apis | ForEach-Object { $_.path }) -join ',')
$legacyResp = if ($legacyEndpoint -and $legacyEndpoint.response) {
    @($legacyEndpoint.response.fields | ForEach-Object { $_.name }) -join ','
} else { '' }
Check ($legacyResp -match 'name') 'interface inherited endpoint still exports fields' $legacyResp
$legacyReq = if ($legacyEndpoint -and $legacyEndpoint.request) {
    @($legacyEndpoint.request.fields | ForEach-Object { $_.name }) -join ','
} else { '' }
Check ($legacyReq -match 'id') 'request param annotation is inherited from interface' $legacyReq
$legacyCode = $null
foreach ($cand in $featJson.apis) {
    if ($cand.path -eq '/api/legacy/{code}') {
        $legacyCode = $cand
    }
}
Check ($null -ne $legacyCode) 'path variable template from interface is kept' `
    (@($featJson.apis | ForEach-Object { $_.path }) -join ',')
$legacyCodeReq = if ($legacyCode -and $legacyCode.request) {
    @($legacyCode.request.fields | Where-Object { $_.in -eq 'path' } | ForEach-Object { $_.name }) -join ','
} else { '' }
Check ($legacyCodeReq -match 'code') 'path variable annotation is inherited as in=path' $legacyCodeReq
$overloadPaths = @()
foreach ($cand in $featJson.apis) {
    if ($cand.path -like '/api/overload/*') {
        $overloadPaths += $cand.path
    }
}
Check (($overloadPaths -contains '/api/overload/by-name') -and ($overloadPaths -contains '/api/overload/by-no')) `
    'overloaded interface methods keep their own mappings' ($overloadPaths -join ',')
$scalarApi = $null
foreach ($cand in $featJson.apis) {
    if ($cand.path -eq '/feat/scalars/{code}') {
        $scalarApi = $cand
    }
}
$scalarFields = if ($scalarApi -and $scalarApi.request) { $scalarApi.request.fields } else { @() }
$codeField = $scalarFields | Where-Object { $_.name -eq 'code' }
$sizeField = $scalarFields | Where-Object { $_.name -eq 'size' }
Check ($null -ne $codeField -and $codeField.required -eq $true -and $codeField.in -eq 'path') `
    'path variable is required by default' (@($scalarFields | ForEach-Object { $_.name }) -join ',')
Check ($null -ne $sizeField -and $sizeField.required -eq $false -and $sizeField.description -eq 'page size') `
    'query param honours required=false and @Parameter description' `
    "required=$($sizeField.required) desc=$($sizeField.description)"
$servletApi = $null
foreach ($cand in $featJson.apis) {
    if ($cand.path -eq '/feat/legacy-query') {
        $servletApi = $cand
    }
}
$servletFields = if ($servletApi -and $servletApi.request) { $servletApi.request.fields } else { @() }
$qField = $servletFields | Where-Object { $_.name -eq 'q' }
$traceField = $servletFields | Where-Object { $_.name -eq 'X-Trace' }
Check ($null -ne $qField -and $qField.in -eq 'query') `
    'servlet request parameter is collected as query' (@($servletFields | ForEach-Object { $_.name }) -join ',')
Check ($null -ne $traceField -and $traceField.in -eq 'header') `
    'servlet request header is collected as header' (@($servletFields | ForEach-Object { $_.name }) -join ',')

$featCsv = Get-Content (Join-Path $featOut 'mappeek-edit.csv') -Raw -Encoding UTF8
Check ($featCsv -match 'endpointEdited,in') 'edit csv exposes in column'
Check ($featCsv -match 'FeatController#detail[^\r\n]*?,request,id,[^\r\n]*,path') `
    'path variable source is persisted in csv'
Check ($featCsv -match 'FeatController#search[^\r\n]*?,request,keyword,[^\r\n]*,query') `
    'query param source is persisted in csv'
Check ($featCsv -match 'FeatController#profile[^\r\n]*?,request,X-Token,[^\r\n]*,header') `
    'header source is persisted in csv'
Check ($featCsv -match 'FeatController#profile[^\r\n]*?,request,sid,[^\r\n]*,cookie') `
    'cookie source is persisted in csv'
Check ($featCsv -match 'FeatController#upload[^\r\n]*?,request,file,string,[^\r\n]*,file') `
    'file source is persisted in csv'
Check ($featCsv -match 'FeatController#upload[^\r\n]*?,request,attachments\[\],string,[^\r\n]*,file') `
    'file array source is persisted in csv'
Check ($featCsv -match 'FeatController#upload[^\r\n]*?,request,name,string,[^\r\n]*,form') `
    'request part dto source is persisted in csv'
$featMd = Get-Content (Join-Path $featOut 'mappeek-api.md') -Raw -Encoding UTF8
Check ($null -ne $deepNote -and $featMd.Contains($deepNote)) `
    'depth truncation note is printed in markdown'
$dtoDir = Join-Path $featOut 'dto'
Check (-not (Test-Path (Join-Path $dtoDir 'FeatControllerDetailRequest.java'))) `
    'query-only endpoint does not emit a request dto'
$searchDto = Join-Path $dtoDir 'FeatControllerSearchRequest.java'
Check (Test-Path $searchDto) 'body endpoint still emits a request dto'
Check (-not ((Get-Content $searchDto -Raw -Encoding UTF8) -match 'keyword')) `
    'request dto excludes explicit query param'
$uploadDto = Join-Path $dtoDir 'FeatControllerUploadRequest.java'
Check ((Test-Path $uploadDto) -and -not ((Get-Content $uploadDto -Raw -Encoding UTF8) -match 'attachments')) `
    'file parts stay out of the request dto'
$searchRespDto = Get-Content (Join-Path $dtoDir 'FeatControllerSearchResponse.java') -Raw -Encoding UTF8
Check (-not ($searchRespDto -match 'java\.math\.BigDecimal') -and -not ($searchRespDto -match 'java\.util\.List')) `
    'dto omits imports that are not used'

# Manual row with in=query must stay a query parameter after rescan
$featEdit = Join-Path $Work 'feat-edit.csv'
Copy-Item (Join-Path $featOut 'mappeek-edit.csv') $featEdit -Force
$manualLine = 'demo.FeatController#search,request,extraFlag,string,false,manual,,,false,false,POST /feat/search,false,query'
[System.IO.File]::AppendAllText($featEdit, "`n" + $manualLine,
    (New-Object System.Text.UTF8Encoding($false)))
$r = Invoke-Core @('--src', $featSrc, '--out', $featOut, '--overrides', $featEdit, '--format', 'openapi')
Check ($r.Code -eq 0) 'manual source override rescan exit code is 0' "actual=$($r.Code) $($r.Text)"
$featSpec = Get-Content (Join-Path $featOut 'mappeek-openapi.json') -Raw -Encoding UTF8 | ConvertFrom-Json
$extraParam = $featSpec.paths.'/feat/search'.post.parameters |
    Where-Object { $_.name -eq 'extraFlag' -and $_.in -eq 'query' }
Check (@($extraParam).Count -eq 1) 'manual query field from csv is exported as query'
$searchProps = $featSpec.components.schemas.FeatControllerSearchRequest.properties.PSObject.Properties.Name
Check (-not ($searchProps -contains 'extraFlag')) 'manual query field stays out of body schema'

# Snapshot rewritten by a third-party plugin with BOM must still work
$modelFile = Join-Path $featOut 'mappeek-model.json'
$modelText = Get-Content $modelFile -Raw -Encoding UTF8
[System.IO.File]::WriteAllText($modelFile, ([char]0xFEFF + $modelText),
    (New-Object System.Text.UTF8Encoding($false)))
$r = Invoke-Core @('--docs', '--out', $featOut, '--format', 'openapi,json')
Check ($r.Code -eq 0) 'docs accepts a snapshot with BOM' "actual=$($r.Code) $($r.Text)"
$docsJson = Get-Content (Join-Path $featOut 'mappeek-api.json') -Raw -Encoding UTF8 | ConvertFrom-Json
$docsDeep = $docsJson.apis | Where-Object { $_.path -eq '/feat/deep' }
Check ($null -ne $docsDeep -and @($docsDeep.notes).Count -ge 1) `
    'docs mode keeps api notes from the snapshot'

# An SDK newer than JavaParser support must clamp instead of failing
$r = Invoke-Core @('--src', $featSrc, '--out', (Join-Path $Work 'feat-level'), '--level', '25')
Check ($r.Code -eq 0) 'unsupported language level is clamped' "actual=$($r.Code) $($r.Text)"

# A missing option value must fail instead of consuming the next flag
$r = Invoke-Core @('--src', '--out', (Join-Path $Work 'feat-missing'))
Check ($r.Code -eq 2) 'missing option value returns exit code 2' "actual=$($r.Code)"
Check ($r.Text -match '--src') 'missing option value names the option' $r.Text.Trim()

# ---------- 8. verify gate thresholds ----------
$gt = Join-Path $Work 'groundtruth.csv'
[System.IO.File]::WriteAllText($gt,
    "apiKey,role,detected,expected`ndemo.FeatController#search,map,page,keyword`n",
    (New-Object System.Text.UTF8Encoding($false)))
$r = Invoke-Core @('--verify', $gt, '--out', (Join-Path $Work 'verify-low'), '--min-recall', '50')
Check ($r.Code -eq 4) 'verify below threshold returns exit code 4' "actual=$($r.Code)"
$r = Invoke-Core @('--verify', $gt, '--out', (Join-Path $Work 'verify-ok'), '--min-recall', '0')
Check ($r.Code -eq 0) 'verify meeting threshold returns exit code 0' "actual=$($r.Code)"
$r = Invoke-Core @('--verify', $gt, '--out', (Join-Path $Work 'verify-json'), '--min-recall', '50', '--json')
Check ($r.Code -eq 4) 'verify gate with json returns exit code 4' "actual=$($r.Code)"
Check ($r.Text.Trim() -match '^\{"ok":true.*"passed":false') 'verify json reports passed=false' $r.Text.Trim()
$r = Invoke-Core @('--verify', (Join-Path $Work 'no-such.csv'), '--json')
Check ($r.Code -eq 3) 'missing groundtruth returns exit code 3' "actual=$($r.Code)"
Check ($r.Text -match '"ok":false' -and $r.Text -match '"code":3') `
    'missing groundtruth emits structured json error' $r.Text.Trim()

# ---------- 8b. verify 按 request/response 方向拆分 ----------
$gtDir = Join-Path $featOut 'mappeek-groundtruth.csv'
$gtHeader = Get-Content $gtDir -Encoding UTF8 -TotalCount 1
Check ($gtHeader -match 'direction') 'groundtruth template splits directions' $gtHeader
$gtRows = Get-Content $gtDir -Encoding UTF8
$gtParsed = $gtRows | ConvertFrom-Csv
$gtFilled = $gtParsed | ForEach-Object {
    $_ | Add-Member -NotePropertyName expected -NotePropertyValue $_.detected -Force -PassThru
}
$gtDirFilled = Join-Path $Work 'groundtruth-directions.csv'
$gtFilled | ConvertTo-Csv -NoTypeInformation | Set-Content $gtDirFilled -Encoding UTF8
$r = Invoke-Core @('--verify', $gtDirFilled, '--out', (Join-Path $Work 'verify-dir'), '--json')
Check ($r.Code -eq 0 -and $r.Text -match '"recall":100') `
    'direction template verifies at full recall' $r.Text.Trim()
$verifyMd = Get-Content (Join-Path $Work 'verify-dir\mappeek-verify.md') -Raw -Encoding UTF8
Check ($verifyMd -match '\| request \|' -and $verifyMd -match '\| response \|') `
    'verify report splits stats by direction'

# ---------- 9. overloaded endpoints keep separate keys and schemas ----------
$overSrc = Join-Path $Work 'overload\src'
$overOut = Join-Path $Work 'overload-out'
New-Item -ItemType Directory -Force -Path (Join-Path $overSrc 'demo') | Out-Null
$overController = @'
package demo;

import java.util.HashMap;
import java.util.Map;

@RestController
public class OverloadController {

    @PostMapping("/a")
    public Map<String, Object> query(Map<String, Object> params) {
        Map<String, Object> r = new HashMap<>();
        r.put("id", params.get("id"));
        return r;
    }

    @PostMapping("/b")
    public Map<String, Object> query(Map<String, Object> params, String tenant) {
        Map<String, Object> r = new HashMap<>();
        r.put("code", params.get("code"));
        return r;
    }
}
'@
[System.IO.File]::WriteAllText((Join-Path $overSrc 'demo\OverloadController.java'), $overController,
    (New-Object System.Text.UTF8Encoding($false)))
$r = Invoke-Core @('--src', $overSrc, '--out', $overOut, '--format', 'all')
Check ($r.Code -eq 0) 'overload scan exit code is 0' "actual=$($r.Code) $($r.Text)"
$overCsv = Get-Content (Join-Path $overOut 'mappeek-edit.csv') -Raw -Encoding UTF8
Check ($overCsv -match 'OverloadController#query\(Map\),request,id') `
    'overloaded endpoints carry the parameter signature in apiKey' $overCsv
Check ($overCsv -match 'OverloadController#query\(Map,String\)",request,code') `
    'second overload gets its own apiKey'
$overSpec = Get-Content (Join-Path $overOut 'mappeek-openapi.json') -Raw -Encoding UTF8 | ConvertFrom-Json
$refA = $overSpec.paths.'/a'.post.requestBody.content.'application/json'.schema.'$ref'
$refB = $overSpec.paths.'/b'.post.requestBody.content.'application/json'.schema.'$ref'
Check ($refA -ne $refB) 'overloaded endpoints reference different request schemas' "$refA vs $refB"
$nameA = ($refA -split '/')[-1]
$nameB = ($refB -split '/')[-1]
Check ((($overSpec.components.schemas.$nameA.properties.PSObject.Properties.Name) -join ',') -eq 'id') `
    'first overload schema keeps only its own fields' $nameA
Check ((($overSpec.components.schemas.$nameB.properties.PSObject.Properties.Name) -join ',') -eq 'code') `
    'second overload schema keeps only its own fields' $nameB

# ---------- 10. ambiguous receiver must not merge unrelated classes ----------
$ambSrc = Join-Path $Work 'ambiguous\src'
$ambOut = Join-Path $Work 'ambiguous-out'
New-Item -ItemType Directory -Force -Path (Join-Path $ambSrc 'demo') | Out-Null
$ambServiceA = @'
package demo;

import java.util.HashMap;
import java.util.Map;

public class AlphaService {
    public Map<String, Object> query() {
        Map<String, Object> r = new HashMap<>();
        r.put("alphaOnly", 1);
        return r;
    }
}
'@
$ambServiceB = @'
package demo;

import java.util.HashMap;
import java.util.Map;

public class BetaService {
    public Map<String, Object> query() {
        Map<String, Object> r = new HashMap<>();
        r.put("betaOnly", 1);
        return r;
    }
}
'@
$ambController = @'
package demo;

import java.util.HashMap;
import java.util.Map;

@RestController
@RequestMapping("/amb")
public class AmbiguousController {
    @PostMapping("/x")
    public Map<String, Object> x(Map<String, Object> params) {
        Map<String, Object> result = new HashMap<>();
        result.put("ok", query());
        return result;
    }
}
'@
[System.IO.File]::WriteAllText((Join-Path $ambSrc 'demo\AlphaService.java'), $ambServiceA,
    (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $ambSrc 'demo\BetaService.java'), $ambServiceB,
    (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $ambSrc 'demo\AmbiguousController.java'), $ambController,
    (New-Object System.Text.UTF8Encoding($false)))
$r = Invoke-Core @('--src', $ambSrc, '--out', $ambOut, '--format', 'all')
Check ($r.Code -eq 0) 'ambiguous receiver scan exit code is 0' "actual=$($r.Code) $($r.Text)"
$ambCsv = Get-Content (Join-Path $ambOut 'mappeek-edit.csv') -Raw -Encoding UTF8
Check (-not ($ambCsv -match 'alphaOnly') -and -not ($ambCsv -match 'betaOnly')) `
    'ambiguous receiver does not merge unrelated class fields' $ambCsv

# ---------- 11. multi-path mappings expand to every declared path ----------
$mpSrc = Join-Path $Work 'multipath\src'
$mpOut = Join-Path $Work 'multipath-out'
New-Item -ItemType Directory -Force -Path (Join-Path $mpSrc 'demo') | Out-Null
$mpController = @'
package demo;

import java.util.HashMap;
import java.util.Map;

@RestController
@RequestMapping(value = {"/m1", "/m2"})
public class MultiController {

    @PostMapping(path = {"/a", "/b"})
    public Map<String, Object> save(Map<String, Object> params) {
        Map<String, Object> r = new HashMap<>();
        r.put("id", params.get("id"));
        return r;
    }
}
'@
[System.IO.File]::WriteAllText((Join-Path $mpSrc 'demo\MultiController.java'), $mpController,
    (New-Object System.Text.UTF8Encoding($false)))
$r = Invoke-Core @('--src', $mpSrc, '--out', $mpOut, '--format', 'all')
Check ($r.Code -eq 0) 'multi-path scan exit code is 0' "actual=$($r.Code) $($r.Text)"
$mpSpec = Get-Content (Join-Path $mpOut 'mappeek-openapi.json') -Raw -Encoding UTF8 | ConvertFrom-Json
$mpPaths = @($mpSpec.paths.PSObject.Properties.Name | Sort-Object) -join ','
Check ($mpPaths -eq '/m1/a,/m1/b,/m2/a,/m2/b') `
    'class and method path arrays expand to the full product' $mpPaths
$r = Invoke-Core @('--docs', '--out', $mpOut, '--format', 'openapi')
Check ($r.Code -eq 0) 'multi-path docs exit code is 0' "actual=$($r.Code) $($r.Text)"
$mpDocs = Get-Content (Join-Path $mpOut 'mappeek-openapi.json') -Raw -Encoding UTF8 | ConvertFrom-Json
$mpDocsPaths = @($mpDocs.paths.PSObject.Properties.Name | Sort-Object) -join ','
Check ($mpDocsPaths -eq $mpPaths) 'docs keeps every expanded path' $mpDocsPaths

# ---------- 12. DTO field names escape keywords and duplicates ----------
$dtoSrc = Join-Path $Work 'dto-names\src'
$dtoOut = Join-Path $Work 'dto-names-out'
New-Item -ItemType Directory -Force -Path (Join-Path $dtoSrc 'demo') | Out-Null
$dtoController = @'
package demo;

import java.util.HashMap;
import java.util.Map;

@RestController
@RequestMapping("/dto")
public class DtoController {
    @PostMapping("/save")
    public Map<String, Object> save(Map<String, Object> params) {
        Map<String, Object> r = new HashMap<>();
        r.put("class", params.get("class"));
        r.put("default", params.get("default"));
        r.put("2020", params.get("2020"));
        r.put("user-name", params.get("user-name"));
        r.put("userName", params.get("userName"));
        return r;
    }
}
'@
[System.IO.File]::WriteAllText((Join-Path $dtoSrc 'demo\DtoController.java'), $dtoController,
    (New-Object System.Text.UTF8Encoding($false)))
$r = Invoke-Core @('--src', $dtoSrc, '--out', $dtoOut, '--format', 'all')
Check ($r.Code -eq 0) 'dto naming scan exit code is 0' "actual=$($r.Code) $($r.Text)"
$dtoFile = Join-Path $dtoOut 'dto\DtoControllerSaveRequest.java'
Check (Test-Path $dtoFile) 'dto skeleton is generated' $dtoFile
$dtoText = Get-Content $dtoFile -Raw -Encoding UTF8
Check ($dtoText -match 'private \S+ class_;') 'keyword field gets an underscore suffix' $dtoText
Check ($dtoText -match 'private \S+ default_;') 'literal-like keyword field gets a suffix'
Check ($dtoText -match 'private \S+ _2020;') 'digit-leading field gets an underscore prefix'
Check (($dtoText -match 'private \S+ userName;') -and ($dtoText -match 'private \S+ userName2;')) `
    'colliding normalized field names are deduplicated' $dtoText
$userOwned = Join-Path $dtoOut 'dto\UserOwned.java'
[System.IO.File]::WriteAllText($userOwned, "package demo;`n`npublic class UserOwned {}`n",
    (New-Object System.Text.UTF8Encoding($false)))
$r = Invoke-Core @('--src', $dtoSrc, '--out', $dtoOut, '--format', 'all')
Check ($r.Code -eq 0 -and (Test-Path $userOwned)) `
    'stale dto cleanup keeps files it did not generate' $userOwned

# ---------- 13. GET non-scalar params leave a note instead of vanishing ----------
$lossySrc = Join-Path $Work 'lossy\src'
$lossyOut = Join-Path $Work 'lossy-out'
New-Item -ItemType Directory -Force -Path (Join-Path $lossySrc 'demo') | Out-Null
$lossyController = @'
package demo;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/lossy")
public class LossyController {

    @GetMapping("/q")
    public Map<String, Object> q(QueryDto dto) {
        Map<String, Object> r = new HashMap<>();
        r.put("ok", 1);
        return r;
    }
}

class QueryDto {
    public String name;
    public Object payload;
}
'@
[System.IO.File]::WriteAllText((Join-Path $lossySrc 'demo\LossyController.java'), $lossyController,
    (New-Object System.Text.UTF8Encoding($false)))
$r = Invoke-Core @('--src', $lossySrc, '--out', $lossyOut, '--format', 'all')
Check ($r.Code -eq 0) 'lossy param scan exit code is 0' "actual=$($r.Code) $($r.Text)"
$lossyJson = Get-Content (Join-Path $lossyOut 'mappeek-api.json') -Raw -Encoding UTF8 | ConvertFrom-Json
$lossyNotes = (@($lossyJson.apis | Where-Object { $_.path -eq '/lossy/q' }) | ForEach-Object { $_.notes }) -join ';'
Check ($lossyNotes -match 'payload') 'non-scalar GET param is reported as a note' $lossyNotes
Check ($lossyNotes -match 'payload.*query') 'the note names the dropped field' $lossyNotes

# ---------- 14. help exits successfully ----------
$r = Invoke-Core @('-h')
Check ($r.Code -eq 0) 'help exits with code 0' "actual=$($r.Code) $($r.Text)"
Check ($r.Text -match 'mappeek') 'help prints usage text' $r.Text

Write-Host ''
if ($script:failed -gt 0) {
    Write-Host "$($script:failed) check(s) failed. Work dir: $Work" -ForegroundColor Red
    exit 1
}
Write-Host 'All smoke checks passed.' -ForegroundColor Green
Write-Host "Work dir (safe to delete): $Work"
exit 0
