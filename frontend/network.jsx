import React, { useEffect, useMemo, useState } from "react";
import { CATEGORIES } from "./equipment.jsx";

/*
 * 네트워크 장비 — 각 PC(Agent)가 보고한 ARP 이웃·프린터 정보로 '발견된 장비'를 모으고,
 * 승인하면 IT 장비 대장에 등록한다. 서버: /api/v1/admin/network/{devices,subnets,summary}
 * 공용 컴포넌트(api, DataGrid …)는 순환 import를 피하려고 kit 프로퍼티로 받는다.
 */
const BASE = "/api/v1/admin/network";
const TYPES = { PRINTER: "프린터", NETWORK: "네트워크 장비", PC: "PC", SERVER: "서버", CCTV: "CCTV", MOBILE: "모바일 기기", IOT: "IoT 장비", UNKNOWN: "미확인" };
const TYPE_TONE = { PRINTER: "info", NETWORK: "info", PC: "neutral", SERVER: "info", CCTV: "info", MOBILE: "neutral", IOT: "neutral", UNKNOWN: "neutral" };
const CONFIDENCE = { HIGH: ["높음", "ok"], MEDIUM: ["보통", "info"], LOW: ["낮음", "warn"], NONE: ["근거 없음", "neutral"] };
const SCAN_STATUS = { PENDING: ["대기 중", "warn"], RUNNING: ["스캔 중", "info"], DONE: ["완료", "ok"], FAILED: ["실패", "danger"], EXPIRED: ["시간 초과", "neutral"] };
const RULE_KIND = { OUI: "MAC 제조사 코드(OUI)", VENDOR: "제조사 이름" };
const TYPE_FILTERS = { "": "전체 유형", UNKNOWN: "미확인(임의 MAC 제외)", RANDOM: "임의 MAC(스마트폰 등)", ...TYPES };
const HIDE_REGISTERED = "HIDE_REGISTERED"; // 화면 전용 값(서버에는 전체를 요청하고 등록됨만 걸러 낸다)
const STATUSES = { DISCOVERED: "승인 대기", REGISTERED: "등록됨", IGNORED: "무시됨" };
const STATUS_TONE = { DISCOVERED: "warn", REGISTERED: "ok", IGNORED: "neutral" };
const DEFAULT_CATEGORY = { PRINTER: "PRINTER", NETWORK: "NETWORK", SERVER: "SERVER", CCTV: "SECURITY", PC: "WORKSTATION" };

const errText = e => { try { return JSON.parse(e.message).error || e.message; } catch { return e.message || "요청에 실패했습니다."; } };
const when = v => (v ? new Date(v).toLocaleString("ko-KR") : "-");
const dash = ({ value }) => value || "-";

export default function NetworkDevices({ kit }) {
  const { api, DataGrid, BtnLabel, StatusBadge, Feedback } = kit;
  const [tab, setTab] = useState("devices");
  const [filter, setFilter] = useState(HIDE_REGISTERED); // 기본: 등록 완료(IT 장비 대장에 등록됨)된 장비는 목록에서 제외
  const [rows, setRows] = useState([]);
  const [subnets, setSubnets] = useState([]);
  const [rules, setRules] = useState([]);
  const [typeFilter, setTypeFilter] = useState("");
  const [cform, setCform] = useState(null); // 유형 수정: {id, ip, vendor, deviceType, saveRule, canOui, canVendor}
  const [bulkType, setBulkType] = useState("");
  const [summary, setSummary] = useState(null);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState("");
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  const [selected, setSelected] = useState([]);
  const [form, setForm] = useState(null); // null = 닫힘, {id, ip, name, category, location, department, manager}
  const post = (url, body) => api(`${BASE}${url}`, { method: "POST", body: body === undefined ? undefined : JSON.stringify(body) });

  async function load(status = filter) {
    setLoading(true);
    try {
      const [d, s, m, ru] = await Promise.all([
        api(`${BASE}/devices${status && status !== HIDE_REGISTERED ? `?status=${status}` : ""}`),
        api(`${BASE}/subnets`),
        api(`${BASE}/summary`),
        api(`${BASE}/rules`),
      ]);
      setRows(Array.isArray(d) ? d : []); setSubnets(Array.isArray(s) ? s : []); setSummary(m); setRules(Array.isArray(ru) ? ru : []); setLoadError(""); setSelected([]);
    } catch (e) { setLoadError(`조회 실패: ${errText(e)}`); }
    finally { setLoading(false); }
  }
  useEffect(() => { load(filter); }, [filter]);

  const shown = useMemo(() => rows.filter(r => filter === HIDE_REGISTERED && r.status === "REGISTERED" ? false : !typeFilter ? true
    : typeFilter === "RANDOM" ? r.mac_kind === "RANDOM"
    : typeFilter === "UNKNOWN" ? r.device_type === "UNKNOWN" && r.mac_kind !== "RANDOM"
    : r.device_type === typeFilter), [rows, typeFilter, filter]);

  function openClassify(r) {
    setCform({ id: r.id, ip: r.ip, vendor: r.mac_kind === "RANDOM" ? "" : (r.vendor || ""), deviceType: r.device_type || "UNKNOWN", saveRule: "NONE",
      canOui: !!r.mac, canVendor: !!r.vendor && r.mac_kind !== "RANDOM" });
    window.scrollTo({ top: 0, behavior: "smooth" });
  }
  async function submitClassify(e) {
    e.preventDefault(); setBusy(true);
    try {
      const r = await api(`${BASE}/devices/${cform.id}/classify`, { method: "PATCH", body: JSON.stringify({ deviceType: cform.deviceType, vendor: cform.vendor || null, saveRule: cform.saveRule }) });
      setCform(null); setMessage(`${cform.ip} 유형을 ${TYPES[cform.deviceType]}(으)로 지정했습니다.${r?.ruleApplied ? ` 규칙을 저장하고 ${r.ruleApplied}건을 다시 판별했습니다.` : ""}`); await load();
    } catch (err) { setMessage(`유형 수정 실패: ${errText(err)}`); } finally { setBusy(false); }
  }
  async function classifyBulk() {
    const list = selected.map(r => r.id);
    if (!list.length || !bulkType) { setMessage("장비를 선택하고 지정할 유형을 고르세요."); return; }
    if (!confirm(`${list.length}건의 유형을 '${TYPES[bulkType]}'(으)로 지정합니다. 이후 자동 판별이 덮어쓰지 않습니다.`)) return;
    setBusy(true);
    try { const r = await post("/devices/classify-bulk", { ids: list, deviceType: bulkType }); setMessage(`${r?.updated ?? 0}건의 유형을 지정했습니다.`); await load(); }
    catch (err) { setMessage(`일괄 지정 실패: ${errText(err)}`); } finally { setBusy(false); }
  }
  async function unlock(r) {
    setBusy(true);
    try { await post(`/devices/${r.id}/unlock`); setMessage(`${r.ip} 장비를 자동 판별로 되돌렸습니다.`); await load(); }
    catch (err) { setMessage(`처리 실패: ${errText(err)}`); } finally { setBusy(false); }
  }
  async function scanSubnet(r) {
    if (!confirm(`${r.cidr} 서브넷을 스캔합니다.\n\n이 서브넷에 속한 PC(Agent) 1대가 ARP 요청을 보내 응답하는 장비를 찾습니다(스캔은 약 1~2분).\nAgent가 다음 통신할 때 시작되므로 최대 5분 걸릴 수 있습니다. 계속하시겠습니까?`)) return;
    setBusy(true);
    try { await post("/subnets/scan", { cidr: r.cidr }); setMessage(`${r.cidr} 스캔을 요청했습니다. Agent가 응답하면 자동으로 진행 상태가 갱신됩니다.`); await load(); }
    catch (err) { setMessage(`스캔 요청 실패: ${errText(err)}`); } finally { setBusy(false); }
  }
  async function reclassify() {
    if (!confirm("직접 지정하지 않은 모든 장비를 현재 제조사 DB·규칙으로 다시 판별합니다. 계속하시겠습니까?")) return;
    setBusy(true);
    try { const r = await post("/reclassify"); setMessage(`${r?.updated ?? 0}건을 다시 판별했습니다.`); await load(); }
    catch (err) { setMessage(`재판별 실패: ${errText(err)}`); } finally { setBusy(false); }
  }
  async function deleteRule(r) {
    if (!confirm(`규칙을 삭제합니다(${RULE_KIND[r.match_kind]}: ${r.pattern}). 자동 판별 장비는 다시 계산됩니다.`)) return;
    setBusy(true);
    try { await api(`${BASE}/rules/${r.id}`, { method: "DELETE" }); setMessage("규칙을 삭제했습니다."); await load(); }
    catch (err) { setMessage(`삭제 실패: ${errText(err)}`); } finally { setBusy(false); }
  }

  const ids = (status) => selected.filter(r => r.status === status).map(r => r.id);

  function openRegister(r) {
    setForm({ id: r.id, ip: r.ip, name: r.hostname || `${TYPES[r.device_type] || "장비"}-${r.ip}`, category: DEFAULT_CATEGORY[r.device_type] || "OTHER", location: "", department: "", manager: "" });
    window.scrollTo({ top: 0, behavior: "smooth" });
  }
  async function submitRegister(e) {
    e.preventDefault(); setBusy(true);
    const { id, ip, ...body } = form;
    try {
      const r = await post(`/devices/${id}/register`, body);
      setForm(null); setMessage(`IT 장비 대장에 등록됨(자산번호 ${r?.assetNo || "-"})`); await load();
    } catch (err) { setMessage(`등록 실패: ${errText(err)}`); } finally { setBusy(false); }
  }
  async function registerBulk() {
    const list = ids("DISCOVERED");
    if (!list.length) { setMessage("승인 대기 상태의 장비를 선택해야 합니다."); return; }
    if (!confirm(`${list.length}건을 IT 장비 대장에 등록합니다. 계속하시겠습니까?`)) return;
    setBusy(true);
    try {
      const r = await post("/devices/register-bulk", { ids: list });
      const errs = r?.errors?.length ? ` 오류 ${r.errors.length}건: ${r.errors.slice(0, 3).join(" / ")}` : "";
      setMessage(`일괄 등록 완료: 등록 ${r?.registered ?? 0}건, 건너뜀 ${r?.skipped ?? 0}건.${errs}`); await load();
    } catch (err) { setMessage(`일괄 등록 실패: ${errText(err)}`); } finally { setBusy(false); }
  }
  async function change(r, action) { // ignore | restore
    setBusy(true);
    try { await post(`/devices/${r.id}/${action}`); setMessage(action === "ignore" ? `${r.ip} 장비를 무시 처리했습니다.` : `${r.ip} 장비를 승인 대기로 복구했습니다.`); await load(); }
    catch (err) { setMessage(`처리 실패: ${errText(err)}`); } finally { setBusy(false); }
  }
  async function ignoreBulk() {
    const list = ids("DISCOVERED");
    if (!list.length) { setMessage("승인 대기 상태의 장비를 선택해야 합니다."); return; }
    if (!confirm(`${list.length}건을 무시 처리합니다. 무시한 장비는 '무시됨' 필터에서 복구할 수 있습니다.`)) return;
    setBusy(true);
    try {
      const res = await Promise.allSettled(list.map(id => post(`/devices/${id}/ignore`)));
      const fail = res.filter(x => x.status === "rejected").length;
      setMessage(fail ? `무시 처리 ${list.length - fail}건 완료, 실패 ${fail}건` : `${list.length}건을 무시 처리했습니다.`); await load();
    } finally { setBusy(false); }
  }

  const columns = useMemo(() => [
    { field: "ip", headerName: "IP", width: 140, pinned: "left", cellClass: "mono" },
    { field: "mac", headerName: "MAC", width: 160, cellClass: "mono", valueFormatter: dash },
    { field: "vendor", headerName: "제조사", minWidth: 190, valueFormatter: dash, tooltipValueGetter: ({ data }) => data?.vendor || "" },
    { field: "device_type", headerName: "유형", width: 140, valueFormatter: ({ value }) => TYPES[value] || value || "-", cellRenderer: ({ value }) => <StatusBadge tone={TYPE_TONE[value] || "neutral"}>{TYPES[value] || value || "-"}</StatusBadge> },
    { field: "type_confidence", headerName: "판별 신뢰도", width: 130, valueFormatter: ({ value }) => (CONFIDENCE[value] || ["-"])[0],
      tooltipValueGetter: ({ data }) => data?.evidence || "",
      cellRenderer: ({ data, value }) => { const [label, tone] = CONFIDENCE[value] || ["-", "neutral"]; return <span title={data.evidence || ""}><StatusBadge tone={tone}>{label}</StatusBadge>{data.classified_locked && <span className="muted"> 수동</span>}</span>; } },
    { field: "evidence", headerName: "판별 근거", minWidth: 260, valueFormatter: dash, tooltipValueGetter: ({ data }) => data?.evidence || "" },
    { headerName: "관리 상태", minWidth: 210, valueGetter: ({ data }) => data.managed ? `Agent 관리 중 · ${data.managed_hostname || "-"}` : data.device_type === "PC" ? "Agent 미설치 후보" : "-",
      cellRenderer: ({ data, value }) => data.managed ? <StatusBadge tone="ok" icon="check">{value}</StatusBadge> : data.device_type === "PC" ? <StatusBadge tone="warn" icon="alert">{value}</StatusBadge> : "-" },
    { field: "subnet", headerName: "서브넷", width: 150, cellClass: "mono", valueFormatter: dash },
    { field: "discovered_by", headerName: "발견한 PC", minWidth: 140, valueFormatter: dash },
    { field: "first_seen_at", headerName: "처음 확인", minWidth: 165, valueFormatter: ({ value }) => when(value) },
    { field: "last_seen_at", headerName: "마지막 확인", minWidth: 165, valueFormatter: ({ value }) => when(value) },
    { field: "status", headerName: "상태", width: 120, valueFormatter: ({ value }) => STATUSES[value] || value, cellRenderer: ({ value }) => <StatusBadge tone={STATUS_TONE[value] || "neutral"}>{STATUSES[value] || value}</StatusBadge> },
    { headerName: "작업", colId: "actions", headerClass: "no-trigger", width: 330, minWidth: 330, filter: false, sortable: false, pinned: "right", cellRenderer: ({ data: r }) => <span className="row-actions">
      {r.status !== "REGISTERED" && !r.managed && <button className="grid-action" disabled={busy} aria-label={`${r.ip} 유형·제조사 수정`} onClick={() => openClassify(r)}><BtnLabel icon="edit">유형 수정</BtnLabel></button>}
      {r.classified_locked && r.status !== "REGISTERED" && <button className="grid-action" disabled={busy} aria-label={`${r.ip} 자동 판별로 되돌리기`} onClick={() => unlock(r)}><BtnLabel icon="history">자동</BtnLabel></button>}
      {r.status === "DISCOVERED" && <><button className="grid-action" disabled={busy} aria-label={`${r.ip} 장비를 IT 장비 대장에 등록`} onClick={() => openRegister(r)}><BtnLabel icon="plus">등록</BtnLabel></button>
        <button className="grid-action" disabled={busy} aria-label={`${r.ip} 장비 무시`} onClick={() => change(r, "ignore")}><BtnLabel icon="ban">무시</BtnLabel></button></>}
      {r.status === "IGNORED" && <button className="grid-action" disabled={busy} aria-label={`${r.ip} 장비 복구`} onClick={() => change(r, "restore")}><BtnLabel icon="history">복구</BtnLabel></button>}
      {r.status === "REGISTERED" && <span className="muted">{r.asset_no || "등록 완료"}</span>}
    </span> },
  ], [busy]);

  const subnetColumns = useMemo(() => [
    { field: "cidr", headerName: "서브넷(CIDR)", minWidth: 160, pinned: "left", cellClass: "mono" },
    { field: "gateway", headerName: "게이트웨이", minWidth: 140, cellClass: "mono", valueFormatter: dash },
    { field: "agent_count", headerName: "Agent 수", width: 100, type: "rightAligned" },
    { field: "online_agents", headerName: "온라인", width: 90, type: "rightAligned", valueFormatter: ({ value }) => value ?? 0 },
    { field: "device_count", headerName: "발견 장비 수", width: 130, type: "rightAligned" },
    { field: "managed_count", headerName: "관리 중 장비 수", width: 150, type: "rightAligned" },
    { field: "last_seen_at", headerName: "마지막 확인", minWidth: 170, valueFormatter: ({ value }) => when(value) },
    { field: "scan_status", headerName: "최근 스캔", minWidth: 280, valueGetter: ({ data }) => data.scan_status ? `${SCAN_STATUS[data.scan_status]?.[0] || data.scan_status} ${when(data.scan_finished_at || data.scan_requested_at)}` : "-",
      tooltipValueGetter: ({ data }) => data?.scan_error || (data?.scan_agent ? `수행 PC: ${data.scan_agent}` : ""),
      cellRenderer: ({ data }) => {
        if (!data.scan_status) return <span className="muted">스캔한 적 없음</span>;
        const [label, tone] = SCAN_STATUS[data.scan_status] || [data.scan_status, "neutral"];
        const detail = data.scan_status === "DONE" ? ` ${data.scan_found ?? 0}대 응답 · 신규 ${data.scan_new ?? 0}대`
          : data.scan_status === "FAILED" ? ` ${data.scan_error || ""}` : "";
        return <span title={data.scan_agent ? `수행 PC: ${data.scan_agent}` : ""}><StatusBadge tone={tone}>{label}</StatusBadge>{detail} <span className="muted">{when(data.scan_finished_at || data.scan_requested_at)}</span></span>;
      } },
    { headerName: "작업", colId: "actions", headerClass: "no-trigger", width: 150, filter: false, sortable: false, pinned: "right",
      cellRenderer: ({ data: r }) => { const active = r.scan_status === "PENDING" || r.scan_status === "RUNNING";
        return <button className="grid-action" disabled={busy || active || !r.online_agents} title={!r.online_agents ? "최근 15분 내 통신한 Agent PC가 없습니다" : active ? "스캔이 진행 중입니다" : "이 서브넷의 장비를 지금 스캔"} aria-label={`${r.cidr} 서브넷 지금 스캔`} onClick={() => scanSubnet(r)}><BtnLabel icon="sync">지금 스캔</BtnLabel></button>; } },
  ], [busy]);

  // 스캔 진행 중에는 15초마다 상태를 새로 고친다(결과가 오면 발견 장비 목록도 함께 갱신됨)
  useEffect(() => {
    if (!subnets.some(x => x.scan_status === "PENDING" || x.scan_status === "RUNNING")) return;
    const t = setInterval(() => load(), 15000);
    return () => clearInterval(t);
  }, [subnets]);

  const ruleColumns = useMemo(() => [
    { field: "match_kind", headerName: "기준", width: 190, valueFormatter: ({ value }) => RULE_KIND[value] || value },
    { field: "pattern", headerName: "값", minWidth: 220, cellClass: "mono" },
    { field: "device_type", headerName: "유형", width: 150, valueFormatter: ({ value }) => TYPES[value] || value, cellRenderer: ({ value }) => <StatusBadge tone={TYPE_TONE[value] || "neutral"}>{TYPES[value] || value}</StatusBadge> },
    { field: "created_by", headerName: "만든 사람", width: 140, valueFormatter: dash },
    { field: "created_at", headerName: "만든 시각", minWidth: 170, valueFormatter: ({ value }) => when(value) },
    { headerName: "작업", colId: "actions", headerClass: "no-trigger", width: 120, filter: false, sortable: false, pinned: "right",
      cellRenderer: ({ data: r }) => <button className="grid-action" disabled={busy} aria-label={`규칙 ${r.pattern} 삭제`} onClick={() => deleteRule(r)}><BtnLabel icon="trash">삭제</BtnLabel></button> },
  ], [busy]);

  const set = (k, v) => setForm(f => ({ ...f, [k]: v }));
  const s = summary || {};
  const num = v => (summary ? (v ?? 0) : "-");
  const selCount = selected.length, pending = ids("DISCOVERED").length;

  return <section className="network-page">
    <div className="intro">
      <div><h1>네트워크 장비</h1><p>Agent가 보고한 이웃(ARP)·프린터 정보로 발견된 장비를 확인하고 IT 장비 대장에 등록합니다.</p></div>
      <div className="list-metrics">
        <button className="primary" onClick={registerBulk} disabled={busy || !pending} aria-label="선택한 장비 일괄 등록"><BtnLabel icon="plus">일괄 등록{pending ? ` (${pending})` : ""}</BtnLabel></button>
        <button onClick={ignoreBulk} disabled={busy || !pending} aria-label="선택한 장비 무시"><BtnLabel icon="ban">무시</BtnLabel></button>
        <button onClick={reclassify} disabled={busy} aria-label="제조사 DB·규칙으로 다시 판별"><BtnLabel icon="refresh">재판별</BtnLabel></button>
        <button onClick={() => load()} disabled={loading} aria-label="목록 새로고침"><BtnLabel icon="refresh">새로고침</BtnLabel></button>
      </div>
    </div>
    {loadError && <div role="alert" className="notice error">{loadError}<button onClick={() => load()}><BtnLabel icon="refresh">다시 시도</BtnLabel></button></div>}
    <Feedback className="notice" text={message} />

    <div className="stats network-stats" role="group" aria-label="네트워크 장비 현황 요약">
      <article title="발견됨 · 검토 필요" className={s.discovered > 0 ? "attn" : ""}><span>승인 대기</span><strong>{num(s.discovered)}</strong><small>발견됨 · 검토 필요</small></article>
      <article title="관리 대상 점검 필요" className={s.unmanaged_pc > 0 ? "attn" : ""}><span>Agent 미설치 PC 후보</span><strong>{num(s.unmanaged_pc)}</strong><small>관리 대상 점검 필요</small></article>
      <article title="직접 지정 또는 규칙 필요" className={s.unclassified > 0 ? "attn" : ""}><span>유형 미확인</span><strong>{num(s.unclassified)}</strong><small>직접 지정 또는 규칙 필요</small></article>
      <article title="ARP·프린터·스캔 기준"><span>전체 발견</span><strong>{num(s.total)}</strong><small>ARP·프린터·스캔 기준</small></article>
      <article title="IT 장비 대장 반영 · 목록 기본 제외"><span>등록됨</span><strong>{num(s.registered)}</strong><small>IT 장비 대장 반영 · 목록 기본 제외</small></article>
      <article title="복구 가능"><span>무시됨</span><strong>{num(s.ignored)}</strong><small>복구 가능</small></article>
      <article title="스마트폰·가상 NIC 추정"><span>임의 MAC</span><strong>{num(s.random_mac)}</strong><small>스마트폰·가상 NIC 추정</small></article>
      <article title="발견된 대역"><span>서브넷</span><strong>{num(s.subnets)}</strong><small>발견된 대역</small></article>
    </div>

    {cform && <article className="panel network-form">
      <div className="panel-heading"><div><h2>유형·제조사 수정</h2><p>{cform.ip} 장비의 유형을 직접 지정합니다. 지정한 값은 자동 판별이 덮어쓰지 않으며 '자동' 버튼으로 되돌릴 수 있습니다.</p></div></div>
      <form onSubmit={submitClassify}>
        <label>유형<select value={cform.deviceType} onChange={e => setCform(f => ({ ...f, deviceType: e.target.value }))}>{Object.entries(TYPES).map(([k, v]) => <option key={k} value={k}>{v}</option>)}</select></label>
        <label>제조사(비우면 현재 값 유지)<input value={cform.vendor} onChange={e => setCform(f => ({ ...f, vendor: e.target.value }))} maxLength={255} /></label>
        <label>규칙으로 저장<select value={cform.saveRule} onChange={e => setCform(f => ({ ...f, saveRule: e.target.value }))}>
          <option value="NONE">이 장비에만 적용</option>
          {cform.canOui && <option value="OUI">같은 MAC 제조사 코드(앞 6자리)의 모든 장비에 적용</option>}
          {cform.canVendor && <option value="VENDOR">같은 제조사 이름의 모든 장비에 적용</option>}
        </select></label>
        <div className="form-actions"><button type="button" onClick={() => setCform(null)}>취소</button><button type="submit" className="primary" disabled={busy}>저장</button></div>
      </form>
    </article>}

    {form && <article className="panel network-form">
      <div className="panel-heading"><div><h2>IT 장비 대장에 등록</h2><p>{form.ip} 장비를 등록합니다. 비워 두면 서버 기본값이 적용됩니다.</p></div></div>
      <form onSubmit={submitRegister}>
        <label>이름<input value={form.name} onChange={e => set("name", e.target.value)} maxLength={255} /></label>
        <label>분류<select value={form.category} onChange={e => set("category", e.target.value)}>{Object.entries(CATEGORIES).map(([k, v]) => <option key={k} value={k}>{v}</option>)}</select></label>
        <label>설치 위치<input value={form.location} onChange={e => set("location", e.target.value)} placeholder="건물 · 층 · 실" /></label>
        <label>담당 부서<input value={form.department} onChange={e => set("department", e.target.value)} /></label>
        <label>담당자<input value={form.manager} onChange={e => set("manager", e.target.value)} /></label>
        <div className="form-actions"><button type="button" onClick={() => setForm(null)}>취소</button><button type="submit" className="primary" disabled={busy}>등록</button></div>
      </form>
    </article>}

    <div className="net-tabs" role="tablist" aria-label="네트워크 장비 보기">
      {[["devices", "발견된 장비"], ["subnets", "서브넷"], ["rules", `분류 규칙${rules.length ? ` (${rules.length})` : ""}`]].map(([k, l]) => <button key={k} role="tab" id={`net-tab-${k}`} aria-selected={tab === k} aria-controls={`net-panel-${k}`} className={tab === k ? "on" : ""} onClick={() => setTab(k)}>{l}</button>)}
    </div>

    {tab === "devices" && <article className="panel table" role="tabpanel" id="net-panel-devices" aria-labelledby="net-tab-devices">
      <div className="panel-heading"><div><h2>발견된 장비</h2><p>체크박스로 여러 건을 선택해 일괄 등록·무시할 수 있습니다. PC가 이미 통신한 이웃(ARP)·프린터 기준이라 일부만 보입니다 — <button type="button" className="net-link" onClick={() => setTab("subnets")}>서브넷 탭에서 지금 스캔</button>으로 전체를 찾을 수 있습니다.{selCount > 0 && ` 선택 ${selCount}건 중 승인 대기 ${pending}건이 처리 대상입니다.`}</p></div>
        <label className="net-filter">유형<select aria-label="유형 필터" value={typeFilter} onChange={e => setTypeFilter(e.target.value)}>{Object.entries(TYPE_FILTERS).map(([k, v]) => <option key={k} value={k}>{v}</option>)}</select></label>
        <label className="net-filter">선택 항목 유형 지정<select aria-label="일괄 유형 지정" value={bulkType} onChange={e => setBulkType(e.target.value)}><option value="">유형 선택</option>{Object.entries(TYPES).map(([k, v]) => <option key={k} value={k}>{v}</option>)}</select></label>
        <button onClick={classifyBulk} disabled={busy || !selCount || !bulkType} aria-label="선택한 장비 유형 일괄 지정"><BtnLabel icon="edit">유형 지정</BtnLabel></button>
        <label className="net-filter">상태<select aria-label="상태 필터" value={filter} onChange={e => setFilter(e.target.value)}><option value={HIDE_REGISTERED}>등록 완료 제외</option><option value="">전체</option>{Object.entries(STATUSES).map(([k, v]) => <option key={k} value={k}>{v}</option>)}</select></label></div>
      <DataGrid label="발견된 장비 목록" loading={loading} rows={shown} columns={columns} pageSize={20} className="network-grid" multiSelect onSelectionChange={setSelected} getRowId={({ data }) => data.id}
        emptyAction={<button onClick={() => load()} disabled={loading}><BtnLabel icon="refresh">새로고침</BtnLabel></button>}
        empty={loadError ? "목록을 불러오지 못했습니다." : "발견된 장비가 없습니다. Agent가 이웃(ARP)·프린터 정보를 보고하면 여기에 표시됩니다."} /></article>}

    {tab === "rules" && <article className="panel table" role="tabpanel" id="net-panel-rules" aria-labelledby="net-tab-rules">
      <div className="panel-heading"><div><h2>분류 규칙</h2><p>'유형 수정'에서 규칙으로 저장한 값입니다. 같은 제조사 코드·이름의 장비는 앞으로 자동으로 이 유형으로 판별됩니다.{s.oui_entries ? ` 내장 제조사 DB ${Number(s.oui_entries).toLocaleString("ko-KR")}건.` : ""}</p></div></div>
      <DataGrid label="분류 규칙 목록" loading={loading} rows={rules} columns={ruleColumns} pageSize={20} className="network-grid"
        empty="저장된 규칙이 없습니다. 발견된 장비에서 '유형 수정' 후 규칙으로 저장하면 여기에 표시됩니다." /></article>}

    {tab === "subnets" && <article className="panel table" role="tabpanel" id="net-panel-subnets" aria-labelledby="net-tab-subnets">
      <div className="panel-heading"><div><h2>서브넷</h2><p>Agent가 속한 대역별 발견·관리 현황입니다. [지금 스캔]은 필요할 때만 실행하며, 그 서브넷의 PC 1대가 ARP 요청으로 응답하는 장비(프린터·공유기 포함)를 찾습니다. 상시 스캔은 하지 않습니다.</p></div></div>
      <DataGrid label="서브넷 목록" loading={loading} rows={subnets} columns={subnetColumns} pageSize={20} className="network-grid"
        empty={loadError ? "목록을 불러오지 못했습니다." : "확인된 서브넷이 없습니다."} /></article>}
  </section>;
}
