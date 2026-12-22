package com.assetflow.api;

import jakarta.validation.Valid;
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

  /** Agent가 관리 중인 PC인지: 이 MAC이 어떤 Agent PC의 NIC이거나 자산의 대표 MAC과 같으면 관리 중이다. */
  static final String MANAGED = "(d.mac IS NOT NULL AND (EXISTS(SELECT 1 FROM network_agent_nic n WHERE n.mac=d.mac) "
      + "OR EXISTS(SELECT 1 FROM asset s WHERE upper(replace(replace(s.mac_address,':',''),'-',''))=d.mac)))";
  private static final String MANAGED_HOST = "COALESCE((SELECT s.hostname FROM network_agent_nic n JOIN asset s ON s.agent_id=n.agent_id WHERE n.mac=d.mac LIMIT 1),"
      + "(SELECT s.hostname FROM asset s WHERE d.mac IS NOT NULL AND upper(replace(replace(s.mac_address,':',''),'-',''))=d.mac LIMIT 1))";

  private final JdbcTemplate db;
  public NetworkController(JdbcTemplate db) { this.db = db; }

  @GetMapping("/devices")
  public List<Map<String, Object>> devices(@RequestParam(required = false) String status) {
    String st = status == null || status.isBlank() ? null : status.trim().toUpperCase(Locale.ROOT);
    if (st != null && !Set.of("DISCOVERED", "REGISTERED", "IGNORED").contains(st)) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, "상태 값이 올바르지 않습니다: " + status);
    return db.queryForList("""
        SELECT d.id, CASE WHEN d.mac IS NULL THEN NULL ELSE regexp_replace(d.mac,'(..)(?=.)','\\1:','g') END mac, d.ip, d.hostname, d.vendor,
               CASE WHEN %1$s THEN 'PC' ELSE d.device_type END device_type, %1$s managed, %2$s managed_hostname, d.subnet,
               a.hostname discovered_by, d.first_seen_at, d.last_seen_at, d.status, d.equipment_id, e.asset_no
        FROM network_device d LEFT JOIN asset a ON a.agent_id=d.discovered_by_agent LEFT JOIN it_equipment e ON e.id=d.equipment_id
        WHERE (?::text IS NULL OR d.status=?) AND (?::text IS DISTINCT FROM 'DISCOVERED' OR NOT %1$s)
        ORDER BY d.last_seen_at DESC, d.id DESC LIMIT 5000""".formatted(MANAGED, MANAGED_HOST), st, st, st);
  }

  @GetMapping("/subnets")
  public List<Map<String, Object>> subnets() {
    return db.queryForList("""
        SELECT s.cidr, s.gateway,
               (SELECT count(*) FROM network_subnet_agent x WHERE x.subnet_id=s.id) agent_count,
               (SELECT count(*) FROM network_device d WHERE d.subnet=s.cidr) device_count,
               (SELECT count(*) FROM network_device d WHERE d.subnet=s.cidr AND %s) managed_count, s.last_seen_at
        FROM network_subnet s ORDER BY s.cidr""".formatted(MANAGED));
  }

  @GetMapping("/summary")
  public Map<String, Object> summary() {
    var row = db.queryForMap("""
        SELECT count(*) total,
               count(*) FILTER (WHERE d.status='DISCOVERED' AND NOT %1$s) discovered,
               count(*) FILTER (WHERE d.status='REGISTERED') registered,
               count(*) FILTER (WHERE d.status='IGNORED') ignored,
               count(*) FILTER (WHERE d.status='DISCOVERED' AND d.device_type='PC' AND NOT %1$s) unmanaged_pc
        FROM network_device d""".formatted(MANAGED));
    var out = new LinkedHashMap<String, Object>(row);
    out.put("subnets", db.queryForObject("SELECT count(*) FROM network_subnet", Long.class));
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
    return switch (deviceType == null ? "" : deviceType) { case "PRINTER" -> "PRINTER"; case "NETWORK" -> "NETWORK"; case "PC" -> "WORKSTATION"; default -> "OTHER"; };
  }
  static String defaultName(String hostname, String type, String ip, String vendor) {
    if (hostname != null && !hostname.isBlank()) return hostname.trim();
    String label = switch (type == null ? "" : type) { case "PRINTER" -> "프린터"; case "NETWORK" -> "네트워크 장비"; case "PC" -> "PC"; default -> "장비"; };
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
