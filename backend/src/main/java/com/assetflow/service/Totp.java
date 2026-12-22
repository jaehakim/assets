package com.assetflow.service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;

/** RFC 6238 TOTP(HMAC-SHA1, 30초, 6자리) — Google Authenticator·Microsoft Authenticator·Authy 호환. 외부 라이브러리 없음. */
public final class Totp {
  private Totp() {}
  public static final int STEP_SECONDS = 30, DIGITS = 6;
  private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
  private static final SecureRandom RANDOM = new SecureRandom();

  public static String newSecret() { byte[] b = new byte[20]; RANDOM.nextBytes(b); return base32(b); }

  public static String base32(byte[] data) {
    StringBuilder out = new StringBuilder(); int buffer = 0, bits = 0;
    for (byte x : data) { buffer = (buffer << 8) | (x & 0xff); bits += 8; while (bits >= 5) { out.append(ALPHABET.charAt((buffer >> (bits - 5)) & 31)); bits -= 5; } }
    if (bits > 0) out.append(ALPHABET.charAt((buffer << (5 - bits)) & 31));
    return out.toString();
  }

  public static byte[] decodeBase32(String s) {
    String v = s.replace(" ", "").replace("-", "").replace("=", "").toUpperCase();
    ByteBuffer out = ByteBuffer.allocate(v.length() * 5 / 8 + 1); int buffer = 0, bits = 0;
    for (char c : v.toCharArray()) { int i = ALPHABET.indexOf(c); if (i < 0) throw new IllegalArgumentException("Base32 문자가 아닙니다."); buffer = (buffer << 5) | i; bits += 5; if (bits >= 8) { out.put((byte) ((buffer >> (bits - 8)) & 0xff)); bits -= 8; } }
    byte[] r = new byte[out.position()]; out.flip(); out.get(r); return r;
  }

  public static String code(String secret, long step) {
    try {
      Mac mac = Mac.getInstance("HmacSHA1"); mac.init(new SecretKeySpec(decodeBase32(secret), "HmacSHA1"));
      byte[] h = mac.doFinal(ByteBuffer.allocate(8).putLong(step).array());
      int o = h[h.length - 1] & 0x0f;
      int bin = ((h[o] & 0x7f) << 24) | ((h[o + 1] & 0xff) << 16) | ((h[o + 2] & 0xff) << 8) | (h[o + 3] & 0xff);
      return String.format("%0" + DIGITS + "d", bin % 1_000_000);
    } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
  }

  public static long currentStep(long epochMillis) { return epochMillis / 1000 / STEP_SECONDS; }

  /** 허용 오차 ±window 스텝에서 일치하는 스텝을 돌려준다(없으면 -1). 상수 시간 비교. */
  public static long match(String secret, String input, long nowStep, int window) {
    if (input == null || !input.matches("\\d{6}")) return -1;
    long found = -1;
    for (long s = nowStep - window; s <= nowStep + window; s++) if (constantEquals(code(secret, s), input)) found = s;
    return found;
  }

  static boolean constantEquals(String a, String b) {
    if (a.length() != b.length()) return false; int r = 0; for (int i = 0; i < a.length(); i++) r |= a.charAt(i) ^ b.charAt(i); return r == 0;
  }

  public static String otpauthUri(String issuer, String account, String secret) {
    String label = enc(issuer) + ":" + enc(account);
    return "otpauth://totp/" + label + "?secret=" + secret + "&issuer=" + enc(issuer) + "&algorithm=SHA1&digits=" + DIGITS + "&period=" + STEP_SECONDS;
  }
  private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20"); }
}
