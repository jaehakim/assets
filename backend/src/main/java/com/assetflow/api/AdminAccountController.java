package com.assetflow.api;

import com.assetflow.service.AdminAccountService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/** 관리자 계정 관리(관리자 세션 필수). 모든 변경은 보안 로그(assetflow.security)에 남는다. */
@RestController
@RequestMapping("/api/v1/admin/accounts")
public class AdminAccountController {
  private final AdminAccountService accounts;
  public AdminAccountController(AdminAccountService accounts) { this.accounts = accounts; }

  public record Create(@NotBlank @Size(max = 64) String username, @NotBlank @Size(max = 128) String password, @Size(max = 100) String displayName) {}
  public record Update(@Size(max = 100) String displayName, Boolean enabled, Boolean otpRequired) {}
  public record Reset(@NotBlank @Size(max = 128) String password) {}

  @GetMapping public List<Map<String, Object>> list() { return accounts.list(); }

  @PostMapping
  public ResponseEntity<?> create(@Valid @RequestBody Create x, Authentication a) { return run(() -> { accounts.create(x.username().trim(), x.password(), x.displayName(), a.getName()); return Map.of("status", "created"); }); }

  @PutMapping("/{id}")
  public ResponseEntity<?> update(@PathVariable long id, @Valid @RequestBody Update x, Authentication a) {
    if (x.enabled() != null && !x.enabled() && isSelf(id, a)) return ResponseEntity.status(409).body(Map.of("error", "본인 계정은 비활성화할 수 없습니다."));
    return run(() -> { accounts.update(id, x.displayName(), x.enabled(), a.getName()); if (x.otpRequired() != null) accounts.setOtpRequired(id, x.otpRequired(), a.getName()); return Map.of("status", "updated"); });
  }

  @PostMapping("/{id}/reset-password")
  public ResponseEntity<?> reset(@PathVariable long id, @Valid @RequestBody Reset x, Authentication a) { return run(() -> { accounts.resetPassword(id, x.password(), a.getName()); return Map.of("status", "reset"); }); }

  @PostMapping("/{id}/unlock")
  public ResponseEntity<?> unlock(@PathVariable long id, Authentication a) { return run(() -> { accounts.unlock(id, a.getName()); return Map.of("status", "unlocked"); }); }

  /** 다른 관리자의 OTP를 초기화(분실 복구). 본인 OTP 해제는 /auth/totp/disable(비밀번호+코드 필요)을 쓴다. */
  @PostMapping("/{id}/totp-reset")
  public ResponseEntity<?> totpReset(@PathVariable long id, Authentication a) {
    if (isSelf(id, a)) return ResponseEntity.status(409).body(Map.of("error", "본인 OTP는 '내 보안'에서 비밀번호와 인증 코드를 입력해 해제하세요."));
    return run(() -> { accounts.disableTotp(id, a.getName()); return Map.of("status", "reset"); });
  }

  @DeleteMapping("/{id}")
  public ResponseEntity<?> delete(@PathVariable long id, Authentication a) { return run(() -> { accounts.delete(id, a.getName()); return Map.of("status", "deleted"); }); }

  private boolean isSelf(long id, Authentication a) { return accounts.findById(id).map(x -> x.username().equalsIgnoreCase(a.getName())).orElse(false); }

  private ResponseEntity<?> run(java.util.function.Supplier<Object> f) {
    try { return ResponseEntity.ok(f.get()); }
    catch (IllegalArgumentException e) { return ResponseEntity.badRequest().body(Map.of("error", e.getMessage())); }
    catch (IllegalStateException e) { return ResponseEntity.status(409).body(Map.of("error", e.getMessage())); }
    catch (NoSuchElementException e) { return ResponseEntity.status(404).body(Map.of("error", e.getMessage())); }
  }
}
