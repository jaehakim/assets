# 25. Windows Agent 슬림화 · PowerShell 한 줄 설치 · Silent 배포 — 분석·기획·테스트

작성일 2026-12-22 / 대상 Agent 0.3.1 / 서버 `https://itassets.ejudata.co.kr`

## 1. 현황 분석

| 항목 | 현재 | 문제 |
|---|---|---|
| EXE 크기 | **69.4 MB** (self-contained + 단일 파일 + 압축) | 설치 다운로드, **5분마다 확인하는 자동 업데이트(전 PC가 버전마다 69MB 수신)** 트래픽 부담 |
| 구성 | 서비스(수집·통신·업데이트) + WinForms 트레이가 **한 EXE** | WinForms가 크기의 큰 부분을 차지하고 트리밍을 막음 |
| 최초 설치 | `install-service.bat`을 **직접 전달** 후 실행 (서버에서 내려받는 경로 없음), 토큰 대화형 입력, 마지막 `pause` | 사용자가 파일을 받아 더블클릭해야 함, 무인 배포 불가(입력·pause·종료코드 없음) |
| Silent 배포 | 없음 (`install-service.ps1`은 로컬 `publish` 폴더 EXE 필요) | GPO/Intune/SCCM 연동 불가 |
| 설치 검증 | 설치 후 서비스 기동만 확인 | 배포 도구가 성공/실패를 구분할 방법 없음 |

## 2. 슬림화 실측 (이 PC: Windows 11 x64, .NET 8.0.420)

`--selftest`(수집기·JSON·DI 실행)로 각 빌드를 실제 실행해 검증했다. **크기만 보고 트리밍하면 안 되는 이유**가 측정에서 드러났다.

| # | 빌드 | 크기 | 수집(WMI) | 직렬화 | 트레이 | 판정 |
|---|---|---|---|---|---|---|
| A | 현재 (self-contained, 압축) | 69.4 MB | OK | OK | OK | 기준 |
| B | 부분 트리밍 (기본 설정) | 41.9 MB | **실패(전 필드 null)** | **실패** | – | ❌ |
| D | 전체 트리밍 (기본 설정) | 22.3 MB | **실패** | **실패** | – | ❌ |
| E | 전체 트리밍 + 보정 | 22.5 MB | OK (기준과 동일) | OK | **죽음 `TypeLoadException`** | ❌ WinForms 미지원 |
| **J** | **부분 트리밍 + 보정 (= `-p:Slim=true`)** | **42.5 MB** | **OK (기준과 동일)** | **OK** | **OK** | ✅ **채택** |
| C | 런타임 미포함(FDD), 압축 없음 | 2.4 MB | OK | OK | OK | 대안 (PC에 .NET 8 Desktop Runtime 필요) |

### 핵심 발견 (조용한 데이터 손실)
1. 트리밍을 켜면 **WMI가 예외 없이 전부 빈 값**을 돌려주고(`System.Management`가 내장 COM 상호운용을 필요로 하는데 트리밍 시 기본 비활성) 주변기기 수집은 `TypeInitializationException`으로 실패한다. 수집기가 예외를 삼키기 때문에 Agent는 정상 가동·정상 전송처럼 보이지만 **서버에는 CPU·메모리·제조사·OS가 null**로 쌓인다. 
2. 모델 JSON 직렬화는 리플렉션을 쓰므로 트리밍 시 `JsonSerializerIsReflectionDisabled`로 실패한다.
3. WinForms(트레이)는 .NET 8에서 트리밍을 지원하지 않는다. 전체 트리밍에서는 트레이가 즉시 죽는다 (부분 트리밍은 정상).

### 적용한 보정 (`AssetFlow.Agent.csproj`, 옵트인 `-p:Slim=true`)
`BuiltInComInteropSupport=true`, `JsonSerializerIsReflectionEnabledByDefault=true`, `System.Management`·`AssetFlow.Agent` TrimmerRootAssembly, `InvariantGlobalization=true`, `SatelliteResourceLanguages=en`, `TrimMode=partial`.
기본 빌드는 변경하지 않았다. 배포 빌드 명령:

```powershell
dotnet publish agent/AssetFlow.Agent.csproj -c Release -p:Slim=true -o agent/publish
agent\publish\AssetFlow.Agent.exe --selftest   # 반드시 통과해야 릴리스 등록 (RESULT PASS)
```

### 신규 `--selftest` / `--version`
서버 통신·레지스트리·ProgramData를 건드리지 않고 WMI 직접 조회, 필수 수집 항목(CPU·메모리·제조사·주변기기 오류) 누락, JSON 직렬화/역직렬화, DI 호스트를 점검한다. 종료코드 0=통과. `ASSETFLOW_SELFTEST_DUMP=<경로>`로 수집 JSON을 저장해 빌드 간 비교할 수 있다. (WinExe라 콘솔 출력은 파이프로 받는다: `Agent.exe --selftest | more`)

## 3. 추가 슬림화 로드맵

| 단계 | 방안 | 예상 크기 | 비고 |
|---|---|---|---|
| 1 (완료) | 슬림 프로파일 (부분 트리밍) | **42.5 MB** (−39%) | 검증 완료 |
| 2 | **트레이를 별도 EXE로 분리** — 서비스는 WinForms 없이 전체 트리밍(실측 E가 22.5MB이고 그중 WinForms 몫이 제외되므로 더 작아짐), 트레이만 부분 트리밍 | 서비스 ≈ 12~15 MB + 트레이 ≈ 25 MB (서비스만 매 업데이트에 필요) | 업데이트는 서비스 EXE만 교체 가능 → 트래픽 대폭 감소. `TrayApplication`을 별도 프로젝트로 분리하는 리팩터링 필요 |
| 3 | **런타임 분리(FDD)** + 설치 스크립트가 .NET 8 Desktop Runtime(약 55MB, PC당 1회) 설치 | EXE **2.4 MB** | 이후 업데이트가 2~3MB. 폐쇄망이면 런타임 설치 파일을 서버에서 배포해야 함 |
| 4 | 서버 측 gzip/조건부 다운로드, 델타 업데이트 | – | 효과 대비 복잡도 높음, 2·3단계 이후 재검토 |

권고: **1단계를 즉시 적용 → 2단계 진행**. 3단계는 전 PC에 런타임 배포가 가능할 때만.

## 4. PowerShell 한 줄 설치 (신규 `install.ps1`)

서버가 `https://itassets.ejudata.co.kr/install.ps1`로 제공한다 (nginx `location = /install.ps1`, 항상 최신본, `no-store`).

```powershell
# 관리자 PowerShell — 대화형 (토큰은 숨김 입력)
irm https://itassets.ejudata.co.kr/install.ps1 | iex

# 토큰을 미리 지정
$env:ASSETFLOW_TOKEN='<등록 토큰>'; irm https://itassets.ejudata.co.kr/install.ps1 | iex

# Silent (무인): 프롬프트·pause 없음, 종료코드만 반환
$env:ASSETFLOW_TOKEN='<등록 토큰>'; $env:ASSETFLOW_SILENT='1'; irm https://itassets.ejudata.co.kr/install.ps1 | iex
```

스크립트가 하는 일: OS·관리자 확인 → 서버 health → 보호 중인 Agent 존재 시 중단(제거 승인 필요) → 장치 등록 → 최신 릴리스 다운로드(재시도 3회) → **사전 점검**(크기·SHA-256·PE·버전·백신 격리 20초 프로브·디스크, 결과를 서버에 PRECHECK 보고, 하나라도 FAIL이면 기존 Agent 미변경) → 서비스·트레이 설치 → **Agent 기동 표식(`agent-started.txt`)을 최대 90초 대기**해 실제 기동까지 확인.

| 옵션 / 환경변수 | 설명 |
|---|---|
| `-ApiUrl` / `ASSETFLOW_API_URL` | 서버 주소 (기본 `https://itassets.ejudata.co.kr`, https만 허용) |
| `-Token` / `ASSETFLOW_TOKEN` | 등록 토큰 (32자 이상) |
| `-Silent` / `ASSETFLOW_SILENT=1` | 무인 모드, 로그는 `%TEMP%\AssetFlow.Install.*.log` |
| `-DryRun` | 관리자·OS·서버 도달성·토큰 형식만 점검, 아무것도 등록·변경 안 함 |
| `-SkipAvProbe` | 20초 백신 프로브 생략 (대량 배포에서 해시 사전 허용 시) |
| `-Force` | 정상 실행 중이어도 재설치(장치 신원 재발급). 기본은 무변경 종료 |

종료 코드: `0` 성공 또는 이미 설치·실행 중(무변경) · `1` 실패 · `2` 관리자 아님 · `3` 토큰 없음/형식 오류 · `4` 사전 점검 차단 · `5` 보호된 Agent가 실행 중(미변경) · `6` 서버 도달/등록 실패 · `7` Agent 미기동.

## 5. Silent 대량 배포 방법

| 도구 | 방법 |
|---|---|
| **GPO 컴퓨터 시작 스크립트** | 시작 스크립트(SYSTEM 실행)에 `powershell -NoProfile -ExecutionPolicy Bypass -Command "$env:ASSETFLOW_TOKEN='…';$env:ASSETFLOW_SILENT='1';irm https://itassets.ejudata.co.kr/install.ps1 \| iex"`. 이미 정상 실행 중인 PC는 아무것도 바꾸지 않고 코드 0으로 종료(멱등)하므로 재부팅마다 실행해도 안전. 강제 재설치는 `-Force` |
| **Intune (Win32 앱 / 스크립트)** | 설치 명령 `powershell.exe -NoProfile -ExecutionPolicy Bypass -File install.ps1 -Token … -Silent`, 감지 규칙: 파일 `%ProgramFiles%\AssetFlow\Agent\AssetFlow.Agent.exe` 존재 + 버전 ≥ 0.3.1 |
| **SCCM** | 위와 동일한 프로그램/감지 방법, 반환 코드 0=성공/이미 설치, 5=보호된 Agent 실행 중(무변경)으로 매핑 |
| **수동/원격 (RMM, PsExec)** | 한 줄 명령 그대로 사용 |

## 6. 위험·보완 필요 사항

1. **등록 토큰 노출 (가장 큰 위험)**: 현재 토큰은 하나의 장기 공용 비밀이며 명령행·GPO(SYSVOL)·Intune 스크립트에 평문으로 존재한다. 환경변수 방식이 명령행 인자보다 `Get-Process`에 덜 노출되지만 충분하지 않다. **서버에 만료 시간·사용 횟수 제한이 있는 배포 전용 등록 토큰**을 추가하고, 배포 종료 후 폐기해야 한다 (서버 기능 개발 필요, 다음 단계 제안).
2. **코드 서명 미적용**: 사전 점검이 `SIGNATURE: WARN`으로 SHA-256 무결성만 확인한다. 한 줄 설치는 스크립트 자체가 TLS 신뢰에 의존하므로 EXE·스크립트 코드 서명(조직 인증서)을 권장한다. 서명 후에는 `AllSigned` 정책 환경에서도 사용 가능.
3. **릴리스 미등록 시 설치 불가**: `updates/latest`가 비어 있으면 설치 스크립트는 코드 6으로 종료한다. 먼저 관리 콘솔(또는 `POST /api/v1/admin/agent-releases`, `X-Update-Token`)로 **슬림 빌드 EXE를 업로드**해야 한다. 현재 서버에는 아직 등록된 릴리스가 없다.
4. **InvariantGlobalization**: 슬림 빌드는 문화권별 정렬·서식이 고정(invariant)된다. 수집 결과(WMI 값)는 영향이 없음을 덤프 비교로 확인했으나(차이는 디스크 여유 용량·소프트웨어 정렬 순서뿐), 릴리스마다 `--selftest`와 덤프 비교를 수행한다.
5. **프록시(NPM)**: Agent 업로드(최대 200MB)를 위해 NPM Advanced에 `client_max_body_size 200m;` 필요.

## 7. 테스트 결과

| 항목 | 결과 |
|---|---|
| 빌드 변형 A~J 실행 검증 (`--selftest`) | 위 표 (J 통과, B·D·E 실패 원인 규명) |
| J와 A의 수집 JSON 필드 비교 | 동일 (차이: 디스크 여유량, 소프트웨어 순서) |
| J 트레이 실행 (10초 생존·오류 로그 없음) | 통과 (RSS 82MB, A는 111MB) |
| `install.ps1` 구문 검사 (Windows PowerShell 5.1, pwsh 7) | 통과 |
| `install.ps1` 비관리자 실행 | 종료코드 2 (`-File`·`irm\|iex`·Silent·대화형 모두) |
| 서버에서 `/install.ps1` 제공 | 배포 후 확인 (아래 §8) |
| **미실시** | 관리자 권한 **실설치·재설치·REPAIR·업데이트 경로** — 실PC/VM(Windows 10·11, 도메인 가입, 백신 설치)에서 §8 체크리스트로 수행해야 함. 이 문서 작성 환경은 비관리자 권한이라 서비스 설치 단계는 실행하지 못했다 |

## 8. 실설치 검증 체크리스트 (VM 권장)

1. 슬림 EXE를 서버에 릴리스로 업로드 → `GET /api/v1/agents/updates/latest`가 메타데이터 반환.
2. 클린 Windows 10/11 VM, 관리자 PowerShell: `-DryRun` → 코드 0 확인.
3. 한 줄 설치(대화형) → 서비스 Running, 트레이 아이콘, 콘솔에 장비 등록·PRECHECK/POSTCHECK 기록.
4. Silent 설치 (`ASSETFLOW_SILENT=1`) → 프롬프트 없음, 종료코드 0, 로그 파일 생성.
5. 같은 PC에서 재실행 → 코드 0 "already installed"(무변경, 장치 ID 유지), `-Force`일 때만 재설치. 제거 보호 정책이 켜진 경우도 무변경 확인.
6. 서비스를 중지한 뒤 재실행 → REPAIR 경로로 복구.
7. 잘못된 토큰 → 코드 6, 서버 다운 → 코드 6, 비관리자 → 코드 2, 디스크 부족·백신 격리 → 코드 4.
8. 다음 버전 릴리스 등록 → 5분 내 자동 업데이트(슬림 EXE 교체) 및 POSTCHECK 확인.
9. GPO/Intune 파일럿 10대 → 성공률·종료코드 수집.
