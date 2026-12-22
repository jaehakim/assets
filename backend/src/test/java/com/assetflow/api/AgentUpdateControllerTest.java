package com.assetflow.api;

import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class AgentUpdateControllerTest {
  @Test void versionComparisonIsNumeric() {
    assertTrue(AgentUpdateController.compareVersions("0.2.10", "0.2.9") > 0);
    assertTrue(AgentUpdateController.compareVersions("0.3.0", "0.2.11") > 0);
    assertEquals(0, AgentUpdateController.compareVersions("1.0.0", "1.0.0.0"));
    assertTrue(AgentUpdateController.compareVersions("0.2.9", "0.2.10") < 0);
  }
  // CR-S05 ②
  @Test void rejectsNonPeFilesAndAcceptsMinimalPeHeader() throws Exception {
    Path text = Files.createTempFile("af", ".exe");
    Files.writeString(text, "this is not an executable, just text long enough to exceed sixty four bytes of content");
    assertFalse(AgentUpdateController.isWindowsExecutable(text));
    byte[] pe = new byte[128];
    pe[0] = 'M'; pe[1] = 'Z'; pe[0x3C] = 0x40; pe[0x40] = 'P'; pe[0x41] = 'E';
    Path exe = Files.createTempFile("af", ".exe");
    Files.write(exe, pe);
    assertTrue(AgentUpdateController.isWindowsExecutable(exe));
    Files.deleteIfExists(text); Files.deleteIfExists(exe);
  }
  @Test void rejectsNotesThatAreJustAFilePath() {
    for (String bad : new String[] {"C:\\Users\\kim\\AppData\\Local\\Temp\\notes.txt", "D:/work/notes.md", "\\\\server\\share\\notes.txt", "notes.txt", "<notes.txt", "@/tmp/notes.md", "  C:\\Program Files\\x\\n.txt  "})
      assertTrue(AgentUpdateController.looksLikeFilePath(bad), bad);
    for (String ok : new String[] {"장치 등록 안정성 개선", "0.3.6: 도메인 변경 대응 (it.ejudata.co.kr)", "수집 오류 수정\n- notes.txt 처리 개선", "README.md 갱신 및 오류 수정", "", null})
      assertFalse(AgentUpdateController.looksLikeFilePath(ok), String.valueOf(ok));
  }
}
