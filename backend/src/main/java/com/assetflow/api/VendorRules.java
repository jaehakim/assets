package com.assetflow.api;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 제조사 이름 → 장비 유형 추정 규칙(문서 28 · 29). 제조사 이름은 IEEE OUI 전체 DB(Oui)에서 얻는다.
 * 점수: 전용 장비 제조사 40(보통), 범용 칩·PC 제조사 30(낮음). 프린터 포트 일치(80)·관리자 규칙(70)·수동 지정(100)이 항상 우선한다.
 * 범용 제조사(HP, Samsung, Apple, Huawei 등 PC·모바일·프린터를 모두 만드는 곳)는 일부러 넣지 않는다 — 틀린 추정이 "미확인"보다 해롭다.
 */
final class VendorRules {
  static final int STRONG = 40, WEAK = 30;
  /** 장비 유형. 화면·등록 분류 매핑과 일치해야 한다. */
  static final Set<String> TYPES = Set.of("PRINTER", "NETWORK", "PC", "SERVER", "CCTV", "MOBILE", "IOT", "UNKNOWN");

  record Rule(String keyword, String type, int score) {}
  record Result(String type, int score) {}

  private static Rule r(String k, String t, int s) { return new Rule(k, t, s); }

  /** 위에서부터 첫 일치. keyword는 소문자 부분 문자열. */
  private static final List<Rule> RULES = List.of(
      // 프린터·복합기
      r("brother industries", "PRINTER", STRONG), r("seiko epson", "PRINTER", STRONG), r("epson", "PRINTER", STRONG), r("fuji xerox", "PRINTER", STRONG),
      r("xerox", "PRINTER", STRONG), r("ricoh", "PRINTER", STRONG), r("kyocera", "PRINTER", STRONG), r("konica minolta", "PRINTER", STRONG),
      r("lexmark", "PRINTER", STRONG), r("canon", "PRINTER", STRONG), r("sindoh", "PRINTER", STRONG), r("oki data", "PRINTER", STRONG),
      r("zebra technologies", "PRINTER", STRONG), r("toshiba tec", "PRINTER", STRONG), r("pantum", "PRINTER", STRONG), r("dascom", "PRINTER", STRONG),
      // 네트워크 장비(스위치·라우터·AP·방화벽)
      r("cisco", "NETWORK", STRONG), r("juniper", "NETWORK", STRONG), r("aruba", "NETWORK", STRONG), r("hewlett packard enterprise", "NETWORK", STRONG),
      r("ruckus", "NETWORK", STRONG), r("commscope", "NETWORK", STRONG), r("ubiquiti", "NETWORK", STRONG), r("mikrotik", "NETWORK", STRONG), r("routerboard", "NETWORK", STRONG),
      r("tp-link", "NETWORK", STRONG), r("d-link", "NETWORK", STRONG), r("netgear", "NETWORK", STRONG), r("efm networks", "NETWORK", STRONG),
      r("iptime", "NETWORK", STRONG), r("dasan", "NETWORK", STRONG), r("ubiquoss", "NETWORK", STRONG), r("handream", "NETWORK", STRONG),
      r("zyxel", "NETWORK", STRONG), r("extreme networks", "NETWORK", STRONG), r("fortinet", "NETWORK", STRONG), r("palo alto", "NETWORK", STRONG),
      r("alcatel", "NETWORK", STRONG), r("ruijie", "NETWORK", STRONG), r("h3c", "NETWORK", STRONG), r("allied telesis", "NETWORK", STRONG),
      r("arista", "NETWORK", STRONG), r("sonicwall", "NETWORK", STRONG), r("check point", "NETWORK", STRONG), r("linksys", "NETWORK", STRONG),
      r("edgecore", "NETWORK", STRONG), r("moxa", "NETWORK", STRONG), r("netis", "NETWORK", STRONG), r("tenda", "NETWORK", STRONG),
      r("nexg", "NETWORK", STRONG), r("piolink", "NETWORK", STRONG), r("axgate", "NETWORK", STRONG), r("secui", "NETWORK", STRONG),
      // 서버·BMC
      r("super micro", "SERVER", STRONG), r("supermicro", "SERVER", STRONG), r("inspur", "SERVER", STRONG), r("hewlett packard enterprise server", "SERVER", STRONG),
      // CCTV·영상 보안
      r("hikvision", "CCTV", STRONG), r("dahua", "CCTV", STRONG), r("axis communications", "CCTV", STRONG), r("hanwha", "CCTV", STRONG),
      r("samsung techwin", "CCTV", STRONG), r("idis", "CCTV", STRONG), r("vivotek", "CCTV", STRONG), r("uniview", "CCTV", STRONG),
      r("mobotix", "CCTV", STRONG), r("geovision", "CCTV", STRONG), r("truen", "CCTV", STRONG), r("reolink", "CCTV", STRONG),
      r("milesight", "CCTV", STRONG), r("pelco", "CCTV", STRONG), r("avigilon", "CCTV", STRONG), r("bosch security", "CCTV", STRONG),
      // 모바일 전용 제조사
      r("oneplus", "MOBILE", STRONG), r("oppo", "MOBILE", STRONG), r("vivo mobile", "MOBILE", STRONG), r("motorola mobility", "MOBILE", STRONG),
      r("xiaomi", "MOBILE", WEAK), r("lg electronics (mobile", "MOBILE", STRONG),
      // IoT·소형 보드
      r("espressif", "IOT", WEAK), r("raspberry pi", "IOT", WEAK), r("tuya", "IOT", WEAK), r("nest labs", "IOT", WEAK), r("sonos", "IOT", WEAK),
      r("amazon technologies", "IOT", WEAK), r("signify", "IOT", WEAK), r("philips lighting", "IOT", WEAK), r("ecobee", "IOT", WEAK),
      r("wyze", "IOT", WEAK), r("arduino", "IOT", WEAK), r("allterco", "IOT", WEAK), r("shelly", "IOT", WEAK),
      // PC 제조사·메인보드·NIC
      r("intel corporate", "PC", WEAK), r("micro-star", "PC", WEAK), r("giga-byte", "PC", WEAK), r("gigabyte", "PC", WEAK), r("asustek", "PC", WEAK),
      r("asrock", "PC", WEAK), r("dell inc", "PC", WEAK), r("lenovo", "PC", WEAK), r("acer", "PC", WEAK), r("hon hai", "PC", WEAK),
      r("foxconn", "PC", WEAK), r("wistron", "PC", WEAK), r("quanta computer", "PC", WEAK), r("compal", "PC", WEAK), r("realtek", "PC", WEAK));

  /** 제조사 이름 → 유형 추정. 일치하는 규칙이 없으면 UNKNOWN(점수 0). */
  static Result classify(String vendor) {
    if (vendor == null || vendor.isBlank()) return new Result("UNKNOWN", 0);
    String v = vendor.toLowerCase(Locale.ROOT);
    for (Rule rule : RULES) if (v.contains(rule.keyword())) return new Result(rule.type(), rule.score());
    return new Result("UNKNOWN", 0);
  }

  /** 점수 → 신뢰도 단계. */
  static String confidence(int score) { return score >= 80 ? "HIGH" : score >= 40 ? "MEDIUM" : score > 0 ? "LOW" : "NONE"; }
}
