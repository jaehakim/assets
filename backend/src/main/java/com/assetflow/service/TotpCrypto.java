package com.assetflow.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/** TOTP 비밀키 암호화(AES-256-GCM). 키는 TOTP_ENC_KEY, 없으면 AGENT_UPDATE_TOKEN에서 파생한다(DB가 유출돼도 비밀키는 복호화 불가). */
@Component
public class TotpCrypto {
  private final SecretKeySpec key;
  private final SecureRandom random = new SecureRandom();
  public TotpCrypto(@Value("${assetflow.totp-key:}") String totpKey, @Value("${assetflow.update-token}") String fallback) {
    try {
      String material = (totpKey == null || totpKey.isBlank()) ? fallback : totpKey;
      key = new SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(("assetflow-totp-v1:" + material).getBytes(StandardCharsets.UTF_8)), "AES");
    } catch (Exception e) { throw new IllegalStateException(e); }
  }
  public String encrypt(String plain) {
    try {
      byte[] iv = new byte[12]; random.nextBytes(iv);
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
      byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
      byte[] out = new byte[iv.length + ct.length]; System.arraycopy(iv, 0, out, 0, iv.length); System.arraycopy(ct, 0, out, iv.length, ct.length);
      return Base64.getEncoder().encodeToString(out);
    } catch (Exception e) { throw new IllegalStateException(e); }
  }
  public String decrypt(String enc) {
    try {
      byte[] in = Base64.getDecoder().decode(enc);
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, in, 0, 12));
      return new String(c.doFinal(in, 12, in.length - 12), StandardCharsets.UTF_8);
    } catch (Exception e) { throw new IllegalStateException("TOTP 비밀키를 복호화할 수 없습니다(암호화 키가 바뀌었을 수 있습니다).", e); }
  }
}
