-- P0 네트워크 장비 수집(문서 28): Agent가 보고한 서브넷·이웃(ARP) 표·프린터를 모아 "발견된 장비"로 보관한다.
-- 능동 스캔은 하지 않는다. 발견 != 등록: 관리자가 승인하면 it_equipment(IT 장비 대장)로 승격한다.
CREATE TABLE IF NOT EXISTS network_subnet(
  id BIGSERIAL PRIMARY KEY,
  cidr VARCHAR(64) NOT NULL UNIQUE,
  gateway VARCHAR(64),
  first_seen_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  last_seen_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS network_subnet_agent(
  subnet_id BIGINT NOT NULL REFERENCES network_subnet(id) ON DELETE CASCADE,
  agent_id UUID NOT NULL REFERENCES agent(id) ON DELETE CASCADE,
  last_seen_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY(subnet_id, agent_id)
);
-- Agent PC 자신의 NIC MAC: 이 MAC이 이웃 표에 나타나면 "Agent 관리 중"으로 표시한다.
CREATE TABLE IF NOT EXISTS network_agent_nic(
  mac VARCHAR(12) PRIMARY KEY,
  agent_id UUID NOT NULL REFERENCES agent(id) ON DELETE CASCADE,
  ip VARCHAR(64),
  last_seen_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_network_agent_nic_agent ON network_agent_nic(agent_id);
-- dev_key: MAC(12자리 대문자 16진수)가 있으면 MAC, 없으면 'ip:<주소>'(MAC을 아직 모르는 네트워크 프린터)
CREATE TABLE IF NOT EXISTS network_device(
  id BIGSERIAL PRIMARY KEY,
  dev_key VARCHAR(80) NOT NULL UNIQUE,
  mac VARCHAR(12) UNIQUE,
  ip VARCHAR(64),
  hostname VARCHAR(255),
  vendor VARCHAR(255),
  device_type VARCHAR(20) NOT NULL DEFAULT 'UNKNOWN',
  subnet VARCHAR(64),
  discovered_by_agent UUID REFERENCES agent(id) ON DELETE SET NULL,
  first_seen_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  last_seen_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  status VARCHAR(20) NOT NULL DEFAULT 'DISCOVERED',
  equipment_id BIGINT REFERENCES it_equipment(id) ON DELETE SET NULL,
  registered_by VARCHAR(255),
  registered_at TIMESTAMPTZ,
  CONSTRAINT chk_network_device_status CHECK (status IN ('DISCOVERED','REGISTERED','IGNORED'))
);
CREATE INDEX IF NOT EXISTS idx_network_device_status ON network_device(status);
CREATE INDEX IF NOT EXISTS idx_network_device_subnet ON network_device(subnet);
CREATE TABLE IF NOT EXISTS network_device_ip_history(
  id BIGSERIAL PRIMARY KEY,
  dev_key VARCHAR(80) NOT NULL,
  old_ip VARCHAR(64),
  new_ip VARCHAR(64),
  changed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_network_device_ip_history ON network_device_ip_history(dev_key);
-- PC가 보고한 프린터(로컬·네트워크). 화면 노출은 P1 이후, 데이터는 지금부터 쌓는다.
CREATE TABLE IF NOT EXISTS asset_printer(
  id BIGSERIAL PRIMARY KEY,
  asset_id UUID NOT NULL REFERENCES asset(id) ON DELETE CASCADE,
  name VARCHAR(255) NOT NULL,
  driver VARCHAR(255),
  port VARCHAR(255),
  port_ip VARCHAR(64),
  shared BOOLEAN,
  is_network BOOLEAN,
  is_default BOOLEAN
);
CREATE INDEX IF NOT EXISTS idx_asset_printer_asset ON asset_printer(asset_id);
