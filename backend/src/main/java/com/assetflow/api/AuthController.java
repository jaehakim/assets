package com.assetflow.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.assetflow.service.AdminAccountService;
import org.springframework.web.bind.annotation.PutMapping;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
  private static final Logger security = LoggerFactory.getLogger("assetflow.security");
  private final AuthenticationManager manager;
  private final AdminAccountService accounts;

  public AuthController(AuthenticationConfiguration c, AdminAccountService accounts) throws Exception { manager = c.getAuthenticationManager(); this.accounts = accounts; }

  // CR-S08: 입력 길이 제한
  public record Login(@NotBlank @Size(max = 64) String username, @NotBlank @Size(max = 128) String password, @Size(max = 32) String otp) {}
  public record Code(@Size(max = 32) String code, @Size(max = 128) String password) {}
  public record PasswordChange(@NotBlank @Size(max = 128) String current, @NotBlank @Size(max = 128) String next) {}

  @PostMapping("/login")
  public ResponseEntity<?> login(@Valid @RequestBody Login x, HttpServletRequest req, HttpServletResponse res) {
    var existing = accounts.find(x.username());
    if (existing.isPresent() && existing.get().locked()) {
      security.warn("LOGIN_LOCKED user={} ip={}", safeLog(x.username()), req.getRemoteAddr());
      return ResponseEntity.status(401).body(Map.of("error", "로그인 시도가 반복되어 계정이 잠겼습니다. " + AdminAccountService.LOCK_MINUTES + "분 후 다시 시도하거나 다른 관리자에게 잠금 해제를 요청하세요."));
    }
    Authentication a;
    try {
      a = manager.authenticate(new UsernamePasswordAuthenticationToken(x.username(), x.password()));
    } catch (AuthenticationException e) {
      accounts.recordFailure(x.username());
      // CR-S17: 로그인 실패 보안 이벤트 (비밀번호 미기록)
      security.warn("LOGIN_FAILED user={} ip={}", safeLog(x.username()), req.getRemoteAddr()); // CR-A05: 로그 위조 방지
      return ResponseEntity.status(401).body(Map.of("error", "아이디 또는 비밀번호가 올바르지 않습니다."));
    }
    var account = accounts.find(a.getName()).orElseThrow();
    if (account.totpEnabled()) {
      if (x.otp() == null || x.otp().isBlank())
        return ResponseEntity.status(401).body(Map.of("error", "인증 앱의 6자리 코드를 입력하세요.", "otpRequired", true));
      if (!accounts.verifyLogin(account, x.otp())) {
        accounts.recordFailure(x.username());
        security.warn("LOGIN_OTP_FAILED user={} ip={}", safeLog(x.username()), req.getRemoteAddr());
        return ResponseEntity.status(401).body(Map.of("error", "인증 코드가 올바르지 않습니다.", "otpRequired", true));
      }
    }
    accounts.recordSuccess(account.id());
    // CR-008: 인증 성공 직후 세션 ID 재발급 (세션 고정 방지)
    if (req.getSession(false) != null) req.changeSessionId();
    SecurityContext c = SecurityContextHolder.createEmptyContext();
    c.setAuthentication(a);
    SecurityContextHolder.setContext(c);
    new HttpSessionSecurityContextRepository().saveContext(c, req, res);
    security.info("LOGIN_SUCCESS user={} ip={} otp={}", a.getName(), req.getRemoteAddr(), account.totpEnabled());
    // OTP 필수 계정이 아직 OTP를 설정하지 않았다면 세션을 '설정 대기' 상태로 제한한다(OtpSetupGuardFilter가 다른 API를 막는다).
    if (account.otpSetupPending()) {
      req.getSession().setAttribute(OtpSetupGuardFilter.PENDING, Boolean.TRUE);
      security.info("LOGIN_OTP_SETUP_REQUIRED user={} ip={}", a.getName(), req.getRemoteAddr());
      return ResponseEntity.ok(Map.of("username", a.getName(), "otpSetupRequired", true));
    }
    return ResponseEntity.ok(Map.of("username", a.getName()));
  }

  /** CR-A05: 사용자 입력에서 제어 문자(CR/LF 등)를 제거해 로그 라인 위조를 막는다. */
  static String safeLog(String value) {
    if (value == null) return "-";
    String cleaned = value.replaceAll("[\\p{Cntrl}]", "?");
    return cleaned.length() > 64 ? cleaned.substring(0, 64) + "…" : cleaned;
  }

  @GetMapping("/me")
  public ResponseEntity<?> me(Authentication a) {
    if (a == null) return ResponseEntity.status(401).build();
    var acc = accounts.find(a.getName());
    Map<String, Object> m = new LinkedHashMap<>(); m.put("username", a.getName());
    acc.ifPresent(x -> { m.put("displayName", x.displayName()); m.put("totpEnabled", x.totpEnabled()); m.put("recoveryRemaining", x.totpEnabled() ? accounts.recoveryRemaining(x.id()) : 0); m.put("otpSetupRequired", x.otpSetupPending()); });
    return ResponseEntity.ok(m);
  }

  // ---- 본인 보안 설정: OTP(Google Authenticator 등), 비밀번호 변경 ----
  @PostMapping("/totp/setup")
  public ResponseEntity<?> totpSetup(Authentication a) {
    var acc = accounts.find(a.getName()).orElseThrow();
    if (acc.totpEnabled()) return ResponseEntity.status(409).body(Map.of("error", "이미 OTP가 활성화되어 있습니다. 먼저 해제한 뒤 다시 설정하세요."));
    String secret = accounts.beginTotpSetup(acc.id());
    return ResponseEntity.ok(Map.of("secret", secret, "otpauthUri", accounts.otpauth(acc, secret)));
  }

  @PostMapping("/totp/enable")
  public ResponseEntity<?> totpEnable(@Valid @RequestBody Code x, Authentication a, HttpServletRequest req) {
    var acc = accounts.find(a.getName()).orElseThrow();
    try {
      List<String> codes = accounts.enableTotp(acc, x.code());
      var s = req.getSession(false); if (s != null) s.removeAttribute(OtpSetupGuardFilter.PENDING); // 설정 완료 → 제한 해제
      return ResponseEntity.ok(Map.of("recoveryCodes", codes));
    }
    catch (IllegalArgumentException | IllegalStateException e) { return ResponseEntity.badRequest().body(Map.of("error", e.getMessage())); }
  }

  /** 해제는 현재 비밀번호와 OTP(또는 복구 코드)를 모두 요구한다 — 탈취된 세션만으로 2차 인증을 끌 수 없게 한다. */
  @PostMapping("/totp/disable")
  public ResponseEntity<?> totpDisable(@Valid @RequestBody Code x, Authentication a) {
    var acc = accounts.find(a.getName()).orElseThrow();
    if (acc.otpRequired()) return ResponseEntity.status(409).body(Map.of("error", "OTP가 필수인 계정은 본인이 해제할 수 없습니다. 분실 시 다른 관리자가 OTP를 초기화하면 다음 로그인에서 다시 설정합니다."));
    try { manager.authenticate(new UsernamePasswordAuthenticationToken(a.getName(), x.password() == null ? "" : x.password())); }
    catch (AuthenticationException e) { return ResponseEntity.badRequest().body(Map.of("error", "비밀번호가 올바르지 않습니다.")); }
    if (acc.totpEnabled() && !accounts.verifyLogin(acc, x.code())) return ResponseEntity.badRequest().body(Map.of("error", "인증 코드가 올바르지 않습니다."));
    accounts.disableTotp(acc.id(), a.getName());
    return ResponseEntity.ok(Map.of("status", "disabled"));
  }

  @PutMapping("/password")
  public ResponseEntity<?> changePassword(@Valid @RequestBody PasswordChange x, Authentication a) {
    try { accounts.changeOwnPassword(accounts.find(a.getName()).orElseThrow(), x.current(), x.next()); return ResponseEntity.ok(Map.of("status", "changed")); }
    catch (IllegalArgumentException e) { return ResponseEntity.badRequest().body(Map.of("error", e.getMessage())); }
  }

  @PostMapping("/logout")
  public Map<String, String> logout(HttpServletRequest req, Authentication a) {
    var s = req.getSession(false);
    if (s != null) s.invalidate();
    SecurityContextHolder.clearContext();
    security.info("LOGOUT user={} ip={}", a == null ? "-" : a.getName(), req.getRemoteAddr());
    return Map.of("status", "ok");
  }
}
