<#
.SYNOPSIS
  AssetFlow Agent one-line installer (interactive or silent). Windows PowerShell 5.1+ / x64 / run as Administrator.

.DESCRIPTION
  Registers this PC with the AssetFlow server, downloads the latest verified Agent (size + SHA-256 + PE + version +
  antivirus probe + disk checks, reported to the server), installs the service and tray, and waits until the new
  Agent has started. Re-running on a PC with a running protected Agent is refused (admin approval is required).

  One-liner (elevated PowerShell):
    $env:ASSETFLOW_TOKEN='<registration token>'; irm https://itassets.ejudata.co.kr/install.ps1 | iex

  Silent / unattended (GPO startup script, Intune, SCCM, RMM) - no prompts, no pause, exit code only:
    $env:ASSETFLOW_TOKEN='<token>'; $env:ASSETFLOW_SILENT='1'; irm https://itassets.ejudata.co.kr/install.ps1 | iex
    powershell -NoProfile -ExecutionPolicy Bypass -File install.ps1 -Token <token> -Silent

.PARAMETER ApiUrl     Server URL. Env: ASSETFLOW_API_URL. Default: https://itassets.ejudata.co.kr
.PARAMETER Token      Registration token. Env: ASSETFLOW_TOKEN. Interactive mode prompts (hidden input) when missing.
.PARAMETER Silent     No prompts / no pause. Env: ASSETFLOW_SILENT=1. Output goes to the log file only (plus exit code).
.PARAMETER DryRun     Validate OS, admin, server reachability and token format only. Nothing is registered or changed.
.PARAMETER SkipAvProbe  Skip the 20 s antivirus quarantine probe (mass deployment with a pre-approved hash).
.PARAMETER Force      Reinstall (new device identity) even when a healthy Agent is already running. Default: leave it untouched (exit 0),
                     which makes repeated GPO/Intune runs safe.

  Exit codes: 0 OK (also: already installed and running - nothing changed) | 1 failed | 2 not elevated | 3 token missing/invalid | 4 pre-install checks blocked
              5 protected Agent already running (nothing changed) | 6 server unreachable / registration failed | 7 Agent did not start
#>
[CmdletBinding()]
param(
    [string]$ApiUrl = $(if ($env:ASSETFLOW_API_URL) { $env:ASSETFLOW_API_URL } else { 'https://itassets.ejudata.co.kr' }),
    [string]$Token = $env:ASSETFLOW_TOKEN,
    [switch]$Silent = ($env:ASSETFLOW_SILENT -in @('1', 'true', 'yes')),
    [switch]$DryRun,
    [switch]$SkipAvProbe,
    [switch]$Force
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'   # Windows PowerShell 5.1: progress rendering makes Invoke-WebRequest 10x+ slower
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$ServiceName = 'AssetFlowAgent'
$shownAgentId = ''
$InstallDir = Join-Path $env:ProgramFiles 'AssetFlow\Agent'
$ExePath = Join-Path $InstallDir 'AssetFlow.Agent.exe'
$DataDir = Join-Path $env:ProgramData 'AssetFlow'
$LogFile = Join-Path $env:TEMP ('AssetFlow.Install.{0:yyyyMMdd-HHmmss}.log' -f (Get-Date))
$Tmp = Join-Path $env:TEMP ('AssetFlow.Install.' + [guid]::NewGuid().ToString('N'))

function Write-Log([string]$Message, [string]$Level = 'INFO') {
    $line = '{0:s} {1,-5} {2}' -f (Get-Date), $Level, $Message
    Add-Content -LiteralPath $LogFile -Value $line -Encoding UTF8
    if ($Silent) { return }
    if ($Level -eq 'STEP') {
        Write-Host ''
        Write-Host ('  ' + ($Message -replace '^STEP (\d+/\d+): ', '[$1] ')) -ForegroundColor Cyan
        return
    }
    if ($Message -like 'AssetFlow Agent installer |*') { return }
    $color = 'Gray'; $tag = '     '
    if ($Level -eq 'ERROR') { $color = 'Red'; $tag = ' ERR ' } elseif ($Level -eq 'WARN') { $color = 'Yellow'; $tag = ' WARN' }
    elseif ($Message -match '^check PASS') { $color = 'Green'; $tag = '  OK ' }
    elseif ($Message -match '^check WARN') { $color = 'Yellow'; $tag = ' WARN' }
    elseif ($Message -match '^check FAIL') { $color = 'Red'; $tag = ' FAIL' }
    elseif ($Message -match '^OK:') { $color = 'Green'; $tag = '  OK ' }
    $text = $Message -replace '^check (PASS|WARN|FAIL)\s+', ''
    Write-Host ('      {0:HH:mm:ss} [' -f (Get-Date)) -NoNewline -ForegroundColor DarkGray
    Write-Host $tag -NoNewline -ForegroundColor $color
    Write-Host ('] ' + $text) -ForegroundColor $(if ($color -eq 'Gray') { 'Gray' } else { $color })
}

$script:StepNo = 0; $script:StepTotal = 6
function Write-Step([string]$Title) {
    $script:StepNo++
    Write-Log ('STEP {0}/{1}: {2}' -f $script:StepNo, $script:StepTotal, $Title) 'STEP'
}
function Write-Banner {
    if ($Silent) { return }
    $bar = '=' * 62
    Write-Host ''
    Write-Host $bar -ForegroundColor DarkCyan
    Write-Host '   AssetFlow Agent Setup' -ForegroundColor Cyan
    Write-Host ('   Server : {0}' -f $ApiUrl) -ForegroundColor Gray
    Write-Host ('   PC     : {0}   User: {1}' -f $env:COMPUTERNAME, $env:USERNAME) -ForegroundColor Gray
    Write-Host ('   Log    : {0}' -f $LogFile) -ForegroundColor DarkGray
    Write-Host $bar -ForegroundColor DarkCyan
}
function Show-Bar([string]$Label, [double]$Done, [double]$Total, [string]$Suffix = '') {
    if ($Silent) { return }
    $w = 30; $pct = if ($Total -gt 0) { [math]::Min(1.0, $Done / $Total) } else { 0 }
    $n = [int][math]::Floor($w * $pct)
    Write-Host ("`      {0} [{1}{2}] {3,3}% {4}   " -f $Label, ('#' * $n), ('-' * ($w - $n)), [int]($pct * 100), $Suffix) -NoNewline -ForegroundColor Cyan
}
function Save-Download([string]$Uri, [hashtable]$Headers, [string]$OutFile, [long]$Size) {
    if ($Silent) { Invoke-WebRequest -UseBasicParsing -Uri $Uri -Headers $Headers -OutFile $OutFile -TimeoutSec 600; return }
    $wc = New-Object System.Net.WebClient
    foreach ($k in $Headers.Keys) { $wc.Headers.Add($k, $Headers[$k]) }
    try {
        $task = $wc.DownloadFileTaskAsync($Uri, $OutFile)
        $t0 = Get-Date
        while (-not $task.IsCompleted) {
            $got = if (Test-Path -LiteralPath $OutFile) { (Get-Item -LiteralPath $OutFile).Length } else { 0 }
            $sec = [math]::Max(0.1, ((Get-Date) - $t0).TotalSeconds)
            Show-Bar 'download' $got $Size ('{0:N1}/{1:N1} MB  {2:N1} MB/s' -f ($got / 1MB), ($Size / 1MB), ($got / 1MB / $sec))
            Start-Sleep -Milliseconds 200
        }
        if ($task.IsFaulted) { throw $task.Exception.InnerException }
        Show-Bar 'download' $Size $Size ('{0:N1} MB  done' -f ($Size / 1MB))
        Write-Host ''
    } finally { $wc.Dispose() }
}

class InstallExit : System.Exception { [int]$Code; InstallExit([int]$c, [string]$m) : base($m) { $this.Code = $c } }
function Stop-Install([int]$Code, [string]$Message) { throw [InstallExit]::new($Code, $Message) }

function Invoke-Retry([scriptblock]$Action, [int]$Times = 3) {
    for ($i = 1; ; $i++) {
        try { return & $Action } catch { if ($i -ge $Times) { throw }; Write-Log ("retry {0}/{1}: {2}" -f $i, $Times, $_.Exception.Message) 'WARN'; Start-Sleep -Seconds (2 * $i) }
    }
}

function Test-Admin {
    $id = [Security.Principal.WindowsIdentity]::GetCurrent()
    (New-Object Security.Principal.WindowsPrincipal $id).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
}

function Read-SecretToken {
    $secure = Read-Host 'AssetFlow registration token' -AsSecureString
    $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
    try { [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr) } finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr) }
}

function Get-DeviceKey {
    $guid = (Get-ItemProperty -LiteralPath 'HKLM:\SOFTWARE\Microsoft\Cryptography' -Name MachineGuid -ErrorAction SilentlyContinue).MachineGuid
    if ([string]::IsNullOrWhiteSpace($guid)) { $guid = $env:COMPUTERNAME }
    $sha = [Security.Cryptography.SHA256]::Create()
    try { ([BitConverter]::ToString($sha.ComputeHash([Text.Encoding]::UTF8.GetBytes($env:COMPUTERNAME + '|' + $guid)))).Replace('-', '') } finally { $sha.Dispose() }
}

function New-Check($Checks, [string]$Name, [bool]$Ok, [string]$Detail, [switch]$Warn) {
    $status = if ($Ok) { 'PASS' } elseif ($Warn) { 'WARN' } else { 'FAIL' }
    [void]$Checks.Add([ordered]@{ name = $Name; status = $status; detail = $Detail })
    Write-Log ('check {0,-5} {1,-13} {2}' -f $status, $Name, $Detail)
}

$exit = 0
try {
    $ApiUrl = $ApiUrl.Trim().TrimEnd('/')
    Write-Banner
    Write-Log "AssetFlow Agent installer | api=$ApiUrl silent=$([bool]$Silent) dryRun=$([bool]$DryRun) log=$LogFile"
    Write-Step 'Checking this PC'
    if (-not (Test-Admin)) { Stop-Install 2 'Run this from an elevated (Administrator) PowerShell.' }
    $os = [Environment]::OSVersion.Version
    if (-not [Environment]::Is64BitOperatingSystem -or $os.Build -lt 14393) { Stop-Install 1 "Requires Windows 10 1607 / Server 2016 or later, x64 (build $($os.Build))." }
    if ($ApiUrl -notmatch '^https://') { Stop-Install 1 'ApiUrl must be https://' }

    Write-Log ('administrator: yes | Windows build {0} | x64' -f $os.Build)
    if ([string]::IsNullOrWhiteSpace($Token) -and -not $Silent) { $Token = Read-SecretToken }
    $Token = "$Token".Trim()
    if ($Token.Length -lt 32 -or $Token -eq 'change-me') { Stop-Install 3 'A valid registration token (32+ chars) is required (-Token or ASSETFLOW_TOKEN).' }

    Write-Step 'Connecting to the AssetFlow server'
    $health = Invoke-Retry { Invoke-RestMethod -Method Get -Uri "$ApiUrl/api/v1/health" -TimeoutSec 15 }
    if ($health.status -ne 'ok') { Stop-Install 6 'Server health check failed.' }
    Write-Log 'server reachable (health ok)'
    if ($DryRun) { Write-Log 'dry run complete: nothing was changed'; return }

    # 1) An already running, protected Agent is never replaced and the device is not re-registered (that would revoke its token).
    $svc = Get-Service -Name $ServiceName -ErrorAction SilentlyContinue
    $kind = 'INSTALL'
    if ($svc) {
        $sd = (& sc.exe sdshow $ServiceName) -join ''
        $protected = ($sd -match '\(A;;[A-Z]*;;;BA\)') -and -not ($sd -match '\(A;;[A-Z]*WP[A-Z]*;;;BA\)')
        if ($protected -and $svc.Status -ne 'Stopped') { Stop-Install 5 'A protected Agent is already installed and running. Remove it with administrator approval first; nothing was changed.' }
        if ($protected) { $kind = 'REPAIR' }
        # Idempotent for GPO/Intune: a healthy installation is left alone (re-registering would reset the device identity).
        if (-not $Force -and $svc.Status -eq 'Running' -and (Test-Path -LiteralPath $ExePath) -and (Test-Path -LiteralPath (Join-Path $DataDir 'agent.json'))) {
            $cur = (Get-Item -LiteralPath $ExePath).VersionInfo.FileVersion
            Write-Log "AssetFlow Agent $cur is already installed and running - nothing changed (use -Force to reinstall)."
            return
        }
    }

    # 2) Register and download (nothing on this PC is changed yet)
    Write-Step 'Registering this PC and downloading the Agent'
    New-Item -ItemType Directory -Force $Tmp | Out-Null
    try {
        $body = @{ agentKey = (Get-DeviceKey); hostname = $env:COMPUTERNAME; version = '0.0.0' } | ConvertTo-Json
        $reg = Invoke-Retry { Invoke-RestMethod -Method Post -Uri "$ApiUrl/api/v1/agents/register" -Headers @{ 'X-Registration-Token' = $Token } -ContentType 'application/json' -Body $body -TimeoutSec 30 }
    } catch { Stop-Install 6 ('Registration failed: ' + $_.Exception.Message) }
    $auth = @{ Authorization = 'Bearer ' + $reg.deviceToken }
    $rel = Invoke-Retry { Invoke-RestMethod -Method Get -Uri "$ApiUrl/api/v1/agents/updates/latest" -Headers $auth -TimeoutSec 30 }
    if (-not $rel -or -not $rel.version -or -not $rel.sha256) { Stop-Install 6 'The server returned no valid release metadata (upload an Agent release first).' }
    $url = if ($rel.downloadUrl -match '^https?://') { $rel.downloadUrl } else { $ApiUrl + '/' + $rel.downloadUrl.TrimStart('/') }
    $file = Join-Path $Tmp 'AssetFlow.Agent.exe'
    Write-Log ("downloading Agent {0} ({1:N1} MB)" -f $rel.version, ($rel.size / 1MB))
    Invoke-Retry { Save-Download $url $auth $file ([long]$rel.size) }

    # 3) Pre-install checks (same set as the batch installer / auto-update); a FAIL leaves the PC untouched
    Write-Step 'Verifying the download (integrity, antivirus, disk space)'
    $checks = New-Object System.Collections.ArrayList
    New-Check $checks 'ADMIN' $true 'elevated installer'
    New-Check $checks 'OS' $true ('Windows build ' + $os.Build)
    New-Check $checks 'REGISTER' ([bool]$reg.deviceToken) ('agent ' + $reg.agentId)
    $len = (Get-Item -LiteralPath $file).Length
    New-Check $checks 'SIZE' ($len -eq [long]$rel.size) ("$len / $($rel.size) bytes")
    $hash = (Get-FileHash -Algorithm SHA256 -LiteralPath $file).Hash
    New-Check $checks 'SHA256' ($hash -eq $rel.sha256) $hash.Substring(0, 12).ToLower()
    $fs = [IO.File]::OpenRead($file); $m0 = $fs.ReadByte(); $m1 = $fs.ReadByte(); $fs.Close()
    New-Check $checks 'PE' ($m0 -eq 77 -and $m1 -eq 90) 'Windows PE'
    $fv = (Get-Item -LiteralPath $file).VersionInfo.FileVersion
    New-Check $checks 'FILE_VERSION' ($fv -eq ($rel.version + '.0') -or $fv -eq $rel.version) "$fv (release $($rel.version))"
    New-Check $checks 'SIGNATURE' $false 'not enforced - SHA-256 integrity instead (CR-001/WP-7)' -Warn
    if (-not $SkipAvProbe) {
        if ($Silent) { Start-Sleep -Seconds 20 }
        else { for ($i = 1; $i -le 20; $i++) { Show-Bar 'AV scan wait' $i 20 ('{0}s / 20s (checking the file is not quarantined)' -f $i); Start-Sleep -Seconds 1 }; Write-Host '' }
        $ok = $false; $d = 'file missing after 20s (quarantine suspected)'
        try { if (Test-Path -LiteralPath $file) { $ok = ((Get-FileHash -Algorithm SHA256 -LiteralPath $file).Hash -eq $hash); $d = 'file intact after 20s' } } catch { $d = 'file access blocked' }
        New-Check $checks 'AV_PROBE' $ok $d
    }
    $free = (Get-PSDrive $env:ProgramFiles.Substring(0, 1)).Free
    New-Check $checks 'DISK' ($free -gt 3 * $len) (('{0:N0}' -f ($free / 1MB)) + ' MB free')
    $from = $null
    if (Test-Path -LiteralPath $ExePath) { try { $v = [version](Get-Item -LiteralPath $ExePath).VersionInfo.FileVersion; $from = '' + $v.Major + '.' + $v.Minor + '.' + $v.Build } catch { $from = 'unknown' } }
    New-Check $checks 'EXISTING' $true $(if ($from) { "installed $from - replaced only after these checks ($kind)" } else { 'none' })

    $blocked = @($checks | Where-Object { $_.status -eq 'FAIL' }).Count -gt 0
    $report = [ordered]@{ kind = $kind; stage = 'PRECHECK'; result = $(if ($blocked) { 'BLOCKED' } else { 'PASSED' }); fromVersion = $from; toVersion = $rel.version
        checks = $checks; summary = ('{0}/{1} passed' -f @($checks | Where-Object { $_.status -eq 'PASS' }).Count, $checks.Count); checkedAt = (Get-Date).ToString('o') }
    try {
        Invoke-RestMethod -Method Post -Uri "$ApiUrl/api/v1/agents/install-report" -Headers $auth -ContentType 'application/json; charset=utf-8' `
            -Body ([Text.Encoding]::UTF8.GetBytes(($report | ConvertTo-Json -Depth 4))) -TimeoutSec 30 | Out-Null
    } catch { Write-Log ('pre-check report not sent: ' + $_.Exception.Message) 'WARN' }
    if ($blocked) { Stop-Install 4 'Pre-install checks failed; the existing Agent was not changed.' }

    # 4) Replace the installation
    Write-Step 'Installing files and registering the Windows service'
    Write-Log $(if ($svc) { "existing installation found - replacing ($kind)" } else { 'new installation' })
    if ($svc) {
        if ($svc.Status -ne 'Stopped') {
            try { Stop-Service $ServiceName -Force; $svc.WaitForStatus('Stopped', [TimeSpan]::FromSeconds(30)) } catch { Stop-Install 5 'The Agent is protected against removal; nothing was changed.' }
        }
        if ($kind -eq 'REPAIR') { & takeown.exe /f $InstallDir /r /d y /a | Out-Null; & icacls.exe $InstallDir /reset /t /c /q | Out-Null }
        else {
            & sc.exe delete $ServiceName | Out-Null
            $limit = (Get-Date).AddSeconds(30)
            while ((Get-Service $ServiceName -ErrorAction SilentlyContinue) -and (Get-Date) -lt $limit) { Start-Sleep -Milliseconds 500 }
            if (Get-Service $ServiceName -ErrorAction SilentlyContinue) { Stop-Install 1 'Could not delete the existing service.' }
        }
    }
    Get-Process 'AssetFlow.Agent' -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $ExePath } | Stop-Process -Force
    if (Test-Path $InstallDir) { Remove-Item $InstallDir -Recurse -Force }
    # never trust a pre-existing ProgramData folder (it may have been created by a standard user) - CR-S01
    if (Test-Path $DataDir) { Remove-Item $DataDir -Recurse -Force }
    New-Item -ItemType Directory -Force $InstallDir, (Join-Path $InstallDir 'logs'), $DataDir, (Join-Path $DataDir 'logs') | Out-Null
    & icacls $DataDir /setowner '*S-1-5-18' | Out-Null
    & icacls $DataDir /inheritance:r /grant:r '*S-1-5-18:(OI)(CI)F' '*S-1-5-32-544:(OI)(CI)F' '*S-1-5-32-545:(CI)RX' | Out-Null
    if ($LASTEXITCODE -ne 0) { Stop-Install 1 'Unable to apply the ProgramData ACL (CR-S01).' }
    & icacls (Join-Path $DataDir 'logs') /grant:r '*S-1-5-32-545:(OI)(CI)RX' | Out-Null
    Move-Item -LiteralPath $file -Destination $ExePath -Force
    Write-Log ('files installed: ' + $ExePath)

    $cfg = Join-Path $DataDir 'agent.json'
    @{ ApiUrl = $ApiUrl; RegistrationToken = $Token; DeviceToken = $reg.deviceToken; AgentId = $reg.agentId; CollectionMinutes = 60; UpdateCheckMinutes = 5 } |
        ConvertTo-Json | Set-Content -LiteralPath $cfg -Encoding UTF8
    & icacls $cfg /inheritance:r /grant:r '*S-1-5-18:F' '*S-1-5-32-544:F' | Out-Null
    [ordered]@{ kind = $kind; fromVersion = $from; toVersion = $rel.version; startedAt = (Get-Date).ToString('o') } |
        ConvertTo-Json | Set-Content -LiteralPath (Join-Path $DataDir 'install-pending.json') -Encoding UTF8
    $shownAgentId = $reg.agentId
    $Token = $null; $reg = $null; $auth = $null

    if ($kind -ne 'REPAIR') {
        & sc.exe create $ServiceName binPath= ('"' + $ExePath + '"') start= auto DisplayName= 'AssetFlow IT Asset Agent' | Out-Null
        if ($LASTEXITCODE -ne 0) { Stop-Install 1 'sc create failed.' }
        & sc.exe description $ServiceName 'Collects PC inventory and checks verified release metadata for AssetFlow.' | Out-Null
        & sc.exe failure $ServiceName reset= 86400 actions= restart/60000/restart/60000/restart/60000 | Out-Null
    }
    Write-Log 'service AssetFlowAgent created (automatic start, auto-restart on failure)'
    New-ItemProperty -Path 'HKLM:\Software\Microsoft\Windows\CurrentVersion\Run' -Name 'AssetFlowAgentTray' -Value ('"' + $ExePath + '" --tray') -PropertyType String -Force | Out-Null
    & sc.exe start $ServiceName | Out-Null
    if ($LASTEXITCODE -ne 0) { Stop-Install 7 'The service did not start.' }

    # 5) Wait until the new Agent reports it is up (it writes agent-started.txt); otherwise fail loudly for deployment tools
    Write-Step 'Starting the Agent and confirming it is running'
    $marker = Join-Path $DataDir 'agent-started.txt'; $t0 = Get-Date; $limit = $t0.AddSeconds(90)
    while (-not (Test-Path -LiteralPath $marker) -and (Get-Date) -lt $limit) { Show-Bar 'starting' ([math]::Min(90, ((Get-Date) - $t0).TotalSeconds)) 90 'waiting for the Agent to report'; Start-Sleep -Seconds 2 }
    if (-not $Silent) { Write-Host '' }
    if (-not (Test-Path -LiteralPath $marker)) { Stop-Install 7 'The Agent service started but did not report a successful start within 90 s (see %ProgramData%\AssetFlow\logs).' }
    Write-Log ("OK: AssetFlow Agent {0} installed and running ({1}). Post-install checks are reported with the first heartbeat." -f $rel.version, $kind)
    if (-not $Silent) {
        $bar = '=' * 62
        Write-Host ''; Write-Host $bar -ForegroundColor Green
        Write-Host '   INSTALLATION COMPLETE' -ForegroundColor Green
        Write-Host ('   Agent version : {0}' -f $rel.version) -ForegroundColor Gray
        Write-Host ('   Service       : {0} ({1})' -f $ServiceName, (Get-Service $ServiceName).Status) -ForegroundColor Gray
        Write-Host ('   Agent ID      : {0}' -f $shownAgentId) -ForegroundColor Gray
        Write-Host '   Next          : this PC appears online in the console within 1-2 minutes.' -ForegroundColor Gray
        Write-Host ('   Log           : {0}' -f $LogFile) -ForegroundColor DarkGray
        Write-Host $bar -ForegroundColor Green; Write-Host ''
    }
}
catch [InstallExit] { $exit = $_.Exception.Code; Write-Log $_.Exception.Message 'ERROR' }
catch { $exit = 1; Write-Log ($_.Exception.GetType().Name + ': ' + $_.Exception.Message) 'ERROR' }
finally {
    $Token = $null
    if (Test-Path -LiteralPath $Tmp) { Remove-Item -LiteralPath $Tmp -Recurse -Force -ErrorAction SilentlyContinue }
}
if ($exit -ne 0 -and -not $Silent) {
    $hint = switch ($exit) { 2 { 'Open PowerShell as Administrator and run again.' } 3 { 'Check the registration token.' } 4 { 'Pre-install checks failed; see the FAIL lines above (antivirus may have blocked the file).' }
        5 { 'A protected Agent is already running; remove it with administrator approval first.' } 6 { 'Check network/proxy access to the server and the token.' } 7 { 'The service did not start; see %ProgramData%\AssetFlow\logs.' } default { 'See the log for details.' } }
    Write-Host ''; Write-Host ('=' * 62) -ForegroundColor Red
    Write-Host ('   INSTALLATION FAILED (exit code {0})' -f $exit) -ForegroundColor Red
    Write-Host ('   {0}' -f $hint) -ForegroundColor Yellow
    Write-Host ('   Log: {0}' -f $LogFile) -ForegroundColor DarkGray
    Write-Host ('=' * 62) -ForegroundColor Red; Write-Host ''
}
# `exit` would close the user's own terminal when this runs through `irm | iex`, so it is used only for files and for
# non-interactive hosts (GPO / Intune / SCCM / -Command / -NonInteractive), where the caller needs the exit code.
$cmdline = [Environment]::GetCommandLineArgs() -join ' '
$nonInteractive = $PSCommandPath -or -not [Environment]::UserInteractive -or ($cmdline -match '(?i)\s-(NonInteractive|Command|c|EncodedCommand|File)\b')
$global:LASTEXITCODE = $exit
if ($nonInteractive) { exit $exit }
