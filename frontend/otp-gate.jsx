import React, { useState } from "react";
import QRCode from "qrcode";
import { errText, group4 } from "./accounts.jsx";
import "./styles/otp-gate.css";

/*
 * 관리자 첫 로그인 직후 Google OTP 설정을 강제하는 전체 화면.
 * 서버는 제한 세션에서 /auth/{me,logout,totp/setup,totp/enable} 외 모든 /api/** 를 403 otp_setup_required 로 막는다.
 * 설정 흐름(QR은 브라우저에서 생성, 복구 코드 1회 표시)은 accounts.jsx "내 보안" 카드와 같다.
 */
const STEPS = ["인증 앱 설치", "QR 스캔", "6자리 코드 입력", "복구 코드 보관"];
const APPS = ["Google Authenticator", "Microsoft Authenticator", "Authy"];

export default function OtpSetupGate({ me, kit, onDone, onLogout }) {
  const { api, BtnLabel, LogoMark } = kit;
  const [stage, setStage] = useState(0); // 0 설치 · 1 QR · 2 코드 · 3 복구 코드
  const [setup, setSetup] = useState(null); // {secret, qr}
  const [code, setCode] = useState("");
  const [recovery, setRecovery] = useState(null);
  const [saved, setSaved] = useState(false);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState({ tone: "", text: "" });
  const fail = text => setMessage({ tone: "error", text });
  const info = text => setMessage({ tone: "ok", text });
  const post = (url, body) => api(url, { method: "POST", body: body === undefined ? undefined : JSON.stringify(body) });
  const expired = e => { if (e?.status === 401) { onLogout(); return true; } return false; };

  async function startSetup() {
    setBusy(true); setMessage({ tone: "", text: "" });
    try {
      const r = await post("/api/v1/auth/totp/setup");
      const qr = await QRCode.toDataURL(r.otpauthUri, { width: 220, margin: 1, errorCorrectionLevel: "M" });
      setSetup({ secret: r.secret, qr }); setCode(""); setStage(1);
    } catch (e) { if (!expired(e)) fail(`OTP 설정을 시작하지 못했습니다: ${errText(e)}`); } finally { setBusy(false); }
  }
  async function enable(e) {
    e.preventDefault(); setBusy(true); setMessage({ tone: "", text: "" });
    try { const r = await post("/api/v1/auth/totp/enable", { code }); setRecovery(r.recoveryCodes || []); setSetup(null); setCode(""); setSaved(false); setStage(3); }
    catch (err) { if (!expired(err)) { fail(`활성화 실패: ${errText(err)}`); setCode(""); } } finally { setBusy(false); }
  }
  const copy = t => navigator.clipboard?.writeText(t).then(() => info("복사했습니다."), () => fail("복사하지 못했습니다. 직접 선택해 복사하세요."));
  function downloadCodes() {
    const blob = new Blob([`EJU IT Assets 복구 코드 (${me?.username})\n각 코드는 한 번만 사용할 수 있습니다.\n\n${recovery.join("\n")}\n`], { type: "text/plain;charset=utf-8" });
    const a = Object.assign(document.createElement("a"), { href: URL.createObjectURL(blob), download: "assetflow-recovery-codes.txt" }); a.click(); URL.revokeObjectURL(a.href);
  }

  return <div className="otp-gate" role="main">
    <header className="og-bar">
      <b className="og-brand">{LogoMark ? <LogoMark size={28} /> : null}<span>AssetFlow</span></b>
      <button type="button" className="og-logout" onClick={onLogout}>{BtnLabel ? <BtnLabel icon="logout">로그아웃</BtnLabel> : "로그아웃"}</button>
    </header>
    <section className="og-card" aria-labelledby="og-title">
      <span className="og-kicker">{me?.username ? `${me.username} · 보안 설정` : "보안 설정"}</span>
      <h1 id="og-title">2단계 인증(OTP) 설정이 필요합니다</h1>
      <p className="og-lead">관리자 계정은 보안을 위해 첫 로그인 시 Google OTP 설정이 필수입니다. 설정을 마치기 전에는 시스템을 사용할 수 없습니다.</p>

      <ol className="og-steps" aria-label="설정 단계">
        {STEPS.map((t, i) => <li key={t} className={i < stage ? "done" : i === stage ? "on" : ""} aria-current={i === stage ? "step" : undefined}><i>{i < stage ? "✓" : i + 1}</i><span>{t}</span></li>)}
      </ol>

      {message.text && <p className={`og-msg ${message.tone}`} role="alert">{message.text}</p>}

      {stage === 0 && <div className="og-body">
        <p>스마트폰에 아래 인증 앱 중 하나를 설치하세요. 이미 설치되어 있다면 다음으로 진행합니다.</p>
        <ul className="og-apps">{APPS.map(a => <li key={a}>{a}</li>)}</ul>
        <div className="og-actions"><button type="button" className="og-primary" onClick={startSetup} disabled={busy}>{busy ? "준비 중…" : "다음: QR 코드 만들기"}</button></div>
      </div>}

      {stage === 1 && setup && <div className="og-body">
        <p>인증 앱에서 <b>계정 추가 → QR 스캔</b>을 선택해 아래 QR을 스캔하세요. 스캔할 수 없으면 <b>설정 키</b>를 직접 입력합니다. (유형: 시간 기반)</p>
        <div className="og-qr"><img src={setup.qr} width="220" height="220" alt="OTP 등록용 QR 코드" />
          <div><small>설정 키 (QR을 쓸 수 없을 때)</small><code className="og-secret">{group4(setup.secret)}</code>
            <button type="button" onClick={() => copy(setup.secret)}>{BtnLabel ? <BtnLabel icon="copy">키 복사</BtnLabel> : "키 복사"}</button></div></div>
        <div className="og-actions"><button type="button" className="og-primary" onClick={() => { setMessage({ tone: "", text: "" }); setStage(2); }}>다음: 코드 입력</button></div>
      </div>}

      {stage === 2 && <form className="og-body" onSubmit={enable}>
        <label>인증 앱에 표시된 6자리 코드
          <input inputMode="numeric" autoComplete="one-time-code" pattern="\d{6}" maxLength={6} value={code} onChange={e => setCode(e.target.value.replace(/\D/g, ""))} placeholder="000000" required autoFocus /></label>
        <div className="og-actions"><button type="button" onClick={() => { setMessage({ tone: "", text: "" }); setStage(1); }}>이전</button>
          <button type="submit" className="og-primary" disabled={busy || code.length !== 6}>{busy ? "확인 중…" : "확인 및 활성화"}</button></div>
      </form>}

      {stage === 3 && recovery && <div className="og-body og-recovery">
        <h2>복구 코드 — 지금 한 번만 표시됩니다</h2>
        <p>휴대폰을 분실했을 때 OTP 대신 사용할 수 있는 1회용 코드입니다. 인쇄하거나 비밀번호 관리자에 보관하세요.</p>
        <ul>{recovery.map(c => <li key={c}><code>{c}</code></li>)}</ul>
        <div className="og-actions og-row"><button type="button" onClick={() => copy(recovery.join("\n"))}>{BtnLabel ? <BtnLabel icon="copy">모두 복사</BtnLabel> : "모두 복사"}</button>
          <button type="button" onClick={downloadCodes}>{BtnLabel ? <BtnLabel icon="download">파일로 저장</BtnLabel> : "파일로 저장"}</button></div>
        <label className="og-check"><input type="checkbox" checked={saved} onChange={e => setSaved(e.target.checked)} /> 복구 코드를 안전한 곳에 보관했습니다.</label>
        <div className="og-actions"><button type="button" className="og-primary" disabled={!saved} onClick={onDone}>계속</button></div>
      </div>}
    </section>
  </div>;
}
