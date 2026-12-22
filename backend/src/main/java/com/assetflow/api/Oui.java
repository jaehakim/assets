package com.assetflow.api;

import java.util.Map;

/**
 * MAC 앞 3바이트(OUI) → 제조사·유형 추정. 정확도가 확실한 항목만 담은 요약본이며(문서 28 §2), 모르는 값은 "미확인"으로 둔다.
 * 유형은 추정일 뿐이므로 화면에서 관리자가 확인한 뒤 등록한다.
 */
final class Oui {
  record Hit(String vendor, String type) {}
  static final Hit UNKNOWN = new Hit(null, "UNKNOWN");
  static final String RANDOM_VENDOR = "임의 MAC(개인정보 보호)";

  private static final Map<String, Hit> TABLE = Map.ofEntries(
      // 가상화·소형 보드
      v("000C29", "VMware(가상)", "UNKNOWN"), v("005056", "VMware(가상)", "UNKNOWN"), v("000569", "VMware(가상)", "UNKNOWN"), v("001C14", "VMware(가상)", "UNKNOWN"),
      v("00155D", "Microsoft Hyper-V(가상)", "UNKNOWN"), v("080027", "VirtualBox(가상)", "UNKNOWN"), v("00163E", "Xen(가상)", "UNKNOWN"),
      v("B827EB", "Raspberry Pi", "UNKNOWN"), v("DCA632", "Raspberry Pi", "UNKNOWN"), v("E45F01", "Raspberry Pi", "UNKNOWN"),
      // 네트워크 장비
      v("00000C", "Cisco", "NETWORK"), v("00156D", "Ubiquiti", "NETWORK"), v("0418D6", "Ubiquiti", "NETWORK"), v("24A43C", "Ubiquiti", "NETWORK"),
      // 프린터·복합기
      v("008077", "Brother", "PRINTER"), v("001BA9", "Brother", "PRINTER"), v("000048", "Seiko Epson", "PRINTER"), v("0026AB", "Seiko Epson", "PRINTER"),
      v("0000AA", "Xerox", "PRINTER"), v("000074", "Ricoh", "PRINTER"), v("00C0EE", "Kyocera", "PRINTER"), v("00206B", "Konica Minolta", "PRINTER"),
      v("002000", "Lexmark", "PRINTER"), v("000085", "Canon", "PRINTER"),
      // PC 메인보드·NIC
      v("309C23", "Micro-Star (MSI)", "PC"), v("001B21", "Intel", "PC"));

  private static Map.Entry<String, Hit> v(String oui, String vendor, String type) { return Map.entry(oui, new Hit(vendor, type)); }

  /** @param mac12 12자리 대문자 16진수 */
  static Hit lookup(String mac12) {
    if (mac12 == null || !mac12.matches("[0-9A-F]{12}")) return UNKNOWN;
    // 두 번째 비트(locally administered)가 켜진 주소는 스마트폰 등의 임의 MAC이거나 가상 NIC이다.
    if ((Integer.parseInt(mac12.substring(0, 2), 16) & 0x02) != 0) return new Hit(RANDOM_VENDOR, "UNKNOWN");
    return TABLE.getOrDefault(mac12.substring(0, 6), UNKNOWN);
  }
}
