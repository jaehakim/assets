package com.assetflow.api;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NetworkDiscoveryTest {
  static Models.NicInfo nic(String ip, int prefix, String gw, String mac) { return new Models.NicInfo("Ethernet", ip, prefix, gw, List.of(), mac); }
  static Models.Neighbor nb(String ip, String mac) { return new Models.Neighbor(ip, mac, "STALE"); }
  static Models.NetworkReport report(List<Models.NicInfo> nics, List<Models.Neighbor> n, List<Models.PrinterInfo> p) { return new Models.NetworkReport(nics, n, p); }

  @Test void macNormalizationRejectsInvalidAndMulticast() {
    assertEquals("309C23E7A904", NetworkDiscovery.normMac("30-9c-23-e7-a9-04"));
    assertEquals("309C23E7A904", NetworkDiscovery.normMac("309C23E7A904"));
    assertNull(NetworkDiscovery.normMac("FF:FF:FF:FF:FF:FF"), "브로드캐스트");
    assertNull(NetworkDiscovery.normMac("00:00:00:00:00:00"));
    assertNull(NetworkDiscovery.normMac("01:00:5E:00:00:FB"), "멀티캐스트");
    assertNull(NetworkDiscovery.normMac("zz"));
    assertNull(NetworkDiscovery.normMac(null));
  }

  @Test void cidrAndPrivateRanges() {
    assertEquals("192.168.0.0/24", NetworkDiscovery.cidr("192.168.0.126", 24));
    assertEquals("10.0.0.0/16", NetworkDiscovery.cidr("10.0.3.9", 16));
    assertEquals("172.16.0.0/12", NetworkDiscovery.cidr("172.20.1.1", 12));
    assertNull(NetworkDiscovery.cidr("10.0.0.1", 32), "/32 는 서브넷이 아님");
    assertNull(NetworkDiscovery.cidr("10.0.0.1", 4), "너무 큰 대역 거부");
    assertNull(NetworkDiscovery.cidr("999.1.1.1", 24));
    assertTrue(NetworkDiscovery.isPrivate("172.31.255.1"));
    assertFalse(NetworkDiscovery.isPrivate("172.32.0.1"));
    assertFalse(NetworkDiscovery.isPrivate("8.8.8.8"));
    assertFalse(NetworkDiscovery.isPrivate("169.254.1.1"));
    assertTrue(NetworkDiscovery.inCidr("192.168.0.200", "192.168.0.0/24"));
    assertFalse(NetworkDiscovery.inCidr("192.168.1.1", "192.168.0.0/24"));
  }

  @Test void planKeepsOnlyPrivateNeighborsInOwnSubnetAndNotSelf() {
    var r = report(List.of(nic("192.168.0.126", 24, "192.168.0.1", "30:9C:23:E7:A9:04")),
        List.of(nb("192.168.0.1", "A4:2B:B0:11:22:33"),   // 게이트웨이(유효)
            nb("192.168.0.126", "30:9C:23:E7:A9:04"),      // 자기 자신
            nb("192.168.0.255", "FF:FF:FF:FF:FF:FF"),       // 브로드캐스트
            nb("224.0.0.22", "01:00:5E:00:00:16"),          // 멀티캐스트
            nb("8.8.8.8", "00:11:22:33:44:55"),             // 공인
            nb("10.9.9.9", "00:11:22:33:44:66"),            // 다른 서브넷
            nb("192.168.0.50", "00:00:0C:AA:BB:CC")),       // Cisco
        List.of());
    var plan = NetworkDiscovery.plan(r);
    assertEquals(1, plan.nics().size());
    assertEquals("192.168.0.0/24", plan.nics().getFirst().cidr());
    assertEquals(Set.of("309C23E7A904"), plan.ownMacs());
    assertEquals(Set.of("A42BB0112233", "00000CAABBCC"), new HashSet<>(plan.devices().stream().map(NetworkDiscovery.Dev::key).toList()));
    var cisco = plan.devices().stream().filter(d -> d.key().equals("00000CAABBCC")).findFirst().orElseThrow();
    assertEquals("NETWORK", cisco.type());
    assertTrue(cisco.vendor().startsWith("Cisco"), cisco.vendor());
    assertEquals("192.168.0.0/24", cisco.subnet());
  }

  @Test void networkPrinterMergesIntoNeighborByIpOrCreatesIpKeyedDevice() {
    var r = report(List.of(nic("192.168.0.126", 24, null, "309C23E7A904")),
        List.of(nb("192.168.0.30", "00:80:77:01:02:03")),
        List.of(new Models.PrinterInfo("1층 복합기", "Brother", "IP_192.168.0.30", "192.168.0.30", false, true, false),
            new Models.PrinterInfo("회의실 프린터", "X", "IP_192.168.0.77", "192.168.0.77", false, true, false),
            new Models.PrinterInfo("USB 프린터", "Y", "USB001", null, false, false, true),
            new Models.PrinterInfo("공인 IP 프린터", "Z", "IP_8.8.8.8", "8.8.8.8", false, true, false)));
    var plan = NetworkDiscovery.plan(r);
    var byKey = new HashMap<String, NetworkDiscovery.Dev>(); plan.devices().forEach(d -> byKey.put(d.key(), d));
    assertEquals(2, byKey.size());
    assertEquals("PRINTER", byKey.get("008077010203").type());
    assertEquals("1층 복합기", byKey.get("008077010203").hostname());
    assertNull(byKey.get("ip:192.168.0.77").mac(), "MAC을 모르는 프린터는 IP 키");
    assertEquals("PRINTER", byKey.get("ip:192.168.0.77").type());
  }

  @Test void ouiHeuristics() {
    assertEquals("NETWORK", Oui.lookup("00000CAABBCC").type());
    assertEquals(Oui.RANDOM_VENDOR, Oui.lookup("DA00112233AA").vendor(), "locally administered = 임의 MAC");
    assertEquals("UNKNOWN", Oui.lookup("DA00112233AA").type());
    assertTrue(Oui.isRandom("DA00112233AA") && !Oui.isRandom("00000CAABBCC") && !Oui.isRandom(null));
    assertSame(Oui.UNKNOWN, Oui.lookup(null));
    assertSame(Oui.UNKNOWN, Oui.lookup("not-a-mac"));
  }

  @Test void fullOuiDatabaseIsLoadedAndTypedByVendorRules() {
    assertTrue(Oui.size() > 50_000, "IEEE OUI 전체 DB 내장: " + Oui.size());
    assertTrue(Oui.sourceInfo().contains("source"));
    var brother = Oui.lookup("008077010203");
    assertTrue(brother.vendor().toLowerCase().contains("brother"));
    assertEquals("PRINTER", brother.type()); assertEquals("OUI", brother.source()); assertEquals(VendorRules.STRONG, brother.score());
    assertEquals("PC", Oui.lookup("001B21AABBCC").type(), "Intel NIC");
    assertEquals(VendorRules.WEAK, Oui.lookup("001B21AABBCC").score());
    // 규칙에 없는 제조사: 제조사는 알지만 유형은 미확인(점수 0) — 틀린 추정보다 낫다
    var hp = Oui.lookup("3C5282010203");
    assertNotNull(hp.vendor()); assertEquals("UNKNOWN", hp.type()); assertEquals(0, hp.score());
    // 길이가 긴 접두어(MA-S 36bit)가 24bit보다 우선한다
    assertNotNull(Oui.vendor("0050C240D012"));
  }

  @Test void vendorRulesAvoidAmbiguousMakers() {
    assertEquals("CCTV", VendorRules.classify("Hangzhou Hikvision Digital Technology").type());
    assertEquals("NETWORK", VendorRules.classify("EFM Networks").type());
    assertEquals("SERVER", VendorRules.classify("Super Micro Computer, Inc.").type());
    for (String ambiguous : new String[] {"Apple, Inc.", "Samsung Electronics Co.,Ltd", "Huawei Technologies Co.,Ltd", "Hewlett Packard", null, ""})
      assertEquals("UNKNOWN", VendorRules.classify(ambiguous).type(), String.valueOf(ambiguous));
    assertEquals("HIGH", VendorRules.confidence(100)); assertEquals("HIGH", VendorRules.confidence(80));
    assertEquals("MEDIUM", VendorRules.confidence(70)); assertEquals("MEDIUM", VendorRules.confidence(40));
    assertEquals("LOW", VendorRules.confidence(30)); assertEquals("NONE", VendorRules.confidence(0));
  }

  @Test void orgRulesOverrideVendorRulesByOuiThenVendorName() {
    var byOui = new Oui.Rules(Map.of("008077", "NETWORK"), Map.of());
    var h = Oui.lookup("008077010203", byOui);
    assertEquals("NETWORK", h.type()); assertEquals("ORG_RULE", h.source()); assertEquals(Oui.ORG_RULE_SCORE, h.score());
    var byVendor = new Oui.Rules(Map.of(), Map.of(Oui.vendor("3C5282010203").toLowerCase(), "PC"));
    assertEquals("PC", Oui.lookup("3C5282010203", byVendor).type());
    assertEquals("UNKNOWN", Oui.lookup("DA00112233AA", byOui).type(), "임의 MAC은 규칙 대상이 아니다");
  }

  @Test void planUsesRulesAndPrinterPortOutranksOui() {
    var rules = new Oui.Rules(Map.of("008077", "NETWORK"), Map.of());
    var rep = report(List.of(nic("10.0.0.5", 24, "10.0.0.1", "AABBCC000001")), List.of(nb("10.0.0.20", "008077010203"), nb("10.0.0.21", "001B21AABBCC")), List.of());
    var devs = NetworkDiscovery.plan(rep, rules).devices();
    var a = devs.stream().filter(d -> d.ip().equals("10.0.0.20")).findFirst().orElseThrow();
    assertEquals("NETWORK", a.type()); assertEquals("ORG_RULE", a.typeSource());
    var b = devs.stream().filter(d -> d.ip().equals("10.0.0.21")).findFirst().orElseThrow();
    assertEquals("PC", b.type()); assertEquals("OUI", b.typeSource());
    var withPrinter = NetworkDiscovery.plan(report(List.of(nic("10.0.0.5", 24, "10.0.0.1", "AABBCC000001")), List.of(nb("10.0.0.21", "001B21AABBCC")),
        List.of(new Models.PrinterInfo("복합기", "drv", "IP_10.0.0.21", "10.0.0.21", false, true, false))), Oui.Rules.NONE).devices().getFirst();
    assertEquals("PRINTER", withPrinter.type()); assertEquals("PRINTER_PORT", withPrinter.typeSource()); assertEquals(NetworkDiscovery.PRINTER_PORT_SCORE, withPrinter.typeScore());
  }

  @Test void evidenceExplainsEachSource() {
    assertTrue(NetworkController.evidence("OUI", "Cisco Systems", "NETWORK", null).contains("Cisco"));
    assertTrue(NetworkController.evidence("MANUAL", "X", "PC", "admin").contains("admin"));
    assertTrue(NetworkController.evidence("PRINTER_PORT", null, "PRINTER", null).contains("포트"));
    assertTrue(NetworkController.evidence("AGENT", null, "PC", null).contains("Agent"));
    assertTrue(NetworkController.evidence(null, null, "UNKNOWN", null).contains("근거 없음"));
  }

  @Test void classifyValidatesTypeRuleAndSavesOrgRule() {
    JdbcTemplate db = mock(JdbcTemplate.class);
    var c = new NetworkController(db);
    var admin = new TestingAuthenticationToken("admin", "x");
    assertEquals(400, c.classify(1L, new NetworkController.ClassifyRequest("TOASTER", null, null), admin).getStatusCode().value());
    assertEquals(400, c.classify(1L, new NetworkController.ClassifyRequest("PC", null, "ALL"), admin).getStatusCode().value());
    when(db.queryForList(contains("SELECT mac,vendor FROM network_device WHERE id=?"), eq(9L))).thenReturn(List.of());
    assertEquals(404, c.classify(9L, new NetworkController.ClassifyRequest("PC", null, null), admin).getStatusCode().value());
    var noMac = new HashMap<String, Object>(); noMac.put("mac", null); noMac.put("vendor", null);
    when(db.queryForList(contains("SELECT mac,vendor FROM network_device WHERE id=?"), eq(2L))).thenReturn(List.of(noMac));
    assertEquals(400, c.classify(2L, new NetworkController.ClassifyRequest("PRINTER", null, "OUI"), admin).getStatusCode().value());
    assertEquals(400, c.classify(2L, new NetworkController.ClassifyRequest("PRINTER", null, "VENDOR"), admin).getStatusCode().value());
    var ok = new HashMap<String, Object>(); ok.put("mac", "3C5282010203"); ok.put("vendor", "Hewlett Packard");
    when(db.queryForList(contains("SELECT mac,vendor FROM network_device WHERE id=?"), eq(3L))).thenReturn(List.of(ok));
    assertEquals(200, c.classify(3L, new NetworkController.ClassifyRequest("printer", null, "oui"), admin).getStatusCode().value());
    verify(db).update(contains("type_source='MANUAL'"), eq("PRINTER"), eq("Hewlett Packard"), eq(100), eq("admin"), eq(3L));
    verify(db).update(contains("INSERT INTO network_device_rule"), eq("OUI"), eq("3C5282"), eq("PRINTER"), eq("admin"));
  }

  @Test void registrationMapsNewTypes() {
    assertEquals("SERVER", NetworkController.defaultCategory("SERVER"));
    assertEquals("SECURITY", NetworkController.defaultCategory("CCTV"));
    assertEquals("OTHER", NetworkController.defaultCategory("IOT"));
    assertEquals("OTHER", NetworkController.defaultCategory("MOBILE"));
    assertEquals("Hikvision CCTV-10.0.0.9", NetworkController.defaultName(null, "CCTV", "10.0.0.9", "Hikvision"));
    for (String t : VendorRules.TYPES) assertTrue(ItEquipmentController.CATEGORIES.contains(NetworkController.defaultCategory(t)), t);
  }

  @Test void oldAgentWithoutNetworkAndEmptyReportAreHarmless() {
    var plan = NetworkDiscovery.plan(report(null, null, null));
    assertTrue(plan.nics().isEmpty()); assertTrue(plan.devices().isEmpty());
    JdbcTemplate db = mock(JdbcTemplate.class);
    new NetworkDiscovery(db).syncSafely(UUID.randomUUID(), UUID.randomUUID(), report(null, null, null)); // 예외 없이 통과
  }

  @Test void syncFailureIsIsolatedByRollbackToSavepoint() {
    JdbcTemplate db = mock(JdbcTemplate.class);
    when(db.update(startsWith("DELETE FROM network_agent_nic"), any(Object[].class))).thenThrow(new RuntimeException("boom"));
    assertDoesNotThrow(() -> new NetworkDiscovery(db).syncSafely(UUID.randomUUID(), UUID.randomUUID(), report(null, null, null)));
    verify(db).execute("ROLLBACK TO SAVEPOINT network_sync");
  }

  @Test void registrationDefaults() {
    assertEquals("PRINTER", NetworkController.defaultCategory("PRINTER"));
    assertEquals("WORKSTATION", NetworkController.defaultCategory("PC"));
    assertEquals("OTHER", NetworkController.defaultCategory("UNKNOWN"));
    assertEquals("1층 복합기", NetworkController.defaultName("1층 복합기", "PRINTER", "1.1.1.1", null));
    assertEquals("Cisco 네트워크 장비-10.0.0.2", NetworkController.defaultName(null, "NETWORK", "10.0.0.2", "Cisco"));
    assertEquals("장비-10.0.0.2", NetworkController.defaultName(null, "UNKNOWN", "10.0.0.2", Oui.RANDOM_VENDOR));
  }

  @Test void registerRejectsManagedRegisteredAndBadCategory() {
    JdbcTemplate db = mock(JdbcTemplate.class);
    var c = new NetworkController(db);
    when(db.queryForList(contains("FROM network_device d WHERE d.id=?"), eq(1L))).thenReturn(List.of());
    assertThrows(NoSuchElementException.class, () -> c.registerOne(1L, null, "admin"));
    when(db.queryForList(contains("FROM network_device d WHERE d.id=?"), eq(2L))).thenReturn(List.of(new HashMap<>(Map.of("managed_flag", true, "status", "DISCOVERED"))));
    assertTrue(assertThrows(IllegalStateException.class, () -> c.registerOne(2L, null, "admin")).getMessage().contains("Agent"));
    var done = new HashMap<String, Object>(Map.of("managed_flag", false, "status", "REGISTERED", "device_type", "PRINTER"));
    when(db.queryForList(contains("FROM network_device d WHERE d.id=?"), eq(3L))).thenReturn(List.of(done));
    assertTrue(assertThrows(IllegalStateException.class, () -> c.registerOne(3L, null, "admin")).getMessage().contains("이미"));
    var ok = new HashMap<String, Object>(Map.of("managed_flag", false, "status", "DISCOVERED", "device_type", "PRINTER", "mac", "008077010203", "ip", "192.168.0.30", "last_seen_at", "x"));
    when(db.queryForList(contains("FROM network_device d WHERE d.id=?"), eq(4L))).thenReturn(List.of(ok));
    assertTrue(assertThrows(IllegalArgumentException.class, () -> c.registerOne(4L, new NetworkController.RegisterRequest(null, "TOASTER", null, null, null), "admin")).getMessage().contains("분류"));
  }

  @Test void registerCreatesEquipmentWithColonMacAndAssetNo() {
    JdbcTemplate db = mock(JdbcTemplate.class);
    var c = new NetworkController(db);
    var row = new HashMap<String, Object>(Map.of("managed_flag", false, "status", "DISCOVERED", "device_type", "PRINTER", "mac", "008077010203", "ip", "192.168.0.30",
        "vendor", "Brother", "hostname", "1층 복합기", "last_seen_at", "2026-12-22"));
    when(db.queryForList(contains("FROM network_device d WHERE d.id=?"), eq(9L))).thenReturn(List.of(row));
    when(db.queryForList(contains("FROM it_equipment WHERE upper"), eq("008077010203"))).thenReturn(List.of());
    when(db.queryForObject(contains("INSERT INTO it_equipment"), eq(Long.class), any(Object[].class))).thenReturn(42L);
    var res = c.registerOne(9L, new NetworkController.RegisterRequest(null, null, "1층", "총무과", "홍길동"), "admin");
    assertEquals("NW-00042", res.get("assetNo"));
    var args = org.mockito.ArgumentCaptor.forClass(Object[].class);
    verify(db).queryForObject(contains("INSERT INTO it_equipment"), eq(Long.class), args.capture());
    assertEquals("1층 복합기", args.getValue()[0]);
    assertEquals("PRINTER", args.getValue()[1]);
    assertEquals("Brother", args.getValue()[2]);
    assertEquals("00:80:77:01:02:03", args.getValue()[4]);
    assertEquals("1층", args.getValue()[5]);
    verify(db).update(contains("SET status='REGISTERED'"), eq(42L), eq("admin"), eq(9L));
  }

  @Test void duplicateMacInEquipmentIsConflict() {
    JdbcTemplate db = mock(JdbcTemplate.class);
    var c = new NetworkController(db);
    var row = new HashMap<String, Object>(Map.of("managed_flag", false, "status", "DISCOVERED", "device_type", "NETWORK", "mac", "00000CAABBCC", "ip", "10.0.0.2", "last_seen_at", "x"));
    when(db.queryForList(contains("FROM network_device d WHERE d.id=?"), eq(5L))).thenReturn(List.of(row));
    when(db.queryForList(contains("FROM it_equipment WHERE upper"), eq("00000CAABBCC"))).thenReturn(List.of(Map.of("id", 1L, "asset_no", "SW-001")));
    var res = c.register(5L, null, new TestingAuthenticationToken("admin", "x"));
    assertEquals(409, res.getStatusCode().value());
  }

  // ───── 서브넷 ARP 스캔(필요할 때 실행) ─────
  @Test void scannableCidrAcceptsOnlyNormalizedPrivate22To30() {
    for (String ok : new String[] {"192.168.0.0/24", "10.1.0.0/22", "172.16.5.0/30", "10.0.0.0/23"}) assertTrue(NetworkDiscovery.scannableCidr(ok), ok);
    for (String bad : new String[] {"192.168.0.5/24", "10.0.0.0/21", "10.0.0.0/8", "10.0.0.0/31", "8.8.8.0/24", "169.254.0.0/24", "192.168.0.0", "x/24", null, "192.168.0.0/24; DROP"})
      assertFalse(NetworkDiscovery.scannableCidr(bad), String.valueOf(bad));
  }

  @Test void scanReportKeepsOnlyHostsInsideRequestedCidr() {
    var r = new Models.ScanReport(1L, null, List.of(nic("192.168.0.5", 24, "192.168.0.1", "AABBCC000001")),
        List.of(new Models.ScanHost("192.168.0.20", "008077010203", "복합기-2F"), new Models.ScanHost("192.168.1.20", "008077010204", null), new Models.ScanHost("10.9.9.9", "008077010205", null)));
    var rep = NetworkDiscovery.scanReport(r, "192.168.0.0/24");
    assertEquals(1, rep.neighbors().size());
    assertEquals("복합기-2F", rep.neighbors().getFirst().name());
    var devs = NetworkDiscovery.plan(rep).devices();
    assertEquals(1, devs.size());
    assertEquals("복합기-2F", devs.getFirst().hostname());
    assertEquals("PRINTER", devs.getFirst().type());
    assertNull(NetworkDiscovery.cleanName("192.168.0.20"));
    assertNull(NetworkDiscovery.cleanName("  "));
    assertEquals("router.local", NetworkDiscovery.cleanName(" router.local "));
  }

  @Test void finishScanChecksOwnershipAndStatus() {
    JdbcTemplate db = mock(JdbcTemplate.class);
    var d = new NetworkDiscovery(db);
    var me = UUID.randomUUID();
    var rep = new Models.ScanReport(7L, null, List.of(), List.of());
    when(db.queryForList(contains("FROM network_scan WHERE id=?"), eq(7L))).thenReturn(List.of());
    assertEquals(404, d.finishScan(me, rep));
    var other = new HashMap<String, Object>(Map.of("cidr", "192.168.0.0/24", "status", "RUNNING", "agent_id", UUID.randomUUID().toString()));
    when(db.queryForList(contains("FROM network_scan WHERE id=?"), eq(7L))).thenReturn(List.of(other));
    assertEquals(409, d.finishScan(me, rep), "다른 Agent의 스캔");
    var done = new HashMap<String, Object>(Map.of("cidr", "192.168.0.0/24", "status", "DONE", "agent_id", me.toString()));
    when(db.queryForList(contains("FROM network_scan WHERE id=?"), eq(7L))).thenReturn(List.of(done));
    assertEquals(409, d.finishScan(me, rep), "이미 끝난 스캔");
    var mine = new HashMap<String, Object>(Map.of("cidr", "192.168.0.0/24", "status", "RUNNING", "agent_id", me.toString()));
    when(db.queryForList(contains("FROM network_scan WHERE id=?"), eq(7L))).thenReturn(List.of(mine));
    assertEquals(200, d.finishScan(me, new Models.ScanReport(7L, "ARP 스캔 실패", null, null)));
    verify(db).update(contains("status='FAILED'"), eq("ARP 스캔 실패"), eq(7L));
    assertEquals(200, d.finishScan(me, new Models.ScanReport(7L, null, List.of(nic("192.168.0.5", 24, null, "AABBCC000001")), List.of(new Models.ScanHost("192.168.0.20", "008077010203", null)))));
    verify(db).update(contains("status='DONE'"), eq(1), anyInt(), eq(7L));
  }

  @Test void claimScanReturnsNullWhenNothingPendingAndSurvivesDbErrors() {
    JdbcTemplate db = mock(JdbcTemplate.class);
    var d = new NetworkDiscovery(db);
    var me = UUID.randomUUID();
    assertNull(d.claimScan(me));
    when(db.queryForList(contains("UPDATE network_scan"), any(Object[].class))).thenReturn(List.of(new HashMap<>(Map.of("id", 5L, "cidr", "192.168.0.0/24"))));
    assertEquals(Map.of("id", 5L, "cidr", "192.168.0.0/24"), d.claimScan(me));
    when(db.queryForList(contains("UPDATE network_scan"), any(Object[].class))).thenThrow(new RuntimeException("db down"));
    assertNull(d.claimScan(me), "하트비트는 스캔 조회 실패로 깨지지 않는다");
  }

  @Test void scanRequestValidation() {
    JdbcTemplate db = mock(JdbcTemplate.class);
    var c = new NetworkController(db);
    var admin = new TestingAuthenticationToken("admin", "x");
    assertEquals(400, c.scan(new NetworkController.ScanRequest("8.8.8.0/24"), admin).getStatusCode().value());
    assertEquals(404, c.scan(new NetworkController.ScanRequest("192.168.0.0/24"), admin).getStatusCode().value(), "알려지지 않은 서브넷");
    when(db.queryForObject(contains("FROM network_subnet WHERE cidr=?"), eq(Long.class), eq("192.168.0.0/24"))).thenReturn(1L);
    when(db.queryForObject(contains("status IN ('PENDING','RUNNING')"), eq(Long.class), eq("192.168.0.0/24"))).thenReturn(1L);
    assertEquals(409, c.scan(new NetworkController.ScanRequest("192.168.0.0/24"), admin).getStatusCode().value(), "진행 중 중복 요청");
    when(db.queryForObject(contains("status IN ('PENDING','RUNNING')"), eq(Long.class), eq("192.168.0.0/24"))).thenReturn(0L);
    when(db.queryForObject(contains("FROM network_subnet_agent a"), eq(Long.class), eq("192.168.0.0/24"))).thenReturn(0L);
    assertEquals(409, c.scan(new NetworkController.ScanRequest("192.168.0.0/24"), admin).getStatusCode().value(), "온라인 Agent 없음");
    when(db.queryForObject(contains("FROM network_subnet_agent a"), eq(Long.class), eq("192.168.0.0/24"))).thenReturn(2L);
    when(db.queryForObject(contains("INSERT INTO network_scan"), eq(Long.class), eq("192.168.0.0/24"), eq("admin"))).thenReturn(11L);
    var ok = c.scan(new NetworkController.ScanRequest("192.168.0.0/24"), admin);
    assertEquals(200, ok.getStatusCode().value());
  }
}
