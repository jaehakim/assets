package com.assetflow.service;

/** 로그 위조 방지(CR-A05): 사용자 입력의 제어문자를 제거하고 길이를 제한한다. */
public final class AuthSafe {
  private AuthSafe() {}
  public static String log(String v) { if (v == null) return "-"; String c = v.replaceAll("[\\p{Cntrl}]", "?"); return c.length() > 64 ? c.substring(0, 64) + "…" : c; }
}
