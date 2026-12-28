'use strict';
/* 群清 Web UI — SQLite-backed paginated cleaner with persistent lock protection & external video fallback. */

const $ = (s, r = document) => r.querySelector(s);
const $$ = (s, r = document) => Array.from(r.querySelectorAll(s));
const LS = {
  get(k, d) { try { const v = localStorage.getItem('qqcache:' + k); return v == null ? d : JSON.parse(v); } catch (e) { return d; } },
  set(k, v) { try { localStorage.setItem('qqcache:' + k, JSON.stringify(v)); } catch (e) {} },
};
const esc = (s) => String(s == null ? '' : s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
const KB = 1024, MB = 1024 * 1024, GB = MB * 1024;
const OLD_DAYS = 90;

const QUALITY = {
  raw: { label: '原图', short: '原图', color: 'var(--k-raw)' },
  img: { label: '压缩图', short: '压缩', color: 'var(--k-img)' },
  thumb: { label: '缩略图', short: '缩略', color: 'var(--k-thumb)' },
  video: { label: '视频', short: '视频', color: 'var(--k-video)' },
  video_thumb: { label: '视频封面', short: '封面', color: 'var(--k-vthumb)' },
};
const QUALITY_ORDER = ['raw', 'video', 'img', 'thumb', 'video_thumb'];
const SORT_MODES = [
  { key: 'size', label: '按占用' },
  { key: 'count', label: '按数量' },
  { key: 'recent', label: '按最近' },
];
const AVATAR_COLORS = ['#006b5e', '#006399', '#6d5a7b', '#2f6b3c', '#9c5d00', '#3a6a8a', '#7c4d79', '#00657a', '#8c532c', '#4b6826'];

const ICON_IMAGE = '<svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="3" width="18" height="18" rx="2"/><circle cx="8.5" cy="8.5" r="1.5"/><polyline points="21 15 16 10 5 21"/></svg>';
const ICON_VIDEO = '<svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><rect x="2.5" y="5" width="19" height="14" rx="2.5"/><path d="M10 9.2l5 2.8-5 2.8z"/></svg>';
const ICON_PLAY_SM = '<svg viewBox="0 0 24 24" width="10" height="10" fill="currentColor"><path d="M8 5.5v13l11-6.5z"/></svg>';
const ICON_CHEVRON = '<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><path d="M6 9l6 6 6-6"/></svg>';
const ICON_INBOX = '<svg viewBox="0 0 24 24" width="23" height="23" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M4 5h16v14H4z"/><path d="M4 13h4l2 2h4l2-2h4"/></svg>';
const ICON_SEARCH_EMPTY = '<svg viewBox="0 0 24 24" width="32" height="32" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round"><circle cx="11" cy="11" r="7"/><path d="M21 21l-4.35-4.35"/></svg>';
const ICON_FLAME = '<svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 2c2.5 3.5 6 6.2 6 11a6 6 0 1 1-12 0c0-2.5 1.2-4.6 2.5-6.2.2 1.8 1.4 2.7 2.5 2.7C11 6.5 11.2 4 12 2z"/></svg>';
const ICON_SPARK = '<svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 3l1.9 5.1L19 10l-5.1 1.9L12 17l-1.9-5.1L5 10l5.1-1.9z"/></svg>';
const ICON_CLOCK = '<svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="9"/><path d="M12 7v5l3.5 2"/></svg>';
const ICON_LOCK = '<svg viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><rect x="5" y="11" width="14" height="10" rx="2"/><path d="M8 11V7a4 4 0 0 1 8 0v4"/></svg>';
const ICON_UNLOCK = '<svg viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="5" y="11" width="14" height="10" rx="2"/><path d="M8 11V7a4 4 0 0 1 7.6-1.5"/></svg>';

const state = {
  summary: null, chats: [], chatById: {},
  tab: 'all', sort: LS.get('sort', 'size'), query: '',
  batchMode: false, selectedChats: new Set(),
  view: 'home', detailKind: 'chat', chatId: null, chat: null, smartKey: null,
  mode: 'month', qualityFilter: 'all', itemView: LS.get('itemView', 'grid'),
  detailData: null, groups: [], groupByKey: {}, itemsById: {},
  // Map<fid, sizeBytes> + incremental running total so selection bar updates in O(1)
  selected: new Map(),
  selectedBytes: 0,
  groupAutoSel: {}, groupFullSel: {},
  scanning: false, polling: false, deleting: false, delPolling: false, preparingDel: false,
  status: null, scanError: '',
  previewIds: [], previewIdx: -1, previewOpen: false, dialogOpen: false,
  dialogPayload: null, dialogMode: '',
  appInfo: { version: '1.4.0', author: 'DoomZjw', authorUrl: 'https://github.com/DoomZjw', repo: 'DoomZjw/QQ-Cache-Cleaner', repoUrl: 'https://github.com/DoomZjw/QQ-Cache-Cleaner' },
  updateInfo: null, checkingUpdate: false, downloadingUpdate: false, updateDlStatus: null,
  dark: false, debugLog: false, debugSummary: '', afterScanToast: '', toastTimer: null,
};

function selectSet(id, size) {
  const sz = Number(size) || 0;
  if (state.selected.has(id)) {
    const prev = state.selected.get(id) || 0;
    if (prev !== sz) { state.selected.set(id, sz); state.selectedBytes += (sz - prev); }
    return;
  }
  state.selected.set(id, sz);
  state.selectedBytes += sz;
  const f = state.itemsById[id];
  if (f && f._gkey && !f.locked) {
    const g = state.groupByKey[f._gkey];
    if (g) g.selCount = (g.selCount || 0) + 1;
  }
}
function selectDelete(id) {
  if (!state.selected.has(id)) return;
  state.selectedBytes = Math.max(0, state.selectedBytes - (state.selected.get(id) || 0));
  state.selected.delete(id);
  const f = state.itemsById[id];
  if (f && f._gkey) {
    const g = state.groupByKey[f._gkey];
    if (g && g.selCount > 0) g.selCount--;
  }
}
function selectClear() {
  state.selected.clear();
  state.selectedBytes = 0;
  for (const g of state.groups) g.selCount = 0;
}

function sleep(ms) { return new Promise((r) => setTimeout(r, ms)); }
function fmtBytes(b) {
  b = Number(b) || 0;
  if (b < KB) return b + ' B';
  if (b < MB) return (b / KB).toFixed(b >= 100 * KB ? 0 : 1) + ' KB';
  if (b < GB) return (b / MB).toFixed(b >= 100 * MB ? 0 : 1) + ' MB';
  return (b / GB).toFixed(2) + ' GB';
}
function pad2(n) { return String(n).padStart(2, '0'); }
function fmtDate(ts) {
  if (!ts) return '未知时间';
  const d = new Date(ts * 1000);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} ${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}
function fmtShortDate(ts) {
  if (!ts) return '';
  const d = new Date(ts * 1000);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}
function fmtDur(sec) {
  sec = Math.round(Number(sec) || 0);
  if (sec <= 0) return '';
  return `${Math.floor(sec / 60)}:${pad2(sec % 60)}`;
}
function fmtMonth(ts) {
  if (!ts) return '';
  const d = new Date(ts * 1000);
  return `${d.getFullYear()}年${d.getMonth() + 1}月`;
}
function typeLabel(type) { return type === 'group' ? '群聊' : type === 'c2c' ? '私聊' : type === 'smart' ? '快捷专清' : '未归属'; }
function qualityLabel(q) { return (QUALITY[q] || { label: '缓存' }).label; }
function qualityShort(q) { return (QUALITY[q] || { short: '缓存' }).short; }
function initials(name) { const s = String(name || '?').trim(); return s ? s[0].toUpperCase() : '?'; }
function avatarColor(id) {
  let h = 0;
  for (const c of String(id || '')) h = (h * 31 + c.charCodeAt(0)) >>> 0;
  return AVATAR_COLORS[h % AVATAR_COLORS.length];
}
function setAvatar(el, chat, large) {
  if (!el) return;
  el.className = 'avatar' + (large ? ' lg' : '');
  if (chat.type === 'other') { el.classList.add('other'); el.removeAttribute('style'); el.innerHTML = ICON_INBOX; }
  else if (chat.type === 'smart') { el.style.background = chat.color || 'var(--accent)'; el.innerHTML = chat.icon || ICON_SPARK; }
  else { el.style.background = avatarColor(chat.id); el.innerHTML = esc(initials(chat.name || chat.id)); }
}
function avatarHtml(chat, large) {
  if (chat.type === 'other') return `<span class="avatar${large ? ' lg' : ''} other">${ICON_INBOX}</span>`;
  return `<span class="avatar${large ? ' lg' : ''}" style="background:${avatarColor(chat.id)}">${esc(initials(chat.name || chat.id))}</span>`;
}
function displayItemTitle(f) {
  if (f.origName) return f.origName;
  const dur = f.duration ? ` · ${fmtDur(f.duration)}` : '';
  return `${qualityLabel(f.quality)} · ${fmtBytes(f.size)}${dur}`;
}
function groupDefLimit() { return state.itemView === 'grid' ? 24 : 20; }
function groupStepLimit() { return state.itemView === 'grid' ? 36 : 30; }

async function apiGet(path) {
  const r = await fetch(path, { cache: 'no-store' });
  if (!r.ok) throw new Error((await r.text().catch(() => '')) || ('HTTP ' + r.status));
  return r.json();
}
async function apiPost(path, body) {
  const r = await fetch(path, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body || {}) });
  if (!r.ok) throw new Error((await r.text().catch(() => '')) || ('HTTP ' + r.status));
  return r.json();
}

/* ---------- toast & theme ---------- */
function toast(msg, ms = 2400) {
  const el = $('#toast'); if (!el) return;
  el.textContent = msg;
  el.classList.remove('hidden');
  el.style.animation = 'none'; void el.offsetWidth; el.style.animation = '';
  clearTimeout(state.toastTimer);
  state.toastTimer = setTimeout(() => el.classList.add('hidden'), ms);
}
function applyTheme(dark) {
  state.dark = !!dark;
  document.body.dataset.mode = state.dark ? 'dark' : 'light';
  const meta = document.querySelector('meta[name="theme-color"]');
  if (meta) meta.setAttribute('content', state.dark ? '#101413' : '#f4f8f6');
  try { if (window.QQCacheBridge && window.QQCacheBridge.setSystemBars) window.QQCacheBridge.setSystemBars(state.dark); } catch (e) {}
}
function initTheme() {
  const saved = LS.get('dark', null);
  const dark = saved == null ? !!(window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches) : !!saved;
  applyTheme(dark);
}

/* ---------- smart definitions ---------- */
function smartDefs() {
  const sm = (state.summary && state.summary.smart) || {};
  const pick = (k) => sm[k] || { count: 0, bytes: 0 };
  return [
    { key: 'big', title: '大文件', desc: '≥ 5 MB 视频与原图', icCls: 'big', color: '#ba1a1a', icon: ICON_FLAME, ...pick('big'), defaultMode: 'size' },
    { key: 'video', title: '全部视频', desc: '短视频与封面缓存', icCls: 'vid', color: '#006399', icon: ICON_VIDEO, ...pick('video'), defaultMode: 'chat' },
    { key: 'raw', title: '高清原图', desc: '清理后仍保留缩略图', icCls: 'raw', color: '#006b5e', icon: ICON_SPARK, ...pick('raw'), defaultMode: 'chat' },
    { key: 'old', title: `${OLD_DAYS} 天前缓存`, desc: '较早的陈年媒体缓存', icCls: 'old', color: '#8a5000', icon: ICON_CLOCK, ...pick('old'), defaultMode: 'size' },
  ];
}
function getSmartDef(key) { return smartDefs().find((d) => d.key === key) || null; }

/* ---------- scan banner / status ---------- */
function setScanBanner(phase, detail) {
  if (phase != null) $('#scan-phase').textContent = phase || '正在扫描…';
  if (detail != null) $('#scan-detail').textContent = detail || '';
  $('#scan-banner').classList.remove('hidden');
}
function hideScanBanner() { $('#scan-banner').classList.add('hidden'); }
function statusDetail(st) {
  const log = Array.isArray(st.log) ? st.log : [];
  if (!log.length) return '读取 QQ 数据库与缓存';
  return String(log[log.length - 1]).replace(/^\[\d+ms\]\s*/, '');
}
function updateScanUI() {
  const heroBtn = $('#hero-scan-btn'), fastBtn = $('#hero-fast-btn'), scanBtn = $('#scan-btn');
  if (scanBtn) scanBtn.disabled = state.scanning;
  if (fastBtn) fastBtn.disabled = state.scanning;
  if (heroBtn) {
    heroBtn.disabled = state.scanning;
    heroBtn.textContent = state.scanning ? '正在扫描…' : (state.scanError && !state.summary ? '重试扫描' : (state.summary ? '重新扫描' : '扫描 QQ 缓存'));
  }
  if (state.view === 'home') {
    const st = $('#scan-time');
    if (st) {
      if (state.scanning) st.textContent = '扫描中…';
      else if (state.scanError) st.textContent = '上次扫描失败';
      else st.textContent = state.summary ? `扫描于 ${fmtDate(state.summary.scannedAt)}` : '';
    }
  }
}

async function startScan(targetUin = '', fast = false) {
  if (state.scanning) return;
  state.scanning = true; state.scanError = '';
  updateScanUI();
  setScanBanner(fast ? '准备极速直扫…' : '准备扫描…', targetUin ? `切换到 QQ ${targetUin}` : '');
  try {
    const payload = {};
    if (targetUin) payload.uin = targetUin;
    if (fast) payload.fast = true;
    const r = await apiPost('/api/scan', payload);
    if (r && r.started === false) {
      if ((r.error || '').includes('正在扫描')) { pollScan(); return; }
      throw new Error(r.error || '无法开始扫描');
    }
    pollScan();
  } catch (e) {
    state.scanning = false; state.scanError = e.message || String(e);
    hideScanBanner(); updateScanUI();
    toast('无法开始扫描：' + state.scanError, 3600);
    if (state.view === 'home') renderHome();
  }
}

async function pollScan() {
  if (state.polling) return;
  state.polling = true;
  try {
    for (let i = 0; i < 3600; i++) {
      const st = await apiGet('/api/status').catch(() => null);
      if (!st) break;
      state.status = st;
      if (st.running) {
        state.scanning = true;
        setScanBanner(st.phase || '正在扫描…', statusDetail(st));
        updateScanUI();
      }
      if (!st.running) {
        state.scanning = false;
        hideScanBanner(); updateScanUI();
        if (st.error) { state.scanError = st.error; toast('扫描失败：' + st.error, 4000); }
        else state.scanError = '';
        const sum = await apiGet('/api/index').catch(() => null);
        if (sum && !sum.empty) applySummary(sum);
        else if (state.view === 'home') renderHome();
        if (state.afterScanToast) { toast(state.afterScanToast, 2800); state.afterScanToast = ''; }
        updateScanUI();
        return;
      }
      await sleep(500);
    }
    state.scanning = false; hideScanBanner(); updateScanUI();
  } finally {
    state.polling = false;
  }
}

/* ---------- summary / home ---------- */
function applySummary(sum) {
  state.summary = sum;
  state.chats = sum.chats || [];
  state.chatById = {};
  for (const c of state.chats) state.chatById[c.id] = c;
  for (const cid of Array.from(state.selectedChats)) if (!state.chatById[cid]) state.selectedChats.delete(cid);
  state.scanError = '';
  if (state.view === 'detail') {
    if (state.detailKind === 'chat') {
      const c = state.chatById[state.chatId];
      if (c) { state.chat = c; loadDetail(); }
      else { toast('该聊天的缓存已全部清理'); goHome(); }
    } else {
      const sd = getSmartDef(state.smartKey);
      if (sd && sd.count > 0) loadDetail();
      else { toast('该分类下的缓存已全部清理'); goHome(); }
    }
  } else {
    if (state.batchMode && !state.chats.length) state.batchMode = false;
    renderHome();
  }
}

function filteredChats() {
  let list = state.chats.slice();
  if (state.tab !== 'all') list = list.filter((c) => c.type === state.tab);
  const q = state.query.trim().toLowerCase();
  if (q) list = list.filter((c) => String(c.name || '').toLowerCase().includes(q) || String(c.peerUin || '').includes(q) || String(c.id || '').toLowerCase().includes(q));
  list.sort((a, b) => {
    const ao = a.type === 'other' ? 1 : 0, bo = b.type === 'other' ? 1 : 0;
    if (ao !== bo) return ao - bo;
    if (state.sort === 'count') return (b.fileCount || 0) - (a.fileCount || 0) || (b.totalBytes || 0) - (a.totalBytes || 0);
    if (state.sort === 'recent') return (b.lastMtime || 0) - (a.lastMtime || 0) || (b.totalBytes || 0) - (a.totalBytes || 0);
    return (b.totalBytes || 0) - (a.totalBytes || 0);
  });
  return list;
}

function renderHero() {
  const sum = state.summary;
  const totalEl = $('#total-size'), metaEl = $('#total-meta'), bar = $('#kind-bar'), legend = $('#kind-legend'), chip = $('#account-chip');
  if (!sum) {
    totalEl.textContent = state.scanError ? '扫描失败' : (state.scanning ? '扫描中…' : '—');
    metaEl.textContent = state.scanError || (state.scanning ? '正在读取 QQ 数据库与缓存目录，文件不会复制进 App。' : '扫描后在这里查看缓存占用');
    bar.innerHTML = ''; legend.innerHTML = ''; chip.classList.add('hidden');
    return;
  }
  totalEl.textContent = fmtBytes(sum.totalBytes || 0);
  const chatsCount = state.chats.filter((c) => c.type !== 'other').length;
  const other = state.chatById['other'];
  const lockedNote = sum.lockedCount ? ` · 已锁 ${sum.lockedCount} 项` : '';
  metaEl.textContent = `${Number(sum.totalFiles || 0).toLocaleString('zh-CN')} 个缓存文件`
    + (chatsCount ? ` · ${chatsCount} 个聊天` : '')
    + (other ? ` · 未归属 ${fmtBytes(other.totalBytes)}` : '')
    + lockedNote;

  const account = sum.account || {};
  const accs = Array.isArray(sum.accounts) ? sum.accounts : [];
  if (account.uin) {
    chip.classList.remove('hidden');
    chip.classList.toggle('switchable', accs.length > 1);
    chip.innerHTML = `<span>QQ ${esc(account.uin)}${account.nickname ? ' · ' + esc(account.nickname) : ''}</span>` + (accs.length > 1 ? ' ▾' : '');
  } else {
    chip.classList.add('hidden');
  }

  const qBytes = sum.qualityBytes || {};
  const total = Number(sum.totalBytes || 0);
  bar.innerHTML = ''; legend.innerHTML = '';
  if (total > 0) {
    for (const q of ['raw', 'img', 'thumb', 'video', 'video_thumb']) {
      const b = Number(qBytes[q] || 0); if (!b) continue;
      const info = QUALITY[q] || { label: '其它', color: 'var(--accent)' };
      const seg = document.createElement('span');
      seg.style.width = Math.max(0.8, (b / total) * 100) + '%';
      seg.style.background = info.color;
      bar.appendChild(seg);
      const lg = document.createElement('span');
      lg.className = 'lg';
      lg.innerHTML = `<i style="background:${info.color}"></i>${esc(info.label)} ${esc(fmtBytes(b))}`;
      legend.appendChild(lg);
    }
  }
}

function renderSmartCards() {
  const sec = $('#smart-section'), grid = $('#smart-grid');
  if (!state.summary || !state.summary.totalFiles) { sec.classList.add('hidden'); return; }
  sec.classList.remove('hidden');
  grid.innerHTML = smartDefs().map((d) => `<button class="smart-card" data-smart="${d.key}" ${d.count ? '' : 'disabled'}>
    <div class="smart-card-top">
      <span class="smart-ic ${d.icCls}">${d.icon}</span>
      <span class="smart-size">${fmtBytes(d.bytes)}</span>
    </div>
    <span class="smart-title">${esc(d.title)}</span>
    <span class="smart-desc">${d.count ? `${d.count} 项 · ` : '暂无 · '}${esc(d.desc)}</span>
  </button>`).join('');
}

function renderHome() {
  renderHero();
  const lsb = $('#low-space-banner');
  const showLow = !!(state.summary && state.summary.lowSpace);
  lsb.classList.toggle('hidden', !showLow);
  if (showLow) $('#low-space-text').textContent = state.summary.lowSpaceReason || '当前手机剩余空间不足以解密聊天库，已切换为免解密直扫模式。';
  renderSmartCards();
  const hasIdx = !!state.summary;
  $('#chat-section-head').classList.toggle('hidden', !hasIdx);
  $('#chat-toolbar').classList.toggle('hidden', !hasIdx);
  const headH2 = $('#chat-section-head h2');
  if (headH2) headH2.textContent = showLow ? '按缓存类型清理' : '按聊天清理';
  const sortObj = SORT_MODES.find((m) => m.key === state.sort) || SORT_MODES[0];
  $('#sort-btn').textContent = sortObj.label;
  $('#batch-btn').textContent = state.batchMode ? '完成批量' : '批量管理';
  $('#batch-btn').classList.toggle('active', state.batchMode);
  if (!hasIdx) {
    $('#chat-list').innerHTML = '';
    renderEmpty(); updateScanUI(); updateSelectionUI(); return;
  }
  $('#chat-list').innerHTML = filteredChats().map(chatRowHtml).join('');
  renderEmpty();
  updateScanUI();
  updateSelectionUI();
}

function chatRowHtml(c) {
  const subBits = [`<span class="type-badge ${esc(c.type)}">${esc(typeLabel(c.type))}</span>`];
  if (c.type === 'group') {
    if (c.memberCount) subBits.push(`${c.memberCount} 人`);
    subBits.push(`${c.fileCount || 0} 个缓存`);
  } else if (c.type === 'c2c') {
    if (c.peerUin) subBits.push(`QQ ${esc(c.peerUin)}`);
    subBits.push(`${c.fileCount || 0} 个缓存`);
  } else {
    subBits.push(`${c.fileCount || 0} 个文件`);
  }
  const sel = state.batchMode && state.selectedChats.has(c.id);
  const chk = state.batchMode ? `<span class="check ${sel ? 'on' : ''}"></span>` : '';
  return `<button class="chat-row ${sel ? 'selected' : ''}" data-chat="${esc(c.id)}">
    ${chk}${avatarHtml(c)}
    <span class="chat-main"><span class="chat-name">${esc(c.name || c.id)}</span><span class="chat-sub">${subBits.join(' · ')}</span></span>
    <span class="chat-side"><b>${fmtBytes(c.totalBytes || 0)}</b><small>${c.lastMtime ? esc(fmtMonth(c.lastMtime)) : ''}</small></span>
  </button>`;
}

function renderEmpty() {
  const el = $('#empty-state');
  let show = false, html = '';
  if (state.scanning || (!state.summary && state.scanError)) show = false;
  else if (!state.summary) {
    show = true;
    html = `<div class="empty-icon">${ICON_INBOX}</div><b>还没有扫描</b><p>扫描只读取 QQ 数据库与缓存目录，不会把图片或视频复制进 App。</p><button class="btn filled" id="empty-scan-btn">扫描 QQ 缓存</button>`;
  } else if (filteredChats().length === 0) {
    show = true;
    html = `<div class="empty-icon">${ICON_SEARCH_EMPTY}</div><b>没有匹配的聊天</b><p>换个关键词，或切换上方的聊天类型。</p>`;
  }
  el.innerHTML = html;
  el.classList.toggle('hidden', !show);
  const b = $('#empty-scan-btn');
  if (b) b.addEventListener('click', () => startScan());
}

/* ---------- detail / SQLite paginated groups ---------- */
function currentScopeId() { return state.detailKind === 'smart' ? state.smartKey : state.chatId; }

function openChat(id) {
  const chat = state.chatById[id]; if (!chat) return;
  state.batchMode = false; state.selectedChats.clear();
  state.view = 'detail'; state.detailKind = 'chat'; state.chatId = id; state.chat = chat; state.smartKey = null;
  state.mode = 'month'; state.qualityFilter = 'all';
  selectClear(); state.groupAutoSel = {}; state.groupFullSel = {}; state.itemsById = {};
  enterDetailView(chat.name || chat.id);
}

function openSmart(key) {
  const sd = getSmartDef(key); if (!sd || !sd.count) return;
  state.batchMode = false; state.selectedChats.clear();
  state.view = 'detail'; state.detailKind = 'smart'; state.chatId = null; state.chat = null; state.smartKey = key;
  state.mode = sd.defaultMode || 'size'; state.qualityFilter = 'all';
  selectClear(); state.groupAutoSel = {}; state.groupFullSel = {}; state.itemsById = {};
  enterDetailView(sd.title);
}

function enterDetailView(subtitle) {
  document.body.dataset.view = 'detail';
  $('#home-view').classList.add('hidden');
  $('#detail-view').classList.remove('hidden');
  $('#back-btn').classList.remove('hidden');
  $('#app-mark').classList.add('hidden');
  $('#page-title').textContent = state.detailKind === 'smart' ? '快捷专清' : '缓存明细';
  $('#page-sub').textContent = subtitle;
  $('#groups').innerHTML = `<div class="empty"><p>正在加载缓存列表…</p></div>`;
  window.scrollTo({ top: 0, behavior: 'auto' });
  loadDetail();
}

function goHome() {
  closePreview(); closeDialog();
  state.view = 'home'; state.chatId = null; state.chat = null; state.smartKey = null;
  selectClear(); state.groupAutoSel = {}; state.groupFullSel = {};
  state.groups = []; state.groupByKey = {}; state.itemsById = {};
  document.body.dataset.view = 'home';
  $('#detail-view').classList.add('hidden');
  $('#home-view').classList.remove('hidden');
  $('#back-btn').classList.add('hidden');
  $('#app-mark').classList.remove('hidden');
  $('#page-title').textContent = '群清';
  $('#page-sub').textContent = 'QQ 媒体缓存清理';
  renderHome();
  window.scrollTo({ top: 0, behavior: 'auto' });
}

async function loadDetail() {
  const scope = state.detailKind;
  const id = currentScopeId();
  const url = `/api/detail?scope=${encodeURIComponent(scope)}&id=${encodeURIComponent(id)}&mode=${encodeURIComponent(state.mode)}&q=${encodeURIComponent(state.qualityFilter)}&limit=${groupDefLimit()}`;
  try {
    const data = await apiGet(url);
    if (!data || !data.ok) throw new Error((data && data.error) || '加载失败');
    state.detailData = data;
    state.itemsById = {};
    state.groups = (data.groups || []).map((g) => {
      const items = g.items || [];
      let selCount = 0, unlockedCount = 0;
      for (const it of items) {
        it._gkey = g.key;
        state.itemsById[it.id] = it;
        if (!it.locked) {
          unlockedCount++;
          if (state.selected.has(it.id)) selCount++;
        }
      }
      return { ...g, items, loaded: items.length, open: !!g.open, selCount, unlockedCount };
    });
    state.groupByKey = {};
    for (const g of state.groups) state.groupByKey[g.key] = g;
    renderDetailHeader();
    renderGroupsDom();
  } catch (e) {
    toast('加载失败：' + (e.message || e), 3200);
  }
}

function renderDetailHeader() {
  const d = state.detailData; if (!d) return;
  if (state.detailKind === 'smart') {
    const sd = getSmartDef(state.smartKey);
    setAvatar($('#detail-avatar'), { type: 'smart', color: sd.color, icon: sd.icon }, true);
    $('#detail-name').textContent = sd.title;
    $('#detail-meta').textContent = `${sd.desc} · 跨全部会话`;
    const badge = $('#detail-type-badge');
    badge.className = 'type-badge smart'; badge.textContent = '快捷专清';
    $('#detail-stats').innerHTML = `<div class="stat"><b>${d.totalFiles}</b><span>匹配文件</span></div>
      <div class="stat"><b>${fmtBytes(d.totalBytes)}</b><span>可释放空间</span></div>
      <div class="stat"><b>${d.involvedChats || 0}</b><span>涉及分类</span></div>`;
    $('#detail-tip').textContent = d.lockedFiles ? `已锁 ${d.lockedFiles} 项（全选自动跳过）` : (sd.key === 'raw' ? '仅含原图，缩略图不受影响' : '');
    $('#group-mode').innerHTML = `<button data-mode="chat" role="tab">按聊天</button><button data-mode="month" role="tab">按月份</button><button data-mode="size" role="tab">按大小</button><button data-mode="quality" role="tab">按类型</button>`;
  } else {
    const c = state.chat;
    setAvatar($('#detail-avatar'), c, true);
    $('#detail-name').textContent = c.name || c.id;
    let meta;
    if (c.type === 'group') meta = `群聊${c.memberCount ? ' · ' + c.memberCount + ' 人' : ''} · 缓存 ${d.totalFiles} 项`;
    else if (c.type === 'c2c') meta = `私聊${c.peerUin ? ' · QQ ' + c.peerUin : ''} · 缓存 ${d.totalFiles} 项`;
    else meta = '未被当前账号本地消息引用或处于免解密直扫模式';
    $('#detail-meta').textContent = meta;
    const badge = $('#detail-type-badge');
    badge.className = 'type-badge ' + c.type; badge.textContent = typeLabel(c.type);
    $('#detail-stats').innerHTML = `<div class="stat"><b>${d.totalFiles}</b><span>缓存文件</span></div>
      <div class="stat"><b>${fmtBytes(d.totalBytes)}</b><span>占用空间</span></div>
      <div class="stat"><b>${d.lockedFiles || d.sharedFiles || '—'}</b><span>${d.lockedFiles ? '已锁定保护' : '共享文件'}</span></div>`;
    const tips = [];
    if (d.sharedFiles) tips.push(`${d.sharedFiles} 项共享`);
    if (d.lockedFiles) tips.push(`${d.lockedFiles} 项已锁`);
    $('#detail-tip').textContent = tips.join(' · ');
    $('#group-mode').innerHTML = `<button data-mode="month" role="tab">按月份</button><button data-mode="size" role="tab">按大小</button><button data-mode="quality" role="tab">按类型</button>`;
  }
  $$('#group-mode button').forEach((b) => b.classList.toggle('active', b.dataset.mode === state.mode));

  const qCounts = d.qualityCounts || {};
  const activeQ = QUALITY_ORDER.filter((q) => (qCounts[q] || 0) > 0);
  const qc = $('#quality-chips');
  if (activeQ.length > 1) {
    qc.classList.remove('hidden');
    qc.innerHTML = `<button class="chip ${state.qualityFilter === 'all' ? 'active' : ''}" data-q="all">全部 ${d.totalFiles}</button>`
      + activeQ.map((q) => `<button class="chip ${state.qualityFilter === q ? 'active' : ''}" data-q="${q}">${esc(qualityLabel(q))} ${qCounts[q]}</button>`).join('');
  } else {
    qc.classList.add('hidden');
  }
  $$('#view-switch button').forEach((b) => b.classList.toggle('active', b.dataset.v === state.itemView));
}

function previewUrlFor(f, full) {
  const pid = full ? (f.fullPreview || f.preview || '') : (f.preview || '');
  if (!pid) return '';
  if (f.kind === 'video' && pid === f.id) return '';
  return `/api/preview?id=${encodeURIComponent(f.id)}${full ? '&full=1' : ''}&v=${f.mtime || 0}`;
}

function tileHtml(f) {
  const sel = !f.locked && state.selected.has(f.id);
  const isVideo = f.kind === 'video';
  const url = previewUrlFor(f, false);
  const img = url ? `<img loading="lazy" decoding="async" src="${url}" onerror="this.closest('.tile-media').classList.add('failed')" alt="">` : '';
  const ph = isVideo ? ICON_VIDEO : ICON_IMAGE;
  return `<div class="tile ${sel ? 'selected' : ''} ${f.locked ? 'locked' : ''}" data-tile="${esc(f.id)}">
    <button class="tile-media" data-thumb="${esc(f.id)}" aria-label="预览"><span class="ph">${ph}</span>${img}</button>
    <span class="tile-q ${esc(f.quality)}">${esc(qualityShort(f.quality))}${isVideo && f.duration ? ' ' + fmtDur(f.duration) : ''}</span>
    <span class="tile-size">${fmtBytes(f.size)}</span>
    ${(f.chatCount || 0) > 1 ? '<span class="tile-shared">共享</span>' : ''}
    <button class="tile-check-hit" data-item-toggle="${esc(f.id)}" aria-label="选择"><span class="tile-check"></span></button>
    <button class="tile-lock-hit" data-lock-toggle="${esc(f.id)}" aria-label="${f.locked ? '解锁' : '锁定保护'}"><span class="tile-lock">${f.locked ? ICON_LOCK : ICON_UNLOCK}</span></button>
  </div>`;
}

function itemHtml(f) {
  const sel = !f.locked && state.selected.has(f.id);
  const isVideo = f.kind === 'video';
  const url = previewUrlFor(f, false);
  const img = url ? `<img loading="lazy" decoding="async" src="${url}" onerror="this.closest('.thumb').classList.add('failed')" alt="">` : '';
  const ph = isVideo ? ICON_VIDEO : ICON_IMAGE;
  return `<div class="item ${sel ? 'selected' : ''} ${f.locked ? 'locked' : ''}" data-item="${esc(f.id)}">
    <button class="thumb" data-thumb="${esc(f.id)}" aria-label="预览"><span class="ph">${ph}</span>${img}${isVideo ? `<span class="thumb-play">${ICON_PLAY_SM}</span>` : ''}</button>
    <div class="item-main">
      <div class="item-name">${esc(displayItemTitle(f))}</div>
      <div class="item-meta"><span class="q ${esc(f.quality)}">${esc(qualityLabel(f.quality))}</span>
        <span>${fmtBytes(f.size)}</span><span>${esc(fmtShortDate(f.mtime))}</span>
        ${(f.chatCount || 0) > 1 ? '<span class="shared">共享</span>' : ''}
      </div>
    </div>
    <button class="item-lock" data-lock-toggle="${esc(f.id)}" aria-label="${f.locked ? '解锁' : '锁定保护'}">${f.locked ? ICON_LOCK : ICON_UNLOCK}</button>
    <span class="check ${sel ? 'on' : ''}"></span>
  </div>`;
}

function groupHtml(g) {
  const isGrid = state.itemView === 'grid';
  const defLimit = groupDefLimit();
  const autoOn = !!state.groupAutoSel[g.key];
  const fullOn = !!state.groupFullSel[g.key];
  const showVisBtn = g.count > defLimit || autoOn;
  const rem = Math.max(0, g.count - g.loaded);
  const bodyInner = isGrid ? `<div class="grid-wrap">${g.items.map(tileHtml).join('')}</div>` : `<div class="list-wrap">${g.items.map(itemHtml).join('')}</div>`;
  return `<section class="group ${g.open ? 'open' : ''}" data-group="${esc(g.key)}">
    <div class="group-head">
      <button class="check ${fullOn ? 'on' : ''}" data-group-check="${esc(g.key)}" aria-label="整组全选 ${esc(g.label)}"></button>
      ${showVisBtn ? `<button class="vis-sel-btn ${autoOn ? 'on' : ''}" data-vis-check="${esc(g.key)}" type="button">${autoOn ? '已显全选 ✓' : '仅选已显'}</button>` : ''}
      <button class="group-toggle" data-group-toggle="${esc(g.key)}">
        <span class="group-title"><b>${esc(g.label)}</b><small>${g.count} 项 · ${fmtBytes(g.bytes)}</small></span>
        <span class="group-chevron">${ICON_CHEVRON}</span>
      </button>
    </div>
    <div class="group-body ${g.open ? '' : 'hidden'}">
      ${bodyInner}
      ${rem > 0 ? `<button class="group-more" data-more="${esc(g.key)}">显示更多（剩余 ${rem} 项）</button>` : ''}
    </div>
  </section>`;
}

function renderGroupsDom() {
  const box = $('#groups');
  if (!state.groups.length) {
    box.innerHTML = `<div class="empty"><b>当前筛选下没有缓存</b><p>可切换上方的类型筛选或返回查看其它分类。</p></div>`;
  } else {
    box.innerHTML = state.groups.map(groupHtml).join('');
  }
  updateSelectionUI();
}

async function toggleGroupOpenInPlace(key) {
  const g = state.groupByKey[key]; if (!g) return;
  const sec = $(`#groups .group[data-group="${CSS.escape(key)}"]`);
  if (!sec) return;
  g.open = !g.open;
  sec.classList.toggle('open', g.open);
  const body = sec.querySelector('.group-body');
  if (!body) return;
  body.classList.toggle('hidden', !g.open);
  if (g.open && g.loaded === 0 && g.count > 0) {
    await fetchMoreGroupItems(key, groupDefLimit(), false);
  }
}

async function fetchMoreGroupItems(key, step, autoSelectNew) {
  const g = state.groupByKey[key]; if (!g) return;
  const sec = $(`#groups .group[data-group="${CSS.escape(key)}"]`); if (!sec) return;
  const moreBtn = sec.querySelector('[data-more]');
  if (moreBtn) { moreBtn.disabled = true; moreBtn.textContent = '加载中…'; }
  try {
    const url = `/api/group-items?scope=${encodeURIComponent(state.detailKind)}&id=${encodeURIComponent(currentScopeId())}&mode=${encodeURIComponent(state.mode)}&q=${encodeURIComponent(state.qualityFilter)}&group=${encodeURIComponent(key)}&offset=${g.loaded}&limit=${step}`;
    const r = await apiGet(url);
    if (!r || !r.ok) throw new Error((r && r.error) || '加载失败');
    const items = r.items || [];
    for (const it of items) {
      it._gkey = key;
      state.itemsById[it.id] = it;
      g.items.push(it);
      if (!it.locked) {
        g.unlockedCount = (g.unlockedCount || 0) + 1;
        if (autoSelectNew) selectSet(it.id, it.size || 0);
        else if (state.selected.has(it.id)) g.selCount = (g.selCount || 0) + 1;
      }
    }
    g.loaded = g.items.length;
    const isGrid = state.itemView === 'grid';
    const wrap = sec.querySelector(isGrid ? '.grid-wrap' : '.list-wrap');
    if (wrap && items.length) {
      wrap.insertAdjacentHTML('beforeend', items.map(isGrid ? tileHtml : itemHtml).join(''));
    }
    const rem = Math.max(0, g.count - g.loaded);
    if (moreBtn) {
      if (rem > 0) { moreBtn.disabled = false; moreBtn.textContent = `显示更多（剩余 ${rem} 项）`; }
      else moreBtn.remove();
    }
    updateGroupHeaderDom(key);
    updateSelectionBar();
  } catch (e) {
    if (moreBtn) { moreBtn.disabled = false; moreBtn.textContent = `显示更多（剩余 ${Math.max(0, g.count - g.loaded)} 项）`; }
    toast('加载更多失败：' + (e.message || e));
  }
}

/* ---------- selection & lock (O(1) targeted DOM updates) ---------- */
function selectionStats() {
  if (state.view === 'home' && state.batchMode) {
    let count = 0, bytes = 0;
    for (const cid of state.selectedChats) {
      const c = state.chatById[cid];
      if (c) { count += c.fileCount || 0; bytes += c.totalBytes || 0; }
    }
    return { chatCount: state.selectedChats.size, count, bytes };
  }
  return { chatCount: 0, count: state.selected.size, bytes: state.selectedBytes };
}

function updateLockAllBtn() {
  const btn = $('#lock-all-btn'); if (!btn) return;
  let total = 0, locked = 0;
  for (const g of state.groups) { total += g.count || 0; locked += g.lockedCount || 0; }
  const allLocked = total > 0 && locked >= total;
  btn.disabled = total === 0;
  btn.classList.toggle('on', allLocked);
  btn.textContent = allLocked ? '取消全锁' : '全部锁定';
}

function updateSelectionBar() {
  const st = selectionStats();
  const bar = $('#selection-bar');
  const show = (state.view === 'detail' && st.count > 0) || (state.view === 'home' && state.batchMode);
  if (bar) bar.classList.toggle('hidden', !show);
  document.body.classList.toggle('has-selection', show);
  if (state.view === 'home' && state.batchMode) {
    $('#sel-count').textContent = `已选 ${st.chatCount} 个聊天 · 约 ${st.count} 项`;
    $('#sel-size').textContent = fmtBytes(st.bytes);
    $('#sel-cancel-btn').classList.remove('hidden');
  } else {
    $('#sel-count').textContent = `已选 ${st.count} 项`;
    $('#sel-size').textContent = fmtBytes(st.bytes);
    $('#sel-cancel-btn').classList.add('hidden');
  }
  const delBtn = $('#sel-delete-btn');
  if (delBtn && !state.preparingDel) delBtn.disabled = st.count === 0 || state.deleting;
  if (state.view === 'detail') {
    $('#clear-sel-btn').classList.toggle('hidden', state.selected.size === 0);
    updateLockAllBtn();
    if (state.previewOpen) updatePreviewButtons();
  }
}

function updateGroupHeaderDom(key) {
  const g = state.groupByKey[key]; if (!g) return;
  const el = $(`#groups .group[data-group="${CSS.escape(key)}"]`); if (!el) return;
  const loadedSel = g.selCount || 0;
  const loadedUnlocked = g.unlockedCount || 0;
  if (state.groupFullSel[key] && loadedUnlocked > 0 && loadedSel < loadedUnlocked) {
    state.groupFullSel[key] = false;
  }
  const fullOn = !!state.groupFullSel[key];
  const some = !fullOn && loadedSel > 0;
  const c = el.querySelector('[data-group-check]');
  if (c) { c.classList.toggle('on', fullOn); c.classList.toggle('partial', some); }
  const vb = el.querySelector('[data-vis-check]');
  if (vb) {
    const on = !!state.groupAutoSel[key];
    vb.classList.toggle('on', on);
    vb.textContent = on ? '已显全选 ✓' : '仅选已显';
  }
  const sm = el.querySelector('.group-title small');
  if (sm) {
    const selHint = fullOn ? ' · 整组已选' : (loadedSel ? ` · 已显选 ${loadedSel}` : '');
    sm.textContent = `${g.count} 项 · ${fmtBytes(g.bytes)}${selHint}`;
  }
}

function updateSingleItemDom(id, lockChanged) {
  const f = state.itemsById[id];
  const lk = !!(f && f.locked);
  const on = !lk && state.selected.has(id);
  const escId = CSS.escape(id);
  if (state.itemView === 'grid') {
    const el = $(`#groups .tile[data-tile="${escId}"]`);
    if (!el) return;
    el.classList.toggle('selected', on);
    if (lockChanged) {
      el.classList.toggle('locked', lk);
      const lb = el.querySelector('.tile-lock');
      if (lb) lb.innerHTML = lk ? ICON_LOCK : ICON_UNLOCK;
    }
  } else {
    const el = $(`#groups .item[data-item="${escId}"]`);
    if (!el) return;
    el.classList.toggle('selected', on);
    const c = el.querySelector('.check');
    if (c) c.classList.toggle('on', on);
    if (lockChanged) {
      el.classList.toggle('locked', lk);
      const lb = el.querySelector('[data-lock-toggle]');
      if (lb) lb.innerHTML = lk ? ICON_LOCK : ICON_UNLOCK;
    }
  }
}

function updateGroupItemsDom(key) {
  const sec = $(`#groups .group[data-group="${CSS.escape(key)}"]`); if (!sec) return;
  if (state.itemView === 'grid') {
    sec.querySelectorAll('.tile').forEach((el) => {
      const id = el.dataset.tile;
      const f = state.itemsById[id];
      const on = !(f && f.locked) && state.selected.has(id);
      if (el.classList.contains('selected') !== on) el.classList.toggle('selected', on);
    });
  } else {
    sec.querySelectorAll('.item').forEach((el) => {
      const id = el.dataset.item;
      const f = state.itemsById[id];
      const on = !(f && f.locked) && state.selected.has(id);
      if (el.classList.contains('selected') !== on) {
        el.classList.toggle('selected', on);
        const c = el.querySelector('.check'); if (c) c.classList.toggle('on', on);
      }
    });
  }
  updateGroupHeaderDom(key);
}

function updateSelectionUI() {
  updateSelectionBar();
  if (state.view !== 'detail') return;
  if (state.itemView === 'grid') {
    $$('#groups .tile').forEach((el) => {
      const id = el.dataset.tile;
      const f = state.itemsById[id];
      const on = !(f && f.locked) && state.selected.has(id);
      if (el.classList.contains('selected') !== on) el.classList.toggle('selected', on);
    });
  } else {
    $$('#groups .item').forEach((el) => {
      const id = el.dataset.item;
      const f = state.itemsById[id];
      const on = !(f && f.locked) && state.selected.has(id);
      if (el.classList.contains('selected') !== on) {
        el.classList.toggle('selected', on);
        const c = el.querySelector('.check'); if (c) c.classList.toggle('on', on);
      }
    });
  }
  for (const g of state.groups) updateGroupHeaderDom(g.key);
}

function toggleItem(id) {
  const f = state.itemsById[id];
  if (f && f.locked) { toast('该缓存已锁定保护，请先点锁标解锁'); return; }
  if (state.selected.has(id)) selectDelete(id);
  else selectSet(id, f ? (f.size || 0) : 0);
  updateSingleItemDom(id, false);
  if (f && f._gkey) updateGroupHeaderDom(f._gkey);
  updateSelectionBar();
}

async function toggleLock(id) {
  const f = state.itemsById[id]; if (!f) return;
  const next = !f.locked;
  try {
    const r = await apiPost('/api/lock', { id, locked: next });
    if (!r || !r.ok) throw new Error((r && r.error) || '操作失败');
    if (next) selectDelete(id);
    f.locked = next;
    const g = f._gkey ? state.groupByKey[f._gkey] : null;
    if (g) {
      g.unlockedCount = Math.max(0, (g.unlockedCount || 0) + (next ? -1 : 1));
      g.lockedCount = Math.max(0, (g.lockedCount || 0) + (next ? 1 : -1));
    }
    if (state.summary) state.summary.lockedCount = r.lockedCount;
    updateSingleItemDom(id, true);
    if (f._gkey) updateGroupHeaderDom(f._gkey);
    updateSelectionBar();
    toast(next ? '已锁定，全选时将自动跳过' : '已解锁', 1600);
  } catch (e) {
    toast('锁定失败：' + (e.message || e));
  }
}

async function toggleLockAllCurrent() {
  const btn = $('#lock-all-btn');
  let total = 0, locked = 0;
  for (const g of state.groups) { total += g.count || 0; locked += g.lockedCount || 0; }
  if (!total) return;
  const targetLocked = !(locked >= total);
  if (btn) { btn.disabled = true; btn.textContent = '处理中…'; }
  try {
    const r = await apiPost('/api/lock-scope', {
      scope: state.detailKind,
      id: currentScopeId(),
      q: state.qualityFilter,
      locked: targetLocked,
    });
    if (!r || !r.ok) throw new Error((r && r.error) || '操作失败');
    if (state.summary && r.lockedCount != null) state.summary.lockedCount = r.lockedCount;
    if (targetLocked) {
      selectClear(); state.groupAutoSel = {}; state.groupFullSel = {};
    }
    await loadDetail();
    toast(targetLocked
      ? `已锁定 ${r.changed || 0} 项缓存，跨群共享文件已同步保护`
      : `已取消锁定 ${r.changed || 0} 项缓存`, 2400);
  } catch (e) {
    updateLockAllBtn();
    toast('批量锁定失败：' + (e.message || e));
  }
}

async function toggleGroupFull(key) {
  const g = state.groupByKey[key]; if (!g) return;
  state.groupAutoSel[key] = false;
  const turningOn = !state.groupFullSel[key];
  try {
    const url = `/api/select-ids?scope=${encodeURIComponent(state.detailKind)}&id=${encodeURIComponent(currentScopeId())}&mode=${encodeURIComponent(state.mode)}&q=${encodeURIComponent(state.qualityFilter)}&group=${encodeURIComponent(key)}`;
    const r = await apiGet(url);
    if (!r || !r.ok) throw new Error((r && r.error) || '查询失败');
    const ids = r.ids || [];
    if (turningOn) {
      let exactSum = 0, exactCnt = 0;
      for (const fid of ids) {
        const it = state.itemsById[fid];
        if (it) { selectSet(fid, it.size || 0); exactSum += it.size || 0; exactCnt++; }
      }
      const remCnt = ids.length - exactCnt;
      const remBytes = Math.max(0, (r.bytes || 0) - exactSum);
      const remAvg = remCnt > 0 ? Math.floor(remBytes / remCnt) : 0;
      let remIdx = 0;
      for (const fid of ids) {
        if (!state.itemsById[fid]) {
          remIdx++;
          const share = remIdx === remCnt ? Math.max(0, remBytes - remAvg * (remCnt - 1)) : remAvg;
          selectSet(fid, share);
        }
      }
      state.groupFullSel[key] = ids.length > 0;
      if (ids.length === 0) toast('该分组内的缓存均已锁定');
    } else {
      for (const fid of ids) selectDelete(fid);
      state.groupFullSel[key] = false;
    }
    updateGroupItemsDom(key);
    updateSelectionBar();
  } catch (e) {
    toast('全选失败：' + (e.message || e));
  }
}

async function toggleGroupVisible(key) {
  const g = state.groupByKey[key]; if (!g) return;
  const nextOn = !state.groupAutoSel[key];
  state.groupAutoSel[key] = nextOn;
  state.groupFullSel[key] = false;
  if (nextOn && !g.open) await toggleGroupOpenInPlace(key);
  let lockedSkipped = 0;
  for (const f of g.items) {
    if (f.locked) { lockedSkipped++; selectDelete(f.id); continue; }
    if (nextOn) selectSet(f.id, f.size || 0);
    else selectDelete(f.id);
  }
  updateGroupItemsDom(key);
  updateSelectionBar();
  if (nextOn && lockedSkipped > 0) toast(`已选当前展开项，自动跳过 ${lockedSkipped} 个已锁定缓存`, 2000);
}

async function toggleAllCurrent() {
  const turningOn = state.selected.size === 0;
  state.groupAutoSel = {};
  if (!turningOn) {
    selectClear(); state.groupFullSel = {}; updateSelectionUI(); return;
  }
  try {
    const url = `/api/select-ids?scope=${encodeURIComponent(state.detailKind)}&id=${encodeURIComponent(currentScopeId())}&mode=${encodeURIComponent(state.mode)}&q=${encodeURIComponent(state.qualityFilter)}`;
    const r = await apiGet(url);
    if (!r || !r.ok) throw new Error((r && r.error) || '查询失败');
    const ids = r.ids || [];
    let exactSum = 0, exactCnt = 0;
    for (const fid of ids) {
      const it = state.itemsById[fid];
      if (it) { selectSet(fid, it.size || 0); exactSum += it.size || 0; exactCnt++; }
    }
    const remCnt = ids.length - exactCnt;
    const remBytes = Math.max(0, (r.bytes || 0) - exactSum);
    const remAvg = remCnt > 0 ? Math.floor(remBytes / remCnt) : 0;
    let remIdx = 0;
    for (const fid of ids) {
      if (!state.itemsById[fid]) {
        remIdx++;
        const share = remIdx === remCnt ? Math.max(0, remBytes - remAvg * (remCnt - 1)) : remAvg;
        selectSet(fid, share);
      }
    }
    for (const g of state.groups) state.groupFullSel[g.key] = true;
    updateSelectionUI();
    if (!ids.length) toast('当前筛选下没有可勾选的未锁定缓存');
  } catch (e) {
    toast('全选失败：' + (e.message || e));
  }
}

/* ---------- preview lightbox (swipe + zoom + lock + video + external player) ---------- */
const lb = {
  scale: 1, tx: 0, ty: 0, mode: null, startX: 0, startY: 0, lastX: 0, lastY: 0,
  startT: 0, lastT: 0, vel: 0, moved: false, pinch0: 1, s0: 1, tx0: 0, ty0: 0,
  mid0: { x: 0, y: 0 }, lastTap: 0, lastTapX: 0, lastTapY: 0,
  animating: false, dragOffset: 0, axis: null, stageLeft: 0, stageTop: 0,
};
function lbStage() { return $('#preview-stage'); }
function lbSize() { const st = lbStage(); return { w: st.clientWidth || 1, h: st.clientHeight || 1 }; }
function lbBase() {
  const img = $('#preview-img'); const { w, h } = lbSize();
  const iw = img.offsetWidth || img.clientWidth || 1, ih = img.offsetHeight || img.clientHeight || 1;
  return { left: (w - iw) / 2, top: (h - ih) / 2, w: iw, h: ih, sw: w, sh: h };
}
function lbClamp(tx, ty, s) {
  if (s <= 1.001) return { tx: 0, ty: 0 };
  const b = lbBase(); let nx = tx, ny = ty;
  const visW = b.w * s, visH = b.h * s;
  if (visW <= b.sw) nx = (b.sw - visW) / 2 - b.left;
  else { const minX = b.sw - (b.left + visW), maxX = -b.left; nx = Math.min(maxX, Math.max(minX, nx)); }
  if (visH <= b.sh) ny = (b.sh - visH) / 2 - b.top;
  else { const minY = b.sh - (b.top + visH), maxY = -b.top; ny = Math.min(maxY, Math.max(minY, ny)); }
  return { tx: nx, ty: ny };
}
function lbApplyZoom(animate) {
  const img = $('#preview-img'); if (!img) return;
  img.style.transition = animate ? 'transform .18s ease' : 'none';
  img.style.transform = lb.scale <= 1.001 ? '' : `translate(${lb.tx}px, ${lb.ty}px) scale(${lb.scale})`;
}
function lbResetZoom() {
  lb.scale = 1; lb.tx = 0; lb.ty = 0;
  const img = $('#preview-img'); if (img) { img.style.transition = 'none'; img.style.transform = ''; }
}
function lbSetTrack(offset, animate) {
  const w = lbSize().w; const tr = $('#preview-track'); if (!tr) return;
  tr.style.transition = animate ? 'transform .22s ease' : 'none';
  tr.style.transform = `translateX(${-w + offset}px)`;
}
function lbToggleZoom(px, py) {
  const img = $('#preview-img'); if (!img || !img.classList.contains('ready')) return;
  const b = lbBase(); if (b.w <= 1 || b.h <= 1) return;
  if (lb.scale > 1.05) { lbResetZoom(); return; }
  const fitOther = b.w > b.h ? (b.sh / b.h) * 1.1 : (b.sw / b.w) * 1.1;
  const s = Math.min(5, Math.max(2.6, fitOther));
  const mx = (px - b.left - lb.tx) / lb.scale, my = (py - b.top - lb.ty) / lb.scale;
  const c = lbClamp(px - b.left - mx * s, py - b.top - my * s, s);
  lb.scale = s; lb.tx = c.tx; lb.ty = c.ty; lbApplyZoom(true);
  setTimeout(() => { if (img) img.style.transition = 'none'; }, 210);
}
function stopPreviewVideo() {
  const v = $('#preview-video'); if (!v) return;
  try { v.pause(); } catch (e) {}
  v.onloadedmetadata = null; v.onloadeddata = null; v.onerror = null;
  v.removeAttribute('src'); v.load();
  v.classList.add('hidden');
}

function openPreview(id) {
  const order = [];
  for (const g of state.groups) for (const f of g.items) order.push(f.id);
  let ids = Array.from(new Set(order));
  if (!ids.includes(id)) ids.push(id);
  state.previewIds = ids;
  state.previewIdx = Math.max(0, ids.indexOf(id));
  state.previewOpen = true;
  $('#preview').classList.remove('hidden');
  document.body.classList.add('modal-open');
  renderPreview();
}
function closePreview() {
  if (!state.previewOpen && $('#preview').classList.contains('hidden')) return;
  stopPreviewVideo();
  fetch('/api/preview-cleanup', { method: 'POST' }).catch(() => {});
  state.previewOpen = false;
  $('#preview').classList.add('hidden');
  $('#preview-img').removeAttribute('src');
  $('#pv-prev-img').removeAttribute('src');
  $('#pv-next-img').removeAttribute('src');
  state.previewIds = []; state.previewIdx = -1;
  if (!state.dialogOpen) document.body.classList.remove('modal-open');
}
function stepPreview(dir) {
  if (!state.previewOpen || lb.animating) return;
  const next = state.previewIdx + dir;
  if (next < 0 || next >= state.previewIds.length) { lbSetTrack(0, true); return; }
  stopPreviewVideo();
  if (lb.scale > 1.05) lbResetZoom();
  lb.animating = true;
  lbSetTrack(dir > 0 ? -lbSize().w : lbSize().w, true);
  setTimeout(() => { state.previewIdx = next; renderPreview(); }, 225);
}

function updatePreviewButtons() {
  const id = state.previewIds[state.previewIdx];
  const f = state.itemsById[id];
  const locked = !!(f && f.locked);
  const on = !locked && id && state.selected.has(id);
  $('#preview-select-btn').classList.toggle('on', !!on);
  $('#preview-select-text').textContent = locked ? '已锁定' : (on ? '已勾选删除' : '勾选此项');
  const lbBtn = $('#preview-lock-btn');
  lbBtn.classList.toggle('locked', locked);
  lbBtn.textContent = locked ? '已锁定 🔒' : '锁定保护';
  const extBtn = $('#preview-ext-btn');
  const canExt = !!(f && f.kind === 'video' && window.QQCacheBridge && window.QQCacheBridge.openExternalVideo);
  extBtn.classList.toggle('hidden', !canExt);
}

function renderPreview() {
  stopPreviewVideo(); lbResetZoom();
  lb.mode = null; lb.animating = false; lb.dragOffset = 0; lb.axis = null; lb.lastTap = 0;
  lbSetTrack(0, false);

  const id = state.previewIds[state.previewIdx];
  const f = state.itemsById[id];
  if (!f) { closePreview(); return; }

  const setNeighbor = (el, idx) => {
    const nf = (idx >= 0 && idx < state.previewIds.length) ? state.itemsById[state.previewIds[idx]] : null;
    const u = nf ? previewUrlFor(nf, true) : '';
    if (u) { el.src = u; el.style.visibility = 'visible'; }
    else { el.removeAttribute('src'); el.style.visibility = 'hidden'; }
  };
  setNeighbor($('#pv-prev-img'), state.previewIdx - 1);
  setNeighbor($('#pv-next-img'), state.previewIdx + 1);

  const url = previewUrlFor(f, true);
  const img = $('#preview-img'), loader = $('#preview-loader'), fb = $('#preview-fallback'), playBtn = $('#preview-play-btn');
  img.classList.remove('ready'); img.style.display = 'none'; img.removeAttribute('src');
  fb.classList.add('hidden'); fb.innerHTML = '';
  playBtn.classList.toggle('hidden', f.kind !== 'video');

  if (url) {
    loader.classList.remove('hidden');
    img.style.display = 'block';
    img.onload = () => { loader.classList.add('hidden'); img.classList.add('ready'); };
    img.onerror = () => { loader.classList.add('hidden'); img.style.display = 'none'; fb.classList.remove('hidden'); fb.innerHTML = `${f.kind === 'video' ? ICON_VIDEO : ICON_IMAGE}<div>预览读取失败</div>`; };
    img.src = url;
  } else {
    loader.classList.add('hidden');
    if (f.kind !== 'video') { fb.classList.remove('hidden'); fb.innerHTML = `${ICON_IMAGE}<div>此缓存无法预览</div>`; }
  }

  $('#preview-index').textContent = `${state.previewIdx + 1} / ${state.previewIds.length}`;
  $('#preview-prev').disabled = state.previewIdx <= 0;
  $('#preview-next').disabled = state.previewIdx >= state.previewIds.length - 1;
  updatePreviewButtons();

  const dims = (f.w && f.h) ? `<span>${f.w}×${f.h}</span>` : '';
  const dur = f.duration ? `<span>时长 ${fmtDur(f.duration)}</span>` : '';
  const bits = [`<span class="q ${esc(f.quality)}">${esc(qualityLabel(f.quality))}</span>`, `<span>${fmtBytes(f.size)}</span>`, `<span>${esc(fmtDate(f.mtime))}</span>`, dims, dur].filter(Boolean);
  $('#preview-info').innerHTML = `<div class="pv-name">${esc(f.origName || f.name)}</div>
    <div class="pv-meta">${bits.join('')}</div>
    <div class="pv-note">${esc(f.rel || '')}</div>`;
}

function initPreviewGestures() {
  const stage = lbStage(); if (!stage) return;
  stage.addEventListener('touchstart', (e) => {
    if (!$('#preview-video').classList.contains('hidden')) return;
    if (e.touches.length === 2) {
      lb.mode = 'pinch';
      const t1 = e.touches[0], t2 = e.touches[1];
      lb.pinch0 = Math.hypot(t1.clientX - t2.clientX, t1.clientY - t2.clientY) || 1;
      const st = stage.getBoundingClientRect();
      lb.stageLeft = st.left; lb.stageTop = st.top;
      lb.mid0 = { x: (t1.clientX + t2.clientX) / 2 - st.left, y: (t1.clientY + t2.clientY) / 2 - st.top };
      lb.s0 = lb.scale; lb.tx0 = lb.tx; lb.ty0 = lb.ty; lb.moved = true; lb.lastTap = 0;
      return;
    }
    if (e.touches.length !== 1 || lb.mode === 'pinch' || lb.animating) return;
    const t = e.touches[0], st = stage.getBoundingClientRect();
    lb.stageLeft = st.left; lb.stageTop = st.top;
    lb.startX = lb.lastX = t.clientX; lb.startY = lb.lastY = t.clientY;
    lb.startT = lb.lastT = Date.now();
    lb.vel = 0; lb.moved = false; lb.dragOffset = 0; lb.axis = null;
    lb.mode = lb.scale > 1.05 ? 'pan' : 'drag';
    if (lb.mode === 'pan') { lb.tx0 = lb.tx; lb.ty0 = lb.ty; }
    $('#preview-track').style.transition = 'none';
  }, { passive: true });
  stage.addEventListener('touchmove', (e) => {
    if (!$('#preview-video').classList.contains('hidden')) return;
    if (e.touches.length >= 2 && lb.mode === 'pinch') {
      e.preventDefault();
      const t1 = e.touches[0], t2 = e.touches[1];
      const d = Math.hypot(t1.clientX - t2.clientX, t1.clientY - t2.clientY) || 1;
      const mid = { x: (t1.clientX + t2.clientX) / 2 - lb.stageLeft, y: (t1.clientY + t2.clientY) / 2 - lb.stageTop };
      const s1 = Math.min(5, Math.max(1, lb.s0 * d / lb.pinch0));
      const b = lbBase();
      const mx = (lb.mid0.x - b.left - lb.tx0) / lb.s0, my = (lb.mid0.y - b.top - lb.ty0) / lb.s0;
      const c = lbClamp(mid.x - b.left - mx * s1, mid.y - b.top - my * s1, s1);
      lb.scale = s1; lb.tx = c.tx; lb.ty = c.ty; lbApplyZoom(false); lb.moved = true;
      return;
    }
    if (e.touches.length !== 1) return;
    if (lb.mode === 'pan') {
      e.preventDefault();
      const t = e.touches[0];
      const dx = t.clientX - lb.startX, dy = t.clientY - lb.startY;
      if (Math.abs(dx) > 8 || Math.abs(dy) > 8) lb.moved = true;
      const c = lbClamp(lb.tx0 + dx, lb.ty0 + dy, lb.scale);
      lb.tx = c.tx; lb.ty = c.ty; lbApplyZoom(false);
      return;
    }
    if (lb.mode !== 'drag') return;
    const t = e.touches[0];
    const dx = t.clientX - lb.startX, dy = t.clientY - lb.startY;
    if (!lb.axis) { if (Math.abs(dx) < 8 && Math.abs(dy) < 8) return; lb.axis = Math.abs(dx) >= Math.abs(dy) ? 'x' : 'y'; lb.moved = true; }
    if (lb.axis === 'x') {
      e.preventDefault();
      let off = dx;
      if ((state.previewIdx === 0 && off > 0) || (state.previewIdx >= state.previewIds.length - 1 && off < 0)) off *= 0.28;
      lb.dragOffset = off; lbSetTrack(off, false);
    }
    const now = Date.now(), dt = now - lb.lastT;
    if (dt > 0) lb.vel = (t.clientX - lb.lastX) / dt;
    lb.lastX = t.clientX; lb.lastY = t.clientY; lb.lastT = now;
  }, { passive: false });
  stage.addEventListener('touchend', (e) => {
    if (lb.mode === 'pinch') {
      if (e.touches.length < 2) {
        if (lb.scale < 1.05) lbResetZoom(); else { const c = lbClamp(lb.tx, lb.ty, lb.scale); lb.tx = c.tx; lb.ty = c.ty; lbApplyZoom(false); }
        lb.mode = e.touches.length ? 'ignore' : null; lb.moved = true;
      }
      return;
    }
    if (e.touches.length > 0) return;
    const mode = lb.mode; lb.mode = null;
    if (mode === 'drag' || mode === 'pan') {
      const now = Date.now();
      if (!lb.moved && now - lb.startT < 320) {
        if (lb.lastTap && now - lb.lastTap < 340 && Math.abs(lb.startX - lb.lastTapX) < 36 && Math.abs(lb.startY - lb.lastTapY) < 36) {
          lb.lastTap = 0; lbToggleZoom(lb.startX - lb.stageLeft, lb.startY - lb.stageTop);
          if (mode === 'drag') { lb.dragOffset = 0; lbSetTrack(0, true); }
          return;
        }
        lb.lastTap = now; lb.lastTapX = lb.startX; lb.lastTapY = lb.startY;
      } else lb.lastTap = 0;
      if (mode === 'drag') {
        const w = lbSize().w, dx = lb.dragOffset, v = lb.vel;
        if (Math.abs(dx) > w * 0.28 || Math.abs(v) > 0.45) stepPreview((Math.abs(dx) > 8 ? dx : v) < 0 ? 1 : -1);
        else { lb.dragOffset = 0; lbSetTrack(0, true); }
      }
    }
  }, { passive: true });
  stage.addEventListener('touchcancel', () => {
    if (lb.mode === 'drag') { lb.dragOffset = 0; lbSetTrack(0, true); }
    lb.mode = null; lb.moved = false;
  }, { passive: true });
  window.addEventListener('resize', () => { if (state.previewOpen) { lbResetZoom(); lbSetTrack(0, false); } });
}

/* ---------- dialogs (delete / progress / debug / account) ---------- */
async function openDeleteDialog() {
  if (state.preparingDel || state.deleting) return;
  state.preparingDel = true;
  const delBtn = $('#sel-delete-btn');
  const prevLabel = delBtn ? delBtn.textContent : '清理所选';
  if (delBtn) { delBtn.disabled = true; delBtn.textContent = '统计中…'; }
  try {
    let ids = [], scope = state.detailKind, scopeId = currentScopeId() || '';
    if (state.view === 'home' && state.batchMode) {
      scope = 'batch'; scopeId = Array.from(state.selectedChats).join(',');
      const r = await apiGet(`/api/select-ids?scope=batch&id=${encodeURIComponent(scopeId)}`);
      if (!r || !r.ok) throw new Error((r && r.error) || '查询失败');
      ids = r.ids || [];
    } else {
      ids = Array.from(state.selected.keys());
    }
    if (!ids.length) { toast('没有可清理的未锁定缓存'); return; }
    const sum = await apiPost('/api/summarize-delete', { ids, scope, scopeId });
    if (!sum || !sum.ok) throw new Error((sum && sum.error) || '统计失败');
    if (!sum.count) { toast('所选缓存已锁定或已不存在'); return; }
    state.dialogPayload = { ids, scope, scopeId, sum, skipShared: false };
    renderDeleteDialog();
    state.dialogOpen = true;
    $('#dialog').classList.remove('hidden');
    document.body.classList.add('modal-open');
  } catch (e) {
    toast('准备清理失败：' + (e.message || e));
  } finally {
    state.preparingDel = false;
    if (delBtn) { delBtn.textContent = prevLabel; delBtn.disabled = selectionStats().count === 0 || state.deleting; }
  }
}

function renderDeleteProgress(st) {
  const total = Math.max(0, Number(st.total) || 0);
  const done = Math.max(0, Number(st.done) || 0);
  const bytes = Math.max(0, Number(st.bytes) || 0);
  const phase = st.phase || '正在清理缓存…';
  const indet = total === 0 || phase.includes('索引') || phase.includes('准备') || phase.includes('校验');
  const pct = total > 0 ? Math.min(100, Math.round((done / total) * 100)) : 0;
  const bar = $('#del-prog-bar');
  if (bar) {
    bar.classList.toggle('indet', indet);
    const fill = $('#del-prog-fill');
    if (fill) fill.style.width = indet ? '' : `${pct}%`;
    const phEl = $('#del-prog-phase'); if (phEl) phEl.textContent = phase;
    const cntEl = $('#del-prog-cnt'); if (cntEl) cntEl.textContent = total > 0 ? `${done.toLocaleString('zh-CN')} / ${total.toLocaleString('zh-CN')} 项 (${pct}%)` : '准备中…';
    const szEl = $('#del-prog-bytes'); if (szEl) szEl.textContent = `已释放 ${fmtBytes(bytes)}`;
    return;
  }
  $('#dialog-box').innerHTML = `<div class="del-prog-head"><span class="spinner accent"></span><h3>正在清理缓存</h3></div>
    <p id="del-prog-phase">${esc(phase)}</p>
    <div id="del-prog-bar" class="del-prog-bar ${indet ? 'indet' : ''}"><div id="del-prog-fill" class="del-prog-fill" style="${indet ? '' : 'width:' + pct + '%'}"></div></div>
    <div class="del-prog-meta"><b id="del-prog-cnt">${total > 0 ? `${done.toLocaleString('zh-CN')} / ${total.toLocaleString('zh-CN')} 项 (${pct}%)` : '准备中…'}</b><span id="del-prog-bytes">已释放 ${fmtBytes(bytes)}</span></div>
    <p style="margin-top:10px;font-size:11.5px">清理进行中，请稍候不要关闭应用…</p>`;
}

function renderDeleteDialog() {
  const dp = state.dialogPayload; if (!dp) return;
  const s = dp.sum;
  const count = dp.skipShared ? Math.max(0, s.count - s.sharedCount) : s.count;
  const bytes = dp.skipShared ? Math.max(0, s.bytes - s.sharedBytes) : s.bytes;
  const qbits = Object.entries(s.qualityCounts || {}).map(([q, n]) => `<span>${esc(qualityLabel(q))} ${n}</span>`).join('');
  const warnHtml = s.sharedCount > 0 ? `<div class="warn-box">
      其中 <b>${s.sharedCount}</b> 个文件被其它聊天共享，删除后那些聊天里的同一张图/视频也会失去本地缓存。
      <label class="skip-shared-row"><input type="checkbox" id="skip-shared-chk" ${dp.skipShared ? 'checked' : ''}><span>跳过这 ${s.sharedCount} 个共享文件（安全保留）</span></label>
    </div>` : '';
  const lockNote = s.lockedSkipped ? `<p>已自动排除 <b>${s.lockedSkipped}</b> 个锁定保护文件。</p>` : '';
  $('#dialog-box').innerHTML = `<h3>清理所选缓存？</h3>
    <p>将从 QQ 缓存目录永久删除 <b>${count}</b> 个文件，释放 <b>${fmtBytes(bytes)}</b>。只删除媒体缓存，不会改动聊天记录或 QQ 数据库。</p>
    <div class="sum">${qbits || '<span>0 项</span>'}</div>
    ${lockNote}${warnHtml}
    <p style="margin-top:8px">清理后 QQ 需要时会重新下载；过期的旧缓存可能无法恢复。</p>
    <div class="dialog-actions"><button class="btn ghost" id="dialog-cancel">取消</button><button class="btn danger" id="dialog-confirm" ${count ? '' : 'disabled'}>永久清理</button></div>`;
}

function updateDebugIndicator() {
  const dot = $('#debug-dot');
  if (dot) dot.classList.toggle('hidden', !state.debugLog);
}

function openExternalLink(url) {
  if (!url) return;
  if (window.QQCacheBridge && window.QQCacheBridge.openUrl) window.QQCacheBridge.openUrl(url);
  else window.open(url, '_blank', 'noopener');
}

function openSettingsDialog() {
  state.dialogMode = 'settings';
  state.dialogOpen = true;
  renderSettingsDialog();
  $('#dialog').classList.remove('hidden');
  document.body.classList.add('modal-open');
}

function renderSettingsDialog() {
  const ver = (state.appInfo && state.appInfo.version) ? `v${state.appInfo.version}` : '';
  $('#dialog-box').innerHTML = `<h3>设置</h3>
    <div class="set-list">
      <div class="set-row">
        <div class="set-row-main"><b>深色模式</b><small>切换浅色 / 深色界面外观</small></div>
        <button id="set-theme-sw" class="switch ${state.dark ? 'on' : ''}" type="button" role="switch" aria-checked="${state.dark ? 'true' : 'false'}"></button>
      </div>
      <button class="set-row" id="set-open-debug" type="button">
        <div class="set-row-main"><b>调试与诊断日志</b><small>开关详细日志、采集空间与导出脱敏包</small></div>
        <span class="set-row-end">${state.debugLog ? '<span class="pill-tag">已开启</span>' : '<span>未开启</span>'}${ICON_CHEVRON.replace('width="18"', 'width="16" style="transform:rotate(-90deg)"')}</span>
      </button>
      <button class="set-row" id="set-open-about" type="button">
        <div class="set-row-main"><b>关于群清</b><small>项目简介、检查新版本与开源仓库</small></div>
        <span class="set-row-end"><span>${esc(ver)}</span>${ICON_CHEVRON.replace('width="18"', 'width="16" style="transform:rotate(-90deg)"')}</span>
      </button>
    </div>
    <div class="dialog-actions"><button class="btn ghost" id="dialog-cancel">关闭</button></div>`;
}

async function openDebugDialog() {
  state.dialogMode = 'debug';
  $('#dialog-box').innerHTML = `<h3>调试与诊断日志</h3><p>正在读取诊断信息…</p>`;
  state.dialogOpen = true;
  $('#dialog').classList.remove('hidden');
  document.body.classList.add('modal-open');
  try {
    const r = await apiGet('/api/debug');
    state.debugLog = !!r.enabled; state.debugSummary = r.summary || '';
    updateDebugIndicator(); renderDebugDialog(false);
  } catch (e) {
    $('#dialog-box').innerHTML = `<h3>调试与诊断日志</h3><p>读取失败：${esc(e.message || e)}</p><div class="dialog-actions"><button class="btn ghost" id="back-to-settings">返回设置</button><button class="btn ghost" id="dialog-cancel">关闭</button></div>`;
  }
}
function renderDebugDialog(probing) {
  const sum = state.debugSummary || '暂无日志，点击下方「采集环境信息」或先执行一次扫描。';
  const canExport = !!(window.QQCacheBridge && window.QQCacheBridge.exportDebugLog);
  $('#dialog-box').innerHTML = `<h3>调试与诊断日志</h3>
    <p>仅记录版本、空间占用与错误栈，不含聊天正文或密钥，导出时自动对 UID 脱敏。单日志上限 512 KB 自动滚动，关闭即停写。</p>
    <div class="debug-switch-row">
      <div><b>开启调试日志</b><small>扫描时自动记录详细阶段、库大小与异常堆栈</small></div>
      <button id="debug-toggle-sw" class="switch ${state.debugLog ? 'on' : ''}" type="button" role="switch" aria-checked="${state.debugLog ? 'true' : 'false'}"></button>
    </div>
    <div class="debug-btn-row">
      <button class="btn ghost small" id="debug-probe-btn" ${probing ? 'disabled' : ''}>${probing ? '采集中…' : '采集环境与目录占用'}</button>
      <button class="btn ghost small" id="debug-copy-btn">复制摘要</button>
      ${canExport ? '<button class="btn filled small" id="debug-export-btn">导出 zip</button>' : ''}
    </div>
    <pre class="debug-pre" id="debug-pre">${esc(sum)}</pre>
    <div class="dialog-actions">
      <button class="text-btn" id="debug-clear-btn" style="margin-right:auto">清空历史日志</button>
      <button class="btn ghost" id="back-to-settings">返回</button>
      <button class="btn ghost" id="dialog-cancel">关闭</button>
    </div>`;
}

function openAboutDialog() {
  state.dialogMode = 'about';
  state.dialogOpen = true;
  renderAboutDialog();
  $('#dialog').classList.remove('hidden');
  document.body.classList.add('modal-open');
}

function renderAboutDialog() {
  const info = state.appInfo || {};
  const ver = info.version || '1.4.2';
  const u = state.updateInfo;
  const dl = state.updateDlStatus;
  let updHtml = '';
  if (state.checkingUpdate) {
    updHtml = `<div class="about-upd-res">正在连接 GitHub 检查最新版本…</div>`;
  } else if (u) {
    if (!u.ok) {
      updHtml = `<div class="about-upd-res">检查失败：${esc(u.error || '网络异常')}（可点击下方仓库直达查看 Releases）</div>`;
    } else if (!u.hasUpdate) {
      updHtml = `<div class="about-upd-res"><b>当前已是最新版本</b>（v${esc(u.latestVersion || ver)}）</div>`;
    } else {
      const sz = u.assetSize ? ` · ${fmtBytes(u.assetSize)}` : '';
      let dlPart = '';
      if (state.downloadingUpdate && dl) {
        const pct = dl.total > 0 ? Math.min(100, Math.round((dl.done / dl.total) * 100)) : 0;
        const indet = !dl.total;
        dlPart = `<div class="del-prog-bar ${indet ? 'indet' : ''}" style="margin:8px 0 6px"><div class="del-prog-fill" style="${indet ? '' : 'width:' + pct + '%'}"></div></div>
          <div class="del-prog-meta"><span>${esc(dl.phase || '正在下载…')}</span><span>${dl.total ? `${fmtBytes(dl.done)} / ${fmtBytes(dl.total)} (${pct}%)` : fmtBytes(dl.done || 0)}</span></div>`;
      } else if (dl && dl.error) {
        dlPart = `<div style="color:var(--danger);margin-top:6px">下载失败：${esc(dl.error)}</div>`;
      }
      const canInAppDl = !!(u.downloadUrl && window.QQCacheBridge && window.QQCacheBridge.installUpdateApk);
      const installReady = !!(dl && dl.ready && !state.downloadingUpdate);
      updHtml = `<div class="about-upd-res">
        <b>发现新版本 v${esc(u.latestVersion)}</b><span>${esc(sz)}</span>
        ${u.notes ? `<div class="about-upd-notes">${esc(u.notes)}</div>` : ''}
        ${dlPart}
        <div class="about-upd-btns">
          ${canInAppDl ? `<button class="btn filled small" id="about-dl-btn" ${state.downloadingUpdate ? 'disabled' : ''}>${state.downloadingUpdate ? '下载中…' : (installReady ? '立即安装' : '下载并安装')}</button>` : ''}
          <button class="btn ghost small" id="about-release-btn">浏览器打开</button>
        </div>
      </div>`;
    }
  }
  $('#dialog-box').innerHTML = `<div class="about-hero">
      <span class="app-mark" aria-hidden="true">
        <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M3 6h18"/><path d="M8 6V4h8v2"/><path d="M6 6l1 14h10l1-14"/><path d="M10 10v6M14 10v6"/></svg>
      </span>
      <div class="about-hero-text"><h3>群清 (QQCache)</h3><span>v${esc(ver)}</span></div>
    </div>
    <p class="about-desc">一款面向大体积手机 QQ 的本地媒体缓存清理工具。将动辄几十 GB 的 QQ 图片与视频缓存按聊天、月份、体积和画质拆开预览，配合逐页全选与跨群共享锁定保护，把「删什么、留什么」的选择权交给你。扫描只读本地数据，不修改 QQ 聊天记录与数据库。</p>
    <div class="about-box">
      <div class="about-ver-row">
        <div><b>版本更新</b><small>当前版本 v${esc(ver)}</small></div>
        <button class="btn ghost small" id="about-check-btn" ${state.checkingUpdate || state.downloadingUpdate ? 'disabled' : ''}>${state.checkingUpdate ? '检查中…' : '检查新版本'}</button>
      </div>
      ${updHtml}
    </div>
    <div class="about-links">
      <button class="about-link-row" id="about-author-btn" type="button"><span>作者</span><b>${esc(info.author || 'DoomZjw')} ↗</b></button>
      <button class="about-link-row" id="about-repo-btn" type="button"><span>开源仓库</span><b>${esc(info.repo || 'DoomZjw/QQ-Cache-Cleaner')} ↗</b></button>
    </div>
    <div class="dialog-actions">
      <button class="btn ghost" id="back-to-settings">返回</button>
      <button class="btn ghost" id="dialog-cancel">关闭</button>
    </div>`;
}

async function checkForUpdate() {
  if (state.checkingUpdate) return;
  state.checkingUpdate = true;
  state.updateDlStatus = null;
  if (state.dialogOpen && state.dialogMode === 'about') renderAboutDialog();
  try {
    state.updateInfo = await apiGet('/api/check-update');
  } catch (e) {
    state.updateInfo = { ok: false, error: e.message || String(e) };
  } finally {
    state.checkingUpdate = false;
    if (state.dialogOpen && state.dialogMode === 'about') renderAboutDialog();
  }
}

async function startUpdateDownload() {
  const u = state.updateInfo;
  if (!u || !u.downloadUrl || state.downloadingUpdate) return;
  if (state.updateDlStatus && state.updateDlStatus.ready) {
    if (window.QQCacheBridge && window.QQCacheBridge.installUpdateApk) window.QQCacheBridge.installUpdateApk();
    return;
  }
  state.downloadingUpdate = true;
  state.updateDlStatus = { running: true, done: 0, total: u.assetSize || 0, phase: '正在启动下载…' };
  if (state.dialogOpen && state.dialogMode === 'about') renderAboutDialog();
  try {
    const r = await apiPost('/api/download-update', { url: u.downloadUrl });
    if (!r || !r.ok) throw new Error((r && r.error) || '无法开始下载');
    for (let i = 0; i < 1800; i++) {
      await sleep(250);
      const st = await apiGet('/api/update-status').catch(() => null);
      if (!st) continue;
      state.updateDlStatus = st;
      if (state.dialogOpen && state.dialogMode === 'about') renderAboutDialog();
      if (!st.running) {
        state.downloadingUpdate = false;
        if (state.dialogOpen && state.dialogMode === 'about') renderAboutDialog();
        if (st.error) { toast('下载失败：' + st.error, 3400); return; }
        if (st.ready) {
          toast('下载完成，正在拉起系统安装器…', 2600);
          if (window.QQCacheBridge && window.QQCacheBridge.installUpdateApk) window.QQCacheBridge.installUpdateApk();
        }
        return;
      }
    }
  } catch (e) {
    state.downloadingUpdate = false;
    state.updateDlStatus = { error: e.message || String(e) };
    if (state.dialogOpen && state.dialogMode === 'about') renderAboutDialog();
    toast('下载失败：' + (e.message || e), 3200);
  }
}
function openAccountDialog() {
  const accs = (state.summary && Array.isArray(state.summary.accounts)) ? state.summary.accounts : [];
  if (accs.length <= 1) return;
  const curUin = state.summary.account ? state.summary.account.uin : '';
  $('#dialog-box').innerHTML = `<h3>切换 QQ 账号</h3>
    <p>检测到本机登录过多个 QQ 账号，默认自动选中最近活跃账号。切换后将按对应账号的聊天记录重新归类缓存。</p>
    <div class="acc-list">${accs.map((a) => `<button class="acc-opt ${a.uin === curUin ? 'active' : ''}" data-pick-uin="${esc(a.uin)}">
      <b>QQ ${esc(a.uin)}</b><span>${a.uin === curUin ? '当前使用' : '切换扫描'}</span>
    </button>`).join('')}</div>
    <div class="dialog-actions"><button class="btn ghost" id="dialog-cancel">关闭</button></div>`;
  state.dialogOpen = true;
  $('#dialog').classList.remove('hidden');
  document.body.classList.add('modal-open');
}
function closeDialog(force) {
  if (state.deleting && !force) return;
  if (!state.dialogOpen && $('#dialog').classList.contains('hidden')) return;
  state.dialogOpen = false; state.dialogPayload = null; state.dialogMode = '';
  $('#dialog').classList.add('hidden');
  if (!state.previewOpen) document.body.classList.remove('modal-open');
}

async function confirmDelete() {
  const dp = state.dialogPayload;
  if (!dp || state.deleting) { if (!state.deleting) closeDialog(); return; }
  const { ids, skipShared, scope, scopeId, sum } = dp;
  state.deleting = true;
  state.dialogPayload = null;
  state.dialogOpen = true;
  $('#dialog').classList.remove('hidden');
  document.body.classList.add('modal-open');
  renderDeleteProgress({ phase: '正在启动清理任务…', total: sum ? sum.count : ids.length, done: 0, bytes: 0 });
  try {
    const r = await apiPost('/api/delete', { ids, skipShared, scope, scopeId });
    if (!r || !r.ok) throw new Error((r && r.error) || '无法启动清理');
    pollDelete();
  } catch (e) {
    state.deleting = false;
    closeDialog(true);
    toast('清理失败：' + (e.message || e), 3800);
  }
}

async function pollDelete() {
  if (state.delPolling) return;
  state.delPolling = true;
  try {
    for (let i = 0; i < 7200; i++) {
      const st = await apiGet('/api/delete-status').catch(() => null);
      if (!st) { await sleep(350); continue; }
      if (st.running) {
        state.deleting = true;
        renderDeleteProgress(st);
        await sleep(220);
        continue;
      }
      state.deleting = false;
      closeDialog(true);
      if (st.error) {
        toast('清理失败：' + st.error, 4000);
        return;
      }
      const res = st.result || st;
      selectClear(); state.groupAutoSel = {}; state.groupFullSel = {};
      state.selectedChats.clear(); state.batchMode = false;
      if (res.summary) {
        applySummary(res.summary);
        toast(`已清理 ${res.deleted || 0} 项，释放 ${fmtBytes(res.bytes || 0)}`, 3000);
      } else {
        state.afterScanToast = `已清理 ${res.deleted || 0} 项，释放 ${fmtBytes(res.bytes || 0)}`;
        await startScan();
      }
      return;
    }
    state.deleting = false;
    closeDialog(true);
  } finally {
    state.delPolling = false;
  }
}

/* ---------- events ---------- */
function bindEvents() {
  $('#settings-btn').addEventListener('click', openSettingsDialog);
  $('#scan-btn').addEventListener('click', () => { if (!state.scanning) startScan(); });
  $('#hero-scan-btn').addEventListener('click', () => { if (!state.scanning) startScan(); });
  $('#hero-fast-btn').addEventListener('click', () => { if (!state.scanning) startScan('', true); });
  $('#account-chip').addEventListener('click', openAccountDialog);
  $('#back-btn').addEventListener('click', () => { if (state.view === 'detail') goHome(); });

  $('#smart-grid').addEventListener('click', (e) => {
    const c = e.target.closest('[data-smart]');
    if (c && !c.disabled) openSmart(c.dataset.smart);
  });
  $('#sort-btn').addEventListener('click', () => {
    const idx = SORT_MODES.findIndex((m) => m.key === state.sort);
    state.sort = SORT_MODES[(idx + 1) % SORT_MODES.length].key;
    LS.set('sort', state.sort); renderHome();
  });
  $('#batch-btn').addEventListener('click', () => {
    if (!state.summary || !state.chats.length) return;
    state.batchMode = !state.batchMode;
    if (!state.batchMode) state.selectedChats.clear();
    renderHome();
  });
  $('#sel-cancel-btn').addEventListener('click', () => { state.batchMode = false; state.selectedChats.clear(); renderHome(); });
  $('#chat-tabs').addEventListener('click', (e) => {
    const chip = e.target.closest('.chip'); if (!chip) return;
    state.tab = chip.dataset.type;
    $$('#chat-tabs .chip').forEach((c) => c.classList.toggle('active', c === chip));
    renderHome();
  });
  $('#chat-search').addEventListener('input', (e) => {
    state.query = e.target.value || '';
    if (state.summary) { $('#chat-list').innerHTML = filteredChats().map(chatRowHtml).join(''); renderEmpty(); }
  });
  $('#chat-list').addEventListener('click', (e) => {
    const row = e.target.closest('.chat-row'); if (!row) return;
    const cid = row.dataset.chat;
    if (state.batchMode) {
      if (state.selectedChats.has(cid)) state.selectedChats.delete(cid); else state.selectedChats.add(cid);
      row.classList.toggle('selected', state.selectedChats.has(cid));
      const c = row.querySelector('.check'); if (c) c.classList.toggle('on', state.selectedChats.has(cid));
      updateSelectionUI();
    } else openChat(cid);
  });

  $('#group-mode').addEventListener('click', (e) => {
    const b = e.target.closest('button[data-mode]'); if (!b || state.mode === b.dataset.mode) return;
    state.mode = b.dataset.mode; state.groupAutoSel = {}; state.groupFullSel = {};
    loadDetail();
  });
  $('#quality-chips').addEventListener('click', (e) => {
    const c = e.target.closest('[data-q]'); if (!c || state.qualityFilter === c.dataset.q) return;
    state.qualityFilter = c.dataset.q; state.groupAutoSel = {}; state.groupFullSel = {};
    loadDetail();
  });
  $('#view-switch').addEventListener('click', (e) => {
    const b = e.target.closest('button[data-v]'); if (!b || state.itemView === b.dataset.v) return;
    state.itemView = b.dataset.v; LS.set('itemView', state.itemView);
    $$('#view-switch button').forEach((x) => x.classList.toggle('active', x === b));
    renderGroupsDom();
  });

  $('#groups').addEventListener('click', (e) => {
    const gc = e.target.closest('[data-group-check]');
    if (gc) { e.stopPropagation(); toggleGroupFull(gc.dataset.groupCheck); return; }
    const vc = e.target.closest('[data-vis-check]');
    if (vc) { e.stopPropagation(); toggleGroupVisible(vc.dataset.visCheck); return; }
    const gt = e.target.closest('[data-group-toggle]');
    if (gt) { toggleGroupOpenInPlace(gt.dataset.groupToggle); return; }
    const more = e.target.closest('[data-more]');
    if (more) { const k = more.dataset.more; fetchMoreGroupItems(k, groupStepLimit(), !!state.groupAutoSel[k]); return; }
    const lk = e.target.closest('[data-lock-toggle]');
    if (lk) { e.stopPropagation(); toggleLock(lk.dataset.lockToggle); return; }
    const itog = e.target.closest('[data-item-toggle]');
    if (itog) { e.stopPropagation(); toggleItem(itog.dataset.itemToggle); return; }
    const thumb = e.target.closest('[data-thumb]');
    if (thumb) { e.stopPropagation(); openPreview(thumb.dataset.thumb); return; }
    const item = e.target.closest('[data-item]');
    if (item) toggleItem(item.dataset.item);
  });

  $('#select-all-btn').addEventListener('click', toggleAllCurrent);
  $('#lock-all-btn').addEventListener('click', toggleLockAllCurrent);
  $('#clear-sel-btn').addEventListener('click', () => { selectClear(); state.groupAutoSel = {}; state.groupFullSel = {}; updateSelectionUI(); });
  $('#sel-delete-btn').addEventListener('click', openDeleteDialog);

  $('#dialog').addEventListener('click', async (e) => {
    if (state.deleting) return;
    if (e.target === $('#dialog') || e.target.closest('#dialog-cancel')) { closeDialog(); return; }
    if (e.target.closest('#dialog-confirm')) { confirmDelete(); return; }
    if (e.target.closest('#back-to-settings')) { openSettingsDialog(); return; }
    if (e.target.closest('#set-theme-sw')) {
      const dark = !state.dark; LS.set('dark', dark); applyTheme(dark);
      renderSettingsDialog(); return;
    }
    if (e.target.closest('#set-open-debug')) { openDebugDialog(); return; }
    if (e.target.closest('#set-open-about')) { openAboutDialog(); return; }
    if (e.target.closest('#about-check-btn')) { checkForUpdate(); return; }
    if (e.target.closest('#about-dl-btn')) { startUpdateDownload(); return; }
    if (e.target.closest('#about-release-btn')) {
      const url = (state.updateInfo && (state.updateInfo.htmlUrl || state.updateInfo.downloadUrl)) || (state.appInfo.repoUrl + '/releases');
      openExternalLink(url); return;
    }
    if (e.target.closest('#about-author-btn')) { openExternalLink(state.appInfo.authorUrl || 'https://github.com/DoomZjw'); return; }
    if (e.target.closest('#about-repo-btn')) { openExternalLink(state.appInfo.repoUrl || 'https://github.com/DoomZjw/QQ-Cache-Cleaner'); return; }
    if (e.target.closest('#debug-toggle-sw')) {
      try {
        const r = await apiPost('/api/debug', { enabled: !state.debugLog });
        state.debugLog = !!r.enabled;
        if (r.summary != null) state.debugSummary = r.summary;
        updateDebugIndicator(); renderDebugDialog(false);
        toast(state.debugLog ? '已开启调试日志' : '已关闭调试日志');
      } catch (err) { toast('切换失败：' + (err.message || err)); }
      return;
    }
    if (e.target.closest('#debug-probe-btn')) {
      renderDebugDialog(true);
      try {
        const r = await apiPost('/api/debug', { action: 'probe' });
        state.debugSummary = r.summary || ''; renderDebugDialog(false);
        toast('已更新环境与目录占用信息');
      } catch (err) { renderDebugDialog(false); toast('采集失败：' + (err.message || err)); }
      return;
    }
    if (e.target.closest('#debug-copy-btn')) {
      const txt = state.debugSummary || '';
      if (window.QQCacheBridge && window.QQCacheBridge.copyText) window.QQCacheBridge.copyText(txt);
      else if (navigator.clipboard) navigator.clipboard.writeText(txt).then(() => toast('已复制')).catch(() => toast('复制失败'));
      return;
    }
    if (e.target.closest('#debug-export-btn')) {
      if (window.QQCacheBridge && window.QQCacheBridge.exportDebugLog) window.QQCacheBridge.exportDebugLog();
      return;
    }
    if (e.target.closest('#debug-clear-btn')) {
      try { const r = await apiPost('/api/debug', { action: 'clear' }); state.debugSummary = r.summary || ''; renderDebugDialog(false); toast('历史调试日志已清空'); }
      catch (err) { toast('清空失败'); }
      return;
    }
    const acc = e.target.closest('[data-pick-uin]');
    if (acc) {
      const uin = acc.dataset.pickUin; closeDialog();
      if (state.summary && state.summary.account && state.summary.account.uin === uin) return;
      startScan(uin);
    }
  });
  $('#dialog').addEventListener('change', (e) => {
    if (e.target && e.target.id === 'skip-shared-chk' && state.dialogPayload) {
      state.dialogPayload.skipShared = !!e.target.checked;
      renderDeleteDialog();
    }
  });

  $('#preview-close').addEventListener('click', closePreview);
  $('#preview-prev').addEventListener('click', () => stepPreview(-1));
  $('#preview-next').addEventListener('click', () => stepPreview(1));
  $('#preview-select-btn').addEventListener('click', () => { const id = state.previewIds[state.previewIdx]; if (id) toggleItem(id); });
  $('#preview-lock-btn').addEventListener('click', () => { const id = state.previewIds[state.previewIdx]; if (id) toggleLock(id); });
  $('#preview-ext-btn').addEventListener('click', () => {
    const id = state.previewIds[state.previewIdx];
    if (id && window.QQCacheBridge && window.QQCacheBridge.openExternalVideo) {
      stopPreviewVideo();
      window.QQCacheBridge.openExternalVideo(id);
    }
  });
  $('#preview-play-btn').addEventListener('click', () => {
    const id = state.previewIds[state.previewIdx];
    const f = state.itemsById[id];
    if (!f || f.kind !== 'video') return;
    $('#preview-img').style.display = 'none';
    $('#preview-play-btn').classList.add('hidden');
    $('#preview-loader').classList.remove('hidden');
    const v = $('#preview-video');
    v.onloadedmetadata = () => {
      if (v.videoWidth === 0) {
        toast('该视频可能为 H.265/HEVC 编码，内置播放无画面，请点下方「外部播放器」观看', 4000);
      }
    };
    v.onloadeddata = () => { $('#preview-loader').classList.add('hidden'); };
    v.onerror = () => {
      $('#preview-loader').classList.add('hidden');
      stopPreviewVideo();
      $('#preview-play-btn').classList.remove('hidden');
      toast('内置播放失败，请点下方「外部播放器」观看', 3200);
    };
    v.src = `/api/video?id=${encodeURIComponent(f.id)}&v=${f.mtime || 0}`;
    v.classList.remove('hidden');
    v.play().catch(() => { $('#preview-loader').classList.add('hidden'); });
  });

  document.addEventListener('keydown', (e) => {
    if (state.previewOpen) {
      if (e.key === 'Escape') closePreview();
      else if (e.key === 'ArrowLeft') stepPreview(-1);
      else if (e.key === 'ArrowRight') stepPreview(1);
      return;
    }
    if (e.key === 'Escape' && state.dialogOpen) closeDialog();
  });
  initPreviewGestures();
}

window.qqcacheBack = function () {
  if (state.deleting) return true;
  if (state.previewOpen) { closePreview(); return true; }
  if (state.dialogOpen) {
    if (state.dialogMode === 'debug' || state.dialogMode === 'about') { openSettingsDialog(); return true; }
    closeDialog(); return true;
  }
  if (state.view === 'detail') { goHome(); return true; }
  if (state.batchMode) { state.batchMode = false; state.selectedChats.clear(); renderHome(); return true; }
  return false;
};

/* ---------- boot ---------- */
async function boot() {
  initTheme();
  bindEvents();
  let st = null, sum = null;
  try { st = await apiGet('/api/status'); } catch (e) {}
  apiGet('/api/app-info').then((info) => { if (info && info.ok) state.appInfo = info; }).catch(() => {});
  if (st) { state.debugLog = !!st.debugLog; updateDebugIndicator(); }
  window.addEventListener('error', (ev) => {
    if (!state.debugLog) return;
    fetch('/api/client-log', { method: 'POST', body: `JSERR: ${ev.message || ''} @${ev.filename || ''}:${ev.lineno || 0}` }).catch(() => {});
  });
  window.addEventListener('unhandledrejection', (ev) => {
    if (!state.debugLog) return;
    fetch('/api/client-log', { method: 'POST', body: `PROMISE: ${String(ev.reason || '')}` }).catch(() => {});
  });
  if (st && st.running) {
    state.scanning = true;
    setScanBanner(st.phase || '正在扫描…', statusDetail(st));
    updateScanUI();
    pollScan();
  }
  const dst = await apiGet('/api/delete-status').catch(() => null);
  if (dst && dst.running) {
    state.deleting = true;
    state.dialogOpen = true;
    $('#dialog').classList.remove('hidden');
    document.body.classList.add('modal-open');
    renderDeleteProgress(dst);
    pollDelete();
  }
  try { sum = await apiGet('/api/index'); } catch (e) {}
  if (sum && !sum.empty) applySummary(sum);
  else if (!(st && st.running)) {
    if (st && st.error && !st.hasIndex) { state.scanError = st.error; renderHome(); }
    else startScan();
  }
}

window.addEventListener('DOMContentLoaded', boot);
