package com.assetflow.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.util.Set;

/**
 * OTP가 필수인데 아직 설정하지 않은 관리자 세션(로그인 시 PENDING 표시)은 OTP 설정에 필요한 API만 쓸 수 있다.
 * 그 외 모든 /api/ 요청은 403 {"error":"otp_setup_required"} 로 막는다. enable 성공 시 표시가 지워진다.
 */
public final class OtpSetupGuardFilter extends OncePerRequestFilter {
  public static final String PENDING = "OTP_SETUP_PENDING";
  static final Set<String> ALLOWED = Set.of("/api/v1/auth/me", "/api/v1/auth/logout", "/api/v1/auth/totp/setup", "/api/v1/auth/totp/enable",
      "/api/v1/auth/login", "/api/v1/health");

  @Override
  protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
    var session = req.getSession(false);
    String path = req.getRequestURI();
    if (session != null && Boolean.TRUE.equals(session.getAttribute(PENDING)) && path.startsWith("/api/") && !ALLOWED.contains(path)) {
      res.setStatus(HttpServletResponse.SC_FORBIDDEN);
      res.setContentType("application/json;charset=UTF-8");
      res.getWriter().write("{\"error\":\"otp_setup_required\",\"message\":\"Google OTP 설정을 완료해야 시스템을 사용할 수 있습니다.\"}");
      return;
    }
    chain.doFilter(req, res);
  }
}
