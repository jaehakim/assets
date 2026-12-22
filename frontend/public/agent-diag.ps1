<#
.SYNOPSIS
  AssetFlow Agent diagnostics (READ-ONLY). Collects evidence about a failed/rolled-back Agent update into one text file on the Desktop.
  Run in an elevated PowerShell:   irm https://<server>/agent-diag.ps1 | iex
  Nothing is changed. Secrets are NOT collected (agent.json / tokens are never read).
#>
$ErrorActionPreference = 'SilentlyContinue'
$ProgressPreference = 'SilentlyContinue'
$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
$out = Join-Path ([Environment]::GetFolderPath('Desktop')) ("AssetFlow-diag-{0}-{1:yyyyMMdd-HHmmss}.txt" -f $env:COMPUTERNAME, (Get-Date))
$lines = New-Object System.Collections.Generic.List[string]
function H([string]$t) { $lines.Add(''); $lines.Add('=== ' + $t + ' ===') }
function L($x) { if ($null -eq $x) { return }; foreach ($l in ($x | Out-String -Width 220).TrimEnd() -split "`r?`n") { $lines.Add($l) } }

Write-Host 'AssetFlow Agent diagnostics (read-only) ...' -ForegroundColor Cyan
if (-not $isAdmin) { Write-Host 'WARNING: not elevated - some files (agent-started.txt, rollback marker) cannot be read. Re-run as Administrator for full results.' -ForegroundColor Yellow }
H 'Summary'; L ("host=$env:COMPUTERNAME  time=$(Get-Date -Format s)  admin=$isAdmin")
$os = Get-CimInstance Win32_OperatingSystem
L ("OS={0} {1} build {2}  lastBoot={3:s}  uptime={4:N1}h" -f $os.Caption, $os.Version, $os.BuildNumber, $os.LastBootUpTime, ((Get-Date) - $os.LastBootUpTime).TotalHours)
L ("RAM={0:N1}GB  SystemDriveFree={1:N1}GB" -f ($os.TotalVisibleMemorySize / 1MB), ((Get-PSDrive C).Free / 1GB))
L ("Disk(system) media type: " + ((Get-PhysicalDisk | Select-Object -First 1 -ExpandProperty MediaType)))

H 'Service'
L (Get-Service AssetFlowAgent | Format-List Name, Status, StartType | Out-String)
L ((& sc.exe qc AssetFlowAgent) -join "`n")
L ((& sc.exe qfailure AssetFlowAgent) -join "`n")

H 'Files (version / size / timestamps / hash)'
$dir = Join-Path $env:ProgramFiles 'AssetFlow\Agent'
foreach ($f in 'AssetFlow.Agent.exe', 'AssetFlow.Agent.exe.bak') {
    $p = Join-Path $dir $f; $i = Get-Item -LiteralPath $p -ErrorAction SilentlyContinue
    if ($i) { L ("{0}: FileVersion={1} size={2} modified={3:s} created={4:s} sha256={5}" -f $f, $i.VersionInfo.FileVersion, $i.Length, $i.LastWriteTime, $i.CreationTime, (Get-FileHash -Algorithm SHA256 -LiteralPath $p).Hash.Substring(0, 16)) } else { L "$f : MISSING" }
}
L ("updates dir: " + ((Get-ChildItem (Join-Path $dir 'updates') | ForEach-Object { '{0} {1} {2:s}' -f $_.Name, $_.Length, $_.LastWriteTime }) -join '; '))
$data = Join-Path $env:ProgramData 'AssetFlow'
foreach ($f in 'update-rollback.txt', 'agent-started.txt', 'install-pending.json', 'agent-status.json') {
    $p = Join-Path $data $f; if (-not (Test-Path -LiteralPath $p)) { $p = Join-Path $dir $f }
    $i = Get-Item -LiteralPath $p -ErrorAction SilentlyContinue
    if ($i) { $c = (Get-Content -LiteralPath $p -Raw -ErrorAction SilentlyContinue); L ("{0}: modified={1:s} bytes={2} content=[{3}]" -f $f, $i.LastWriteTime, $i.Length, $(if ($c) { $c.Trim() -replace '\s+', ' ' } else { '(unreadable)' })) } else { L "$f : none" }
}

H 'Agent log (last update window: lines that are not plain HTTP noise)'
$log = Join-Path $data ('logs\agent-{0:yyyyMMdd}.log' -f (Get-Date))
$logs = @($log) + @(Get-ChildItem (Join-Path $data 'logs') -Filter 'agent-*.log' | Sort-Object LastWriteTime -Descending | Select-Object -First 2 -ExpandProperty FullName) | Select-Object -Unique
foreach ($lf in $logs) {
    if (-not (Test-Path -LiteralPath $lf)) { continue }
    L "--- $lf"
    Get-Content -LiteralPath $lf -Encoding UTF8 | Where-Object { $_ -notmatch 'HttpClient\.AgentClient|Agent (인벤토리|하트비트|업데이트) completed' } | Select-Object -Last 120 | ForEach-Object { $lines.Add($_.Substring(0, [Math]::Min(300, $_.Length))) }
}

H 'Windows Defender'
$mp = Get-MpComputerStatus
if ($mp) { L ("RealTime={0} AntivirusEnabled={1} AMServiceEnabled={2} Engine={3} Signatures={4}" -f $mp.RealTimeProtectionEnabled, $mp.AntivirusEnabled, $mp.AMServiceEnabled, $mp.AMEngineVersion, $mp.AntivirusSignatureVersion) }
$pref = Get-MpPreference
if ($pref) { L ("MAPSReporting={0} CloudBlockLevel={1} SubmitSamples={2} PUAProtection={3} ExclusionPath={4}" -f $pref.MAPSReporting, $pref.CloudBlockLevel, $pref.SubmitSamplesConsent, $pref.PUAProtection, ($pref.ExclusionPath -join ',')) }
L "Threat detections mentioning AssetFlow:"
L (Get-MpThreatDetection | Where-Object { ($_.Resources -join ' ') -match 'AssetFlow' } | Select-Object InitialDetectionTime, ThreatID, ActionSuccess, @{n = 'Resources'; e = { $_.Resources -join ' | ' } } | Format-List | Out-String)
L "Defender operational events (detect/quarantine/block) mentioning AssetFlow, last 2 days:"
L (Get-WinEvent -FilterHashtable @{ LogName = 'Microsoft-Windows-Windows Defender/Operational'; Id = 1006, 1007, 1008, 1116, 1117, 1118, 1119, 1121, 1122, 5007; StartTime = (Get-Date).AddDays(-2) } | Where-Object { $_.Message -match 'AssetFlow' } | Select-Object -First 10 TimeCreated, Id, @{n = 'Msg'; e = { ($_.Message -split "`n")[0..3] -join ' ' } } | Format-List | Out-String)
$other = Get-CimInstance -Namespace root/SecurityCenter2 -ClassName AntiVirusProduct
if ($other) { L ("Registered AV products: " + (($other | ForEach-Object { $_.displayName }) -join ', ')) }

H 'Event log: service start failures / crashes (last 2 days)'
L (Get-WinEvent -FilterHashtable @{ LogName = 'System'; ProviderName = 'Service Control Manager'; Id = 7000, 7001, 7009, 7011, 7023, 7024, 7031, 7032, 7034, 7045; StartTime = (Get-Date).AddDays(-2) } | Where-Object { $_.Message -match 'AssetFlow' } | Select-Object -First 20 TimeCreated, Id, @{n = 'Msg'; e = { ($_.Message -replace '\s+', ' ') } } | Format-List | Out-String)
L (Get-WinEvent -FilterHashtable @{ LogName = 'Application'; Id = 1000, 1026, 1001; StartTime = (Get-Date).AddDays(-2) } | Where-Object { $_.Message -match 'AssetFlow' } | Select-Object -First 8 TimeCreated, Id, @{n = 'Msg'; e = { ($_.Message -split "`n")[0..6] -join ' ' } } | Format-List | Out-String)
H 'Event log: sleep/wake and shutdown around the update (Power-Troubleshooter 1, Kernel-Power 41/42/109)'
L (Get-WinEvent -FilterHashtable @{ LogName = 'System'; Id = 1, 41, 42, 107, 109, 1074, 6005, 6006, 6008; StartTime = (Get-Date).AddDays(-1) } | Select-Object -First 25 TimeCreated, Id, ProviderName | Format-Table -AutoSize | Out-String)

H 'Update helper leftovers / temp extraction'
L ("helper scripts: " + ((Get-ChildItem $data -Filter '*.cmd' | ForEach-Object { '{0} {1:s}' -f $_.Name, $_.LastWriteTime }) -join '; '))
L ("dotnet single-file extraction dirs (SYSTEM): " + ((Get-ChildItem 'C:\Windows\Temp\.net' -ErrorAction SilentlyContinue | ForEach-Object { '{0} {1:s}' -f $_.Name, $_.LastWriteTime }) -join '; '))
H 'Reachability (HTTPS to the server)'
try { $t = Measure-Command { $r = Invoke-RestMethod -Uri 'https://itassets.ejudata.co.kr/api/v1/health' -TimeoutSec 15 }; L ("health=$($r.status) in {0:N0} ms" -f $t.TotalMilliseconds) } catch { L ("health FAILED: " + $_.Exception.Message) }

[IO.File]::WriteAllLines($out, $lines, (New-Object Text.UTF8Encoding($true)))
Write-Host ('Done. Result file: ' + $out) -ForegroundColor Green
Write-Host 'Send this file to the IT administrator (it contains no passwords or tokens).' -ForegroundColor Gray
