-- 문서 29 A단계: 제조사·유형 판별 근거와 신뢰도, 관리자 보정, 조직 규칙.
-- type_score: 판별 근거 점수(수동 100 > 프린터 포트 80 > 관리자 규칙 70 > 제조사 규칙 30~40). 더 높은 점수만 기존 유형을 덮어쓴다.
ALTER TABLE network_device ADD COLUMN IF NOT EXISTS type_source VARCHAR(20) NOT NULL DEFAULT 'NONE';
ALTER TABLE network_device ADD COLUMN IF NOT EXISTS type_score SMALLINT NOT NULL DEFAULT 0;
ALTER TABLE network_device ADD COLUMN IF NOT EXISTS classified_locked BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE network_device ADD COLUMN IF NOT EXISTS classified_by VARCHAR(255);
ALTER TABLE network_device ADD COLUMN IF NOT EXISTS classified_at TIMESTAMPTZ;
-- 이미 프린터로 확정된 기존 행(프린터 포트 일치)은 높은 점수로 시작한다.
UPDATE network_device SET type_source='PRINTER_PORT', type_score=80 WHERE device_type='PRINTER' AND dev_key LIKE 'ip:%';
UPDATE network_device SET type_source='OUI', type_score=30 WHERE type_score=0 AND device_type NOT IN ('UNKNOWN');
CREATE TABLE IF NOT EXISTS network_device_rule(
  id BIGSERIAL PRIMARY KEY,
  match_kind VARCHAR(10) NOT NULL CHECK (match_kind IN ('OUI','VENDOR')),
  pattern VARCHAR(255) NOT NULL,
  device_type VARCHAR(20) NOT NULL,
  created_by VARCHAR(255),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE(match_kind, pattern)
);
