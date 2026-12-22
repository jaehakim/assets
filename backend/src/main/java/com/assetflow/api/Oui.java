package com.assetflow.api;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * MAC → 제조사·유형 추정. 제조사는 IEEE OUI 전체 DB(MA-L 24bit, MA-M 28bit, MA-S 36bit)를 내장 리소스(oui/oui.tsv.gz)에서 읽는다.
 * 갱신: backend/tools/build-oui.py. 유형은 제조사 이름 규칙(VendorRules)과 관리자 규칙(Rules)으로 추정하며 확정이 아니다.
 * 읽기 실패 시 빈 표로 동작한다(분류가 "미확인"이 될 뿐 수집은 계속된다).
 */
final class Oui {
  private static final Logger log = LoggerFactory.getLogger(Oui.class);
  /** @param score 유형 판별 근거 점수(0=근거 없음), @param source OUI(제조사 규칙)·ORG_RULE(관리자 규칙)·NONE */
  record Hit(String vendor, String type, int score, String source) {}
  /** 관리자 규칙: OUI 6자리 → 유형, 제조사 이름(소문자) → 유형. */
  record Rules(Map<String, String> oui, Map<String, String> vendor) {
    static final Rules NONE = new Rules(Map.of(), Map.of());
  }
  static final int ORG_RULE_SCORE = 70;
  static final Hit UNKNOWN = new Hit(null, "UNKNOWN", 0, "NONE");
  static final String RANDOM_VENDOR = "임의 MAC(개인정보 보호)";

  private static final class Holder {
    static final Map<String, String> TABLE = new HashMap<>(1 << 17);
    static String source = "";
    static {
      try (InputStream in = Oui.class.getResourceAsStream("/oui/oui.tsv.gz")) {
        if (in == null) log.warn("oui/oui.tsv.gz not found; manufacturer lookup is disabled");
        else try (var br = new BufferedReader(new InputStreamReader(new GZIPInputStream(in), StandardCharsets.UTF_8))) {
          String line;
          while ((line = br.readLine()) != null) {
            if (line.startsWith("#")) { if (line.startsWith("# source")) source = line.substring(2); continue; }
            int tab = line.indexOf('\t');
            if (tab > 0) TABLE.put(line.substring(0, tab), line.substring(tab + 1).intern());
          }
        }
      } catch (Exception e) { log.warn("OUI table load failed: {}", e.toString()); }
    }
  }

  static int size() { return Holder.TABLE.size(); }
  static String sourceInfo() { return Holder.source; }

  /** 임의(로컬 관리) MAC: 첫 바이트의 두 번째 비트. 스마트폰·Windows 임의 MAC·가상 NIC. */
  static boolean isRandom(String mac12) {
    return mac12 != null && mac12.matches("[0-9A-Fa-f]{12}") && (Integer.parseInt(mac12.substring(0, 2), 16) & 0x02) != 0;
  }

  /** 제조사 이름만 조회(36→28→24bit 순으로 가장 긴 접두어). 없으면 null. */
  static String vendor(String mac12) {
    if (mac12 == null || !mac12.matches("[0-9A-Fa-f]{12}")) return null;
    String m = mac12.toUpperCase(Locale.ROOT);
    String v = Holder.TABLE.get(m.substring(0, 9));
    if (v == null) v = Holder.TABLE.get(m.substring(0, 7));
    if (v == null) v = Holder.TABLE.get(m.substring(0, 6));
    return v;
  }

  static Hit lookup(String mac12) { return lookup(mac12, Rules.NONE); }

  /** @param mac12 12자리 대문자 16진수. */
  static Hit lookup(String mac12, Rules rules) {
    if (mac12 == null || !mac12.matches("[0-9A-F]{12}")) return UNKNOWN;
    if (isRandom(mac12)) return new Hit(RANDOM_VENDOR, "UNKNOWN", 0, "NONE");
    String vendor = vendor(mac12);
    String orgType = rules.oui().get(mac12.substring(0, 6));
    if (orgType == null && vendor != null) orgType = rules.vendor().get(vendor.toLowerCase(Locale.ROOT));
    if (orgType != null) return new Hit(vendor, orgType, ORG_RULE_SCORE, "ORG_RULE");
    if (vendor == null) return UNKNOWN;
    var c = VendorRules.classify(vendor);
    return new Hit(vendor, c.type(), c.score(), c.score() > 0 ? "OUI" : "NONE");
  }
}
