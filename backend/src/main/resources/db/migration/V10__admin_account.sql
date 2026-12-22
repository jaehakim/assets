-- 관리자 계정(여러 명) + 사이트별 TOTP(Google Authenticator 호환). 비밀키는 AES-GCM으로 암호화해 저장하고 복구 코드는 해시만 저장한다.
CREATE TABLE IF NOT EXISTS admin_account(
  id BIGSERIAL PRIMARY KEY,
  username VARCHAR(64) NOT NULL,
  display_name VARCHAR(100),
  password_hash VARCHAR(255) NOT NULL,
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  totp_secret_enc VARCHAR(255),
  totp_enabled BOOLEAN NOT NULL DEFAULT FALSE,
  last_totp_step BIGINT NOT NULL DEFAULT 0,
  failed_count INTEGER NOT NULL DEFAULT 0,
  locked_until TIMESTAMPTZ,
  last_login_at TIMESTAMPTZ,
  created_by VARCHAR(64),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_admin_account_username ON admin_account(lower(username));
CREATE TABLE IF NOT EXISTS admin_recovery_code(
  id BIGSERIAL PRIMARY KEY,
  account_id BIGINT NOT NULL REFERENCES admin_account(id) ON DELETE CASCADE,
  code_hash CHAR(64) NOT NULL,
  used_at TIMESTAMPTZ,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_admin_recovery_account ON admin_recovery_code(account_id);
