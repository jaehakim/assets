package com.assetflow.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.regex.Pattern;

/** 관리자 계정 저장소 + 인증 정책(잠금·OTP·복구 코드). 기동 시 계정이 하나도 없으면 환경변수 관리자를 최초 계정으로 만든다. */
@Service
public class AdminAccountService implements UserDetailsService, ApplicationRunner {
  private static final Logger security = LoggerFactory.getLogger("assetflow.security");
  public static final int MAX_FAILURES = 5, LOCK_MINUTES = 15, RECOVERY_CODES = 10;
  static final Pattern USERNAME = Pattern.compile("^[A-Za-z0-9._-]{3,32}$");
  private static final String RC_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

  public record Account(long id, String username, String displayName, String passwordHash, boolean enabled, String totpSecretEnc,
      boolean totpEnabled, long lastTotpStep, boolean locked, boolean otpRequired) {
    /** 첫 로그인에서 OTP 설정을 끝내야 하는 상태(필수인데 아직 켜지 않음). */
    public boolean otpSetupPending() { return otpRequired && !totpEnabled; }
  }

  private final JdbcTemplate db; private final PasswordEncoder encoder; private final TotpCrypto crypto;
  private final String seedUser, seedPassword; private final SecureRandom random = new SecureRandom();

  public AdminAccountService(JdbcTemplate db, PasswordEncoder encoder, TotpCrypto crypto,
      @Value("${assetflow.admin-username}") String seedUser, @Value("${assetflow.admin-password}") String seedPassword) {
    this.db = db; this.encoder = encoder; this.crypto = crypto; this.seedUser = seedUser; this.seedPassword = seedPassword;
  }

  @Override public void run(ApplicationArguments args) {
    Integer n = db.queryForObject("SELECT count(*) FROM admin_account", Integer.class);
    if (n != null && n == 0) {
      db.update("INSERT INTO admin_account(username,display_name,password_hash,created_by) VALUES(?,?,?,?)", seedUser, "최초 관리자", encoder.encode(seedPassword), "system");
      security.info("ADMIN_ACCOUNT_SEEDED user={}", AuthSafe.log(seedUser));
    }
  }

  // ---- 조회 ----
  private static Account map(java.sql.ResultSet r) throws java.sql.SQLException {
    java.sql.Timestamp lock = r.getTimestamp("locked_until");
    return new Account(r.getLong("id"), r.getString("username"), r.getString("display_name"), r.getString("password_hash"), r.getBoolean("enabled"),
        r.getString("totp_secret_enc"), r.getBoolean("totp_enabled"), r.getLong("last_totp_step"), lock != null && lock.getTime() > System.currentTimeMillis(), r.getBoolean("otp_required"));
  }
  public Optional<Account> find(String username) {
    if (username == null) return Optional.empty();
    return db.query("SELECT * FROM admin_account WHERE lower(username)=lower(?)", (rs, i) -> map(rs), username).stream().findFirst();
  }
  public Optional<Account> findById(long id) { return db.query("SELECT * FROM admin_account WHERE id=?", (rs, i) -> map(rs), id).stream().findFirst(); }

  @Override public UserDetails loadUserByUsername(String username) {
    Account a = find(username).orElseThrow(() -> new UsernameNotFoundException("not found"));
    return User.withUsername(a.username()).password(a.passwordHash()).authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))
        .disabled(!a.enabled()).accountLocked(a.locked()).build();
  }

  public List<Map<String, Object>> list() {
    return db.queryForList("SELECT id,username,display_name,enabled,totp_enabled,otp_required,(locked_until IS NOT NULL AND locked_until>now()) AS locked,failed_count,last_login_at,created_by,created_at FROM admin_account ORDER BY id");
  }
  public int enabledCount() { Integer n = db.queryForObject("SELECT count(*) FROM admin_account WHERE enabled", Integer.class); return n == null ? 0 : n; }

  // ---- 정책 ----
  public static String passwordProblem(String username, String password) {
    if (password == null || password.length() < 12) return "비밀번호는 12자 이상이어야 합니다.";
    if (password.length() > 128) return "비밀번호는 128자 이하여야 합니다.";
    int classes = 0; if (password.matches(".*[a-z].*")) classes++; if (password.matches(".*[A-Z].*")) classes++; if (password.matches(".*\\d.*")) classes++; if (password.matches(".*[^A-Za-z0-9].*")) classes++;
    if (classes < 3) return "영문 대문자·소문자·숫자·특수문자 중 3가지 이상을 포함해야 합니다.";
    if (username != null && password.toLowerCase().contains(username.toLowerCase())) return "비밀번호에 아이디를 포함할 수 없습니다.";
    return null;
  }

  // ---- 계정 관리 ----
  public long create(String username, String password, String displayName, String by) {
    if (username == null || !USERNAME.matcher(username).matches()) throw new IllegalArgumentException("아이디는 영문·숫자·._- 3~32자여야 합니다.");
    String p = passwordProblem(username, password); if (p != null) throw new IllegalArgumentException(p);
    if (find(username).isPresent()) throw new IllegalStateException("이미 사용 중인 아이디입니다.");
    Long id = db.queryForObject("INSERT INTO admin_account(username,display_name,password_hash,created_by,otp_required) VALUES(?,?,?,?,TRUE) RETURNING id", Long.class,
        username, blank(displayName), encoder.encode(password), by);
    security.info("ADMIN_ACCOUNT_CREATED user={} by={}", AuthSafe.log(username), AuthSafe.log(by));
    return id;
  }
  public void update(long id, String displayName, Boolean enabled, String by) {
    Account a = findById(id).orElseThrow(() -> new NoSuchElementException("계정을 찾을 수 없습니다."));
    if (enabled != null && !enabled && a.enabled() && enabledCount() <= 1) throw new IllegalStateException("마지막 활성 관리자는 비활성화할 수 없습니다.");
    db.update("UPDATE admin_account SET display_name=COALESCE(?,display_name),enabled=COALESCE(?,enabled),updated_at=now() WHERE id=?", blank(displayName), enabled, id);
    security.info("ADMIN_ACCOUNT_UPDATED user={} enabled={} by={}", AuthSafe.log(a.username()), enabled, AuthSafe.log(by));
  }
  /** 새 계정은 항상 필수. 기존 계정에 대해 관리자가 켜거나 끌 수 있다(끄면 이후 로그인부터 선택 사항). */
  public void setOtpRequired(long id, boolean required, String by) {
    Account a = findById(id).orElseThrow(() -> new NoSuchElementException("계정을 찾을 수 없습니다."));
    db.update("UPDATE admin_account SET otp_required=?,updated_at=now() WHERE id=?", required, id);
    security.info("ADMIN_OTP_REQUIRED user={} required={} by={}", AuthSafe.log(a.username()), required, AuthSafe.log(by));
  }
  public void resetPassword(long id, String password, String by) {
    Account a = findById(id).orElseThrow(() -> new NoSuchElementException("계정을 찾을 수 없습니다."));
    String p = passwordProblem(a.username(), password); if (p != null) throw new IllegalArgumentException(p);
    db.update("UPDATE admin_account SET password_hash=?,failed_count=0,locked_until=NULL,updated_at=now() WHERE id=?", encoder.encode(password), id);
    security.info("ADMIN_PASSWORD_RESET user={} by={}", AuthSafe.log(a.username()), AuthSafe.log(by));
  }
  public void changeOwnPassword(Account a, String current, String next) {
    if (!encoder.matches(current == null ? "" : current, a.passwordHash())) throw new IllegalArgumentException("현재 비밀번호가 올바르지 않습니다.");
    resetPassword(a.id(), next, a.username());
  }
  public void unlock(long id, String by) { db.update("UPDATE admin_account SET failed_count=0,locked_until=NULL WHERE id=?", id); security.info("ADMIN_UNLOCK id={} by={}", id, AuthSafe.log(by)); }
  public void delete(long id, String selfUsername) {
    Account a = findById(id).orElseThrow(() -> new NoSuchElementException("계정을 찾을 수 없습니다."));
    if (a.username().equalsIgnoreCase(selfUsername)) throw new IllegalStateException("본인 계정은 삭제할 수 없습니다.");
    if (a.enabled() && enabledCount() <= 1) throw new IllegalStateException("마지막 활성 관리자는 삭제할 수 없습니다.");
    db.update("DELETE FROM admin_account WHERE id=?", id);
    security.info("ADMIN_ACCOUNT_DELETED user={} by={}", AuthSafe.log(a.username()), AuthSafe.log(selfUsername));
  }

  // ---- 로그인 실패·성공 ----
  public void recordFailure(String username) {
    db.update("UPDATE admin_account SET failed_count=CASE WHEN failed_count+1>=? THEN 0 ELSE failed_count+1 END, locked_until=CASE WHEN failed_count+1>=? THEN now()+make_interval(mins=>?) ELSE locked_until END WHERE lower(username)=lower(?)",
        MAX_FAILURES, MAX_FAILURES, LOCK_MINUTES, username);
  }
  public void recordSuccess(long id) { db.update("UPDATE admin_account SET failed_count=0,locked_until=NULL,last_login_at=now() WHERE id=?", id); }

  // ---- TOTP ----
  /** 설정 시작: 새 비밀키를 (아직 비활성 상태로) 저장하고 평문을 돌려준다. */
  public String beginTotpSetup(long id) {
    String secret = Totp.newSecret();
    db.update("UPDATE admin_account SET totp_secret_enc=?,totp_enabled=FALSE,last_totp_step=0,updated_at=now() WHERE id=?", crypto.encrypt(secret), id);
    return secret;
  }
  /** 코드 확인 후 활성화하고 복구 코드(평문, 이번 한 번만 표시)를 돌려준다. */
  public List<String> enableTotp(Account a, String code) {
    if (a.totpSecretEnc() == null) throw new IllegalStateException("먼저 OTP 설정을 시작하세요.");
    long step = Totp.match(crypto.decrypt(a.totpSecretEnc()), clean(code), Totp.currentStep(System.currentTimeMillis()), 1);
    if (step < 0) throw new IllegalArgumentException("인증 코드가 올바르지 않습니다. 앱의 현재 6자리 코드를 입력하세요.");
    db.update("UPDATE admin_account SET totp_enabled=TRUE,last_totp_step=?,updated_at=now() WHERE id=?", step, a.id());
    List<String> codes = new ArrayList<>(); db.update("DELETE FROM admin_recovery_code WHERE account_id=?", a.id());
    for (int i = 0; i < RECOVERY_CODES; i++) { String c = recoveryCode(); codes.add(c); db.update("INSERT INTO admin_recovery_code(account_id,code_hash) VALUES(?,?)", a.id(), sha256(normRecovery(c))); }
    security.info("TOTP_ENABLED user={}", AuthSafe.log(a.username()));
    return codes;
  }
  public void disableTotp(long id, String by) {
    db.update("UPDATE admin_account SET totp_enabled=FALSE,totp_secret_enc=NULL,last_totp_step=0,updated_at=now() WHERE id=?", id);
    db.update("DELETE FROM admin_recovery_code WHERE account_id=?", id);
    security.info("TOTP_DISABLED id={} by={}", id, AuthSafe.log(by));
  }
  public int recoveryRemaining(long id) { Integer n = db.queryForObject("SELECT count(*) FROM admin_recovery_code WHERE account_id=? AND used_at IS NULL", Integer.class, id); return n == null ? 0 : n; }
  public String otpauth(Account a, String secret) { return Totp.otpauthUri("EJU IT Assets", a.username(), secret); }

  /** 로그인 시 OTP 또는 복구 코드 검증. 같은 TOTP 스텝 재사용(재전송 공격)과 사용된 복구 코드는 거부한다. */
  public boolean verifyLogin(Account a, String input) {
    String in = clean(input);
    if (in.matches("\\d{6}")) {
      if (a.totpSecretEnc() == null) return false;
      long step = Totp.match(crypto.decrypt(a.totpSecretEnc()), in, Totp.currentStep(System.currentTimeMillis()), 1);
      if (step < 0) return false;
      return db.update("UPDATE admin_account SET last_totp_step=? WHERE id=? AND last_totp_step<?", step, a.id(), step) == 1;
    }
    String norm = normRecovery(input);
    if (norm.length() == 10) {
      boolean ok = db.update("UPDATE admin_recovery_code SET used_at=now() WHERE id=(SELECT id FROM admin_recovery_code WHERE account_id=? AND code_hash=? AND used_at IS NULL LIMIT 1)", a.id(), sha256(norm)) == 1;
      if (ok) security.warn("RECOVERY_CODE_USED user={} remaining={}", AuthSafe.log(a.username()), recoveryRemaining(a.id()));
      return ok;
    }
    return false;
  }

  private String recoveryCode() { StringBuilder s = new StringBuilder(); for (int i = 0; i < 10; i++) { if (i == 5) s.append('-'); s.append(RC_ALPHABET.charAt(random.nextInt(RC_ALPHABET.length()))); } return s.toString(); }
  private static String normRecovery(String s) { return s == null ? "" : s.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT); }
  private static String clean(String s) { return s == null ? "" : s.replaceAll("\\s", ""); }
  private static String blank(String s) { return s == null || s.isBlank() ? null : s.trim(); }
  static String sha256(String s) {
    try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))); } catch (Exception e) { throw new IllegalStateException(e); }
  }
}
