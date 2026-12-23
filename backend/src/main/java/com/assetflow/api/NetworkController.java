package com.assetflow.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.util.*;

/** 발견된 네트워크 장비(P0): 목록·서브넷·요약, 승인 후 IT 장비 대장으로 등록, 무시/복구. 발견 != 등록(관리자 승인 필요). */
@RestController
@RequestMapping("/api/v1/admin/network")
public class NetworkController {
  public record RegisterRequest(@Size(max = 255) String name, @Size(max = 30) String category, @Size(max = 255) String location,
      @Size(max = 255) String department, @Size(max = 255) String manager) {}
  public record BulkRequest(@NotEmpty @Size(max = 200) List<Long> ids) {}
  /** saveRule: NONE | OUI(이 MAC 앞 6자리 제조사 코드 전체) | VENDOR(같은 제조사 이름 전체). 규칙은 이후 발견·재분류에 자동 적용된다. */
  public record ClassifyRequest(@NotBlank @Size(max = 20) String deviceType, @Size(max = 255) String vendor, @Size(max = 10) String saveRule) {}
  public record ScanRequest(@NotBlank @Size(max = 64) String cidr) {}
  public record ClassifyBulkRequest(@NotEmpty @Size(max = 200) List<Long> ids, @NotBlank @Size(max = 20) String deviceType) {}

  /** Agent가 관리 중인 PC인지: 이 MAC이 어떤 Agent PC의 NIC이거나 자산의 대표 MAC과 같으면 관리 중이다. */
  static final String MANAGED = "(d.mac IS NOT NULL AND (EXISTS(SELECT 1 FROM network_agent_nic n WHERE n.mac=d.mac) "
      + "OR EXISTS(SELECT 1 FROM asset s WHERE upper(replace(replace(s.mac_address,':',''),'-',''))=d.mac)))";
  private static final String MANAGED_HOST = "COALESCE((SELECT s.hostname FROM network_agent_nic n JOIN asset s ON s.agent_id=n.agent_id WHERE n.mac=d.mac LIMIT 1),"
      + "(SELECT s.hostname FROM asset s WHERE d.mac IS NOT NULL AND upper(replace(replace(s.mac_address,':',''),'-',''))=d.mac LIMIT 1))";

  private final JdbcTemplate db;
  public NetworkController(JdbcTemplate db) { this.db = db; }
  private NetworkDiscovery discovery() { return new NetworkDiscovery(db); }

  @GetMapping("/devices")
  public List<Map<String, Object>> devices(@RequestParam(required = false) String status) {
    var rows = deviceRows(status);
    for (var r : rows) { // 판별 근거를 사람이 읽을 수 있게 덧붙인다
      boolean managed = Boolean.TRUE.equals(r.get("managed"));
      int score = r.get("type_score") instanceof Number n ? n.intValue() : 0;
      r.put("type_confidence", managed ? "HIGH" : VendorRules.confidence(score));
      r.put("evidence", evidence(managed ? "AGENT" : (String) r.get("type_source"), (String) r.get("vendor"), (String) r.get("device_type"), (String) r.get("classified_by")));
    }
    return rows;
  }

  /** 판별 근거 한 줄 설명. */
  static String evidence(String source, String vendor, String type, String by) {
    String v = vendor == null || vendor.isBlank() ? "제조사 미확인" : vendor;
    return switch (source == null ? "NONE" : source) {
      case "AGENT" -> "Agent가 설치된 PC의 NIC와 MAC이 일치";
      case "MANUAL" -> "관리자가 직접 지정" + (by == null ? "" : "(" + by + ")");
      case "PRINTER_PORT" -> "PC에 설치된 프린터의 포트 IP와 일치";
      case "ORG_RULE" -> "관리자 규칙 적용: " + v;
      case "OUI" -> "MAC 제조사 규칙(OUI): " + v + " → 추정";
      default -> "판별 근거 없음 · " + v;
    };
  }

  private List<Map<String, Object>> deviceRows(String status) {
    String st = status == null || status.isBlank() ? null : status.trim().toUpperCase(Locale.ROOT);
    if (st != null && !Set.of("DISCOVERED", "REGISTERED", "IGNORED").contains(st)) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, "상태 값이 올바르지 않습니다: " + status);
    return new ArrayList<>(db.queryForList("""
        SELECT d.id, CASE WHEN d.mac IS NULL THEN NULL ELSE regexp_replace(d.mac,'(..)(?=.)','\\1:','g') END mac, d.ip, d.hostname, d.vendor,
               CASE WHEN %1$s THEN 'PC' ELSE d.device_type END device_type, %1$s managed, %2$s managed_hostname, d.subnet,
               a.hostname discovered_by, d.first_seen_at, d.last_seen_at, d.status, d.equipment_id, e.asset_no,
               d.type_source, d.type_score, d.classified_locked, d.classified_by,
               CASE WHEN d.mac IS NOT NULL AND ((('x'||substr(d.mac,1,2))::bit(8)::int & 2) <> 0) THEN 'RANDOM' ELSE NULL END mac_kind
        FROM network_device d LEFT JOIN asset a ON a.agent_id=d.discovered_by_agent LEFT JOIN it_equipment e ON e.id=d.equipment_id
        WHERE (?::text IS NULL OR d.status=?) AND (?::text IS DISTINCT FROM 'DISCOVERED' OR NOT %1$s)
        ORDER BY d.last_seen_at DESC, d.id DESC LIMIT 5000""".formatted(MANAGED, MANAGED_HOST), st, st, st));
  }

  @GetMapping("/subnets")
  public List<Map<String, Object>> subnets() {
    return db.queryForList("""
        SELECT s.cidr, s.gateway,
               (SELECT count(*) FROM network_subnet_agent x WHERE x.subnet_id=s.id) agent_count,
               (SELECT count(*) FROM network_subnet_agent x JOIN agent g ON g.id=x.agent_id WHERE x.subnet_id=s.id AND g.uninstalled_at IS NULL AND g.last_seen_at>now()-interval '15 minutes') online_agents,
               (SELECT count(*) FROM network_device d WHERE d.subnet=s.cidr) device_count,
               (SELECT count(*) FROM network_device d WHERE d.subnet=s.cidr AND %s) managed_count, s.last_seen_at,
               sc.id scan_id, sc.status scan_status, sc.requested_at scan_requested_at, sc.finished_at scan_finished_at,
               sc.found_count scan_found, sc.new_count scan_new, sc.error scan_error, a.hostname scan_agent
        FROM network_subnet s
        LEFT JOIN LATERAL (SELECT * FROM network_scan q WHERE q.cidr=s.cidr ORDER BY q.id DESC LIMIT 1) sc ON true
        LEFT JOIN asset a ON a.agent_id=sc.agent_id
        ORDER BY s.cidr""".formatted(MANAGED));
  }

  /**
   * 서브넷 ARP 스캔 요청(필요할 때만). 그 서브넷에 속한 온라인 Agent 1대가 다음 하트비트(최대 5분)에 작업을 받아 수행한다.
   * 같은 서브넷에 진행 중인 요청이 있으면 거절한다. 오래된 요청은 먼저 만료 처리한다.
   */
  @Transactional
  @PostMapping("/subnets/scan")
  public ResponseEntity<?> scan(@Valid @RequestBody ScanRequest x, Authentication user) {
    String cidr = x.cidr().trim();
    if (!NetworkDiscovery.scannableCidr(cidr)) return ResponseEntity.badRequest().body(Map.of("error", "스캔할 수 없는 대역입니다(사설 대역 /22~/30만 가능): " + cidr));
    Long known = db.queryForObject("SELECT count(*) FROM network_subnet WHERE cidr=?", Long.class, cidr);
    if (known == null || known == 0) return ResponseEntity.status(404).body(Map.of("error", "발견된 적 없는 서브넷입니다"));
    db.update("UPDATE network_scan SET status='EXPIRED', finished_at=now(), error='시간 초과' WHERE status IN ('PENDING','RUNNING') AND requested_at<now()-interval '20 minutes'");
    Long active = db.queryForObject("SELECT count(*) FROM network_scan WHERE cidr=? AND status IN ('PENDING','RUNNING')", Long.class, cidr);
    if (active != null && active > 0) return ResponseEntity.status(409).body(Map.of("error", "이 서브넷의 스캔이 이미 진행 중입니다"));
    Long online = db.queryForObject("""
        SELECT count(*) FROM network_subnet_agent a JOIN network_subnet n ON n.id=a.subnet_id JOIN agent g ON g.id=a.agent_id
        WHERE n.cidr=? AND g.uninstalled_at IS NULL AND g.last_seen_at>now()-interval '15 minutes'""", Long.class, cidr);
    if (online == null || online == 0) return ResponseEntity.status(409).body(Map.of("error", "이 서브넷에서 스캔을 수행할 온라인 Agent가 없습니다(최근 15분 내 통신한 PC 필요)"));
    Long id = db.queryForObject("INSERT INTO network_scan(cidr,requested_by) VALUES(?,?) RETURNING id", Long.class, cidr, user.getName());
    return ResponseEntity.ok(Map.of("id", id, "cidr", cidr, "onlineAgents", online));
  }

  @GetMapping("/scans")
  public List<Map<String, Object>> scans() {
    return db.queryForList("""
        SELECT q.id, q.cidr, q.status, q.requested_by, q.requested_at, q.started_at, q.finished_at, q.found_count, q.new_count, q.error, a.hostname agent
        FROM network_scan q LEFT JOIN asset a ON a.agent_id=q.agent_id ORDER BY q.id DESC LIMIT 30""");
  }

  @GetMapping("/summary")
  public Map<String, Object> summary() {
    var row = db.queryForMap("""
        SELECT count(*) total,
               count(*) FILTER (WHERE d.status='DISCOVERED' AND NOT %1$s) discovered,
               count(*) FILTER (WHERE d.status='REGISTERED') registered,
               count(*) FILTER (WHERE d.status='IGNORED') ignored,
               count(*) FILTER (WHERE d.status='DISCOVERED' AND d.device_type='PC' AND NOT %1$s) unmanaged_pc,
               count(*) FILTER (WHERE d.status='DISCOVERED' AND NOT %1$s AND d.device_type='UNKNOWN' AND NOT (d.mac IS NOT NULL AND ((('x'||substr(d.mac,1,2))::bit(8)::int & 2) <> 0))) unclassified,
               count(*) FILTER (WHERE d.status='DISCOVERED' AND NOT %1$s AND d.mac IS NOT NULL AND ((('x'||substr(d.mac,1,2))::bit(8)::int & 2) <> 0)) random_mac
        FROM network_device d""".formatted(MANAGED));
    var out = new LinkedHashMap<String, Object>(row);
    out.put("subnets", db.queryForObject("SELECT count(*) FROM network_subnet", Long.class));
    out.put("oui_entries", Oui.size());
    out.put("oui_source", Oui.sourceInfo());
    return out;
  }

  @Transactional
  @PostMapping("/devices/{id}/register")
  public ResponseEntity<?> register(@PathVariable long id, @Valid @RequestBody(required = false) RegisterRequest x, Authentication user) {
    try { return ResponseEntity.ok(registerOne(id, x, user.getName())); }
    catch (IllegalArgumentException e) { return ResponseEntity.badRequest().body(Map.of("error", e.getMessage())); }
    catch (NoSuchElementException e) { return ResponseEntity.notFound().build(); }
    catch (IllegalStateException e) { return ResponseEntity.status(409).body(Map.of("error", e.getMessage())); }
  }

  @Transactional
  @PostMapping("/devices/register-bulk")
  public Map<String, Object> bulk(@Valid @RequestBody BulkRequest x, Authentication user) {
    int registered = 0, skipped = 0; List<String> errors = new ArrayList<>();
    for (Long id : new LinkedHashSet<>(x.ids())) {
      try { db.execute("SAVEPOINT bulk_one"); registerOne(id, null, user.getName()); db.execute("RELEASE SAVEPOINT bulk_one"); registered++; }
      catch (RuntimeException e) {
        try { db.execute("ROLLBACK TO SAVEPOINT bulk_one"); } catch (RuntimeException ignore) { }
        skipped++; errors.add("#" + id + ": " + (e instanceof NoSuchElementException ? "장비를 찾을 수 없습니다" : e.getMessage()));
      }
    }
    return Map.of("registered", registered, "skipped", skipped, "errors", errors);
  }

  /** 유형·제조사를 관리자가 직접 지정한다(이후 자동 판별이 덮어쓰지 않는다). saveRule로 같은 OUI/제조사 전체에 규칙을 남길 수 있다. */
  @Transactional
  @PatchMapping("/devices/{id}/classify")
  public ResponseEntity<?> classify(@PathVariable long id, @Valid @RequestBody ClassifyRequest x, Authentication user) {
    String type = x.deviceType().trim().toUpperCase(Locale.ROOT);
    if (!VendorRules.TYPES.contains(type)) return ResponseEntity.badRequest().body(Map.of("error", "유형 값이 올바르지 않습니다: " + x.deviceType()));
    String rule = x.saveRule() == null || x.saveRule().isBlank() ? "NONE" : x.saveRule().trim().toUpperCase(Locale.ROOT);
    if (!Set.of("NONE", "OUI", "VENDOR").contains(rule)) return ResponseEntity.badRequest().body(Map.of("error", "규칙 저장 값이 올바르지 않습니다: " + x.saveRule()));
    var rows = db.queryForList("SELECT mac,vendor FROM network_device WHERE id=?", id);
    if (rows.isEmpty()) return ResponseEntity.notFound().build();
    String mac = (String) rows.getFirst().get("mac");
    String vendor = nz(x.vendor()) != null ? nz(x.vendor()) : (String) rows.getFirst().get("vendor");
    if ("OUI".equals(rule) && mac == null) return ResponseEntity.badRequest().body(Map.of("error", "MAC을 모르는 장비는 OUI 규칙을 만들 수 없습니다"));
    if ("VENDOR".equals(rule) && (vendor == null || vendor.startsWith("임의"))) return ResponseEntity.badRequest().body(Map.of("error", "제조사를 모르는 장비는 제조사 규칙을 만들 수 없습니다"));
    db.update("UPDATE network_device SET device_type=?, vendor=?, type_source='MANUAL', type_score=?, classified_locked=true, classified_by=?, classified_at=now() WHERE id=?",
        type, vendor, NetworkDiscovery.MANUAL_SCORE, user.getName(), id);
    int applied = 0;
    if (!"NONE".equals(rule)) {
      String pattern = "OUI".equals(rule) ? mac.substring(0, 6) : vendor.toLowerCase(Locale.ROOT);
      db.update("INSERT INTO network_device_rule(match_kind,pattern,device_type,created_by) VALUES(?,?,?,?) ON CONFLICT(match_kind,pattern) DO UPDATE SET device_type=EXCLUDED.device_type, created_by=EXCLUDED.created_by, created_at=now()",
          rule, pattern, type, user.getName());
      applied = discovery().reclassify(null);
    }
    return ResponseEntity.ok(Map.of("deviceType", type, "ruleApplied", applied));
  }

  @Transactional
  @PostMapping("/devices/classify-bulk")
  public ResponseEntity<?> classifyBulk(@Valid @RequestBody ClassifyBulkRequest x, Authentication user) {
    String type = x.deviceType().trim().toUpperCase(Locale.ROOT);
    if (!VendorRules.TYPES.contains(type)) return ResponseEntity.badRequest().body(Map.of("error", "유형 값이 올바르지 않습니다: " + x.deviceType()));
    int n = 0;
    for (Long id : new LinkedHashSet<>(x.ids()))
      n += db.update("UPDATE network_device SET device_type=?, type_source='MANUAL', type_score=?, classified_locked=true, classified_by=?, classified_at=now() WHERE id=?",
          type, NetworkDiscovery.MANUAL_SCORE, user.getName(), id);
    return ResponseEntity.ok(Map.of("updated", n));
  }

  /** 수동 지정을 풀고 자동 판별(OUI DB·관리자 규칙)로 되돌린다. */
  @Transactional
  @PostMapping("/devices/{id}/unlock")
  public ResponseEntity<?> unlock(@PathVariable long id) {
    int n = db.update("UPDATE network_device SET classified_locked=false, type_source='NONE', type_score=0, classified_by=NULL, classified_at=NULL WHERE id=?", id);
    if (n == 0) return ResponseEntity.notFound().build();
    discovery().reclassify(id);
    return ResponseEntity.ok(Map.of("status", "AUTO"));
  }

  /** OUI DB·규칙이 바뀐 뒤 수동 지정이 아닌 모든 장비를 다시 판별한다. */
  @Transactional
  @PostMapping("/reclassify")
  public Map<String, Object> reclassify() { return Map.of("updated", discovery().reclassify(null)); }

  @GetMapping("/rules")
  public List<Map<String, Object>> rules() {
    return db.queryForList("SELECT id,match_kind,pattern,device_type,created_by,created_at FROM network_device_rule ORDER BY created_at DESC, id DESC");
  }

  @Transactional
  @DeleteMapping("/rules/{id}")
  public ResponseEntity<?> deleteRule(@PathVariable long id) {
    if (db.update("DELETE FROM network_device_rule WHERE id=?", id) == 0) return ResponseEntity.notFound().build();
    return ResponseEntity.ok(Map.of("updated", discovery().reclassify(null)));
  }

  @PostMapping("/devices/{id}/ignore")
  public ResponseEntity<?> ignore(@PathVariable long id) { return move(id, "DISCOVERED", "IGNORED"); }

  @PostMapping("/devices/{id}/restore")
  public ResponseEntity<?> restore(@PathVariable long id) { return move(id, "IGNORED", "DISCOVERED"); }

  private ResponseEntity<?> move(long id, String from, String to) {
    int n = db.update("UPDATE network_device SET status=? WHERE id=? AND status=?", to, id, from);
    if (n == 1) return ResponseEntity.ok(Map.of("status", to));
    return db.queryForObject("SELECT count(*) FROM network_device WHERE id=?", Long.class, id) == 0 ? ResponseEntity.notFound().build()
        : ResponseEntity.status(409).body(Map.of("error", "현재 상태에서는 처리할 수 없습니다"));
  }

  static String defaultCategory(String deviceType) {
    return switch (deviceType == null ? "" : deviceType) { case "PRINTER" -> "PRINTER"; case "NETWORK" -> "NETWORK"; case "PC" -> "WORKSTATION"; case "SERVER" -> "SERVER"; case "CCTV" -> "SECURITY"; default -> "OTHER"; };
  }
  static String defaultName(String hostname, String type, String ip, String vendor) {
    if (hostname != null && !hostname.isBlank()) return hostname.trim();
    String label = switch (type == null ? "" : type) { case "PRINTER" -> "프린터"; case "NETWORK" -> "네트워크 장비"; case "PC" -> "PC"; case "SERVER" -> "서버"; case "CCTV" -> "CCTV"; case "MOBILE" -> "모바일 기기"; case "IOT" -> "IoT 장비"; default -> "장비"; };
    return (vendor != null && !vendor.isBlank() && !vendor.startsWith("임의") ? vendor + " " : "") + label + (ip == null ? "" : "-" + ip);
  }

  Map<String, Object> registerOne(long id, RegisterRequest x, String by) {
    var rows = db.queryForList("SELECT d.*, " + MANAGED + " AS managed_flag FROM network_device d WHERE d.id=?", id);
    if (rows.isEmpty()) throw new NoSuchElementException();
    var d = rows.getFirst();
    if (Boolean.TRUE.equals(d.get("managed_flag"))) throw new IllegalStateException("Agent로 관리 중인 PC는 장비 대장에 등록하지 않습니다");
    if ("REGISTERED".equals(d.get("status"))) throw new IllegalStateException("이미 장비 대장에 등록된 장비입니다");
    String mac = (String) d.get("mac"), ip = (String) d.get("ip");
    String category = x != null && x.category() != null && !x.category().isBlank() ? x.category().trim().toUpperCase(Locale.ROOT) : defaultCategory((String) d.get("device_type"));
    if (!ItEquipmentController.CATEGORIES.contains(category)) throw new IllegalArgumentException("분류 값이 올바르지 않습니다: " + category);
    String macColon = mac == null ? null : String.join(":", mac.split("(?<=\\G.{2})"));
    if (macColon != null) {
      var dup = db.queryForList("SELECT id,asset_no FROM it_equipment WHERE upper(replace(mac_address,':',''))=?", mac);
      if (!dup.isEmpty()) throw new IllegalStateException("같은 MAC의 장비가 이미 대장에 있습니다(자산번호 " + dup.getFirst().get("asset_no") + ")");
    }
    String name = x != null && x.name() != null && !x.name().isBlank() ? x.name().trim() : defaultName((String) d.get("hostname"), (String) d.get("device_type"), ip, (String) d.get("vendor"));
    String vendor = (String) d.get("vendor");
    String vendorName = vendor == null || vendor.startsWith("임의") ? null : vendor;
    Long eid = db.queryForObject("""
        INSERT INTO it_equipment(name,category,manufacturer,ip_address,mac_address,location,department,manager,status,source,notes,created_by,updated_by)
        VALUES(?,?,?,?,?,?,?,?, 'IN_USE','DISCOVERY',?,?,?) RETURNING id""", Long.class,
        name, category, vendorName, ip, macColon, nz(x == null ? null : x.location()), nz(x == null ? null : x.department()), nz(x == null ? null : x.manager()),
        "네트워크 발견으로 등록(마지막 확인 " + d.get("last_seen_at") + "). 유형·제조사는 MAC 기반 추정이므로 확인하세요.", by, by);
    String assetNo = "NW-" + String.format("%05d", eid);
    db.update("UPDATE it_equipment SET asset_no=? WHERE id=?", assetNo, eid);
    db.update("UPDATE network_device SET status='REGISTERED', equipment_id=?, registered_by=?, registered_at=now() WHERE id=?", eid, by, id);
    return Map.of("equipmentId", eid, "assetNo", assetNo);
  }

  private static String nz(String s) { return s == null || s.isBlank() ? null : s.trim(); }
}
