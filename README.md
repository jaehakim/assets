# AssetFlow

Windows PC의 하드웨어·OS·네트워크·소프트웨어·보안 상태를 수집하고 중앙에서 관리하는 IT 자산관리 시스템입니다. 에이전트는 자산관리 목적의 정보만 수집하며 원격 명령, 파일 전송, 화면 캡처 기능을 제공하지 않습니다.

## 아키텍처

```text
Windows PC                    Docker Server
┌──────────────────┐  HTTPS  ┌─────────────────────────────┐
│ .NET 8 Service   ├────────►│ Nginx → Spring Boot API     │
│ WMI / Registry   │  JSON   │          ↓                  │
│ Windows API      │         │       PostgreSQL            │
└──────────────────┘         │          ↓                  │
                             │     React Admin UI          │
                             └─────────────────────────────┘
```

| 영역 | 기술 | 구현 내용 |
|---|---|---|
| Windows Agent | C# / .NET 8 Worker Service | 장치 등록, WMI·Registry 수집, 인벤토리·하트비트 전송 |
| Backend | Java 21 / Spring Boot 3 | 등록 인증, 장치 토큰 인증, 자산 저장·조회·집계 API |
| Database | PostgreSQL 16 | Agent와 Asset 분리, 디스크·소프트웨어 관계 저장 |
| Frontend | React 19 / Vite | 현황 카드, 보안 알림, 자산 검색 및 상태 목록 |
| Proxy | Nginx | SPA 제공 및 `/api` 리버스 프록시 |

### React 적용 분석

초기 기획의 Vue 3 대신 React를 적용했습니다. 현재 화면은 서버 상태 조회와 검색 중심이라 React hooks만으로 상태를 관리하며, 불필요한 전역 상태 라이브러리를 도입하지 않았습니다. API 계약은 프런트엔드 프레임워크와 독립적이므로 Agent와 Backend에는 변경이 없습니다. 규모가 커지면 React Router와 TanStack Query를 추가하는 것을 권장합니다.

## 구현된 기능

- 회사 등록 토큰을 이용한 최초 Agent 등록
- 256-bit 장치 토큰 발급 및 SHA-256 해시 저장
- 호스트명, 제조사, 모델, 시리얼, BIOS, CPU, RAM, OS 수집
- IP, MAC, 고정 디스크 및 설치 프로그램 수집
- BitLocker, Firewall, Defender 상태 수집
- 연결된 모니터(제조사·모델·시리얼·크기·제조연도·연결 방식)와 키보드·마우스(제조사·VID/PID·USB/블루투스/내장 구분) 수집 — Agent 0.2.13+
- USB 장치의 현재·과거 연결 기록(분류·제조사·VID/PID·시리얼·최초 설치·최근 연결/분리 시각) 수집, 서버 누적 보관 — Agent 0.2.14+
- 15분 기준 온라인/오프라인, 7일 기준 장기 미접속 집계
- 자산 검색, 최근 접속 장비 및 보안 경고 대시보드
- 기관 판정목록과 설치 프로그램 자동 대조, 탐지 장비 표시
- 승인된 공공기관 CSV/JSON 자료 URL의 매일 자동 동기화 및 이력 관리
- PostgreSQL 영속 볼륨 및 Docker health check
- Windows Service 설치·제거 PowerShell 스크립트
- 설치 폴더 `logs`의 날짜별 Agent 실행 로그
- Windows 시스템 트레이에서 Agent 버전과 PC 요약 정보 확인 및 관리 페이지 열기
- 5분 주기 신규 버전 확인, SHA-256 검증 및 서비스 자동 교체
- 관리자 로그인 세션과 Agent 운영 Mermaid 다이어그램

## 실행

```bash
cp .env.example .env
# .env의 비밀번호와 토큰을 변경
docker-compose up -d --build
```

- Web: `http://localhost:18080`
- API 상태: `http://localhost:18080/api/v1/health`
- 권장 운영 도메인: `it.ejudata.co.kr`

## Windows Agent 설치

Windows 관리자 PowerShell에서 .NET 8 SDK로 빌드합니다.

```powershell
cd agent
dotnet publish -c Release -r win-x64 --self-contained true -o publish
.\scripts\install-service.ps1 `
  -ApiUrl "https://it.ejudata.co.kr" `
  -RegistrationToken "서버의-AGENT_REGISTRATION_TOKEN"
```

**0.3.1부터 설치 전·후 점검**: 새 버전은 설치 전 보안 점검(무결성·실행 파일 버전·백신 격리 확인·디스크)을 통과해야 기존 버전을 교체하고, 설치 후 점검 결과와 함께 서버(업데이트 이력 › 설치·업데이트 점검 기록)에 기록됩니다. 새 버전이 3분 안에 기동하지 않으면 이전 버전으로 자동 복원됩니다.
**제거 보호(0.3.1, 서버 정책 `AGENT_REMOVAL_PROTECTION`)**: 사용자(로컬 관리자 포함)는 Agent를 임의로 중지·삭제할 수 없습니다. 제거는 관리 콘솔(자산 상세 › 관리·이력 › Agent 제거 승인)에서 승인하거나, 콘솔이 발급한 이 PC 전용 제거 코드를 `uninstall-service.bat`에 입력해야 합니다 — [삭제 방지 계획·구현](docs/windows-agent-removal-protection-plan.md) §8.
장치 설정과 발급 토큰은 `%ProgramData%\AssetFlow\agent.json`에 저장됩니다. 0.2.12부터 장치 토큰은 DPAPI(LocalMachine)로 암호화되고 등록 토큰은 최초 등록 후 삭제되며, 폴더는 SYSTEM·Administrators 전용 ACL로 보호됩니다(트레이는 `tray.json`만 읽음). 서비스 제거는 `scripts\uninstall-service.ps1`을 사용합니다.
0.2.11부터 실행 로그는 `%ProgramData%\AssetFlow\logs\agent-YYYYMMDD.log`, 통신 이력은 같은 폴더의 `communication-YYYYMMDD.log`에 저장됩니다. `CollectionMinutes`의 기본값은 60분, `UpdateCheckMinutes`의 기본값은 5분이며 최소 실행 주기는 각각 5분입니다.
Windows 서비스는 활성 사용자 세션의 트레이 앱을 주기적으로 확인합니다. 트레이 앱이 종료되거나 Agent 자동 업데이트로 교체된 경우에도 로그인된 사용자 세션에서 자동으로 다시 실행됩니다.
0.2.10부터 트레이를 STA UI 스레드에서 실행하고, 설치 직후에는 서비스가 일반 사용자 권한으로 트레이를 시작합니다. Windows 10·11 x64에서 알림 영역의 숨김 아이콘도 확인하십시오. 트레이 오류 로그는 `%LOCALAPPDATA%\AssetFlow\logs`에 저장됩니다.
상세 변경과 Windows 검증 절차는 [트레이 검증 문서](docs/windows-agent-tray-validation.md), 사용자 임의 삭제 방지 방안은 [적용 계획서](docs/windows-agent-removal-protection-plan.md)를 참고하십시오. 삭제 방지 ACL·승인 제거 기능은 계획 단계이며 이번 트레이 배포에는 포함하지 않습니다.
0.2.11의 상태 색상·통신 로그·보관 정책은 [통신 상태 및 로그 안내](docs/windows-agent-communication-status.md)를 참고하십시오.
하트비트는 인벤토리 수집과 독립적으로 5분마다 전송되므로 WMI 또는 인벤토리 오류가 발생해도 Agent 온라인 상태와 실행 버전을 보고합니다.

빌드된 단일 실행 파일은 `agent/release/AssetFlow.Agent.exe`에 포함됩니다. 배포 전 `agent/release/SHA256SUMS.txt`로 무결성을 확인하십시오.

## API

| Method | Path | 인증 | 설명 |
|---|---|---|---|
| POST | `/api/v1/agents/register` | `X-Registration-Token` | Agent 최초 등록 및 장치 토큰 발급 |
| POST | `/api/v1/agents/inventory` | `Bearer DEVICE_TOKEN` | 전체 인벤토리 갱신 (SW 상한 초과 시 `software_truncated`) |
| POST | `/api/v1/agents/heartbeat` | `Bearer DEVICE_TOKEN` | Agent 상태 보고 |
| GET | `/api/v1/agents/updates/latest` | `Bearer DEVICE_TOKEN` | 최신 Agent 버전 조회 |
| GET | `/api/v1/agents/updates/{version}/download` | `Bearer DEVICE_TOKEN` | Agent 실행 파일 다운로드 |
| POST | `/api/v1/auth/login` | 계정 | 관리자 로그인 (세션 ID 재발급, 유휴 30분) |
| GET | `/api/v1/auth/me` | 관리자 세션 | 현재 세션 확인 |
| POST | `/api/v1/auth/logout` | 관리자 세션 | 로그아웃 |
| GET | `/api/v1/dashboard` | 관리자 세션 | 현황 집계 |
| GET | `/api/v1/assets` | 관리자 세션 | 자산 검색·목록 (최대 500건) |
| GET | `/api/v1/assets/{id}` | 관리자 세션 | 디스크·SW·관리 이력 포함 상세 |
| PATCH | `/api/v1/assets/{id}/management` | 관리자 세션 | 자산 관리정보(태그·생애주기·담당·보증 등) 변경 |
| GET | `/api/v1/assets-export.csv` | 관리자 세션 | 전체 자산 CSV (수식 인젝션 이스케이프) |
| GET | `/api/v1/admin/agent-releases` | 관리자 세션 | 등록된 Agent 버전 목록 |
| POST | `/api/v1/admin/agent-releases` | 관리자 세션 + `X-Update-Token` | 신규 Agent EXE 등록 (버전 불변, PE 검사, 100MB) |
| GET | `/api/v1/admin/agent-update-history` | 관리자 세션 | 장비별 Agent 버전 변경 이력 조회 |
| GET | `/api/v1/peripherals`, `/api/v1/usb-devices?days&category` | 관리자 세션 | 전사 주변기기·USB 현황 (CSV: `*-export.csv`) |
| GET | `/api/v1/admin/asset-audit` | 관리자 세션 | 폐기·분실 통신, 중복 의심, 기준정보 누락, 차단 Agent |
| POST | `/api/v1/admin/agents/{id}/block`, `/unblock` | 관리자 세션 | Agent 차단(장치 토큰·재등록 거부)·해제 |
| POST | `/api/v1/agents/uninstall/request`, `/uninstall/complete` | `Bearer DEVICE_TOKEN` | PC의 제거 요청 / 제거 시작 보고(장치 토큰 폐기) |
| POST | `/api/v1/agents/install-report` | `Bearer DEVICE_TOKEN` | 설치·업데이트 전/후 점검 결과 보고(PRECHECK·POSTCHECK) |
| GET | `/api/v1/admin/agent-install-reports` | 관리자 세션 | 설치·업데이트 점검 기록 |
| GET | `/api/v1/admin/agent-uninstalls` | 관리자 세션 | Agent 제거 요청 대장 |
| POST | `/api/v1/admin/agents/{id}/uninstall/approve`, `/uninstall/code`, `/api/v1/admin/agent-uninstalls/{id}/reject` | 관리자 세션 | 제거 승인(최대 5분 내 자동 제거) / 오프라인 제거 코드 발급 / 거절 |
| GET | `/api/v1/admin/software-compliance` | 관리자 세션 | 판정 목록·탐지 장비·동기화 이력 |
| POST | `/api/v1/admin/software-compliance/policies` | 관리자 세션 | 기관 자체 판정 기준 등록 |
| PUT / DELETE | `/api/v1/admin/software-compliance/policies/{id}` | 관리자 세션 | 판정 기준 수정·삭제 |
| POST | `/api/v1/admin/software-compliance/sync` | 관리자 세션 | 공공기관 기초자료 즉시 동기화 (HTTPS·허용 호스트만) |
| GET / POST | `/api/v1/admin/system-inspections` | 관리자 세션 | 일일 점검 이력 조회 / 즉시 점검 |
| GET | `/api/v1/admin/system-inspections/live` | 관리자 세션 | 실시간 k3s·DB 상태 |
| GET | `/api/v1/health`, `/actuator/health/readiness`, `/actuator/health/liveness` | 없음 | 상태 확인 (readiness는 DB 포함) |

외부 기초자료 연동은 `SOFTWARE_POLICY_SOURCE_URL`에 승인받은 HTTP(S) CSV/JSON 주소를 지정합니다. CSV 헤더는 `id,name,publisher,match_type,classification,source_ref,notes`, JSON은 동일 필드의 배열 또는 `{ "items": [...] }` 형식입니다. 기본 동기화 시각은 매일 03:20(KST)이며 `SOFTWARE_POLICY_SYNC_CRON`으로 변경할 수 있습니다. 한국저작권보호원 점검 DB처럼 공개 API가 아닌 자료는 이용 승인과 제공 URL을 확보한 뒤 연결해야 합니다.

## 개발 계획

| 단계 | 상태 | 내용 |
|---|---|---|
| 1. MVP 기반 | 완료 | 모노레포, DB, API, React 대시보드, Agent 수집기 |
| 2. 운영 인증 | 예정 | 관리자 OIDC/세션, RBAC, 감사 로그, API rate limit |
| 3. 신뢰성 | 예정 | Agent 로컬 SQLite queue, 재전송·backoff, 변경 이력 |
| 4. 관리 기능 | 예정 | 부서·사용자·자산번호, 상세 화면, SW/보안 통계 |
| 5. 배포 자동화 | 예정 | MSI, 코드 서명, 서명된 자동 업데이트, CI/CD |
| 6. 대량 배포 | 예정 | AD GPO, Intune/SCCM 배포 가이드와 정책 템플릿 |

## 보안 원칙

- 브라우저 기록·비밀번호, 문서/메일 내용, 키 입력, 화면, 개인 파일 목록은 수집하지 않습니다.
- 서버에서 임의 CMD/PowerShell/EXE를 실행하는 RMM 기능은 범위에서 제외합니다.
- 운영 전 관리자 인증, TLS, 비밀값 교체, Agent 실행 파일 코드 서명을 완료해야 합니다.
- Agent ID만으로 인증하지 않고 등록 토큰과 장치별 Bearer 토큰을 분리합니다.

## 변경 이력

### 2026-12-23 — Agent 0.3.6 / Backend 0.5.0 / Frontend 0.8.0 (운영 도메인 변경 · 네트워크 장비 식별 고도화)

- 도메인 변경: `itassets.ejudata.co.kr` → `it.ejudata.co.kr` (Agent 기본 URL, 설치 스크립트 `install.ps1`·`install-service.bat/ps1`, 릴리스 게시·재설치 스크립트, 진단 스크립트, 시스템 가이드, 배포 문서, 개발 프록시)
- Agent 0.3.6: 이미 설치된 Agent가 `agent.json`에 저장한 구 주소를 시작 시 신 주소로 자동 이전(호스트만 치환, `tray.json` 동시 갱신). 재설치 불필요. 자동 업데이트로 0.3.6을 받으면 적용됨
- Frontend: 시스템 가이드의 점검 명령·도메인 표기 갱신, **Agent 배포 화면에 "설치·재설치 방법"**(한 줄 설치 스크립트·0.3.6 자동 이전·보호 Agent 재설치 절차·-Force·무인 배포) 추가
- Agent 배포 › 등록된 Agent 버전: 변경내역은 한 줄 요약으로 표시하고 **[상세보기] 모달**에서 전체 내용·파일·SHA-256 확인, 업데이트 토큰으로 변경내역 수정(`PUT /api/v1/admin/agent-releases/{version}/notes`). 변경내역에 파일 경로를 입력하면 등록·수정 모두 거부(0.3.3~0.3.5에 경로가 저장된 사례 재발 방지), Flyway `V14`이 0.3.2·0.3.4·0.3.5의 경로 값을 실제 내용으로 보정
- Agent 0.3.7 / Backend 0.6.0 / Frontend 0.9.0 — **서브넷 ARP 스캔(필요할 때 실행)**: 네트워크 장비 › 서브넷 탭의 [지금 스캔]으로 관리자가 요청하면, 그 서브넷에 속한 온라인 Agent PC 1대가 하트비트로 작업을 받아 `SendARP`로 서브넷 전체에 ARP 요청을 보내고 응답한 장비(프린터·공유기 포함)의 IP·MAC·역방향 DNS 이름을 보고합니다. 상시 스캔 없음, 이 PC의 NIC가 속한 사설 대역(/22~/30)만 허용(서버가 다른 대역을 지시해도 Agent가 거부), 동시 32개·전체 4분 제한. Flyway `V15`(network_scan), `POST /api/v1/admin/network/subnets/scan`, `GET .../scans`, Agent `POST /api/v1/agents/network-scan`. 로컬 진단: `AssetFlow.Agent.exe --scan <CIDR>`. 하트비트 JSON 파서가 숫자가 아닌 id에서 예외를 던지던 문제도 방어 처리
- `install.ps1`: 설치 전 점검에 **실행 확인(EXEC_PROBE)** 추가 — 내려받은 Agent를 Program Files 안 임시 위치에서 `--selftest`로 한 번 실행해 Smart App Control·WDAC·AppLocker 차단을 설치 전에 감지하고, 차단이면 종료 코드 **8**로 중단(기존 설치 변경 없음). 그 밖의 시작 문제는 경고로만 기록. `-SkipExecProbe`로 생략 가능
- Backend 0.5.0 / Frontend 0.8.0 — 네트워크 장비 제조사·유형 식별 고도화(문서 29 A단계): IEEE OUI 전체 DB(약 59,000건, `backend/tools/build-oui.py`로 갱신) 내장, 제조사→유형 규칙(PRINTER·NETWORK·SERVER·CCTV·MOBILE·IOT·PC), 판별 근거·신뢰도(높음/보통/낮음) 표시, 관리자 유형 수정·일괄 지정·"자동으로 되돌리기", 규칙 저장(OUI/제조사)과 재판별, 임의 MAC·유형 미확인 집계. Flyway `V13`
- 서버 측 작업(코드 외): Nginx Proxy Manager에 `it.ejudata.co.kr` Proxy Host·TLS 인증서 추가. 구 도메인은 모든 Agent가 0.3.6으로 올라올 때까지 유지 권장

### 2026-11-25 — Agent 0.3.1 / Backend 0.4.1 / Frontend 0.7.1 (0.3.0 배포 보류·보완, 설치 전·후 점검)

- 0.3.0 배포 보류: 파일럿 PC가 업데이트 후 재접속하지 않아 릴리스 회수(분석: [삭제 방지 계획](docs/windows-agent-removal-protection-plan.md) §9)
- Agent 0.3.1: 보호를 외부 명령(`sc sdset`/`icacls`) 대신 Win32 API로 적용, 서버 통신 확인 뒤 서버 정책에 따라 적용·해제, 업데이트 기동 확인·자동 롤백, 설치 전 보안 점검(차단 시 기존 버전 유지)·설치 후 점검 서버 보고
- Backend 0.4.1: Flyway `V8` 설치 점검 기록, `POST /api/v1/agents/install-report`, 하트비트 `protection` 정책(`AGENT_REMOVAL_PROTECTION`, 기본 true), 차단·롤백·실패 업데이트 이력
- Frontend 0.7.1: 업데이트 이력 › 설치·업데이트 점검 기록, 자산 상세 점검 기록 카드, 시스템 가이드 설치 절차 갱신
- 설치 도구: 기존 Agent 확인 → 다운로드 → 설치 전 점검 → 기존 버전 삭제·재설치 순서, 보호 중 멈춘 Agent 복구 설치

### 2026-11-25 — Agent 0.3.0 / Backend 0.4.0 / Frontend 0.7.0 (Agent 제거 보호·승인 제거)

- Agent 0.3.0: 서비스 권한 잠금(SYSTEM만 중지·삭제·설정 변경, 관리자는 조회·시작만), 설치 폴더 읽기 전용, 승인 시 자기 제거, 오프라인 제거 코드 검증, 트레이 "프로그램 제거 안내"
- Backend 0.4.0: Flyway `V7` 제거 요청 대장, 하트비트로 승인 전달, 제거 완료 시 장치 토큰 폐기, 제거 코드 발급(장치 전용·최대 72시간)
- Frontend 0.7.0: 자산 상세 "Agent 제거 승인" 카드, 자산 점검 "Agent 제거 요청" 목록, 대시보드 승인 대기 건수, 시스템 가이드 설치·제거 안내 갱신
- 설치 도구: `install-service.bat`이 설치 직후 보호 적용·보호 중 Agent 덮어쓰기 거부, `uninstall-service.bat`은 제거 코드 입력/승인 요청 방식으로 변경

### 2026-11-23 — Frontend 0.6.0 (디자인 정적·동적 전수검사 조치)

- axe-core 위반 0(제목 단계·로그인 영역), 표 Tab 이동 개선·검색칸 포커스 표시, 영문 라벨 한국어화
- nginx gzip·해시 파일 장기 캐시(JS 전송 1.95MB → 447KB), 미사용 CSS 241개 선택자 제거(픽셀 변화 0)
- 1920px 메뉴 간격, 1024px 대시보드 지표 배치, 나란한 카드 윗선 정렬 — [24 전수검사](docs/24_디자인_정적동적_전수검사.md)

### 2026-11-23 — Frontend 0.5.1~0.5.3 (왼쪽 메뉴·표 간격·여백)

- 0.5.1: 접힌 메뉴의 로그아웃 글자 세로 쌓임, 모바일 메뉴 상단 카드 잘림 수정(실브라우저 확인)
- 0.5.2: 모든 표 기본 행 간격을 조밀 38px로(보통 48px 전환 가능), 두 줄 셀 맞춤, 디자인 가이드 반영
- 0.5.3: 화면 여백 축소(여백 단계 토큰), 제목 카드 93→69px, 표 높이를 행 수에 맞춤, Agent 배포 폼 한 줄 배치

### 2026-11-23 — Frontend 0.5.0 (CSS 통합·디자인 토큰)

- CSS 12개 → `frontend/styles/tokens.css`(디자인 토큰) + `frontend/styles/app.css`(화면). 효과 없는 선언 269개 제거, 색은 팔레트 토큰 75색만 참조, 글자 크기·모서리 단계 토큰
- 화면 제목 h1 정리, 0건 표 한 줄 안내 공통화, 상태 배지 `StatusBadge` 통일
- 모바일 로그인 버튼 글자 숨김(0.4.1) 등 운영 결함 수정 — [23 §8](docs/23_디자인_가이드_및_전수검사.md)

### 2026-11-23 — Frontend 0.4.1 (디자인 가이드·전수검사)

- 버튼 = 아이콘 + 표준 단어, 용도별 5종(주요·보조·위험·복구·이동) — `frontend/button-system.css`
- 결과 메시지 ✅/⚠️/⛔ 표시, 대시보드 문자 기호 → SVG 아이콘
- 글꼴 Pretendard 1종, 최소 11px, 명도 대비 보정(미달 492→8곳), 모서리 4/8px 정리
- 시스템 가이드에 살아 있는 디자인 가이드 견본, [23 디자인 가이드 및 전수검사](docs/23_디자인_가이드_및_전수검사.md)

### 2026-11-23 — Backend 0.3.0 / Frontend 0.4.0 (ITAM 기능 추가)

- 주변기기·USB 현황 화면(모니터 대장·노후 모니터, 키보드·마우스, USB 연결 기록, CSV)
- 자산 점검 화면: 폐기·분실 자산 통신 경보(FR-005), 중복 등록 의심(FR-004 탐지), 관리 기준정보 누락(AR-003)
- Agent 차단·해제(FR-016, Flyway `V6`): 장치 토큰 인증·재등록 거부
- 관리정보 필드 단위 변경 이력(AR-002)
- 실데이터 화면 디자인 검토 반영(표 열 순서, 하드웨어 탭 1단, 빈 점검 결과 압축, 요약 타일 가독성, 대시보드 정렬·연결률 색상)
- 기능추가 누적 기록·분석: [22 기능추가 이력 및 추가기능 검토](docs/22_기능추가_이력_및_추가기능_검토.md)

### 2026-11-23 — Agent 0.2.16 / Backend 0.2.4 (장치명 보완)

- Agent 0.2.16: 휴대기기의 "MTP USB 장치" 일반명 대신 모델명 사용, 무선 수신기 키보드·마우스를 "Logitech USB Receiver"처럼 제조사와 함께 표시
- Backend 0.2.4: 주변기기 식별 키를 모델·시리얼 기준으로 변경(이름 개선 시 가짜 연결/분리 이력 방지)

### 2026-11-23 — Agent 0.2.15 / Backend 0.2.3 (운영 실데이터 보정)

- Agent 0.2.15: USB 복합 장치 기능을 장치 트리 부모 기준으로 병합(삼성 휴대기기 1행), 키보드·마우스 이름·제조사를 USB 제품 정보로 보강, 시리얼 자리표시자·손상 문자·열거 실패 장치 처리
- Backend 0.2.3: Flyway `V5` — 0.2.14 보고분 초기화(다음 보고를 최초 수집으로 처리). CI: Backend Dockerfile jar 이름 고정 해소, Frontend 이미지 빌드의 QEMU 정지 해소

### 2026-11-23 — Agent 0.2.14 / Backend 0.2.2 / Frontend 0.3.2 (USB 장치 이력)

- Agent 0.2.14: SetupAPI로 USB 장치 현재·과거 연결 기록 수집(허브 제외, 복합 장치 병합, 저장장치·휴대기기·카메라 등 분류), 0.2.13 키보드 WQL 오류 수정(주변기기 미수집 원인), 수집 실패 사유를 서버로 보고
- Backend 0.2.2: Flyway `V4__asset_usb_device`, 장치별 누적 upsert(PC 기록 정리 후에도 보관), 새 USB 저장장치·휴대기기 관리 이력, `collection_errors`
- Frontend 0.3.2: 자산 상세 "USB 장치" 표, 수집 실패 알림

### 2026-11-23 — Agent 0.2.13 / Backend 0.2.1 / Frontend 0.3.1 (주변기기 수집)

- Agent 0.2.13: 모니터(`root\wmi` WmiMonitorID·BasicDisplayParams·ConnectionParams), 키보드(`Win32_Keyboard`), 마우스(`Win32_PointingDevice`) 수집. RDP·Hyper-V 가상 장치 제외, 한 장치의 HID 컬렉션 중복 제거, 실패 시 `null` 전송(서버는 기존 목록 유지). 키 입력·포인터 이동은 수집하지 않음. 0.2.12 변경분 포함
- Backend 0.2.1: Flyway `V3__asset_peripheral`, 인벤토리 `peripherals` 필드(최대 64건, 형식 검증 422), 계속 연결된 장치의 최초 확인 시각 유지, 연결·분리 시 관리 이력 `PERIPHERAL_CHANGED`, 자산 검색 API에 주변기기 장치명·시리얼 포함
- Frontend 0.3.1: 자산 상세(요약·하드웨어 탭)에 "주변기기" 표
- 검토·시험 결과: [21 주변기기 수집 검토·시험 보고서](docs/21_주변기기수집_검토시험보고서.md)

### 2026-10-23 — Agent 0.2.12 / Backend 0.2.0 / Frontend 0.3.0 (수정요청 1차 반영)

- 배포 상태: Backend·Frontend는 커밋 `79df064`로 운영 배포 완료. **Agent 0.2.12는 관리 화면에서 업로드 전까지 운영 PC에 미적용**(PC는 0.2.11)
- 2차 보완(AF-CR-2026-004, [20 추가수정요청서](docs/20_추가수정요청서.md)): 프록시 뒤 속도 제한 실 IP 키, 컴퓨터 계정 "미식별", 보안 로그 위조 방지, **Flyway 마이그레이션 전환**(`db/migration`), `pg_trgm` 탐지 인덱스, 검색 와일드카드 이스케이프, CI 테스트 게이트, Agent 장치 토큰 401 자동 복구, 백업 복구 리허설 기록

- 검토 문서(docs 07·13·15) 수정요청 반영 계획 [16 적용계획서](docs/16_수정요청_적용계획서.md), 추가 요구사항 [17 검토서](docs/17_추가요구사항_검토서.md), 조치 현황 [18 조치결과보고서](docs/18_조치결과보고서_1차.md)
- Backend: 릴리스 업로드 관리자 세션 필수·버전 불변(409)·PE 헤더 검증·업로드자 기록, 기본 비밀값 기동 차단, 로그인 세션 ID 재발급, CSV 수식 이스케이프, 입력 길이 검증(422), Actuator readiness(DB 포함), ShedLock, 점검 DB 상태 실측, 인덱스 4종, SW 절삭 플래그
- Agent 0.2.12: 장치 토큰 DPAPI 보호·등록 토큰 자동 삭제, `%ProgramData%\AssetFlow` 소유자·ACL 검증과 자가 복구, 트레이용 `tray.json` 분리, 로그온 사용자(`DOMAIN\user`) 수집, 메모리 미수집 시 null, 설치 스크립트 `icacls`, `scripts\fix-acl.ps1`
- 배포: CI `paths-ignore`·`environment: production`·`persist-credentials:false`, kustomize 단일 롤아웃, DB 백업 CronJob과 복구 절차, nginx 보안 헤더·속도 제한·본문 크기 제한, kubeconfig 600, 프런트 의존성 고정

### 2026-08-22 — 0.2.7

- 도메인/워크그룹, 장치 UUID, OS 빌드·아키텍처·설치일·최근 부팅 정보 수집
- CPU 코어, 논리 프로세서, TPM·Secure Boot 및 소프트웨어 설치일 수집
- 관리자 상세 화면의 시스템·보안 정보 확장
- GHCR 이미지와 k3s 2 Replica RollingUpdate 기반 무중단 배포 구성
- 운영형 Admin UI 패턴을 적용한 로그인·대시보드 개편

### 2026-08-22 — 0.2.6

- Agent 등록 및 하트비트에서 버전 변경을 감지해 업데이트 이력으로 저장
- Agent 운영 화면에 장비명, 이전/현재 버전, 변경 시각 표시
- 사용자 로그인 시 시스템 트레이 아이콘 실행, Agent 버전·PC 정보·관리 페이지 메뉴 제공
- Agent 운영 Mermaid에 서비스, 트레이, 자동 업데이트, 이력 저장 흐름 반영

### 2026-08-22 — 0.2.2

- 등록 토큰 앞뒤 공백 정규화 및 기본 토큰 설치 차단
- 저장된 설정보다 `ASSETFLOW_API_URL`, `ASSETFLOW_REGISTRATION_TOKEN` 환경변수를 우선 적용
- HTTP 401 등록 실패 시 설정 파일 위치와 복구 방법을 로그에 명시

### 2026-08-22 — 0.1.0

- 초기 모노레포와 Docker Compose 구축
- Vue 3 계획을 검토해 React 19 + Vite로 변경
- Spring Boot 수집/조회 API 및 PostgreSQL 스키마 추가
- .NET 8 Windows Service Agent와 설치 스크립트 추가
- Nginx 기반 단일 진입점과 반응형 관리자 대시보드 추가

운영 및 Nginx Proxy Manager 연결 방법은 [배포 문서](deploy/README.md)를 참고하십시오.
k3s·GHCR 기반 무중단 운영 구성은 [k3s 배포 문서](deploy/k3s/README.md)를 참고하십시오.
