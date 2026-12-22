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
    assertEquals("Cisco", cisco.vendor());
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
    assertSame(Oui.UNKNOWN, Oui.lookup("102030405060"));
    assertSame(Oui.UNKNOWN, Oui.lookup(null));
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
}
