-- IT 장비 대장: Agent를 설치할 수 없는 장비(서버·스토리지·네트워크·보안장비·프린터·UPS 등)를 공공기관 자산관리 양식에 맞춰 관리한다.
-- source: MANUAL(직접 등록) / CSV(가져오기) / DISCOVERY(네트워크 검색, 추후). asset(PC)과 분리해 기존 Agent 1:1 구조에 영향이 없다.
CREATE TABLE IF NOT EXISTS it_equipment(
  id BIGSERIAL PRIMARY KEY,
  asset_no VARCHAR(100) UNIQUE,
  name VARCHAR(255) NOT NULL,
  category VARCHAR(30) NOT NULL,
  subtype VARCHAR(100),
  manufacturer VARCHAR(255),
  model VARCHAR(255),
  serial_no VARCHAR(255),
  ip_address VARCHAR(64),
  mac_address VARCHAR(32),
  os_firmware VARCHAR(255),
  purpose VARCHAR(255),
  location VARCHAR(255),
  rack_position VARCHAR(100),
  department VARCHAR(255),
  manager VARCHAR(255),
  status VARCHAR(20) NOT NULL DEFAULT 'IN_USE',
  importance CHAR(1),
  acquired_at DATE,
  acquisition_cost NUMERIC(15,2),
  service_life_years INTEGER,
  vendor VARCHAR(255),
  maintenance_vendor VARCHAR(255),
  maintenance_start DATE,
  maintenance_end DATE,
  warranty_expires_at DATE,
  notes VARCHAR(2000),
  source VARCHAR(20) NOT NULL DEFAULT 'MANUAL',
  created_by VARCHAR(100),
  updated_by VARCHAR(100),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_it_equipment_category ON it_equipment(category);
CREATE INDEX IF NOT EXISTS idx_it_equipment_status ON it_equipment(status);
CREATE INDEX IF NOT EXISTS idx_it_equipment_serial ON it_equipment(lower(serial_no)) WHERE serial_no IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_it_equipment_ip ON it_equipment(ip_address) WHERE ip_address IS NOT NULL;
