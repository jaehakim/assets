package com.assetflow.api;

import com.assetflow.api.ItEquipmentController.Equipment;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import java.math.BigDecimal;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ItEquipmentControllerTest {
  private static Equipment equip(String name, String category, String status, String ip, String mac, String date) {
    return new Equipment("AS-001", name, category, null, "Cisco", "C9300", "SN1", ip, mac, null, null, null, null, null, null, status, null, date, null, null, null, null, null, null, null, null);
  }

  @Test void normalizesAndValidates() {
    Object[] v = ItEquipmentController.values(equip(" 코어 스위치 ", "network", null, "10.0.0.1", "aa-bb-cc-dd-ee-ff", "2024/03/05"));
    assertEquals("코어 스위치", v[1]);
    assertEquals("NETWORK", v[2]);
    assertEquals("IN_USE", v[15], "상태 미지정 시 운영중");
    assertEquals("AA:BB:CC:DD:EE:FF", v[8], "MAC은 콜론 구분 대문자로 정규화");
    assertEquals(java.sql.Date.valueOf("2024-03-05"), v[17], "날짜는 / . 구분도 허용");
  }

  @Test void rejectsBadValuesWithKoreanMessages() {
    assertTrue(assertThrows(IllegalArgumentException.class, () -> ItEquipmentController.values(equip("a", "TOASTER", null, null, null, null))).getMessage().contains("분류"));
    assertTrue(assertThrows(IllegalArgumentException.class, () -> ItEquipmentController.values(equip("a", "SERVER", "WEIRD", null, null, null))).getMessage().contains("상태"));
    assertTrue(assertThrows(IllegalArgumentException.class, () -> ItEquipmentController.values(equip("a", "SERVER", null, "999.1.1.1", null, null))).getMessage().contains("IP"));
    assertTrue(assertThrows(IllegalArgumentException.class, () -> ItEquipmentController.values(equip("a", "SERVER", null, null, "zz:zz", null))).getMessage().contains("MAC"));
    assertTrue(assertThrows(IllegalArgumentException.class, () -> ItEquipmentController.values(equip("a", "SERVER", null, null, null, "2024-13-40"))).getMessage().contains("도입일"));
  }

  @Test void duplicateAssetNoIs409AndBadInputIs400() {
    JdbcTemplate db = mock(JdbcTemplate.class);
    when(db.update(anyString(), any(Object[].class))).thenThrow(new DuplicateKeyException("dup"));
    var c = new ItEquipmentController(db);
    var user = new TestingAuthenticationToken("admin", "x");
    assertEquals(409, c.create(equip("a", "SERVER", null, null, null, null), user).getStatusCode().value());
    assertEquals(400, c.create(equip("a", "TOASTER", null, null, null, null), user).getStatusCode().value());
  }

  @Test void importReportsPerRowErrorsAndCounts() {
    JdbcTemplate db = mock(JdbcTemplate.class);
    when(db.update(anyString(), any(Object[].class))).thenReturn(1);
    when(db.queryForObject(anyString(), org.mockito.ArgumentMatchers.eq(Boolean.class), any(Object[].class))).thenReturn(Boolean.TRUE, Boolean.FALSE);
    var c = new ItEquipmentController(db);
    var rows = List.of(equip("ok1", "SERVER", null, null, null, null), equip("ok2", "STORAGE", null, null, null, null),
        equip("bad", "TOASTER", null, null, null, null), equip("", "SERVER", null, null, null, null));
    ResponseEntity<?> r = c.importRows(new ItEquipmentController.ImportRequest(rows), new TestingAuthenticationToken("admin", "x"));
    @SuppressWarnings("unchecked") Map<String, Object> body = (Map<String, Object>) r.getBody();
    assertEquals(1, body.get("created")); assertEquals(1, body.get("updated")); assertEquals(2, body.get("failed"));
  }

  @Test void importRejectsEmptyAndOversizedBatches() {
    var c = new ItEquipmentController(mock(JdbcTemplate.class));
    var user = new TestingAuthenticationToken("admin", "x");
    assertEquals(400, c.importRows(new ItEquipmentController.ImportRequest(List.of()), user).getStatusCode().value());
    var big = new ArrayList<Equipment>(); for (int i = 0; i < 1001; i++) big.add(equip("n" + i, "SERVER", null, null, null, null));
    assertEquals(400, c.importRows(new ItEquipmentController.ImportRequest(big), user).getStatusCode().value());
  }
}
