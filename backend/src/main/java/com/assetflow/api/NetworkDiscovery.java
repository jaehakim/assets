package com.assetflow.api;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import java.net.InetAddress;
import java.util.*;

/**
 * P0 네트워크 수집(문서 28): Agent가 보고한 NIC·이웃(ARP) 표·프린터를 서브넷/발견 장비로 병합한다.
 * 계산은 순수 정적 메서드(plan)로 분리해 단위 테스트하고, SQL은 sync 한 곳에서만 실행한다.
 */
final class NetworkDiscovery {
  private static final Logger log = LoggerFactory.getLogger(NetworkDiscovery.class);
  private final JdbcTemplate db;
  NetworkDiscovery(JdbcTemplate db) { this.db = db; }

  // ───────── 순수 계산 ─────────
  record Nic(String ip, int prefix, String cidr, String gateway, String mac) {}
  record Dev(String key, String mac, String ip, String subnet, String vendor, String type, String hostname, String typeSource, int typeScore) {}
  record Plan(List<Nic> nics, List<Dev> devices, Set<String> ownMacs) {}

  /** 프린터 포트 일치(Windows가 이 IP를 프린터 포트로 쓴다): 제조사 규칙보다 강한 근거. */
  static final int PRINTER_PORT_SCORE = 80;
  static final int MANUAL_SCORE = 100;

  /** 역방향 DNS 이름 정리: 공백 제거, 빈 값·IP 그대로인 값은 null, 255자 제한. */
  static String cleanName(String n) {
    if (n == null) return null;
    String t = n.trim();
    if (t.isEmpty() || t.matches("\\d{1,3}(\\.\\d{1,3}){3}")) return null;
    return t.length() > 255 ? t.substring(0, 255) : t;
  }

  static String normMac(String s) {
    if (s == null) return null;
    String h = s.replaceAll("[^0-9A-Fa-f]", "").toUpperCase(Locale.ROOT);
    if (h.length() != 12 || h.equals("000000000000") || h.equals("FFFFFFFFFFFF")) return null;
    if ((Integer.parseInt(h.substring(0, 2), 16) & 0x01) != 0) return null; // 멀티캐스트
    return h;
  }

  static long ipv4(String ip) {
    if (ip == null || !ip.matches("\\d{1,3}(\\.\\d{1,3}){3}")) return -1;
    long v = 0;
    for (String p : ip.split("\\.")) { int n = Integer.parseInt(p); if (n > 255) return -1; v = (v << 8) | n; }
    return v;
  }
  static String ipv4(long v) { return ((v >> 24) & 255) + "." + ((v >> 16) & 255) + "." + ((v >> 8) & 255) + "." + (v & 255); }

  static boolean isPrivate(String ip) {
    long v = ipv4(ip); if (v < 0) return false;
    return (v >> 24) == 10 || (v >> 20) == (172L << 4 | 1) || (v >> 16) == (192L << 8 | 168);
  }
  static String cidr(String ip, int prefix) {
    long v = ipv4(ip); if (v < 0 || prefix < 8 || prefix > 30) return null; // /31·/32 는 서브넷 의미가 없고 /8 보다 큰 대역은 거부
    long mask = (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
    return ipv4(v & mask) + "/" + prefix;
  }
  static boolean inCidr(String ip, String cidr) {
    long v = ipv4(ip); if (v < 0 || cidr == null) return false;
    String[] p = cidr.split("/"); long n = ipv4(p[0]); int prefix = Integer.parseInt(p[1]);
    long mask = (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
    return (v & mask) == (n & mask);
  }

  /** 서버가 한 번 더 걸러 낸다: 사설 IP·자기 서브넷 안·자기 자신 제외·유효 MAC만 통과(Agent가 걸렀어도 신뢰하지 않는다). */
  static Plan plan(Models.NetworkReport n) { return plan(n, Oui.Rules.NONE); }

  static Plan plan(Models.NetworkReport n, Oui.Rules rules) {
    List<Nic> nics = new ArrayList<>(); Set<String> own = new HashSet<>(); Set<String> ownIps = new HashSet<>();
    if (n.interfaces() != null) for (var i : n.interfaces()) {
      if (i.ip() == null || i.prefixLength() == null || !isPrivate(i.ip())) continue;
      String c = cidr(i.ip(), i.prefixLength()); if (c == null) continue;
      String mac = normMac(i.mac());
      nics.add(new Nic(i.ip(), i.prefixLength(), c, i.gateway() != null && ipv4(i.gateway()) >= 0 ? i.gateway() : null, mac));
      ownIps.add(i.ip()); if (mac != null) own.add(mac);
    }
    Map<String, Dev> byKey = new LinkedHashMap<>(); Map<String, String> ipToKey = new HashMap<>();
    if (n.neighbors() != null) for (var nb : n.neighbors()) {
      String mac = normMac(nb.mac());
      if (mac == null || own.contains(mac) || ownIps.contains(nb.ip()) || !isPrivate(nb.ip())) continue;
      String sub = nics.stream().map(Nic::cidr).filter(c -> inCidr(nb.ip(), c)).findFirst().orElse(null);
      if (sub == null) continue;
      var hit = Oui.lookup(mac, rules);
      byKey.put(mac, new Dev(mac, mac, nb.ip(), sub, hit.vendor(), hit.type(), cleanName(nb.name()), hit.source(), hit.score()));
      ipToKey.put(nb.ip(), mac);
    }
    if (n.printers() != null) for (var p : n.printers()) {
      if (!Boolean.TRUE.equals(p.isNetwork()) || p.portIp() == null || !isPrivate(p.portIp())) continue;
      String sub = nics.stream().map(Nic::cidr).filter(c -> inCidr(p.portIp(), c)).findFirst().orElse(null);
      if (sub == null) continue;
      String key = ipToKey.get(p.portIp());
      if (key != null) { var d = byKey.get(key); byKey.put(key, new Dev(d.key(), d.mac(), d.ip(), d.subnet(), d.vendor(), "PRINTER", p.name(), "PRINTER_PORT", PRINTER_PORT_SCORE)); }
      else byKey.put("ip:" + p.portIp(), new Dev("ip:" + p.portIp(), null, p.portIp(), sub, null, "PRINTER", p.name(), "PRINTER_PORT", PRINTER_PORT_SCORE));
    }
    return new Plan(nics, new ArrayList<>(byKey.values()), own);
  }

  // ───────── 저장 ─────────
  /** 트랜잭션 안에서 호출되므로 SAVEPOINT로 격리해, 네트워크 정보 저장 실패가 인벤토리 저장을 되돌리지 않게 한다. */
  void syncSafely(UUID agentId, UUID assetId, Models.NetworkReport report) {
    try {
      db.execute("SAVEPOINT network_sync");
      sync(agentId, assetId, report);
      db.execute("RELEASE SAVEPOINT network_sync");
    } catch (RuntimeException e) {
      log.warn("network sync failed (inventory kept): {}", e.toString());
      try { db.execute("ROLLBACK TO SAVEPOINT network_sync"); } catch (RuntimeException ignore) { }
    }
  }

  void sync(UUID agentId, UUID assetId, Models.NetworkReport report) {
    Plan p = plan(report, loadRules());
    // 서브넷 + 이 PC가 속한 서브넷, 이 PC의 NIC MAC
    db.update("DELETE FROM network_agent_nic WHERE agent_id=?", agentId);
    for (Nic n : p.nics()) {
      Long sid = db.queryForObject("""
          INSERT INTO network_subnet(cidr,gateway) VALUES(?,?)
          ON CONFLICT(cidr) DO UPDATE SET gateway=COALESCE(EXCLUDED.gateway,network_subnet.gateway), last_seen_at=now() RETURNING id""", Long.class, n.cidr(), n.gateway());
      db.update("INSERT INTO network_subnet_agent(subnet_id,agent_id) VALUES(?,?) ON CONFLICT(subnet_id,agent_id) DO UPDATE SET last_seen_at=now()", sid, agentId);
      if (n.mac() != null)
        db.update("INSERT INTO network_agent_nic(mac,agent_id,ip) VALUES(?,?,?) ON CONFLICT(mac) DO UPDATE SET agent_id=EXCLUDED.agent_id,ip=EXCLUDED.ip,last_seen_at=now()", n.mac(), agentId, n.ip());
    }
    upsertDevices(agentId, p);
    // 프린터 목록(로컬·네트워크 모두) — 화면 노출은 이후 단계
    db.update("DELETE FROM asset_printer WHERE asset_id=?", assetId);
    if (report.printers() != null) for (var pr : report.printers())
      db.update("INSERT INTO asset_printer(asset_id,name,driver,port,port_ip,shared,is_network,is_default) VALUES(?,?,?,?,?,?,?,?)",
          assetId, pr.name(), pr.driver(), pr.port(), pr.portIp(), pr.shared(), pr.isNetwork(), pr.isDefault());
  }

  /** 발견 장비를 병합 저장하고, 이미 IT 장비 대장에 있는 장비는 "등록됨"으로 연결한다. */
  void upsertDevices(UUID agentId, Plan p) {
    for (Dev d : p.devices()) {
      var old = db.queryForList("SELECT ip FROM network_device WHERE dev_key=?", d.key());
      db.update("""
          INSERT INTO network_device(dev_key,mac,ip,hostname,vendor,device_type,subnet,discovered_by_agent,type_source,type_score) VALUES(?,?,?,?,?,?,?,?,?,?)
          ON CONFLICT(dev_key) DO UPDATE SET ip=EXCLUDED.ip, subnet=EXCLUDED.subnet, discovered_by_agent=EXCLUDED.discovered_by_agent, last_seen_at=now(),
            hostname=COALESCE(EXCLUDED.hostname,network_device.hostname),
            vendor=CASE WHEN network_device.classified_locked THEN network_device.vendor ELSE COALESCE(EXCLUDED.vendor,network_device.vendor) END,
            device_type=CASE WHEN network_device.classified_locked THEN network_device.device_type
                             WHEN EXCLUDED.type_score>0 AND EXCLUDED.type_score>=network_device.type_score THEN EXCLUDED.device_type
                             ELSE network_device.device_type END,
            type_source=CASE WHEN network_device.classified_locked THEN network_device.type_source
                             WHEN EXCLUDED.type_score>0 AND EXCLUDED.type_score>=network_device.type_score THEN EXCLUDED.type_source
                             ELSE network_device.type_source END,
            type_score=CASE WHEN network_device.classified_locked THEN network_device.type_score
                            WHEN EXCLUDED.type_score>0 AND EXCLUDED.type_score>=network_device.type_score THEN EXCLUDED.type_score
                            ELSE network_device.type_score END""",
          d.key(), d.mac(), d.ip(), d.hostname(), d.vendor(), d.type(), d.subnet(), agentId, d.typeSource(), d.typeScore());
      if (!old.isEmpty() && old.getFirst().get("ip") != null && !Objects.equals(old.getFirst().get("ip"), d.ip()))
        db.update("INSERT INTO network_device_ip_history(dev_key,old_ip,new_ip) VALUES(?,?,?)", d.key(), old.getFirst().get("ip"), d.ip());
    }
    // 이미 IT 장비 대장에 있는 장비는 자동으로 "등록됨"으로 연결한다.
    db.update("""
        UPDATE network_device d SET status='REGISTERED', equipment_id=e.id FROM it_equipment e
        WHERE d.status='DISCOVERED' AND ((d.mac IS NOT NULL AND upper(replace(replace(e.mac_address,':',''),'-',''))=d.mac) OR (d.mac IS NULL AND e.ip_address=d.ip))""");
  }

  // ───────── 서브넷 ARP 스캔(필요할 때 실행) ─────────
  /** 스캔 가능한 CIDR: 정규화된 사설 대역, 접두어 22~30(최대 1,022대). */
  static boolean scannableCidr(String cidr) {
    if (cidr == null || !cidr.matches("\\d{1,3}(\\.\\d{1,3}){3}/\\d{1,2}")) return false;
    String[] p = cidr.split("/"); int prefix = Integer.parseInt(p[1]);
    return prefix >= 22 && prefix <= 30 && isPrivate(p[0]) && cidr.equals(cidr(p[0], prefix));
  }

  /** 스캔 보고를 장비 병합용 NetworkReport 로 바꾼다: 요청한 CIDR 밖의 호스트는 버린다. */
  static Models.NetworkReport scanReport(Models.ScanReport r, String cidr) {
    List<Models.Neighbor> hosts = new ArrayList<>();
    if (r.hosts() != null) for (var h : r.hosts()) if (h.ip() != null && inCidr(h.ip(), cidr)) hosts.add(new Models.Neighbor(h.ip(), h.mac(), "SCAN", h.name()));
    return new Models.NetworkReport(r.interfaces() == null ? List.of() : r.interfaces(), hosts, List.of());
  }

  /** 하트비트에서 호출: 이 Agent가 속한 서브넷의 대기 중 스캔 1건을 가져가 RUNNING 으로 만든다. 실패해도 하트비트는 영향받지 않는다. */
  Map<String, Object> claimScan(UUID agentId) {
    try {
      var rows = db.queryForList("""
          UPDATE network_scan s SET status='RUNNING', agent_id=?, started_at=now()
          WHERE s.id=(SELECT s2.id FROM network_scan s2 JOIN network_subnet n ON n.cidr=s2.cidr JOIN network_subnet_agent a ON a.subnet_id=n.id AND a.agent_id=?
                      WHERE s2.status='PENDING' AND s2.requested_at>now()-interval '15 minutes'
                        AND NOT EXISTS(SELECT 1 FROM network_scan r WHERE r.agent_id=? AND r.status='RUNNING' AND r.started_at>now()-interval '20 minutes')
                      ORDER BY s2.id LIMIT 1 FOR UPDATE OF s2 SKIP LOCKED) AND s.status='PENDING'
          RETURNING s.id, s.cidr""", agentId, agentId, agentId);
      return rows.isEmpty() ? null : Map.of("id", rows.getFirst().get("id"), "cidr", rows.getFirst().get("cidr"));
    } catch (RuntimeException e) { log.warn("scan claim failed: {}", e.toString()); return null; }
  }

  /** @return HTTP 상태: 200 처리됨, 404 없는 스캔, 409 이 Agent의 진행 중 스캔이 아님 */
  int finishScan(UUID agentId, Models.ScanReport r) {
    var rows = db.queryForList("SELECT cidr,status,agent_id FROM network_scan WHERE id=?", r.scanId());
    if (rows.isEmpty()) return 404;
    var s = rows.getFirst();
    if (!"RUNNING".equals(s.get("status")) || !agentId.toString().equals(String.valueOf(s.get("agent_id")))) return 409;
    String cidr = (String) s.get("cidr");
    if (r.error() != null && !r.error().isBlank()) {
      db.update("UPDATE network_scan SET status='FAILED', finished_at=now(), error=? WHERE id=?", r.error().trim(), r.scanId());
      return 200;
    }
    try {
      db.execute("SAVEPOINT network_scan_sync");
      var report = scanReport(r, cidr);
      upsertDevices(agentId, plan(report, loadRules()));
      db.execute("RELEASE SAVEPOINT network_scan_sync");
      int found = report.neighbors().size();
      Long fresh = db.queryForObject("SELECT count(*) FROM network_device WHERE first_seen_at>=(SELECT started_at FROM network_scan WHERE id=?)", Long.class, r.scanId());
      db.update("UPDATE network_scan SET status='DONE', finished_at=now(), found_count=?, new_count=? WHERE id=?", found, fresh == null ? 0 : fresh.intValue(), r.scanId());
    } catch (RuntimeException e) {
      log.warn("scan result save failed: {}", e.toString());
      try { db.execute("ROLLBACK TO SAVEPOINT network_scan_sync"); } catch (RuntimeException ignore) { }
      db.update("UPDATE network_scan SET status='FAILED', finished_at=now(), error='결과 저장 실패' WHERE id=?", r.scanId());
    }
    return 200;
  }

  // ───────── 관리자 규칙·재분류 ─────────
  /** 관리자가 저장한 분류 규칙(OUI 6자리·제조사 이름). 표가 없거나 읽기에 실패하면 빈 규칙. */
  Oui.Rules loadRules() {
    try {
      Map<String, String> oui = new HashMap<>(), vendor = new HashMap<>();
      for (var r : db.queryForList("SELECT match_kind,pattern,device_type FROM network_device_rule")) {
        String kind = (String) r.get("match_kind"), pat = (String) r.get("pattern"), type = (String) r.get("device_type");
        if (kind == null || pat == null || type == null) continue;
        if ("OUI".equals(kind)) oui.put(pat.toUpperCase(Locale.ROOT), type); else vendor.put(pat.toLowerCase(Locale.ROOT), type);
      }
      return new Oui.Rules(oui, vendor);
    } catch (RuntimeException e) { log.warn("rule load failed: {}", e.toString()); return Oui.Rules.NONE; }
  }

  /**
   * 잠기지 않은(관리자가 직접 지정하지 않은) 장비를 현재 OUI DB·규칙으로 다시 판별한다.
   * 프린터 포트 근거(80)는 유지하고, 그 외 장비는 제조사·유형·근거를 새로 계산한다. @return 갱신 건수
   */
  int reclassify(Long onlyId) {
    var rules = loadRules();
    var rows = db.queryForList("SELECT id,mac,type_source FROM network_device WHERE mac IS NOT NULL AND NOT classified_locked AND (?::bigint IS NULL OR id=?)", onlyId, onlyId);
    int n = 0;
    for (var r : rows) {
      var hit = Oui.lookup((String) r.get("mac"), rules);
      boolean keepType = "PRINTER_PORT".equals(r.get("type_source"));
      n += db.update("""
          UPDATE network_device SET vendor=?,
            device_type=CASE WHEN ? THEN device_type ELSE ? END,
            type_source=CASE WHEN ? THEN type_source ELSE ? END,
            type_score=CASE WHEN ? THEN type_score ELSE ? END
          WHERE id=?""", hit.vendor(), keepType, hit.type(), keepType, hit.source(), keepType, hit.score(), ((Number) r.get("id")).longValue());
    }
    return n;
  }
}
