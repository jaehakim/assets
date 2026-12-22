import React, { useEffect, useMemo, useRef, useState } from "react";

/*
 * IT 장비 대장 — Agent를 설치할 수 없는 장비(서버·스토리지·네트워크·보안장비·프린터·UPS 등)를 공공기관 자산관리 양식으로 관리한다.
 * 직접 등록 · CSV 가져오기(자산번호 기준 업서트) · CSV 내보내기. 서버: /api/v1/admin/it-equipment
 * 공용 컴포넌트(api, DataGrid …)는 순환 import를 피하려고 kit 프로퍼티로 받는다.
 */
export const CATEGORIES = { SERVER: "서버", STORAGE: "스토리지", NETWORK: "네트워크", SECURITY: "보안장비", PRINTER: "프린터·복합기", UPS: "UPS·전원", RACK: "랙·함체", WORKSTATION: "워크스테이션", OTHER: "기타" };
export const STATUSES = { IN_USE: "운영중", SPARE: "예비", REPAIR: "수리중", RETIRED: "폐기" };
const STATUS_TONE = { IN_USE: "ok", SPARE: "info", REPAIR: "warn", RETIRED: "neutral" };

// 화면·CSV 공통 필드 정의: [키, 한글 라벨(CSV 머리글), 유형]
export const FIELDS = [
  ["assetNo", "자산번호"], ["name", "장비명"], ["category", "분류"], ["subtype", "세부유형"], ["manufacturer", "제조사"], ["model", "모델"],
  ["serialNo", "시리얼"], ["ipAddress", "IP"], ["macAddress", "MAC"], ["osFirmware", "OS/펌웨어"], ["purpose", "용도"], ["location", "설치위치"],
  ["rackPosition", "랙위치"], ["department", "담당부서"], ["manager", "담당자"], ["status", "상태"], ["importance", "중요도"],
  ["acquiredAt", "도입일"], ["acquisitionCost", "도입금액"], ["serviceLifeYears", "내용연수"], ["vendor", "납품업체"],
  ["maintenanceVendor", "유지보수업체"], ["maintenanceStart", "유지보수시작"], ["maintenanceEnd", "유지보수종료"], ["warrantyExpiresAt", "보증만료"], ["notes", "비고"],
];
const LABEL_TO_KEY = Object.fromEntries(FIELDS.flatMap(([k, l]) => [[l, k], [k, k], [l.toLowerCase(), k]]));
const REV = o => Object.fromEntries(Object.entries(o).flatMap(([k, v]) => [[v, k], [k, k]]));
const CATEGORY_IN = { ...REV(CATEGORIES), 프린터: "PRINTER", 복합기: "PRINTER", 전원: "UPS", 스위치: "NETWORK", 라우터: "NETWORK", 방화벽: "SECURITY", UTM: "SECURITY" };
const STATUS_IN = REV(STATUSES);
const EMPTY = Object.fromEntries(FIELDS.map(([k]) => [k, ""]));

/** RFC 4180 수준의 CSV 파서: 따옴표·이스케이프·줄바꿈·BOM 지원. */
export function parseCsv(text) {
  const rows = []; let row = [], cell = "", q = false;
  const s = text.replace(/^\uFEFF/, "");
  for (let i = 0; i < s.length; i++) {
    const c = s[i];
    if (q) { if (c === '"') { if (s[i + 1] === '"') { cell += '"'; i++; } else q = false; } else cell += c; }
    else if (c === '"') q = true;
    else if (c === ",") { row.push(cell); cell = ""; }
    else if (c === "\n" || c === "\r") { if (c === "\r" && s[i + 1] === "\n") i++; row.push(cell); cell = ""; if (row.some(x => x.trim() !== "")) rows.push(row); row = []; }
    else cell += c;
  }
  row.push(cell); if (row.some(x => x.trim() !== "")) rows.push(row);
  return rows;
}

/** CSV 행 → 서버 요청 객체. 한글 분류·상태를 코드로 바꾸고 금액의 쉼표를 제거한다. */
export function csvToEquipment(rows) {
  const [head, ...body] = rows;
  const keys = head.map(h => LABEL_TO_KEY[h.trim()] || LABEL_TO_KEY[h.trim().toLowerCase()] || null);
  if (!keys.includes("name")) throw new Error("머리글에 '장비명' 열이 없습니다. 'CSV 양식'을 내려받아 형식을 확인하세요.");
  return body.map(r => {
    const o = {};
    keys.forEach((k, i) => { if (k && (r[i] ?? "").trim() !== "") o[k] = r[i].trim(); });
    if (o.category) o.category = CATEGORY_IN[o.category] || o.category;
    if (o.status) o.status = STATUS_IN[o.status] || o.status;
    if (o.acquisitionCost) o.acquisitionCost = Number(String(o.acquisitionCost).replace(/[,원\s]/g, ""));
    if (o.serviceLifeYears) o.serviceLifeYears = Number(String(o.serviceLifeYears).replace(/[^\d]/g, ""));
    return o;
  });
}

const today = () => new Date().toISOString().slice(0, 10);
const addDays = n => new Date(Date.now() + n * 86400000).toISOString().slice(0, 10);
const errText = e => { try { return JSON.parse(e.message).error || e.message; } catch { return e.message; } };
const won = v => (v == null || v === "" ? "-" : Number(v).toLocaleString("ko-KR") + "원");

export default function ItEquipment({ kit }) {
  const { api, DataGrid, BtnLabel, StatusBadge, Feedback } = kit;
  const [rows, setRows] = useState([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState("");
  const [message, setMessage] = useState("");
  const [form, setForm] = useState(null); // null = 닫힘, {id?, ...fields}
  const [busy, setBusy] = useState(false);
  const [report, setReport] = useState(null);
  const fileRef = useRef(null);

  async function load() {
    setLoading(true);
    try { setRows(await api("/api/v1/admin/it-equipment")); setLoadError(""); }
    catch (e) { setLoadError(`조회 실패: ${errText(e)}`); }
    finally { setLoading(false); }
  }
  useEffect(() => { load(); }, []);

  const summary = useMemo(() => {
    const t = today(), soon = addDays(90);
    const byCat = {};
    rows.forEach(r => { byCat[r.category] = (byCat[r.category] || 0) + 1; });
    return {
      total: rows.length,
      inUse: rows.filter(r => r.status === "IN_USE").length,
      maintSoon: rows.filter(r => r.maintenance_end && r.maintenance_end >= t && r.maintenance_end <= soon && r.status !== "RETIRED").length,
      maintExpired: rows.filter(r => r.maintenance_end && r.maintenance_end < t && r.status !== "RETIRED").length,
      overLife: rows.filter(r => r.acquired_at && r.service_life_years && r.status !== "RETIRED" && new Date(r.acquired_at).getFullYear() + r.service_life_years <= new Date().getFullYear()).length,
      top: Object.entries(byCat).sort((a, b) => b[1] - a[1]).slice(0, 3).map(([k, n]) => `${CATEGORIES[k] || k} ${n}`).join(" · ") || "등록된 장비 없음",
    };
  }, [rows]);

  function edit(r) {
    setReport(null);
    setForm({ id: r.id, ...Object.fromEntries(FIELDS.map(([k]) => [k, r[k.replace(/[A-Z]/g, m => "_" + m.toLowerCase())] ?? ""])) });
    window.scrollTo({ top: 0, behavior: "smooth" });
  }
  const set = (k, v) => setForm(f => ({ ...f, [k]: v }));

  async function save(e) {
    e.preventDefault(); setBusy(true);
    const { id, ...f } = form;
    const body = { ...f, acquisitionCost: f.acquisitionCost === "" ? null : Number(f.acquisitionCost), serviceLifeYears: f.serviceLifeYears === "" ? null : Number(f.serviceLifeYears) };
    try {
      await api(id ? `/api/v1/admin/it-equipment/${id}` : "/api/v1/admin/it-equipment", { method: id ? "PUT" : "POST", body: JSON.stringify(body) });
      setForm(null); setMessage(id ? "장비 정보를 수정했습니다." : "장비를 등록했습니다."); await load();
    } catch (err) { setMessage(`저장 실패: ${errText(err)}`); } finally { setBusy(false); }
  }
  async function remove(r) {
    if (!confirm(`'${r.name}' 장비를 삭제하시겠습니까? 삭제하면 복구할 수 없습니다. (폐기 처리는 상태를 '폐기'로 변경하세요)`)) return;
    try { await api(`/api/v1/admin/it-equipment/${r.id}`, { method: "DELETE" }); setMessage("장비를 삭제했습니다."); await load(); }
    catch (err) { setMessage(`삭제 실패: ${errText(err)}`); }
  }

  function template() {
    const head = FIELDS.map(([, l]) => l).join(",");
    const sample = ["IT-2024-0001", "코어 스위치 A", "네트워크", "L3 스위치", "Cisco", "C9300-48P", "FOC1234ABCD", "10.0.0.1", "AA:BB:CC:DD:EE:FF", "IOS-XE 17.9", "전산실 코어망", "본관 3층 전산실", "R01-U20", "정보화담당관", "홍길동", "운영중", "A", "2024-03-05", "12500000", "6", "OO정보통신", "OO정보통신", "2024-03-05", "2027-03-04", "2027-03-04", ""].map(x => `"${x}"`).join(",");
    const blob = new Blob(["\uFEFF" + head + "\n" + sample + "\n"], { type: "text/csv;charset=utf-8" });
    const a = Object.assign(document.createElement("a"), { href: URL.createObjectURL(blob), download: "it-equipment-template.csv" });
    a.click(); URL.revokeObjectURL(a.href);
  }
  async function importFile(file) {
    if (!file) return;
    setBusy(true); setReport(null);
    try {
      const data = csvToEquipment(parseCsv(await file.text()));
      if (!data.length) throw new Error("가져올 데이터 행이 없습니다.");
      if (data.length > 1000) throw new Error("한 번에 최대 1,000행까지 가져올 수 있습니다. 파일을 나누어 올려 주세요.");
      const res = await api("/api/v1/admin/it-equipment/import", { method: "POST", body: JSON.stringify({ rows: data }) });
      setReport(res); setForm(null); setMessage(`가져오기 완료: 신규 ${res.created}건, 갱신 ${res.updated}건` + (res.failed ? `, 제외 ${res.failed}건(아래 사유 확인)` : "")); await load();
    } catch (err) { setMessage(`가져오기 실패: ${errText(err)}`); }
    finally { setBusy(false); if (fileRef.current) fileRef.current.value = ""; }
  }

  const columns = useMemo(() => [
    { field: "category", headerName: "분류", width: 120, pinned: "left", valueFormatter: ({ value }) => CATEGORIES[value] || value },
    { field: "name", headerName: "장비명", minWidth: 180, pinned: "left" },
    { field: "asset_no", headerName: "자산번호", minWidth: 130, valueFormatter: ({ value }) => value || "-" },
    { headerName: "제조사 / 모델", minWidth: 190, valueGetter: ({ data }) => [data.manufacturer, data.model].filter(Boolean).join(" ") || "-" },
    { field: "serial_no", headerName: "시리얼", minWidth: 140, valueFormatter: ({ value }) => value || "-" },
    { field: "ip_address", headerName: "IP", width: 130, cellClass: "mono", valueFormatter: ({ value }) => value || "-" },
    { headerName: "설치위치 / 랙", minWidth: 180, valueGetter: ({ data }) => [data.location, data.rack_position].filter(Boolean).join(" · ") || "-" },
    { headerName: "담당", minWidth: 150, valueGetter: ({ data }) => [data.department, data.manager].filter(Boolean).join(" / ") || "-" },
    { field: "status", headerName: "상태", width: 110, cellRenderer: ({ value }) => <StatusBadge tone={STATUS_TONE[value] || "neutral"}>{STATUSES[value] || value}</StatusBadge> },
    { field: "importance", headerName: "중요도", width: 95, valueFormatter: ({ value }) => value || "-" },
    { field: "maintenance_end", headerName: "유지보수 종료", width: 135, cellClass: ({ value, data }) => data.status !== "RETIRED" && value && value < today() ? "cell-danger" : value && value <= addDays(90) ? "cell-warn" : "", valueFormatter: ({ value }) => value || "-" },
    { field: "acquisition_cost", headerName: "도입금액", width: 130, type: "rightAligned", valueFormatter: ({ value }) => won(value) },
    { headerName: "관리", colId: "actions", width: 150, filter: false, sortable: false, pinned: "right", headerClass: "no-trigger", cellRenderer: ({ data }) => <span className="row-actions"><button className="grid-action" onClick={() => edit(data)}><BtnLabel icon="edit">수정</BtnLabel></button><button className="danger-button grid-action" onClick={() => remove(data)}><BtnLabel icon="trash">삭제</BtnLabel></button></span> },
  ], []);

  const input = (k, label, props = {}) => <label key={k}>{label}<input value={form[k] ?? ""} onChange={e => set(k, e.target.value)} {...props} /></label>;

  return <section className="equipment-page">
    <div className="intro">
      <div><h1>IT 장비 대장</h1><p>서버·네트워크·보안장비·프린터 등 Agent를 설치할 수 없는 장비를 공공기관 자산관리 양식으로 등록·관리합니다.</p></div>
      <div className="list-metrics">
        <button onClick={load} disabled={loading}><BtnLabel icon="refresh">새로고침</BtnLabel></button>
        <button onClick={template}><BtnLabel icon="download">CSV 양식</BtnLabel></button>
        <button onClick={() => fileRef.current?.click()} disabled={busy}><BtnLabel icon="upload">CSV 가져오기</BtnLabel></button>
        <a className="export-button" href="/api/v1/admin/it-equipment/export.csv"><BtnLabel icon="download">CSV 내보내기</BtnLabel></a>
        <button className="primary" onClick={() => { setReport(null); setForm({ ...EMPTY, category: "SERVER", status: "IN_USE" }); }}><BtnLabel icon="plus">장비 등록</BtnLabel></button>
        <input ref={fileRef} type="file" accept=".csv,text/csv" hidden onChange={e => importFile(e.target.files?.[0])} />
      </div>
    </div>
    {loadError && <div role="alert" className="notice error">{loadError}<button onClick={load}><BtnLabel icon="refresh">다시 시도</BtnLabel></button></div>}
    <Feedback className="notice" text={message} />
    {report && report.failed > 0 && <div className="notice error" role="alert"><b>제외된 {report.failed}행</b> (나머지 행은 정상 반영되었습니다)<ul>{report.errors.map(x => <li key={x.row}>{x.row}행: {x.error}</li>)}</ul></div>}

    <div className="stats equipment-stats">
      <article><span>전체 장비</span><strong>{summary.total}</strong><small>{summary.top}</small></article>
      <article><span>운영중</span><strong>{summary.inUse}</strong><small>폐기·예비 제외</small></article>
      <article><span>유지보수 만료 임박</span><strong>{summary.maintSoon}</strong><small>90일 이내 종료</small></article>
      <article><span>유지보수 만료</span><strong>{summary.maintExpired}</strong><small>계약 종료일 경과</small></article>
      <article><span>내용연수 도래</span><strong>{summary.overLife}</strong><small>도입연도 + 내용연수 ≤ 올해</small></article>
    </div>

    {form && <article className="panel equipment-form">
      <div className="panel-heading"><div><h2>{form.id ? "장비 정보 수정" : "장비 등록"}</h2><p>* 표시는 필수 항목입니다. 날짜는 YYYY-MM-DD 형식입니다.</p></div></div>
      <form onSubmit={save}>
        <fieldset><legend>기본 정보</legend>
          {input("name", "장비명 *", { required: true, maxLength: 255 })}
          {input("assetNo", "자산번호", { maxLength: 100, placeholder: "예: IT-2024-0001" })}
          <label>분류 *<select value={form.category} onChange={e => set("category", e.target.value)}>{Object.entries(CATEGORIES).map(([k, v]) => <option key={k} value={k}>{v}</option>)}</select></label>
          {input("subtype", "세부유형", { placeholder: "예: L3 스위치, NAS, UTM" })}
          {input("manufacturer", "제조사")}{input("model", "모델")}{input("serialNo", "시리얼")}
          <label>상태<select value={form.status || "IN_USE"} onChange={e => set("status", e.target.value)}>{Object.entries(STATUSES).map(([k, v]) => <option key={k} value={k}>{v}</option>)}</select></label>
          <label>중요도<select value={form.importance || ""} onChange={e => set("importance", e.target.value)}><option value="">미지정</option><option value="A">A (핵심)</option><option value="B">B (중요)</option><option value="C">C (일반)</option></select></label>
        </fieldset>
        <fieldset><legend>네트워크·운영</legend>
          {input("ipAddress", "IP 주소", { placeholder: "10.0.0.1" })}{input("macAddress", "MAC 주소", { placeholder: "AA:BB:CC:DD:EE:FF" })}
          {input("osFirmware", "OS / 펌웨어")}{input("purpose", "용도")}
          {input("location", "설치위치", { placeholder: "건물 · 층 · 실" })}{input("rackPosition", "랙 위치", { placeholder: "R01-U20" })}
          {input("department", "담당부서")}{input("manager", "담당자")}
        </fieldset>
        <fieldset><legend>도입·유지보수</legend>
          {input("acquiredAt", "도입일", { type: "date" })}{input("acquisitionCost", "도입금액(원)", { type: "number", min: 0, step: 1 })}
          {input("serviceLifeYears", "내용연수(년)", { type: "number", min: 0, max: 100 })}{input("vendor", "납품업체")}
          {input("maintenanceVendor", "유지보수업체")}{input("maintenanceStart", "유지보수 시작", { type: "date" })}
          {input("maintenanceEnd", "유지보수 종료", { type: "date" })}{input("warrantyExpiresAt", "보증 만료", { type: "date" })}
        </fieldset>
        <label className="wide">비고<textarea value={form.notes ?? ""} onChange={e => set("notes", e.target.value)} maxLength={2000} rows={2} /></label>
        <div className="form-actions"><button type="button" onClick={() => setForm(null)}>취소</button><button type="submit" className="primary" disabled={busy}>{form.id ? "수정 저장" : "등록"}</button></div>
      </form>
    </article>}

    <article className="panel table"><div className="panel-heading"><div><h2>장비 목록</h2><p>장비 정보를 검색·정렬하고 수정할 수 있습니다. 유지보수 종료일이 지났거나 90일 이내이면 색으로 표시합니다.</p></div></div>
      <DataGrid label="IT 장비 목록" loading={loading} rows={rows} columns={columns} pageSize={20} className="equipment-grid" emptyAction={<><button className="primary" onClick={() => { setReport(null); setForm({ ...EMPTY, category: "SERVER", status: "IN_USE" }); }}><BtnLabel icon="plus">장비 등록</BtnLabel></button><button onClick={() => fileRef.current?.click()} disabled={busy}><BtnLabel icon="upload">CSV 가져오기</BtnLabel></button></>} empty="등록된 IT 장비가 없습니다. '장비 등록' 또는 'CSV 가져오기'로 추가하세요." /></article>
  </section>;
}
