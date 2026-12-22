package com.assetflow.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;

/**
 * IT 장비 대장 — Agent를 설치할 수 없는 장비(서버·스토리지·네트워크·보안장비·프린터·UPS 등)의 등록·수정·삭제·CSV 가져오기/내보내기.
 * 관리자 세션 필수(SecurityConfig anyRequest().authenticated()). 입력은 모두 서버에서 검증·정규화한다.
 */
@RestController
@RequestMapping("/api/v1/admin/it-equipment")
public class ItEquipmentController {
  static final Set<String> CATEGORIES = Set.of("SERVER", "STORAGE", "NETWORK", "SECURITY", "PRINTER", "UPS", "RACK", "WORKSTATION", "OTHER");
  static final Set<String> STATUSES = Set.of("IN_USE", "SPARE", "REPAIR", "RETIRED");
  private static final Pattern IPV4 = Pattern.compile("^((25[0-5]|2[0-4]\\d|1?\\d?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1?\\d?\\d)$");
  private static final Pattern IPV6 = Pattern.compile("^[0-9a-fA-F:]{2,45}$");
  private static final Pattern MAC = Pattern.compile("^([0-9A-Fa-f]{2}[:-]?){5}[0-9A-Fa-f]{2}$");
  private static final int MAX_IMPORT = 1000;

  private final JdbcTemplate db;
  public ItEquipmentController(JdbcTemplate db) { this.db = db; }

  public record Equipment(
      @Size(max = 100) String assetNo, @NotBlank @Size(max = 255) String name, @NotBlank String category, @Size(max = 100) String subtype,
      @Size(max = 255) String manufacturer, @Size(max = 255) String model, @Size(max = 255) String serialNo,
      @Size(max = 64) String ipAddress, @Size(max = 32) String macAddress, @Size(max = 255) String osFirmware,
      @Size(max = 255) String purpose, @Size(max = 255) String location, @Size(max = 100) String rackPosition,
      @Size(max = 255) String department, @Size(max = 255) String manager, String status, String importance,
      String acquiredAt, BigDecimal acquisitionCost, Integer serviceLifeYears,
      @Size(max = 255) String vendor, @Size(max = 255) String maintenanceVendor, String maintenanceStart, String maintenanceEnd,
      String warrantyExpiresAt, @Size(max = 2000) String notes) {}
  public record ImportRequest(@Valid List<Equipment> rows) {}

  /** 정규화·검증 후 INSERT/UPDATE에 쓰는 값 배열(컬럼 순서 고정). 잘못된 값은 IllegalArgumentException(한국어 메시지). */
  static Object[] values(Equipment e) {
    String category = Objects.toString(e.category(), "").trim().toUpperCase(Locale.ROOT);
    if (!CATEGORIES.contains(category)) throw new IllegalArgumentException("분류 값이 올바르지 않습니다: " + e.category());
    String status = nz(e.status()) == null ? "IN_USE" : e.status().trim().toUpperCase(Locale.ROOT);
    if (!STATUSES.contains(status)) throw new IllegalArgumentException("상태 값이 올바르지 않습니다: " + e.status());
    String importance = nz(e.importance()) == null ? null : e.importance().trim().toUpperCase(Locale.ROOT);
    if (importance != null && !importance.matches("[ABC]")) throw new IllegalArgumentException("중요도는 A/B/C 중 하나여야 합니다: " + e.importance());
    String ip = nz(e.ipAddress());
    if (ip != null && !(IPV4.matcher(ip).matches() || (ip.contains(":") && IPV6.matcher(ip).matches()))) throw new IllegalArgumentException("IP 주소 형식이 올바르지 않습니다: " + ip);
    String mac = nz(e.macAddress());
    if (mac != null) {
      if (!MAC.matcher(mac).matches()) throw new IllegalArgumentException("MAC 주소 형식이 올바르지 않습니다: " + mac);
      String hex = mac.replaceAll("[:-]", "").toUpperCase(Locale.ROOT);
      mac = String.join(":", hex.split("(?<=\\G.{2})"));
    }
    if (e.serviceLifeYears() != null && (e.serviceLifeYears() < 0 || e.serviceLifeYears() > 100)) throw new IllegalArgumentException("내용연수는 0~100 사이여야 합니다.");
    if (e.acquisitionCost() != null && e.acquisitionCost().signum() < 0) throw new IllegalArgumentException("도입금액은 0 이상이어야 합니다.");
    return new Object[] {
        nz(e.assetNo()), e.name().trim(), category, nz(e.subtype()), nz(e.manufacturer()), nz(e.model()), nz(e.serialNo()),
        ip, mac, nz(e.osFirmware()), nz(e.purpose()), nz(e.location()), nz(e.rackPosition()), nz(e.department()), nz(e.manager()),
        status, importance, date(e.acquiredAt(), "도입일"), e.acquisitionCost(), e.serviceLifeYears(), nz(e.vendor()), nz(e.maintenanceVendor()),
        date(e.maintenanceStart(), "유지보수 시작일"), date(e.maintenanceEnd(), "유지보수 종료일"), date(e.warrantyExpiresAt(), "보증 만료일"), nz(e.notes())
    };
  }
  private static String nz(String s) { return s == null || s.isBlank() ? null : s.trim(); }
  private static java.sql.Date date(String s, String label) {
    if (nz(s) == null) return null;
    try { return java.sql.Date.valueOf(LocalDate.parse(s.trim().replace('/', '-').replace('.', '-'))); }
    catch (Exception ex) { throw new IllegalArgumentException(label + " 형식이 올바르지 않습니다(YYYY-MM-DD): " + s); }
  }

  private static final String COLS = "asset_no,name,category,subtype,manufacturer,model,serial_no,ip_address,mac_address,os_firmware,purpose,location,rack_position,department,manager,status,importance,acquired_at,acquisition_cost,service_life_years,vendor,maintenance_vendor,maintenance_start,maintenance_end,warranty_expires_at,notes";
  private static final String INSERT = "INSERT INTO it_equipment(" + COLS + ",source,created_by,updated_by) VALUES(" + "?,".repeat(26) + "?,?,?)";
  private static final String UPSERT = INSERT + " ON CONFLICT (asset_no) DO UPDATE SET " +
      Arrays.stream(COLS.split(",")).filter(c -> !c.equals("asset_no")).map(c -> c + "=EXCLUDED." + c).reduce((a, b) -> a + "," + b).orElseThrow() +
      ",source=EXCLUDED.source,updated_by=EXCLUDED.updated_by,updated_at=now() RETURNING (xmax = 0) AS inserted";

  @GetMapping
  public List<Map<String, Object>> list() {
    return db.queryForList("SELECT * FROM it_equipment ORDER BY updated_at DESC, id DESC LIMIT 5000");
  }

  @PostMapping
  public ResponseEntity<?> create(@Valid @RequestBody Equipment e, Authentication user) {
    try {
      Object[] v = values(e);
      Object[] args = Arrays.copyOf(v, v.length + 3);
      args[v.length] = "MANUAL"; args[v.length + 1] = user.getName(); args[v.length + 2] = user.getName();
      db.update(INSERT, args);
      return ResponseEntity.ok(Map.of("status", "created"));
    } catch (IllegalArgumentException ex) { return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage())); }
    catch (DuplicateKeyException ex) { return ResponseEntity.status(409).body(Map.of("error", "이미 등록된 자산번호입니다.")); }
  }

  @PutMapping("/{id}")
  public ResponseEntity<?> update(@PathVariable long id, @Valid @RequestBody Equipment e, Authentication user) {
    try {
      Object[] v = values(e);
      String set = Arrays.stream(COLS.split(",")).map(c -> c + "=?").reduce((a, b) -> a + "," + b).orElseThrow();
      Object[] args = Arrays.copyOf(v, v.length + 2);
      args[v.length] = user.getName(); args[v.length + 1] = id;
      int n = db.update("UPDATE it_equipment SET " + set + ",updated_by=?,updated_at=now() WHERE id=?", args);
      return n == 0 ? ResponseEntity.notFound().build() : ResponseEntity.ok(Map.of("status", "updated"));
    } catch (IllegalArgumentException ex) { return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage())); }
    catch (DuplicateKeyException ex) { return ResponseEntity.status(409).body(Map.of("error", "이미 등록된 자산번호입니다.")); }
  }

  @DeleteMapping("/{id}")
  public ResponseEntity<?> delete(@PathVariable long id) {
    return db.update("DELETE FROM it_equipment WHERE id=?", id) == 0 ? ResponseEntity.notFound().build() : ResponseEntity.noContent().build();
  }

  /** CSV 가져오기: 자산번호가 있으면 같은 자산번호를 갱신(업서트), 없으면 신규 등록. 행별 오류를 모아 돌려준다(성공 행은 반영). */
  @PostMapping("/import")
  public ResponseEntity<?> importRows(@Valid @RequestBody ImportRequest req, Authentication user) {
    List<Equipment> rows = req.rows() == null ? List.of() : req.rows();
    if (rows.isEmpty()) return ResponseEntity.badRequest().body(Map.of("error", "가져올 행이 없습니다."));
    if (rows.size() > MAX_IMPORT) return ResponseEntity.badRequest().body(Map.of("error", "한 번에 최대 " + MAX_IMPORT + "행까지 가져올 수 있습니다."));
    int created = 0, updated = 0; List<Map<String, Object>> errors = new ArrayList<>();
    for (int i = 0; i < rows.size(); i++) {
      try {
        Equipment e = rows.get(i);
        if (e.name() == null || e.name().isBlank()) throw new IllegalArgumentException("장비명이 비어 있습니다.");
        Object[] v = values(e);
        Object[] args = Arrays.copyOf(v, v.length + 3);
        args[v.length] = "CSV"; args[v.length + 1] = user.getName(); args[v.length + 2] = user.getName();
        if (v[0] == null) { db.update(INSERT, args); created++; }
        else { Boolean inserted = db.queryForObject(UPSERT, Boolean.class, args); if (Boolean.TRUE.equals(inserted)) created++; else updated++; }
      } catch (Exception ex) { errors.add(Map.of("row", i + 1, "error", Objects.toString(ex.getMessage(), "처리 실패"))); }
    }
    return ResponseEntity.ok(Map.of("created", created, "updated", updated, "failed", errors.size(), "errors", errors.size() > 50 ? errors.subList(0, 50) : errors));
  }

  @GetMapping(value = "/export.csv", produces = "text/csv;charset=UTF-8")
  public ResponseEntity<String> export() {
    var rows = db.queryForList("SELECT " + COLS + " FROM it_equipment ORDER BY category, name");
    StringBuilder csv = new StringBuilder("자산번호,장비명,분류,세부유형,제조사,모델,시리얼,IP,MAC,OS/펌웨어,용도,설치위치,랙위치,담당부서,담당자,상태,중요도,도입일,도입금액,내용연수,납품업체,유지보수업체,유지보수시작,유지보수종료,보증만료,비고\n");
    for (var row : rows) { int i = 0; for (Object value : row.values()) { if (i++ > 0) csv.append(','); csv.append(AssetController.csv(value)); } csv.append('\n'); }
    return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=it-equipment.csv")
        .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8)).body("\uFEFF" + csv);
  }
}
