-- 0.3.2~0.3.5 릴리스는 게시 스크립트의 curl 파일 참조 오류로 변경내역 대신 파일 경로(예: C:\...\notes.txt)가 저장되었다.
-- 경로로 보이는 한 줄 값만, 실제 변경 내용(저장소 이력 기준)으로 바로잡는다. 그 외 값·그 밖의 버전은 건드리지 않는다.
-- 이후에는 Agent 배포 화면의 "상세보기 > 변경내역 수정"으로 고칠 수 있다.
UPDATE agent_release SET release_notes='슬림 빌드(실행 파일 약 69MB → 42MB), 설치 전 자가 진단(--selftest), PowerShell 한 줄 설치 스크립트(install.ps1) 도입'
 WHERE version='0.3.2' AND release_notes !~ '[\r\n]' AND release_notes ~* '^([a-z]:[\\/]|\\\\).*|^[<@]?[^[:space:]]+\.(txt|md)$';
UPDATE agent_release SET release_notes='자동 업데이트가 항상 이전 버전으로 복원되던 문제 수정(시작 확인 파일 끝에 줄바꿈 추가), 자가 진단에 업데이트 확인 단계 추가'
 WHERE version='0.3.4' AND release_notes !~ '[\r\n]' AND release_notes ~* '^([a-z]:[\\/]|\\\\).*|^[<@]?[^[:space:]]+\.(txt|md)$';
UPDATE agent_release SET release_notes='네트워크 수집 추가: 활성 NIC(IP·서브넷·게이트웨이)·이웃(ARP) 표·설치된 프린터를 서버에 보고(수동 수집, 패킷 송신 없음)'
 WHERE version='0.3.5' AND release_notes !~ '[\r\n]' AND release_notes ~* '^([a-z]:[\\/]|\\\\).*|^[<@]?[^[:space:]]+\.(txt|md)$';
