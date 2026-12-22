package com.assetflow.service;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import java.util.List;
import java.util.NoSuchElementException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TotpTest {
  // RFC 6238 부록 B: 비밀키 "12345678901234567890", T=59초 → 8자리 94287082 → 6자리 287082
  static final String RFC_SECRET = Totp.base32("12345678901234567890".getBytes());

  @Test void matchesRfc6238Vectors() {
    assertEquals("287082", Totp.code(RFC_SECRET, 59 / 30));
    assertEquals("081804", Totp.code(RFC_SECRET, 1111111109L / 30));
    assertEquals("050471", Totp.code(RFC_SECRET, 1111111111L / 30));
    assertEquals("005924", Totp.code(RFC_SECRET, 1234567890L / 30));
  }

  @Test void base32RoundTripAndSecretShape() {
    String s = Totp.newSecret();
    assertEquals(32, s.length());
    assertTrue(s.matches("[A-Z2-7]{32}"));
    assertArrayEquals("12345678901234567890".getBytes(), Totp.decodeBase32(RFC_SECRET));
    assertThrows(IllegalArgumentException.class, () -> Totp.decodeBase32("abc1"));
  }

  @Test void windowAllowsOneStepDriftOnly() {
    long now = 1000;
    String prev = Totp.code(RFC_SECRET, now - 1), next = Totp.code(RFC_SECRET, now + 1), far = Totp.code(RFC_SECRET, now + 2);
    assertEquals(now - 1, Totp.match(RFC_SECRET, prev, now, 1));
    assertEquals(now + 1, Totp.match(RFC_SECRET, next, now, 1));
    assertEquals(-1, Totp.match(RFC_SECRET, far, now, 1));
    assertEquals(-1, Totp.match(RFC_SECRET, "12345", now, 1));
    assertEquals(-1, Totp.match(RFC_SECRET, "abcdef", now, 1));
  }

  @Test void otpauthUriIsEncodedForAuthenticatorApps() {
    String u = Totp.otpauthUri("EJU IT Assets", "kim@x", "ABCDEF");
    assertEquals("otpauth://totp/EJU%20IT%20Assets:kim%40x?secret=ABCDEF&issuer=EJU%20IT%20Assets&algorithm=SHA1&digits=6&period=30", u);
  }

  @Test void secretEncryptionRoundTripsAndIsRandomised() {
    var c = new TotpCrypto("", "update-token-update-token-update-token");
    String a = c.encrypt("JBSWY3DPEHPK3PXP"), b = c.encrypt("JBSWY3DPEHPK3PXP");
    assertNotEquals(a, b);
    assertFalse(a.contains("JBSWY3DP"));
    assertEquals("JBSWY3DPEHPK3PXP", c.decrypt(a));
    assertThrows(IllegalStateException.class, () -> new TotpCrypto("other-key", "x").decrypt(a), "키가 다르면 복호화 불가");
    String tampered = a.substring(0, a.length() - 4) + "AAAA";
    assertThrows(IllegalStateException.class, () -> c.decrypt(tampered), "변조 탐지(GCM)");
  }

  @Test void passwordPolicy() {
    assertNotNull(AdminAccountService.passwordProblem("kim", "short1A!"));
    assertNotNull(AdminAccountService.passwordProblem("kim", "alllowercaseletters"));
    assertNotNull(AdminAccountService.passwordProblem("kim", "Contains-kim-inside1"));
    assertNull(AdminAccountService.passwordProblem("kim", "Correct-Horse-9-Battery"));
  }

  private AdminAccountService service(JdbcTemplate db) {
    return new AdminAccountService(db, PasswordEncoderFactories.createDelegatingPasswordEncoder(), new TotpCrypto("", "u"), "admin", "seed");
  }

  @Test @SuppressWarnings("unchecked") void lastEnabledAdminCannotBeDisabledOrDeleted() {
    JdbcTemplate db = mock(JdbcTemplate.class);
    var acc = new AdminAccountService.Account(7, "boss", null, "h", true, null, false, 0, false, false);
    when(db.query(startsWith("SELECT * FROM admin_account WHERE id=?"), any(RowMapper.class), eq(7L))).thenReturn(List.of(acc));
    when(db.queryForObject(startsWith("SELECT count(*) FROM admin_account WHERE enabled"), eq(Integer.class))).thenReturn(1);
    var s = service(db);
    assertTrue(assertThrows(IllegalStateException.class, () -> s.update(7, null, false, "x")).getMessage().contains("마지막"));
    assertTrue(assertThrows(IllegalStateException.class, () -> s.delete(7, "someoneelse")).getMessage().contains("마지막"));
    assertTrue(assertThrows(IllegalStateException.class, () -> s.delete(7, "BOSS")).getMessage().contains("본인"), "본인 삭제 금지(대소문자 무시)");
  }

  @Test void createValidatesUsernameAndPassword() {
    var s = service(mock(JdbcTemplate.class));
    assertThrows(IllegalArgumentException.class, () -> s.create("a b", "Correct-Horse-9-Battery", null, "x"));
    assertThrows(IllegalArgumentException.class, () -> s.create("ok.user", "weak", null, "x"));
  }

  @Test @SuppressWarnings("unchecked") void unknownAccountThrows() {
    JdbcTemplate db = mock(JdbcTemplate.class);
    when(db.query(anyString(), any(RowMapper.class), anyLong())).thenReturn(List.of());
    assertThrows(NoSuchElementException.class, () -> service(db).resetPassword(99, "Correct-Horse-9-Battery", "x"));
  }

  @Test @SuppressWarnings("unchecked") void newAccountsRequireOtpSetupOnFirstLogin() {
    JdbcTemplate db = mock(JdbcTemplate.class);
    when(db.query(startsWith("SELECT * FROM admin_account WHERE lower(username)"), any(RowMapper.class), anyString())).thenReturn(List.of());
    when(db.queryForObject(startsWith("INSERT INTO admin_account"), eq(Long.class), any(Object[].class))).thenReturn(5L);
    service(db).create("newadmin", "Str0ng-Passw0rd!x", "신규", "admin");
    var sql = org.mockito.ArgumentCaptor.forClass(String.class);
    verify(db).queryForObject(sql.capture(), eq(Long.class), any(Object[].class));
    assertTrue(sql.getValue().contains("otp_required") && sql.getValue().contains("TRUE"), "새 계정은 OTP 필수로 생성");
  }

  @Test void otpSetupPendingOnlyWhenRequiredAndNotYetEnabled() {
    assertTrue(new AdminAccountService.Account(1, "a", null, "h", true, null, false, 0, false, true).otpSetupPending());
    assertFalse(new AdminAccountService.Account(1, "a", null, "h", true, "x", true, 0, false, true).otpSetupPending(), "이미 설정함");
    assertFalse(new AdminAccountService.Account(1, "a", null, "h", true, null, false, 0, false, false).otpSetupPending(), "필수 아님(기존 계정)");
  }
}
