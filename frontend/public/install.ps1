<#
.SYNOPSIS
  AssetFlow Agent one-line installer (interactive or silent). Windows PowerShell 5.1+ / x64 / run as Administrator.

.DESCRIPTION
  Registers this PC with the AssetFlow server, downloads the latest verified Agent (size + SHA-256 + PE + version +
  antivirus probe + disk checks, reported to the server), installs the service and tray, and waits until the new
  Agent has started. Re-running on a PC with a running protected Agent is refused (admin approval is required).

  One-liner (elevated PowerShell):
    $env:ASSETFLOW_TOKEN='<registration token>'; irm https://it.ejudata.co.kr/install.ps1 | iex

  Silent / unattended (GPO startup script, Intune, SCCM, RMM) - no prompts, no pause, exit code only:
    $env:ASSETFLOW_TOKEN='<token>'; $env:ASSETFLOW_SILENT='1'; irm https://it.ejudata.co.kr/install.ps1 | iex
    powershell -NoProfile -ExecutionPolicy Bypass -File install.ps1 -Token <token> -Silent

.PARAMETER ApiUrl     Server URL. Env: ASSETFLOW_API_URL. Default: https://it.ejudata.co.kr
.PARAMETER Token      Registration token. Env: ASSETFLOW_TOKEN. Interactive mode prompts (hidden input) when missing.
.PARAMETER Silent     No prompts / no pause. Env: ASSETFLOW_SILENT=1. Output goes to the log file only (plus exit code).
.PARAMETER DryRun     Validate OS, admin, server reachability and token format only. Nothing is registered or changed.
.PARAMETER SkipAvProbe  Skip the 20 s antivirus quarantine probe (mass deployment with a pre-approved hash).
.PARAMETER SkipExecProbe  Skip the execution probe (the downloaded Agent is started once with --selftest from the install location to detect Smart App Control / WDAC / AppLocker blocks).
.PARAMETER NoPopup    Do not show message boxes (interactive runs show one when administrator rights or a user action are needed, and at the end).
.PARAMETER Force      Reinstall (new device identity) even when a healthy Agent is already running. Default: leave it untouched (exit 0),
                     which makes repeated GPO/Intune runs safe.

  Exit codes: 0 OK (also: already installed and running - nothing changed) | 1 failed | 2 not elevated | 3 token missing/invalid | 4 pre-install checks blocked
              5 protected Agent already running (nothing changed) | 6 server unreachable / registration failed | 7 Agent did not start | 8 Agent blocked by an application control policy
#>
[CmdletBinding()]
param(
    [string]$ApiUrl = $(if ($env:ASSETFLOW_API_URL) { $env:ASSETFLOW_API_URL } else { 'https://it.ejudata.co.kr' }),
    [string]$Token = $env:ASSETFLOW_TOKEN,
    [switch]$Silent = ($env:ASSETFLOW_SILENT -in @('1', 'true', 'yes')),
    [switch]$DryRun,
    [switch]$SkipAvProbe,
    [switch]$SkipExecProbe,
    [switch]$NoPopup,
    [switch]$Force
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'   # Windows PowerShell 5.1: progress rendering makes Invoke-WebRequest 10x+ slower
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$ServiceName = 'AssetFlowAgent'
$shownAgentId = ''
$script:Elevated = $false
$InstallDir = Join-Path $env:ProgramFiles 'AssetFlow\Agent'
$ExePath = Join-Path $InstallDir 'AssetFlow.Agent.exe'
$DataDir = Join-Path $env:ProgramData 'AssetFlow'
$LogFile = Join-Path $env:TEMP ('AssetFlow.Install.{0:yyyyMMdd-HHmmss}.log' -f (Get-Date))
$Tmp = Join-Path $env:TEMP ('AssetFlow.Install.' + [guid]::NewGuid().ToString('N'))

# Console look: emoji on Windows Terminal / VS Code / PowerShell 7, plain [ OK ] tags on the legacy console host.
# Emoji are built from code points so this file stays plain text.
$script:UseEmoji = [bool]($env:WT_SESSION -or $env:TERM_PROGRAM -or $PSVersionTable.PSVersion.Major -ge 7)
if ($script:UseEmoji -and -not $Silent) { try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { $script:UseEmoji = $false } }
$IcoCode = @{ ok = 0x2705; fail = 0x274C; warn = 0x26A0; info = 0x1F4AC; pc = 0x1F5A5; net = 0x1F310; down = 0x1F4E5; shield = 0x1F6E1; pkg = 0x1F4E6; rocket = 0x1F680
    party = 0x1F389; key = 0x1F511; lock = 0x1F512; bulb = 0x1F4A1; hand = 0x1F449; clock = 0x23F3; wrench = 0x1F527; box = 0x1F4CB }
$IcoText = @{ ok = ' OK '; fail = 'FAIL'; warn = 'WARN'; info = 'INFO'; pc = ' PC '; net = 'NET '; down = ' DL '; shield = 'SEC '; pkg = 'PKG '; rocket = 'RUN '
    party = 'DONE'; key = 'KEY '; lock = 'ADM '; bulb = 'TIP '; hand = ' => '; clock = '... '; wrench = 'FIX '; box = 'LIST' }
function Ico([string]$Name) {
    if ($script:UseEmoji) { $c = $IcoCode[$Name]; if ($c -eq 0x26A0) { return [char]0x26A0 + [char]0xFE0F }; return [char]::ConvertFromUtf32($c) }
    return '[' + $IcoText[$Name] + ']'
}

function Write-Log([string]$Message, [string]$Level = 'INFO') {
    $line = '{0:s} {1,-5} {2}' -f (Get-Date), $Level, $Message
    Add-Content -LiteralPath $LogFile -Value $line -Encoding UTF8
    if ($Silent) { return }
    if ($Level -eq 'STEP') {
        $m = [regex]::Match($Message, '^STEP (\d+/\d+): (.*?)\|(\w+)$')
        Write-Host ''
        Write-Host ('  {0} [{1}] {2}' -f (Ico $m.Groups[3].Value), $m.Groups[1].Value, $m.Groups[2].Value) -ForegroundColor Cyan
        return
    }
    if ($Message -like 'AssetFlow Agent installer |*') { return }
    $color = 'Gray'; $ico = 'info'
    if ($Level -eq 'ERROR') { $color = 'Red'; $ico = 'fail' } elseif ($Level -eq 'WARN') { $color = 'Yellow'; $ico = 'warn' }
    elseif ($Message -match '^check PASS') { $color = 'Green'; $ico = 'ok' }
    elseif ($Message -match '^check WARN') { $color = 'Yellow'; $ico = 'warn' }
    elseif ($Message -match '^check FAIL') { $color = 'Red'; $ico = 'fail' }
    elseif ($Message -match '^OK:') { $color = 'Green'; $ico = 'ok' }
    $text = $Message -replace '^check (PASS|WARN|FAIL)\s+', ''
    Write-Host ('      {0:HH:mm:ss} ' -f (Get-Date)) -NoNewline -ForegroundColor DarkGray
    Write-Host ((Ico $ico) + ' ' + $text) -ForegroundColor $color
}

$script:StepNo = 0; $script:StepTotal = 6
function Write-Step([string]$Title, [string]$Icon = 'info') {
    $script:StepNo++
    Write-Log ('STEP {0}/{1}: {2}|{3}' -f $script:StepNo, $script:StepTotal, $Title, $Icon) 'STEP'
}

# Message box for things the user must act on (interactive runs only; never in -Silent / GPO runs).
function Show-Popup([string]$Title, [string]$Text, [string]$Kind = 'Information') {
    if ($Silent -or $NoPopup -or -not [Environment]::UserInteractive) { return }
    try {
        Add-Type -AssemblyName System.Windows.Forms
        [void][Windows.Forms.MessageBox]::Show($Text, $Title, 'OK', $Kind, 'Button1', 'DefaultDesktopOnly')
    } catch { }
}
function Write-Notice([string]$IconName, [string]$Color, [string[]]$Lines) {
    if ($Silent) { return }
    Write-Host ''
    for ($i = 0; $i -lt $Lines.Count; $i++) {
        $prefix = if ($i -eq 0) { (Ico $IconName) + ' ' } else { '     ' }
        Write-Host ('  ' + $prefix + $Lines[$i]) -ForegroundColor $(if ($i -eq 0) { $Color } else { 'Gray' })
    }
}

function Write-Banner {
    if ($Silent) { return }
    $bar = '=' * 64
    Write-Host ''
    Write-Host $bar -ForegroundColor DarkCyan
    Write-Host ('  {0}  AssetFlow Agent 설치' -f (Ico 'rocket')) -ForegroundColor Cyan
    Write-Host ('  {0} 서버 : {1}' -f (Ico 'net'), $ApiUrl) -ForegroundColor Gray
    Write-Host ('  {0} PC   : {1}   사용자: {2}' -f (Ico 'pc'), $env:COMPUTERNAME, $env:USERNAME) -ForegroundColor Gray
    Write-Host ('  {0} 로그 : {1}' -f (Ico 'box'), $LogFile) -ForegroundColor DarkGray
    Write-Host $bar -ForegroundColor DarkCyan
    Write-Notice 'bulb' 'Yellow' @('설치 중 안내 (약 1~2분 소요)',
        '- 설치가 끝날 때까지 이 창을 닫지 마세요.',
        '- 보안(백신) 프로그램 알림이 뜨면 "허용" 또는 "예외 추가"를 선택하세요.',
        '- "사용자 계정 컨트롤(UAC)" 창이 뜨면 "예"를 누르세요.')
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
            Show-Bar '다운로드' $got $Size ('{0:N1}/{1:N1} MB  {2:N1} MB/s' -f ($got / 1MB), ($Size / 1MB), ($got / 1MB / $sec))
            Start-Sleep -Milliseconds 200
        }
        if ($task.IsFaulted) { throw $task.Exception.InnerException }
        Show-Bar '다운로드' $Size $Size ('{0:N1} MB  완료' -f ($Size / 1MB))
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
    Write-Notice 'key' 'Yellow' @('등록 토큰이 필요합니다.',
        '관리자(IT 담당자)에게 받은 "에이전트 등록 토큰"을 붙여넣고 Enter를 누르세요.',
        '(입력한 글자는 화면에 표시되지 않습니다. 토큰은 서버 설정 또는 관리자 콘솔에서 확인할 수 있습니다.)')
    Show-Popup 'AssetFlow Agent 설치' "등록 토큰 입력이 필요합니다.`n`n[확인]을 누른 뒤 PowerShell 창에 등록 토큰을 붙여넣고 Enter를 누르세요.`n(입력 글자는 화면에 보이지 않습니다.)" 'Information'
    # Key-by-key input (a paste arrives as ordinary key presses, so every character is accepted and shown as *).
    # Empty input + Enter reads the token from the clipboard. Falls back to Read-Host when the console cannot read keys.
    try {
        Write-Host ('  ' + (Ico 'hand') + ' 토큰을 붙여넣고 Enter (붙여넣기가 안 되면 토큰을 복사한 뒤 그냥 Enter만 누르세요): ') -NoNewline -ForegroundColor Cyan
        $sb = New-Object Text.StringBuilder
        while ($true) {
            $k = [Console]::ReadKey($true)
            if ($k.Key -eq 'Enter') { break }
            if ($k.Key -eq 'Backspace') { if ($sb.Length -gt 0) { [void]$sb.Remove($sb.Length - 1, 1); Write-Host "`b `b" -NoNewline }; continue }
            if ($k.Key -eq 'Escape') { $sb.Clear() | Out-Null; break }
            if ($k.KeyChar -and -not [char]::IsControl($k.KeyChar)) { [void]$sb.Append($k.KeyChar); Write-Host '*' -NoNewline }
        }
        Write-Host ''
        $t = $sb.ToString().Trim()
        if ([string]::IsNullOrWhiteSpace($t)) {
            $t = ("" + (Get-Clipboard -Raw -ErrorAction SilentlyContinue)).Trim()
            if ($t) { Write-Host ('  ' + (Ico 'ok') + ' 클립보드에서 토큰을 읽었습니다: ' + ('*' * $t.Length) + (' ({0}자)' -f $t.Length)) -ForegroundColor Green }
        } else { Write-Host ('  ' + (Ico 'ok') + ' 토큰 입력됨: ' + ('*' * $t.Length) + (' ({0}자)' -f $t.Length)) -ForegroundColor Green }
        return $t
    } catch {
        $secure = Read-Host 'AssetFlow registration token' -AsSecureString
        $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
        try { return [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr) } finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr) }
    }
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
$script:ExecBlocked = $false
try {
    $ApiUrl = $ApiUrl.Trim().TrimEnd('/')
    Write-Banner
    Write-Log "AssetFlow Agent installer | api=$ApiUrl silent=$([bool]$Silent) dryRun=$([bool]$DryRun) log=$LogFile"
    Write-Step 'PC 환경 확인' 'pc'
    if (-not (Test-Admin)) {
        if ($Silent -or $DryRun) { Stop-Install 2 'Run this from an elevated (Administrator) PowerShell.' }
        Write-Notice 'lock' 'Yellow' @('관리자 권한이 필요합니다.',
            '곧 "사용자 계정 컨트롤(UAC)" 창이 나타납니다. 반드시 "예"를 눌러 주세요.',
            '"아니요"를 누르면 설치되지 않습니다. 새로 열리는 관리자 창에서 설치가 이어집니다.')
        Write-Log 'not elevated - requesting administrator rights (UAC)' 'WARN'
        Show-Popup 'AssetFlow Agent 설치' "관리자 권한이 필요합니다.`n`n[확인]을 누르면 '사용자 계정 컨트롤' 창이 나타납니다.`n반드시 [예]를 눌러 주세요. 설치는 새로 열리는 관리자 창에서 계속됩니다." 'Warning'
        if (-not [string]::IsNullOrWhiteSpace($Token)) { $env:ASSETFLOW_TOKEN = $Token }
        $env:ASSETFLOW_API_URL = $ApiUrl
        $ps = if ($PSVersionTable.PSVersion.Major -ge 7) { 'pwsh.exe' } else { 'powershell.exe' }
        $inner = if ($PSCommandPath) { "& '$PSCommandPath' -ApiUrl '$ApiUrl'" + $(if ($Force) { ' -Force' } else { '' }) + $(if ($SkipAvProbe) { ' -SkipAvProbe' } else { '' }) + $(if ($SkipExecProbe) { ' -SkipExecProbe' } else { '' }) }
                 else { "irm '$ApiUrl/install.ps1' | iex" }
        try { Start-Process -FilePath $ps -Verb RunAs -ArgumentList @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-NoExit', '-Command', $inner) -ErrorAction Stop }
        catch { Remove-Item Env:\ASSETFLOW_TOKEN -ErrorAction SilentlyContinue; Stop-Install 2 'Administrator approval (UAC) was cancelled. Run again and choose Yes.' }
        Remove-Item Env:\ASSETFLOW_TOKEN -ErrorAction SilentlyContinue
        Write-Log 'an Administrator window was opened - continue the installation there' 
        $script:Elevated = $true
        return
    }
    $os = [Environment]::OSVersion.Version
    if (-not [Environment]::Is64BitOperatingSystem -or $os.Build -lt 14393) { Stop-Install 1 "Requires Windows 10 1607 / Server 2016 or later, x64 (build $($os.Build))." }
    if ($ApiUrl -notmatch '^https://') { Stop-Install 1 'ApiUrl must be https://' }

    Write-Log ('administrator: yes | Windows build {0} | x64' -f $os.Build)
    if ([string]::IsNullOrWhiteSpace($Token) -and -not $Silent) { $Token = Read-SecretToken }
    $Token = "$Token".Trim()
    if ($Token.Length -lt 32 -or $Token -eq 'change-me') { Stop-Install 3 'A valid registration token (32+ chars) is required (-Token or ASSETFLOW_TOKEN).' }

    Write-Step '서버 연결 확인' 'net'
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
    Write-Step '이 PC 등록 및 Agent 다운로드' 'down'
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
    Write-Step '다운로드 파일 검증 (무결성 · 백신 · 디스크)' 'shield'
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
        else { for ($i = 1; $i -le 20; $i++) { Show-Bar '백신 격리 확인' $i 20 ('{0}초 / 20초  (파일이 격리되지 않는지 확인 중)' -f $i); Start-Sleep -Seconds 1 }; Write-Host '' }
        $ok = $false; $d = 'file missing after 20s (quarantine suspected)'
        try { if (Test-Path -LiteralPath $file) { $ok = ((Get-FileHash -Algorithm SHA256 -LiteralPath $file).Hash -eq $hash); $d = 'file intact after 20s' } } catch { $d = 'file access blocked' }
        New-Check $checks 'AV_PROBE' $ok $d
    }
    # 실행 가능 여부 확인: Smart App Control·WDAC·AppLocker 같은 응용 프로그램 제어가 서명 없는 Agent 실행을 막으면
    # 설치 후 서비스가 시작되지 못한다(종료 코드 7). 실제 설치 위치(Program Files)에서 한 번 실행해 설치 전에 알아낸다.
    # 정책 차단만 FAIL(기존 설치는 그대로 유지)이고, 그 밖의 시작 문제·selftest 비정상 종료는 WARN으로 기록만 한다.
    if (-not $SkipExecProbe) {
        $probeDir = Join-Path $env:ProgramFiles 'AssetFlow'
        $probe = Join-Path $probeDir ('probe-' + [guid]::NewGuid().ToString('N').Substring(0, 8) + '.exe')
        $pok = $true; $pwarn = $false; $pd = 'started from the install location (--selftest)'
        try {
            New-Item -ItemType Directory -Force $probeDir | Out-Null
            Copy-Item -LiteralPath $file -Destination $probe -Force
            $pp = Start-Process -FilePath $probe -ArgumentList '--selftest' -PassThru -WindowStyle Hidden -ErrorAction Stop
            if ($pp.WaitForExit(90000)) { if ($pp.ExitCode -ne 0) { $pok = $false; $pwarn = $true; $pd = "started, selftest exit code $($pp.ExitCode)" } }
            else { try { $pp.Kill(); $pp.WaitForExit(5000) | Out-Null } catch { }; $pok = $false; $pwarn = $true; $pd = 'started, selftest did not finish within 90 s' }
        } catch {
            $ie = $_.Exception; while ($ie.InnerException) { $ie = $ie.InnerException }
            $native = if ($ie -is [System.ComponentModel.Win32Exception]) { $ie.NativeErrorCode } else { 0 }
            $pmsg = ($_.Exception.Message -replace '\s+', ' ').Trim()
            $pok = $false
            if ((@(1260, 1261) -contains $native) -or ($pmsg -match 'Application Control|blocked this file|Group Policy|AppLocker|응용 프로그램 제어|그룹 정책')) { $pd = 'BLOCKED by an application control policy (Smart App Control / WDAC / AppLocker): ' + $pmsg }
            else { $pwarn = $true; $pd = 'could not start (' + $native + '): ' + $pmsg }
            if ($pd.Length -gt 280) { $pd = $pd.Substring(0, 280) }
        }
        finally {
            Remove-Item -LiteralPath $probe -Force -ErrorAction SilentlyContinue
            try { if ((Test-Path -LiteralPath $probeDir) -and -not (Get-ChildItem -LiteralPath $probeDir -Force -ErrorAction SilentlyContinue)) { Remove-Item -LiteralPath $probeDir -Force -ErrorAction SilentlyContinue } } catch { }
        }
        New-Check $checks 'EXEC_PROBE' $pok $pd -Warn:$pwarn
        if (-not $pok -and -not $pwarn) { $script:ExecBlocked = $true }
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
    if ($script:ExecBlocked) { Stop-Install 8 'Windows blocked the Agent from running (Smart App Control / application control policy); nothing was changed.' }
    if ($blocked) { Stop-Install 4 'Pre-install checks failed; the existing Agent was not changed.' }

    # 4) Replace the installation
    Write-Step '파일 설치 및 Windows 서비스 등록' 'pkg'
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
    Write-Step 'Agent 시작 확인' 'rocket'
    $marker = Join-Path $DataDir 'agent-started.txt'; $t0 = Get-Date; $limit = $t0.AddSeconds(90)
    while (-not (Test-Path -LiteralPath $marker) -and (Get-Date) -lt $limit) { Show-Bar 'Agent 시작' ([math]::Min(90, ((Get-Date) - $t0).TotalSeconds)) 90 'Agent 응답 대기 중'; Start-Sleep -Seconds 2 }
    if (-not $Silent) { Write-Host '' }
    if (-not (Test-Path -LiteralPath $marker)) { Stop-Install 7 'The Agent service started but did not report a successful start within 90 s (see %ProgramData%\AssetFlow\logs).' }
    Write-Log ("OK: AssetFlow Agent {0} installed and running ({1}). Post-install checks are reported with the first heartbeat." -f $rel.version, $kind)
    if (-not $Silent) {
        $bar = '=' * 64
        Write-Host ''; Write-Host $bar -ForegroundColor Green
        Write-Host ('  {0}  설치가 완료되었습니다' -f (Ico 'party')) -ForegroundColor Green
        Write-Host ('  {0} Agent 버전 : {1}' -f (Ico 'pkg'), $rel.version) -ForegroundColor Gray
        Write-Host ('  {0} 서비스     : {1} ({2})' -f (Ico 'ok'), $ServiceName, (Get-Service $ServiceName).Status) -ForegroundColor Gray
        Write-Host ('  {0} Agent ID   : {1}' -f (Ico 'key'), $shownAgentId) -ForegroundColor Gray
        Write-Host ('  {0} 다음 단계  : 1~2분 안에 관리 콘솔의 "자산 관리"에 이 PC가 온라인으로 표시됩니다.' -f (Ico 'hand')) -ForegroundColor Gray
        Write-Host ('  {0} 로그       : {1}' -f (Ico 'box'), $LogFile) -ForegroundColor DarkGray
        Write-Host $bar -ForegroundColor Green; Write-Host ''
        Show-Popup 'AssetFlow Agent 설치' "설치가 완료되었습니다.`n`nAgent $($rel.version) 실행 중`n1~2분 안에 관리 콘솔에 이 PC가 표시됩니다." 'Information'
    }
}
catch [InstallExit] { $exit = $_.Exception.Code; Write-Log $_.Exception.Message 'ERROR' }
catch { $exit = 1; Write-Log ($_.Exception.GetType().Name + ': ' + $_.Exception.Message) 'ERROR' }
finally {
    $Token = $null
    if (Test-Path -LiteralPath $Tmp) { Remove-Item -LiteralPath $Tmp -Recurse -Force -ErrorAction SilentlyContinue }
}
if ($exit -ne 0 -and -not $Silent) {
    $hint = switch ($exit) {
        2 { @('관리자 권한이 필요합니다.', '시작 메뉴에서 PowerShell을 마우스 오른쪽 클릭 > "관리자 권한으로 실행" 후 다시 실행하세요.', 'UAC 창에서 "아니요"를 눌렀다면 다시 실행하고 "예"를 누르세요.') }
        3 { @('등록 토큰이 올바르지 않습니다.', '토큰 앞뒤에 < > 또는 공백이 없는지, 32자 이상인지 확인하세요.', '관리자(IT 담당자)에게 올바른 등록 토큰을 다시 받으세요.') }
        4 { @('설치 전 점검에서 차단되었습니다. (기존 설치는 변경되지 않았습니다)', '위 로그의 FAIL 항목을 확인하세요. 백신이 파일을 막았다면 IT 담당자에게 예외 등록을 요청하세요.') }
        5 { @('보호된 Agent가 이미 실행 중입니다. (아무것도 변경하지 않았습니다)', '재설치가 필요하면 관리 콘솔에서 "Agent 제거 승인"을 받은 뒤 제거하고 다시 설치하세요.') }
        6 { @('서버 연결 또는 등록에 실패했습니다.', '인터넷/프록시/방화벽에서 ' + $ApiUrl + ' 접속이 허용되는지 확인하세요.', '브라우저로 ' + $ApiUrl + ' 가 열리는지 확인하고, 토큰도 다시 확인하세요.') }
        7 { @('서비스가 시작되지 않았습니다.', '로그 폴더를 확인하세요: C:\ProgramData\AssetFlow\logs', '백신 또는 Windows 응용 프로그램 제어(Smart App Control·WDAC)가 실행을 막고 있지 않은지 IT 담당자에게 문의하세요.') }
        8 { @('Windows가 Agent 실행을 차단했습니다. (아무것도 변경하지 않았습니다)', 'Smart App Control 또는 회사의 응용 프로그램 제어(WDAC/AppLocker) 정책이 서명 없는 Agent를 막고 있습니다.', 'IT 담당자에게 AssetFlow.Agent.exe 허용(게시자·해시·경로 규칙)을 요청하세요. 개별 PC는 Windows 보안 > 앱 및 브라우저 컨트롤 > Smart App Control 을 끄면 됩니다(끄면 되돌릴 수 없음).') }
        default { @('설치 중 오류가 발생했습니다.', '아래 로그 파일을 IT 담당자에게 전달해 주세요.') }
    }
    Write-Host ''; Write-Host ('=' * 64) -ForegroundColor Red
    Write-Host ('  {0}  설치에 실패했습니다 (종료 코드 {1})' -f (Ico 'fail'), $exit) -ForegroundColor Red
    for ($i = 0; $i -lt $hint.Count; $i++) { Write-Host ('  {0} {1}' -f $(if ($i -eq 0) { Ico 'wrench' } else { '   ' }), $hint[$i]) -ForegroundColor Yellow }
    Write-Host ('  {0} 로그: {1}' -f (Ico 'box'), $LogFile) -ForegroundColor DarkGray
    Write-Host ('=' * 64) -ForegroundColor Red; Write-Host ''
    if ($exit -ne 2 -or -not $script:Elevated) { Show-Popup 'AssetFlow Agent 설치 실패' ("설치에 실패했습니다 (종료 코드 $exit).`n`n" + ($hint -join "`n") + "`n`n로그: $LogFile") 'Error' }
}
# `exit` would close the user's own terminal when this runs through `irm | iex`, so it is used only for files and for
# non-interactive hosts (GPO / Intune / SCCM / -Command / -NonInteractive), where the caller needs the exit code.
$cmdline = [Environment]::GetCommandLineArgs() -join ' '
$nonInteractive = $PSCommandPath -or -not [Environment]::UserInteractive -or ($cmdline -match '(?i)\s-(NonInteractive|Command|c|EncodedCommand|File)\b')
$global:LASTEXITCODE = $exit
if ($nonInteractive) { exit $exit }
