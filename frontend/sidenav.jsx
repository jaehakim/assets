import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";

/*
 * 사이드 메뉴 — 데이터 기반(menuGroups). 메뉴가 늘어나도 코드 수정 없이 항목만 추가하면 된다.
 *   group: { id, title, items: [{ name, icon, keywords?: string[], badge?: string|number, hidden?: boolean }] }
 * 기능: ① 그룹 접기/펼치기(현재 화면이 속한 그룹은 자동 펼침) ② 즐겨찾기(★) — 상단 "즐겨찾기" 그룹에 고정
 *       ③ 메뉴 검색(항목이 SEARCH_MIN개 이상일 때 표시, "/" 로 포커스, Enter 로 첫 결과 열기)
 * 즐겨찾기·접힘 상태는 관리자 계정별로 브라우저에 저장한다(localStorage). 계정 체계가 서버 저장을 지원하면 같은 형태로 이전한다.
 */
const SEARCH_MIN = 8;
const MAX_FAVORITES = 10;
const storageKey = user => `assetflow.nav.v1.${user}`;

function readPrefs(user) {
  try {
    const v = JSON.parse(localStorage.getItem(storageKey(user)) || "{}");
    return { fav: Array.isArray(v.fav) ? v.fav.filter(x => typeof x === "string") : [], collapsed: v.collapsed && typeof v.collapsed === "object" ? v.collapsed : {} };
  } catch { return { fav: [], collapsed: {} }; }
}

export function useNavPrefs(user) {
  const [prefs, setPrefs] = useState(() => readPrefs(user));
  useEffect(() => { setPrefs(readPrefs(user)); }, [user]);
  const update = useCallback(fn => setPrefs(prev => {
    const next = fn(prev);
    try { localStorage.setItem(storageKey(user), JSON.stringify(next)); } catch { /* 저장 불가(사생활 보호 모드) — 세션 동안만 유지 */ }
    return next;
  }), [user]);
  return { prefs, update };
}

export function SideNav({ groups, active, onOpen, user, Icon }) {
  const { prefs, update } = useNavPrefs(user);
  const [filter, setFilter] = useState("");
  const [notice, setNotice] = useState("");
  const searchRef = useRef(null);

  const visibleGroups = useMemo(() => groups.map(g => ({ ...g, items: g.items.filter(i => !i.hidden) })).filter(g => g.items.length), [groups]);
  const all = useMemo(() => visibleGroups.flatMap(g => g.items.map(i => ({ ...i, group: g.id }))), [visibleGroups]);
  const byName = useMemo(() => new Map(all.map(i => [i.name, i])), [all]);
  const favorites = prefs.fav.map(n => byName.get(n)).filter(Boolean); // 사라진 메뉴는 조용히 무시
  const showSearch = all.length >= SEARCH_MIN;
  const q = filter.trim().toLowerCase();
  const results = q ? all.filter(i => (i.name + " " + (i.keywords || []).join(" ")).toLowerCase().includes(q)) : null;
  const activeGroup = byName.get(active)?.group;

  useEffect(() => {
    if (!showSearch) return undefined;
    const key = e => {
      if (e.key !== "/" || e.ctrlKey || e.metaKey || e.altKey) return;
      const t = e.target;
      if (t instanceof HTMLElement && (t.isContentEditable || /^(INPUT|TEXTAREA|SELECT)$/.test(t.tagName))) return;
      e.preventDefault();
      searchRef.current?.focus();
    };
    document.addEventListener("keydown", key);
    return () => document.removeEventListener("keydown", key);
  }, [showSearch]);

  const toggleFav = name => {
    const has = prefs.fav.includes(name);
    if (!has && prefs.fav.length >= MAX_FAVORITES) { setNotice(`즐겨찾기는 최대 ${MAX_FAVORITES}개까지 고정할 수 있습니다.`); return; }
    setNotice(has ? `'${name}' 즐겨찾기를 해제했습니다.` : `'${name}'을(를) 즐겨찾기에 추가했습니다.`);
    update(p => ({ ...p, fav: has ? p.fav.filter(n => n !== name) : [...p.fav, name] }));
  };
  const toggleGroup = id => update(p => ({ ...p, collapsed: { ...p.collapsed, [id]: !p.collapsed[id] } }));

  // 컴포넌트가 아닌 렌더 함수: 렌더링마다 재마운트되어 포커스를 잃지 않게 한다.
  const row = (item, scope) => {
    const on = active === item.name;
    const fav = prefs.fav.includes(item.name);
    return <div className={`nav-row ${on ? "on" : ""} ${fav ? "is-fav" : ""}`} key={`${scope}-${item.name}`}>
      <button className={`nav-link ${on ? "on" : ""}`} title={item.name} aria-current={on ? "page" : undefined} aria-label={item.name} onClick={() => { onOpen(item.name); setFilter(""); }}>
        <span><Icon name={item.icon} /></span><b className="nav-label">{item.name}</b>
        {item.badge != null && item.badge !== "" && <em className="nav-badge">{item.badge}</em>}
      </button>
      <button className="nav-star" aria-pressed={fav} aria-label={`${item.name} 즐겨찾기${fav ? " 해제" : " 추가"}`} title={fav ? "즐겨찾기 해제" : "즐겨찾기에 고정"} onClick={() => toggleFav(item.name)}>
        <svg viewBox="0 0 24 24" aria-hidden="true" fill={fav ? "currentColor" : "none"} stroke="currentColor" strokeWidth="1.8" strokeLinejoin="round"><path d="m12 3.2 2.7 5.5 6 .9-4.4 4.2 1 6-5.3-2.8-5.4 2.8 1.1-6L3.3 9.6l6-.9z" /></svg>
      </button>
    </div>;
  };

  const group = ({ id, title, items, scope, collapsible = true }) => {
    const open = !collapsible || !prefs.collapsed[id] || activeGroup === id;
    return <div className="nav-group" data-scope={scope} key={`${scope}-${id}`}>
      {collapsible
        ? <button className="nav-group-head" aria-expanded={open} onClick={() => toggleGroup(id)}><span>{title}</span><i aria-hidden="true">{open ? "−" : "+"}</i></button>
        : <div className="nav-group-head static"><span>{title}</span></div>}
      {open && items.map(item => row(item, scope))}
    </div>;
  };

  return <>
    {showSearch && <div className="nav-search" role="search">
      <svg viewBox="0 0 24 24" aria-hidden="true" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round"><circle cx="11" cy="11" r="7" /><path d="m20 20-3.5-3.5" /></svg>
      <input ref={searchRef} type="search" value={filter} placeholder="메뉴 검색" aria-label="메뉴 검색" autoComplete="off"
        onChange={e => setFilter(e.target.value)}
        onKeyDown={e => { if (e.key === "Escape") { setFilter(""); e.currentTarget.blur(); } if (e.key === "Enter" && results?.[0]) { onOpen(results[0].name); setFilter(""); e.currentTarget.blur(); } }} />
      {!filter && <kbd aria-hidden="true">/</kbd>}
    </div>}
    <nav aria-label="업무 메뉴">
      {results
        ? (results.length
          ? group({ id: "__results", title: `검색 결과 ${results.length}`, items: results, scope: "q", collapsible: false })
          : <p className="nav-empty">일치하는 메뉴가 없습니다.</p>)
        : <>
          {favorites.length > 0
            ? group({ id: "__fav", title: "즐겨찾기", items: favorites, scope: "fav", collapsible: false })
            : <p className="nav-hint">자주 쓰는 메뉴는 항목 오른쪽 <b>★</b> 로 상단에 고정하세요.</p>}
          {visibleGroups.map(g => group({ id: g.id, title: g.title, items: g.items, scope: "all" }))}
        </>}
    </nav>
    <div className="sr-only" role="status" aria-live="polite">{notice}</div>
  </>;
}
