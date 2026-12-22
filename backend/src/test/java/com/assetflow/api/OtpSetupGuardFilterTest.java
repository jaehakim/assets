package com.assetflow.api;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.junit.jupiter.api.Assertions.*;

class OtpSetupGuardFilterTest {
  private static MockHttpServletResponse run(String path, boolean pending) throws Exception {
    var req = new MockHttpServletRequest("GET", path);
    if (pending) req.getSession(true).setAttribute(OtpSetupGuardFilter.PENDING, Boolean.TRUE);
    var res = new MockHttpServletResponse(); var chain = new MockFilterChain();
    new OtpSetupGuardFilter().doFilter(req, res, chain);
    if (chain.getRequest() != null) res.setStatus(200); // 통과한 요청 표시
    return res;
  }

  @Test void pendingSessionIsBlockedFromEverythingExceptOtpSetup() throws Exception {
    for (String p : new String[]{"/api/v1/assets", "/api/v1/admin/accounts", "/api/v1/admin/it-equipment", "/api/v1/auth/password", "/api/v1/auth/totp/disable"}) {
      var r = run(p, true);
      assertEquals(403, r.getStatus(), p);
      assertTrue(r.getContentAsString().contains("otp_setup_required"), p);
    }
    for (String p : new String[]{"/api/v1/auth/me", "/api/v1/auth/logout", "/api/v1/auth/totp/setup", "/api/v1/auth/totp/enable", "/api/v1/health"})
      assertEquals(200, run(p, true).getStatus(), p);
  }

  @Test void normalSessionsAndNonApiRequestsAreNotAffected() throws Exception {
    assertEquals(200, run("/api/v1/assets", false).getStatus());
    assertEquals(200, run("/index.html", true).getStatus(), "정적 파일은 막지 않는다(화면은 로드되어야 게이트를 보여줄 수 있다)");
  }
}
