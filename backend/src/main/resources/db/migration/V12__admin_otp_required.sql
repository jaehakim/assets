-- 관리자 계정 생성 시 첫 로그인에서 Google OTP(2단계 인증) 설정을 강제한다.
-- 새로 만드는 계정은 TRUE. 기존 계정은 FALSE(배포·자동화에 쓰는 계정이 막히지 않도록)이며 관리자가 계정별로 켤 수 있다.
ALTER TABLE admin_account ADD COLUMN IF NOT EXISTS otp_required BOOLEAN NOT NULL DEFAULT FALSE;
