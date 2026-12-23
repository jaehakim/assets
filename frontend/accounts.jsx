import React, { useEffect, useMemo, useState } from "react";
import QRCode from "qrcode";

/*
 * 관리자 계정 관리 + 내 보안(OTP·비밀번호).
 * OTP는 사이트별 TOTP(Google Authenticator·Microsoft Authenticator·Authy 호환). 비밀키는 서버에 암호화 저장되고 QR은 브라우저에서만 생성한다.
 * 서버: /api/v1/admin/accounts , /api/v1/auth/{me,totp/*,password}
 */
export const errText = e => { try { return JSON.parse(e.message).error || e.message; } catch { return e.message || "요청에 실패했습니다."; } };
const when = v => (v ? new Date(v).toLocaleString("ko-KR") : "-");
export const group4 = s => (s || "").replace(/(.{4})/g, "$1 ").trim();

function randomPassword() {
  const sets = ["ABCDEFGHJKLMNPQRSTUVWXYZ", "abcdefghijkmnopqrstuvwxyz", "23456789", "!@#$%^&*-_=+"];
  const all = sets.join("");
  const rnd = n => { const a = new Uint32Array(1); let x; do { crypto.getRandomValues(a); x = a[0]; } while (x >= Math.floor(4294967296 / n) * n); return x % n; };
  const chars = sets.map(s => s[rnd(s.length)]);
  while (chars.length < 16) chars.push(all[rnd(all.length)]);
  for (let i = chars.length - 1; i > 0; i--) { const j = rnd(i + 1); [chars[i], chars[j]] = [chars[j], chars[i]]; }
  return chars.join("");
}

export default function AdminAccounts({ kit }) {
  const { api, DataGrid, BtnLabel, StatusBadge, Feedback, Core16Icon } = kit;
  const [me, setMe] = useState(null);
  const [rows, setRows] = useState([]);
  const [loading, setLoading] = useState(true);
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  const [form, setForm] = useState({ username: "", displayName: "", password: "" });
  const [reset, setReset] = useState(null); // {id, username, password}
  // OTP 설정 흐름
  const [setup, setSetup] = useState(null); // {secret, uri, qr}
  const [code, setCode] = useState("");
  const [recovery, setRecovery] = useState(null); // string[]
  const [saved, setSaved] = useState(false);
  const [dis, setDis] = useState(null); // {password, code}
  const [pw, setPw] = useState(null); // {current, next, confirm}

  async function load() {
    setLoading(true);
    try { const [m, l] = await Promise.all([api("/api/v1/auth/me"), api("/api/v1/admin/accounts")]); setMe(m); setRows(l); }
    catch (e) { setMessage(`조회 실패: ${errText(e)}`); }
    finally { setLoading(false); }
  }
  useEffect(() => { load(); }, []);

  async function act(fn, ok) {
    setBusy(true);
    try { await fn(); if (ok) setMessage(ok); await load(); return true; }
    catch (e) { setMessage(`처리 실패: ${errText(e)}`); return false; }
    finally { setBusy(false); }
  }
  const post = (url, body, method = "POST") => api(url, { method, body: body === undefined ? undefined : JSON.stringify(body) });

  // ── 내 OTP ──
  async function startSetup() {
    setBusy(true); setRecovery(null); setSaved(false); setCode("");
    try {
      const r = await post("/api/v1/auth/totp/setup");
      const qr = await QRCode.toDataURL(r.otpauthUri, { width: 220, margin: 1, errorCorrectionLevel: "M" });
      setSetup({ secret: r.secret, uri: r.otpauthUri, qr });
    } catch (e) { setMessage(`OTP 설정을 시작하지 못했습니다: ${errText(e)}`); } finally { setBusy(false); }
  }
  async function enable(e) {
    e.preventDefault(); setBusy(true);
    try { const r = await post("/api/v1/auth/totp/enable", { code }); setRecovery(r.recoveryCodes); setSetup(null); setCode(""); setMessage("OTP가 활성화되었습니다. 복구 코드를 안전한 곳에 보관하세요."); await load(); }
    catch (err) { setMessage(`활성화 실패: ${errText(err)}`); } finally { setBusy(false); }
  }
  async function disable(e) {
    e.preventDefault();
    if (!confirm("OTP를 해제하면 로그인이 비밀번호만으로 가능해져 보안이 낮아집니다. 해제하시겠습니까?")) return;
    if (await act(() => post("/api/v1/auth/totp/disable", dis), "OTP를 해제했습니다.")) setDis(null);
  }
  async function changePw(e) {
    e.preventDefault();
    if (pw.next !== pw.confirm) { setMessage("새 비밀번호 확인이 일치하지 않습니다."); return; }
    if (await act(() => post("/api/v1/auth/password", { current: pw.current, next: pw.next }, "PUT"), "비밀번호를 변경했습니다.")) setPw(null);
  }
  const copy = t => navigator.clipboard?.writeText(t).then(() => setMessage("복사했습니다."), () => setMessage("복사하지 못했습니다. 직접 선택해 복사하세요."));
  function downloadCodes() {
    const blob = new Blob([`EJU IT Assets 복구 코드 (${me?.username})\n각 코드는 한 번만 사용할 수 있습니다.\n\n${recovery.join("\n")}\n`], { type: "text/plain;charset=utf-8" });
    const a = Object.assign(document.createElement("a"), { href: URL.createObjectURL(blob), download: "assetflow-recovery-codes.txt" }); a.click(); URL.revokeObjectURL(a.href);
  }

  // ── 계정 관리 ──
  async function create(e) {
    e.preventDefault();
    if (await act(() => post("/api/v1/admin/accounts", form), `'${form.username}' 계정을 만들었습니다. 최초 비밀번호는 안전한 방법으로 전달하고, 로그인 후 OTP 등록을 안내하세요.`)) setForm({ username: "", displayName: "", password: "" });
  }
  async function doReset(e) {
    e.preventDefault();
    if (await act(() => post(`/api/v1/admin/accounts/${reset.id}/reset-password`, { password: reset.password }), `'${reset.username}' 비밀번호를 재설정했습니다.`)) setReset(null);
  }

  const isSelf = r => me && r.username.toLowerCase() === me.username.toLowerCase();
  const columns = useMemo(() => [
    { field: "username", headerName: "아이디", minWidth: 150, pinned: "left" },
    { field: "display_name", headerName: "이름/부서", minWidth: 150, valueFormatter: ({ value }) => value || "-" },
    { headerName: "상태", width: 120, valueGetter: ({ data }) => (!data.enabled ? "비활성" : data.locked ? "잠김" : "활성"), cellRenderer: ({ value }) => <StatusBadge tone={{ 활성: "ok", 잠김: "warn", 비활성: "neutral" }[value]}>{value}</StatusBadge> },
    { field: "totp_enabled", headerName: "OTP", width: 110, cellRenderer: ({ value, data }) => (!value && (data?.otp_required ?? data?.otpRequired) === true) ? <StatusBadge tone="warn" icon="alert">설정 필요</StatusBadge> : <StatusBadge tone={value ? "ok" : "warn"} icon={value ? "shield" : "alert"}>{value ? "사용" : "미설정"}</StatusBadge> },
    { field: "last_login_at", headerName: "마지막 로그인", minWidth: 170, valueFormatter: ({ value }) => when(value) },
    { field: "created_by", headerName: "생성자", width: 110, valueFormatter: ({ value }) => value || "-" },
    { headerName: "관리", colId: "actions", headerClass: "no-trigger", width: 440, minWidth: 440, filter: false, sortable: false, pinned: "right", cellRenderer: ({ data: r }) => <span className="row-actions">
      <button className="grid-action" onClick={() => setReset({ id: r.id, username: r.username, password: "" })}><BtnLabel icon="lock">비밀번호</BtnLabel></button>
      {r.locked && <button className="grid-action" onClick={() => act(() => post(`/api/v1/admin/accounts/${r.id}/unlock`), "잠금을 해제했습니다.")}><BtnLabel icon="unlock">잠금 해제</BtnLabel></button>}
      {r.totp_enabled && !isSelf(r) && <button className="grid-action" onClick={() => confirm(`'${r.username}'의 OTP를 초기화할까요? 해당 관리자는 다시 등록해야 합니다.`) && act(() => post(`/api/v1/admin/accounts/${r.id}/totp-reset`), "OTP를 초기화했습니다.")}><BtnLabel icon="shield">OTP 초기화</BtnLabel></button>}
      {!isSelf(r) && <button className="grid-action" onClick={() => act(() => post(`/api/v1/admin/accounts/${r.id}`, { enabled: !r.enabled }, "PUT"), r.enabled ? "비활성화했습니다." : "활성화했습니다.")}><BtnLabel icon={r.enabled ? "ban" : "check"}>{r.enabled ? "비활성" : "활성화"}</BtnLabel></button>}
      {!isSelf(r) && <button className="danger-button grid-action" onClick={() => confirm(`'${r.username}' 계정을 삭제하시겠습니까? 복구할 수 없습니다.`) && act(() => post(`/api/v1/admin/accounts/${r.id}`, undefined, "DELETE"), "계정을 삭제했습니다.")}><BtnLabel icon="trash">삭제</BtnLabel></button>}
    </span> },
  ], [me]);

  const otpOn = !!me?.totpEnabled;
  return <section className="accounts-page">
    <div className="intro"><div><h1>관리자 계정</h1><p>관리자 계정을 추가·관리하고, 내 계정에 Google OTP(2단계 인증)를 설정합니다.</p></div>
      <div className="list-metrics"><button onClick={load} disabled={loading}><BtnLabel icon="refresh">새로고침</BtnLabel></button></div></div>
    <Feedback className="notice" text={message} />

    <article className="panel table"><div className="panel-heading"><div><h2>계정 목록</h2><p>OTP 미설정 계정은 비밀번호만으로 로그인됩니다. 5회 연속 실패하면 15분간 잠깁니다.</p></div></div>
      <DataGrid label="관리자 계정 목록" loading={loading} rows={rows} columns={columns} pageSize={20} className="accounts-grid" empty="등록된 관리자 계정이 없습니다." /></article>

    <div className="account-cards">
      <article className="panel">
        <div className="panel-heading"><div><h2>내 보안 · 2단계 인증(OTP)</h2><p>{me ? `${me.username}${me.displayName ? ` (${me.displayName})` : ""}` : "불러오는 중…"}</p></div>
          {me && <StatusBadge tone={otpOn ? "ok" : "warn"} icon={otpOn ? "shield" : "alert"}>{otpOn ? "OTP 사용 중" : "OTP 미설정"}</StatusBadge>}</div>

        {!otpOn && !setup && !recovery && <div className="otp-block">
          <p>Google Authenticator, Microsoft Authenticator, Authy 등 <b>인증 앱</b>으로 로그인 시 6자리 코드를 한 번 더 확인합니다. 이 사이트 전용으로 등록되므로 다른 시스템과 독립적입니다.</p>
          <button className="primary" onClick={startSetup} disabled={busy}><BtnLabel icon="shield">OTP 설정 시작</BtnLabel></button></div>}

        {setup && <form className="otp-setup" onSubmit={enable}>
          <ol className="otp-steps"><li>스마트폰에서 인증 앱을 엽니다.</li><li>아래 QR을 스캔하거나, <b>설정 키</b>를 직접 입력합니다. (계정: {me?.username}, 유형: 시간 기반)</li><li>앱에 표시된 <b>6자리 코드</b>를 입력하고 활성화합니다.</li></ol>
          <div className="otp-qr"><img src={setup.qr} width="220" height="220" alt="OTP 등록용 QR 코드" />
            <div><small>설정 키 (QR을 쓸 수 없을 때)</small><code className="otp-secret">{group4(setup.secret)}</code>
              <button type="button" onClick={() => copy(setup.secret)}><BtnLabel icon="copy">키 복사</BtnLabel></button></div></div>
          <label>인증 앱의 6자리 코드<input inputMode="numeric" autoComplete="one-time-code" pattern="\d{6}" maxLength={6} value={code} onChange={e => setCode(e.target.value.replace(/\D/g, ""))} placeholder="000000" required autoFocus /></label>
          <div className="form-actions"><button type="button" onClick={() => { setSetup(null); setCode(""); }}>취소</button><button type="submit" className="primary" disabled={busy || code.length !== 6}>확인 및 활성화</button></div></form>}

        {recovery && <div className="otp-recovery" role="alert">
          <h3>복구 코드 — 지금 한 번만 표시됩니다</h3>
          <p>휴대폰을 분실했을 때 OTP 대신 사용할 수 있는 1회용 코드입니다. 인쇄하거나 비밀번호 관리자에 보관하세요.</p>
          <ul>{recovery.map(c => <li key={c}><code>{c}</code></li>)}</ul>
          <div className="form-actions"><button onClick={() => copy(recovery.join("\n"))}><BtnLabel icon="copy">모두 복사</BtnLabel></button><button onClick={downloadCodes}><BtnLabel icon="download">파일로 저장</BtnLabel></button></div>
          <label className="check"><input type="checkbox" checked={saved} onChange={e => setSaved(e.target.checked)} /> 복구 코드를 안전한 곳에 보관했습니다.</label>
          <button className="primary" disabled={!saved} onClick={() => setRecovery(null)}>닫기</button></div>}

        {otpOn && !recovery && !dis && <div className="otp-block">
          <p>로그인 시 인증 앱의 6자리 코드가 필요합니다. 남은 복구 코드: <b>{me.recoveryRemaining}개</b>{me.recoveryRemaining <= 2 && <span className="warn-text"> — 부족합니다. OTP를 해제 후 다시 설정하면 새 복구 코드가 발급됩니다.</span>}</p>
          <button className="danger-button" onClick={() => setDis({ password: "", code: "" })}><BtnLabel icon="unlock">OTP 해제</BtnLabel></button></div>}

        {dis && <form className="otp-setup" onSubmit={disable}>
          <p>보안을 위해 <b>현재 비밀번호</b>와 <b>인증 코드(또는 복구 코드)</b>를 모두 입력해야 해제할 수 있습니다.</p>
          <label>현재 비밀번호<input type="password" autoComplete="current-password" value={dis.password} onChange={e => setDis({ ...dis, password: e.target.value })} required /></label>
          <label>인증 코드 / 복구 코드<input autoComplete="one-time-code" maxLength={16} value={dis.code} onChange={e => setDis({ ...dis, code: e.target.value })} required /></label>
          <div className="form-actions"><button type="button" onClick={() => setDis(null)}>취소</button><button type="submit" className="danger-button" disabled={busy}>OTP 해제</button></div></form>}

        <div className="pw-block">{!pw ? <button onClick={() => setPw({ current: "", next: "", confirm: "" })}><BtnLabel icon="lock">내 비밀번호 변경</BtnLabel></button> :
          <form className="otp-setup" onSubmit={changePw}>
            <label>현재 비밀번호<input type="password" autoComplete="current-password" value={pw.current} onChange={e => setPw({ ...pw, current: e.target.value })} required /></label>
            <label>새 비밀번호 <small>(12자 이상, 대·소문자·숫자·특수문자 중 3종)</small><input type="password" autoComplete="new-password" value={pw.next} onChange={e => setPw({ ...pw, next: e.target.value })} required minLength={12} /></label>
            <label>새 비밀번호 확인<input type="password" autoComplete="new-password" value={pw.confirm} onChange={e => setPw({ ...pw, confirm: e.target.value })} required /></label>
            <div className="form-actions"><button type="button" onClick={() => setPw(null)}>취소</button><button type="submit" className="primary" disabled={busy}>변경</button></div></form>}</div>
      </article>

      <article className="panel">
        <div className="panel-heading"><div><h2>관리자 계정 추가</h2><p>아이디는 영문·숫자·._- 3~32자, 비밀번호는 12자 이상(3종 이상 문자)입니다.</p><p className="otp-required-note">새 계정은 첫 로그인 시 Google OTP 설정이 필수입니다.</p></div></div>
        <form className="account-form" onSubmit={create}>
          <label>아이디 *<input value={form.username} onChange={e => setForm({ ...form, username: e.target.value })} required maxLength={32} autoComplete="off" /></label>
          <label>이름 / 부서<input value={form.displayName} onChange={e => setForm({ ...form, displayName: e.target.value })} maxLength={100} autoComplete="off" /></label>
          <label>최초 비밀번호 *<span className="pw-row"><input type="text" value={form.password} onChange={e => setForm({ ...form, password: e.target.value })} required minLength={12} autoComplete="new-password" /><button type="button" onClick={() => setForm({ ...form, password: randomPassword() })} title="무작위 비밀번호 생성"><BtnLabel icon="sync">생성</BtnLabel></button></span></label>
          <div className="form-actions"><button type="submit" className="primary" disabled={busy}><BtnLabel icon="plus">계정 추가</BtnLabel></button></div>
        </form>
        {reset && <form className="otp-setup reset-box" onSubmit={doReset}>
          <p><b>{reset.username}</b> 비밀번호 재설정 — 잠금도 함께 해제됩니다.</p>
          <label>새 비밀번호<span className="pw-row"><input type="text" value={reset.password} onChange={e => setReset({ ...reset, password: e.target.value })} required minLength={12} autoComplete="off" /><button type="button" onClick={() => setReset({ ...reset, password: randomPassword() })}><BtnLabel icon="sync">생성</BtnLabel></button></span></label>
          <div className="form-actions"><button type="button" onClick={() => setReset(null)}>취소</button><button type="submit" className="primary" disabled={busy}>재설정</button></div></form>}
      </article>
    </div>

  </section>;
}
