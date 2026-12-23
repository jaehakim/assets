-- 필요할 때 실행하는 서브넷 ARP 스캔(문서 30). 관리자가 요청하면 그 서브넷에 속한 온라인 Agent 1대가 하트비트로 작업을 받아 수행하고 결과를 보고한다.
-- 상시 스캔은 하지 않는다. PENDING/RUNNING 이 20분을 넘기면 EXPIRED 로 정리한다.
CREATE TABLE IF NOT EXISTS network_scan(
  id BIGSERIAL PRIMARY KEY,
  cidr VARCHAR(64) NOT NULL,
  status VARCHAR(10) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','RUNNING','DONE','FAILED','EXPIRED')),
  requested_by VARCHAR(255),
  requested_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  agent_id UUID REFERENCES agent(id) ON DELETE SET NULL,
  started_at TIMESTAMPTZ,
  finished_at TIMESTAMPTZ,
  found_count INTEGER,
  new_count INTEGER,
  error VARCHAR(300)
);
CREATE INDEX IF NOT EXISTS idx_network_scan_cidr ON network_scan(cidr, status);
CREATE INDEX IF NOT EXISTS idx_network_scan_requested ON network_scan(requested_at DESC);
