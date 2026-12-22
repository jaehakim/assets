<#
.SYNOPSIS
  AssetFlow Agent repeated uninstall/reinstall test (run on a test PC; self-elevates once via UAC).

.DESCRIPTION
  For each cycle:
    1. Issue a device-bound removal code through the admin API (the Agent is removal-protected; protection is NOT bypassed).
    2. Hand the code to the Agent (same file protocol as uninstall-service.bat) and wait until the service and processes are gone.
    3. Reinstall with the real one-line installer (install.ps1, silent).
    4. Verify: service Running, server heartbeat received, same agent id (no duplicate asset), install log exit code.
  Results: <LogDir>\result.json and <LogDir>\test.log. The secrets file is always deleted at the end.

.PARAMETER SecretsFile  JSON: { "adminUser": "...", "adminPassword": "...", "token": "<registration token>" } (deleted afterwards)
.PARAMETER Cycles       Number of uninstall+install cycles (default 10)
#>
[CmdletBinding()]
param(
    [int]$Cycles = 10,
    [string]$ApiUrl = 'https://itassets.ejudata.co.kr',
    [Parameter(Mandatory = $true)][string]$SecretsFile,
    [string]$LogDir = (Join-Path $env:TEMP 'AssetFlow.ReinstallTest'),
    [int]$UninstallTimeoutSec = 180,
    [int]$HeartbeatTimeoutSec = 150
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

# ---- self-elevate (one UAC prompt) ----
$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) {
    $argList = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', ('"{0}"' -f $PSCommandPath), '-Cycles', $Cycles, '-ApiUrl', $ApiUrl,
        '-SecretsFile', ('"{0}"' -f $SecretsFile), '-LogDir', ('"{0}"' -f $LogDir), '-UninstallTimeoutSec', $UninstallTimeoutSec, '-HeartbeatTimeoutSec', $HeartbeatTimeoutSec)
    Start-Process -FilePath 'powershell.exe' -ArgumentList $argList -Verb RunAs
    exit 0
}

New-Item -ItemType Directory -Force -Path $LogDir | Out-Null
$LogFile = Join-Path $LogDir 'test.log'
function Log([string]$m, [string]$lvl = 'INFO') { Add-Content -LiteralPath $LogFile -Value ('{0:s} {1,-5} {2}' -f (Get-Date), $lvl, $m) -Encoding UTF8 }

$Service = 'AssetFlowAgent'
$InstallDir = Join-Path $env:ProgramFiles 'AssetFlow\Agent'
$DataDir = Join-Path $env:ProgramData 'AssetFlow'
$RequestFile = Join-Path $DataDir 'uninstall-request.json'
$ResultFile = Join-Path $DataDir 'uninstall-result.json'
$results = New-Object System.Collections.ArrayList
$secrets = $null
$script:session = $null

function Api([string]$Method, [string]$Path, $Body = $null) {
    $p = @{ Uri = "$ApiUrl$Path"; Method = $Method; WebSession = $script:session; UseBasicParsing = $true; ContentType = 'application/json'; TimeoutSec = 30 }
    if ($null -ne $Body) { $p.Body = ($Body | ConvertTo-Json -Compress) }
    $r = Invoke-WebRequest @p
    if ($r.Content) { return ($r.Content | ConvertFrom-Json) }
}
function Login {
    $script:session = New-Object Microsoft.PowerShell.Commands.WebRequestSession
    $body = @{ username = $secrets.adminUser; password = $secrets.adminPassword } | ConvertTo-Json -Compress
    Invoke-WebRequest -Uri "$ApiUrl/api/v1/auth/login" -Method Post -Body $body -ContentType 'application/json' -WebSession $script:session -UseBasicParsing -TimeoutSec 30 | Out-Null
}
function Get-Asset {
    $list = Api 'GET' '/api/v1/assets'
    $rows = @($list | Where-Object { $_.hostname -eq $env:COMPUTERNAME })
    $out = @{ count = $rows.Count; detail = $null }
    if ($rows.Count -ge 1) { $out.detail = Api 'GET' ("/api/v1/assets/" + $rows[0].id) }
    return $out
}
function Agent-Procs { @(Get-Process -Name 'AssetFlow.Agent' -ErrorAction SilentlyContinue) }

try {
    # the secrets file holds an admin password and the registration token: refuse (and delete) it if it is older than 2 hours
    if (((Get-Date) - (Get-Item -LiteralPath $SecretsFile).LastWriteTime).TotalMinutes -gt 120) { Remove-Item -LiteralPath $SecretsFile -Force; throw 'secrets file is older than 2 hours and was deleted; create a new one' }
    $secrets = Get-Content -LiteralPath $SecretsFile -Raw | ConvertFrom-Json
    Log "== reinstall test start: cycles=$Cycles host=$env:COMPUTERNAME api=$ApiUrl =="
    Login
    $before = Get-Asset
    if (-not $before.detail) { throw 'No asset for this PC on the server; install the Agent first.' }
    $agentId = $before.detail.agent_id
    Log "baseline agentId=$agentId version=$($before.detail.agent_version) assetCount=$($before.count)"

    for ($i = 1; $i -le $Cycles; $i++) {
        $row = [ordered]@{ cycle = $i; ok = $false; uninstallSec = $null; installSec = $null; installExit = $null; serviceState = $null; procs = $null; heartbeatSec = $null; sameAgentId = $null; assetCount = $null; version = $null; error = $null }
        try {
            Log "---- cycle $i/$Cycles ----"
            Login
            # 1) removal code
            $code = Api 'POST' "/api/v1/admin/agents/$agentId/uninstall/code" @{ hours = 1; reason = "reinstall test $i/$Cycles" }
            Log "removal code issued (expires $($code.expiresAt))"
            # 2) approved removal
            $t0 = Get-Date
            Remove-Item -LiteralPath $ResultFile -Force -ErrorAction SilentlyContinue
            $req = @{ code = $code.code; requestedBy = "$env:USERDOMAIN\$env:USERNAME (reinstall-test)" } | ConvertTo-Json -Compress
            [IO.File]::WriteAllText($RequestFile, $req)
            $gone = $false
            while (((Get-Date) - $t0).TotalSeconds -lt $UninstallTimeoutSec) {
                Start-Sleep 2
                if (-not (Get-Service -Name $Service -ErrorAction SilentlyContinue)) { $gone = $true; break }
                if (Test-Path -LiteralPath $ResultFile) {
                    $x = Get-Content -LiteralPath $ResultFile -Raw | ConvertFrom-Json
                    if ($x.status -ne 'UNINSTALLING') { throw "removal refused: $($x.message)" }
                }
            }
            if (-not $gone) { throw "service still present after ${UninstallTimeoutSec}s" }
            $w = Get-Date
            while ((Agent-Procs).Count -gt 0 -and ((Get-Date) - $w).TotalSeconds -lt 40) { Start-Sleep 2 }
            $row.uninstallSec = [math]::Round(((Get-Date) - $t0).TotalSeconds, 1)
            if ((Agent-Procs).Count -gt 0) { throw 'Agent processes still running after removal' }
            $leftExe = Test-Path -LiteralPath (Join-Path $InstallDir 'AssetFlow.Agent.exe')
            Log ("removed in {0}s (exe left behind: {1})" -f $row.uninstallSec, $leftExe)
            Start-Sleep 3
            # 3) reinstall with the real one-line installer
            $script = Join-Path $LogDir 'install.ps1'
            # install.ps1 contains Korean text: Windows PowerShell 5.1 reads a BOM-less file as ANSI, so save it as UTF-8 with BOM
            $dl = Invoke-WebRequest -Uri "$ApiUrl/install.ps1" -UseBasicParsing -TimeoutSec 60
            [IO.File]::WriteAllText($script, [string]$dl.Content, (New-Object Text.UTF8Encoding($true)))
            $t1 = Get-Date
            $env:ASSETFLOW_TOKEN = $secrets.token
            $extra = @(); if ($i -ne 1 -and $i -ne $Cycles) { $extra += '-SkipAvProbe' }   # full AV probe on first and last cycle only (saves 20s each)
            $p = Start-Process -FilePath 'powershell.exe' -ArgumentList (@('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', ('"{0}"' -f $script), '-ApiUrl', $ApiUrl, '-Silent') + $extra) -Wait -PassThru -WindowStyle Hidden
            Remove-Item Env:\ASSETFLOW_TOKEN -ErrorAction SilentlyContinue
            $row.installExit = $p.ExitCode; $row.installSec = [math]::Round(((Get-Date) - $t1).TotalSeconds, 1)
            Log "installer exit=$($row.installExit) in $($row.installSec)s"
            if ($p.ExitCode -ne 0) { throw "installer exit code $($p.ExitCode)" }
            # 4) verification
            $svc = Get-Service -Name $Service -ErrorAction SilentlyContinue
            $row.serviceState = if ($svc) { [string]$svc.Status } else { 'MISSING' }
            if ($row.serviceState -ne 'Running') { throw "service state $($row.serviceState)" }
            $row.procs = (Agent-Procs).Count
            $hb = $null; $w = Get-Date
            while (((Get-Date) - $w).TotalSeconds -lt $HeartbeatTimeoutSec) {
                Login
                $a = Get-Asset
                $d = $a.detail
                if ($d -and $d.agent_last_seen_at -and ([datetimeoffset]$d.agent_last_seen_at).UtcDateTime -gt $t1.ToUniversalTime() -and -not $d.agent_uninstalled_at) { $hb = $a; break }
                Start-Sleep 5
            }
            if (-not $hb) { throw "no heartbeat on server within ${HeartbeatTimeoutSec}s" }
            $row.heartbeatSec = [math]::Round(((Get-Date) - $t1).TotalSeconds, 1)
            $row.sameAgentId = ($hb.detail.agent_id -eq $agentId); $row.assetCount = $hb.count; $row.version = $hb.detail.agent_version
            if (-not $row.sameAgentId) { Log "agent id changed: $agentId -> $($hb.detail.agent_id)" 'WARN'; $agentId = $hb.detail.agent_id }
            if ($row.assetCount -ne 1) { throw "duplicate assets for this PC: $($row.assetCount)" }
            $row.ok = $true
            Log "cycle $i PASS (heartbeat after $($row.heartbeatSec)s, procs=$($row.procs), version=$($row.version))"
        } catch {
            $row.error = $_.Exception.Message
            Log "cycle $i FAIL: $($row.error)" 'ERROR'
        }
        [void]$results.Add([pscustomobject]$row)
        if (-not $row.ok) {
            # leave the PC in a working state: if the Agent is gone, try one recovery install, then stop the loop
            if (-not (Get-Service -Name $Service -ErrorAction SilentlyContinue)) {
                Log 'recovery install attempt' 'WARN'
                try { $env:ASSETFLOW_TOKEN = $secrets.token; & powershell.exe -NoProfile -ExecutionPolicy Bypass -File (Join-Path $LogDir 'install.ps1') -ApiUrl $ApiUrl -Silent -SkipAvProbe | Out-Null; Log "recovery exit=$LASTEXITCODE" } catch { Log "recovery failed: $($_.Exception.Message)" 'ERROR' } finally { Remove-Item Env:\ASSETFLOW_TOKEN -ErrorAction SilentlyContinue }
            }
            Log 'stopping after first failure' 'WARN'
            break
        }
        Start-Sleep 5
    }
} catch {
    Log "fatal: $($_.Exception.Message)" 'ERROR'
    [void]$results.Add([pscustomobject]@{ cycle = 0; ok = $false; error = $_.Exception.Message })
} finally {
    & icacls.exe $SecretsFile /grant:r ('{0}:(F)' -f $env:USERNAME) 2>&1 | Out-Null   # the file may have been created with a narrow ACL
    Remove-Item -LiteralPath $SecretsFile -Force -ErrorAction SilentlyContinue
    if (Test-Path -LiteralPath $SecretsFile) { Log 'WARNING: secrets file could not be deleted; delete it manually' 'ERROR' }
    Remove-Item Env:\ASSETFLOW_TOKEN -ErrorAction SilentlyContinue
    $pass = @($results | Where-Object { $_.ok }).Count
    $summary = [pscustomobject]@{ host = $env:COMPUTERNAME; requested = $Cycles; ran = $results.Count; passed = $pass; failed = ($results.Count - $pass); finishedAt = (Get-Date).ToString('s'); results = $results }
    $summary | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $LogDir 'result.json') -Encoding UTF8
    Log "== done: passed $pass / ran $($results.Count) (requested $Cycles); secrets file removed =="
    Set-Content -LiteralPath (Join-Path $LogDir 'DONE') -Value (Get-Date).ToString('s')
}
