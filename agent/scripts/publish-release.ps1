<#
.SYNOPSIS
  Agent 빌드(슬림) -> 자가 진단 -> 서버에 릴리스 등록(업로드). 작업 PC(.NET 8 SDK)에서 실행한다. 관리자 권한 불필요.

.DESCRIPTION
  1) dotnet publish -p:Slim=true (약 42MB)  2) AssetFlow.Agent.exe --selftest 통과 확인  3) 관리자 로그인 후 릴리스 업로드
  서버는 버전 불변·단조 증가를 강제한다(이미 있는 버전 또는 더 낮은 버전은 거부). 올리기 전에 csproj의 Version을 올린다.

.EXAMPLE
  # 환경변수로 비밀값 전달 (명령행/기록에 남기지 않음)
  $env:ASSETFLOW_ADMIN_PASSWORD='...'; $env:ASSETFLOW_UPDATE_TOKEN='...'
  .\publish-release.ps1 -Notes '0.3.3: 수집 오류 수정'

  .\publish-release.ps1 -SkipUpload      # 빌드·자가 진단만
.PARAMETER Version  등록할 버전. 기본값: csproj의 <Version>
.PARAMETER Notes    릴리스 노트(1~2000자, 필수)
#>
[CmdletBinding()]
param(
    [string]$ApiUrl = $(if ($env:ASSETFLOW_API_URL) { $env:ASSETFLOW_API_URL } else { 'https://it.ejudata.co.kr' }),
    [string]$AdminUser = $(if ($env:ASSETFLOW_ADMIN_USER) { $env:ASSETFLOW_ADMIN_USER } else { 'admin' }),
    [string]$AdminPassword = $env:ASSETFLOW_ADMIN_PASSWORD,
    [string]$UpdateToken = $env:ASSETFLOW_UPDATE_TOKEN,
    [string]$Version,
    [string]$Notes = 'Agent release',
    [switch]$SkipUpload
)
$ErrorActionPreference = 'Stop'
$agentDir = Split-Path -Parent $PSScriptRoot
$csproj = Join-Path $agentDir 'AssetFlow.Agent.csproj'
$out = Join-Path $agentDir 'publish'
if (-not $Version) { $Version = ([xml](Get-Content $csproj -Raw)).Project.PropertyGroup.Version | Where-Object { $_ } | Select-Object -First 1 }
if ($Version -notmatch '^\d+\.\d+\.\d+(\.\d+)?$') { throw "잘못된 버전: $Version" }
$ApiUrl = $ApiUrl.Trim().TrimEnd('/')
function Get-Sha256([string]$Path) {
    $sha = [Security.Cryptography.SHA256]::Create(); $fs = [IO.File]::OpenRead($Path)
    try { ([BitConverter]::ToString($sha.ComputeHash($fs)) -replace '-', '').ToLower() } finally { $fs.Dispose(); $sha.Dispose() }
}

Write-Host "== 1/3 빌드 (슬림) v$Version"
if (Test-Path $out) { Remove-Item $out -Recurse -Force }
& dotnet publish $csproj -c Release -p:Slim=true -o $out | Out-Host
if ($LASTEXITCODE -ne 0) { throw 'dotnet publish 실패' }
$exe = Join-Path $out 'AssetFlow.Agent.exe'
$built = (Get-Item $exe).VersionInfo.FileVersion
if ($built -ne "$Version.0" -and $built -ne $Version) { throw "빌드된 EXE 버전($built)이 등록할 버전($Version)과 다릅니다. csproj의 Version을 먼저 올리세요." }
'{0}  {1:N1} MB  SHA256 {2}' -f $exe, ((Get-Item $exe).Length / 1MB), (Get-Sha256 $exe)

Write-Host '== 2/3 자가 진단 (--selftest)'
$result = & $exe --selftest 2>&1 | Out-String   # WinExe: 파이프로 받아야 출력됨
Write-Host $result
if ($LASTEXITCODE -ne 0 -or $result -notmatch 'RESULT PASS') { throw '자가 진단 실패: 이 빌드는 등록하지 않습니다 (수집 누락/직렬화 오류).' }

if ($SkipUpload) { Write-Host '== 3/3 업로드 생략(-SkipUpload)'; return }

if ([string]::IsNullOrWhiteSpace($AdminPassword)) {
    $s = Read-Host "관리자($AdminUser) 비밀번호" -AsSecureString
    $AdminPassword = [Runtime.InteropServices.Marshal]::PtrToStringBSTR([Runtime.InteropServices.Marshal]::SecureStringToBSTR($s))
}
if ([string]::IsNullOrWhiteSpace($UpdateToken)) {
    $s = Read-Host 'AGENT_UPDATE_TOKEN (릴리스 업로드 토큰)' -AsSecureString
    $UpdateToken = [Runtime.InteropServices.Marshal]::PtrToStringBSTR([Runtime.InteropServices.Marshal]::SecureStringToBSTR($s))
}

Write-Host "== 3/3 서버 등록: $ApiUrl"
# 비밀값이 프로세스 목록에 보이지 않도록 curl 인자 대신 임시 파일(@file)로 전달하고 끝나면 삭제한다.
$tmp = Join-Path $env:TEMP ('af-pub-' + [guid]::NewGuid().ToString('N')); New-Item -ItemType Directory $tmp | Out-Null
try {
    $jar = Join-Path $tmp 'jar.txt'; $login = Join-Path $tmp 'login.json'; $hdr = Join-Path $tmp 'hdr.txt'; $notesFile = Join-Path $tmp 'notes.txt'
    [IO.File]::WriteAllText($login, (@{ username = $AdminUser; password = $AdminPassword } | ConvertTo-Json -Compress), (New-Object Text.UTF8Encoding $false))
    [IO.File]::WriteAllText($hdr, "X-Update-Token: $UpdateToken", (New-Object Text.UTF8Encoding $false))
    [IO.File]::WriteAllText($notesFile, $Notes, (New-Object Text.UTF8Encoding $false))
    # (0.3.7) 0.3.3~0.3.5 노트가 파일 경로로 저장된 진짜 원인: PowerShell 변수는 대소문자를 구분하지 않아 `$notes`(임시 파일 경로)가 `$Notes`(파라미터)를 덮어썼다. 변수명을 분리하고 노트는 --form-string 으로 직접 전달한다.
    # Git for Windows 의 curl(PATH 앞쪽에 있을 수 있음)은 `name=<파일` 형식을 다르게 해석해 노트에 파일 경로가 저장되었다(0.3.3~0.3.5).
    # 항상 Windows 기본 curl 을 쓰고, 임시 폴더로 이동해 상대 경로로 읽게 한다.
    $curl = Join-Path $env:SystemRoot 'System32\curl.exe'; if (-not (Test-Path $curl)) { $curl = 'curl.exe' }
    Push-Location $tmp
    $code = & $curl -sS -o NUL -w '%{http_code}' -c $jar -H 'Content-Type: application/json' --data-binary "@$login" "$ApiUrl/api/v1/auth/login"
    if ($code -ne '200') { throw "관리자 로그인 실패 (HTTP $code)" }
    $resp = & $curl -sS -b $jar -H "@$hdr" -F "version=$Version" --form-string "releaseNotes=$Notes" -F "file=@$exe;type=application/octet-stream" -w "`nHTTP %{http_code}" "$ApiUrl/api/v1/admin/agent-releases"
    Pop-Location
    Write-Host $resp
    if (($resp | Out-String) -notmatch 'HTTP 200') { throw '릴리스 등록 실패 (위 응답 확인: 401=업데이트 토큰, 409=이미 있는 버전, 400=버전이 최신보다 낮음/노트 누락)' }
    Write-Host "등록 완료. 설치는 PC에서:  irm $ApiUrl/install.ps1 | iex   (기존 설치 PC는 5분 내 자동 업데이트)"
}
finally { Pop-Location -ErrorAction SilentlyContinue; Set-Location $agentDir; Remove-Item $tmp -Recurse -Force -ErrorAction SilentlyContinue; $AdminPassword = $null; $UpdateToken = $null }
