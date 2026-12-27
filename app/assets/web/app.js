'use strict';
/* 群清 Web UI — modern QQ cache cleaner served by the app's localhost HTTP server.
   No cache media is copied into the app; previews & videos stream on-demand from QQ's cache. */

const $ = (s, r = document) => r.querySelector(s);
const $$ = (s, r = document) => Array.from(r.querySelectorAll(s));
const LS = {
  get(k, d) { try { const v = localStorage.getItem('qqcache:' + k); return v == null ? d : JSON.parse(v); } catch (e) { return d; } },
  set(k, v) { try { localStorage.setItem('qqcache:' + k, JSON.stringify(v)); } catch (e) {} },
};
const esc = (s) => String(s == null ? '' : s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
const KB = 1024, MB = 1024 * 1024, GB = MB * 1024;
const BIG_THRESHOLD = 5 * MB;
const OLD_DAYS = 90;

const QUALITY = {
  raw: { label: '原图', short: '原图', color: 'var(--k-raw)' },
  img: { label: '压缩图', short: '压缩', color: 'var(--k-img)' },
  thumb: { label: '缩略图', short: '缩略', color: 'var(--k-thumb)' },
  video: { label: '视频', short: '视频', color: 'var(--k-video)' },
  video_thumb: { label: '视频封面', short: '封面', color: 'var(--k-vthumb)' },
};
const QUALITY_ORDER = ['raw', 'video', 'img', 'thumb', 'video_thumb'];
const SIZE_TIERS = [
  { key: 'xl', label: '20 MB 以上', min: 20 * MB, max: Infinity },
  { key: 'lg', label: '5 – 20 MB', min: 5 * MB, max: 20 * MB },
  { key: 'md', label: '1 – 5 MB', min: 1 * MB, max: 5 * MB },
  { key: 'sm', label: '500 KB – 1 MB', min: 500 * KB, max: 1 * MB },
  { key: 'xs', label: '100 – 500 KB', min: 100 * KB, max: 500 * KB },
  { key: 'tiny', label: '小于 100 KB', min: 0, max: 100 * KB },
];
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

const state = {
  index: null, files: {}, chats: [], chatById: {},
  tab: 'all', sort: LS.get('sort', 'size'), query: '',
  batchMode: false, selectedChats: new Set(),
  view: 'home', detailKind: 'chat', chatId: null, chat: null, smartKey: null,
  mode: 'month', qualityFilter: 'all', itemView: LS.get('itemView', 'grid'),
  selected: new Set(), groupOpen: {}, groupLimit: {}, groupAutoSel: {}, renderedGroups: [],
  scanning: false, polling: false, status: null, scanError: '',
  previewIds: [], previewIdx: -1, previewOpen: false, dialogOpen: false,
  dialogPayload: null,
  dark: false, debugLog: false, debugSummary: '', afterScanToast: '', toastTimer: null,
};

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
  const m = Math.floor(sec / 60), s = sec % 60;
  return `${m}:${pad2(s)}`;
}
function monthKey(ts) {
  if (!ts) return '0000-00';
  const d = new Date(ts * 1000);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}`;
}
function monthLabel(key) {
  if (!key || key === '0000-00') return '未知时间';
  const [y, m] = key.split('-');
  return `${y}年${Number(m)}月`;
}
function fmtMonth(ts) { return ts ? monthLabel(monthKey(ts)) : ''; }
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
  if (chat.type === 'other') {
    el.classList.add('other'); el.removeAttribute('style'); el.innerHTML = ICON_INBOX;
  } else if (chat.type === 'smart') {
    el.style.background = chat.color || 'var(--accent)'; el.innerHTML = chat.icon || ICON_SPARK;
  } else {
    el.style.background = avatarColor(chat.id); el.innerHTML = esc(initials(chat.name || chat.id));
  }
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

/* ---------- smart buckets ---------- */
function smartDefs() {
  const all = Object.values(state.files);
  const cutoff = Math.floor(Date.now() / 1000) - OLD_DAYS * 86400;
  const big = all.filter((f) => (f.size || 0) >= BIG_THRESHOLD);
  const vid = all.filter((f) => f.kind === 'video' || f.kind === 'video_thumb');
  const raw = all.filter((f) => f.quality === 'raw');
  const old = all.filter((f) => f.mtime > 0 && f.mtime < cutoff);
  const sum = (arr) => arr.reduce((n, f) => n + (f.size || 0), 0);
  return [
    { key: 'big', title: '大文件', desc: '≥ 5 MB 视频与原图', icCls: 'big', color: '#ba1a1a', icon: ICON_FLAME, files: big, bytes: sum(big), defaultMode: 'size' },
    { key: 'video', title: '全部视频', desc: '短视频与封面缓存', icCls: 'vid', color: '#006399', icon: ICON_VIDEO, files: vid, bytes: sum(vid), defaultMode: 'chat' },
    { key: 'raw', title: '高清原图', desc: '清理后仍保留缩略图', icCls: 'raw', color: '#006b5e', icon: ICON_SPARK, files: raw, bytes: sum(raw), defaultMode: 'chat' },
    { key: 'old', title: `${OLD_DAYS} 天前缓存`, desc: '较早的陈年媒体缓存', icCls: 'old', color: '#8a5000', icon: ICON_CLOCK, files: old, bytes: sum(old), defaultMode: 'month' },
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
    heroBtn.textContent = state.scanning ? '正在扫描…' : (state.scanError && !state.index ? '重试扫描' : (state.index ? '重新扫描' : '扫描 QQ 缓存'));
  }
  if (state.view === 'home') {
    const st = $('#scan-time');
    if (st) {
      if (state.scanning) st.textContent = '扫描中…';
      else if (state.scanError) st.textContent = '上次扫描失败';
      else st.textContent = state.index ? `扫描于 ${fmtDate(state.index.scannedAt)}` : '';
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
        const idx = await apiGet('/api/index').catch(() => null);
        if (idx && !idx.empty) applyIndex(idx, false);
        else if (state.view === 'home') renderHome();
        if (state.afterScanToast) { toast(state.afterScanToast, 2800); state.afterScanToast = ''; }
        updateScanUI();
        return;
      }
      await sleep(480);
    }
    state.scanning = false; hideScanBanner(); updateScanUI();
  } finally {
    state.polling = false;
  }
}

/* ---------- index / home ---------- */
function applyIndex(idx, keepDetailUI) {
  state.index = idx;
  state.files = idx.files || {};
  for (const fid of Object.keys(state.files)) {
    const f = state.files[fid];
    f.id = fid;
    if (!f.name && f.rel) { const sl = f.rel.lastIndexOf('/'); f.name = sl >= 0 ? f.rel.substring(sl + 1) : f.rel; }
    if (!f.kind) f.kind = f.quality === 'video' ? 'video' : (f.quality === 'video_thumb' ? 'video_thumb' : 'image');
    if (!f.chats) f.chats = [];
  }
  state.chats = idx.chats || [];
  state.chatById = {};
  for (const c of state.chats) state.chatById[c.id] = c;
  // Prune any selected IDs that no longer exist
  for (const id of Array.from(state.selected)) if (!state.files[id]) state.selected.delete(id);
  for (const cid of Array.from(state.selectedChats)) if (!state.chatById[cid]) state.selectedChats.delete(cid);
  state.scanError = '';
  if (state.view === 'detail') {
    if (state.detailKind === 'chat') {
      const c = state.chatById[state.chatId];
      if (c) {
        state.chat = c;
        if (!keepDetailUI) { state.groupOpen = {}; state.groupLimit = {}; state.groupAutoSel = {}; }
        renderDetail();
      } else {
        toast('该聊天的缓存已全部清理');
        goHome();
      }
    } else {
      const sd = getSmartDef(state.smartKey);
      if (sd && sd.files.length) {
        if (!keepDetailUI) { state.groupOpen = {}; state.groupLimit = {}; state.groupAutoSel = {}; }
        renderDetail();
      } else {
        toast('该分类下的缓存已全部清理');
        goHome();
      }
    }
  } else {
    if (state.batchMode && !state.chats.length) state.batchMode = false;
    renderHome();
  }
  updateSelectionUI();
}

function filteredChats() {
  let list = (state.index && state.index.chats ? state.index.chats : []).slice();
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
  const idx = state.index;
  const totalEl = $('#total-size'), metaEl = $('#total-meta'), bar = $('#kind-bar'), legend = $('#kind-legend'), chip = $('#account-chip');
  if (!idx) {
    totalEl.textContent = state.scanError ? '扫描失败' : (state.scanning ? '扫描中…' : '—');
    metaEl.textContent = state.scanError || (state.scanning ? '正在读取 QQ 数据库与缓存目录，文件不会复制进 App。' : '扫描后在这里查看缓存占用');
    bar.innerHTML = ''; legend.innerHTML = ''; chip.classList.add('hidden');
    return;
  }
  totalEl.textContent = fmtBytes(idx.totalBytes || 0);
  const chatsCount = state.chats.filter((c) => c.type !== 'other').length;
  const other = state.chatById['other'];
  metaEl.textContent = `${Number(idx.totalFiles || 0).toLocaleString('zh-CN')} 个缓存文件 · ${chatsCount} 个聊天` + (other ? ` · 未归属 ${fmtBytes(other.totalBytes)}` : '');
  const account = idx.account || {};
  const accs = Array.isArray(idx.accounts) ? idx.accounts : [];
  if (account.uin) {
    chip.classList.remove('hidden');
    chip.classList.toggle('switchable', accs.length > 1);
    chip.innerHTML = `<span>QQ ${esc(account.uin)}${account.nickname ? ' · ' + esc(account.nickname) : ''}</span>` + (accs.length > 1 ? ' ▾' : '');
  } else {
    chip.classList.add('hidden');
  }
  const sums = {}; let total = 0;
  for (const f of Object.values(state.files)) {
    const q = f.quality || 'other';
    sums[q] = (sums[q] || 0) + (f.size || 0);
    total += f.size || 0;
  }
  bar.innerHTML = ''; legend.innerHTML = '';
  if (total > 0) {
    for (const q of ['raw', 'img', 'thumb', 'video', 'video_thumb']) {
      const b = sums[q] || 0; if (!b) continue;
      const info = QUALITY[q] || { label: '其它', color: 'var(--accent)' };
      const seg = document.createElement('span');
      seg.style.width = Math.max(0.8, (b / total) * 100) + '%';
      seg.style.background = info.color;
      seg.title = `${info.label} ${fmtBytes(b)}`;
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
  if (!state.index || !Object.keys(state.files).length) {
    sec.classList.add('hidden'); return;
  }
  sec.classList.remove('hidden');
  const defs = smartDefs();
  grid.innerHTML = defs.map((d) => `<button class="smart-card" data-smart="${d.key}" ${d.files.length ? '' : 'disabled'}>
    <div class="smart-card-top">
      <span class="smart-ic ${d.icCls}">${d.icon}</span>
      <span class="smart-size">${fmtBytes(d.bytes)}</span>
    </div>
    <span class="smart-title">${esc(d.title)}</span>
    <span class="smart-desc">${d.files.length ? `${d.files.length} 项 · ` : '暂无 · '}${esc(d.desc)}</span>
  </button>`).join('');
}

function renderHome() {
  renderHero();
  const lsb = $('#low-space-banner');
  const showLow = !!(state.index && state.index.lowSpace);
  lsb.classList.toggle('hidden', !showLow);
  if (showLow) $('#low-space-text').textContent = state.index.lowSpaceReason || '当前手机剩余空间不足以解密聊天库，已切换为免解密直扫模式。';
  renderSmartCards();
  const hasIdx = !!state.index;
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
    renderEmpty(); updateScanUI(); return;
  }
  const list = filteredChats();
  $('#chat-list').innerHTML = list.map(chatRowHtml).join('');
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
  if (state.scanning || (!state.index && state.scanError)) show = false;
  else if (!state.index) {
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

/* ---------- detail / smart view ---------- */
function detailAllFiles() {
  if (state.detailKind === 'smart') {
    const sd = getSmartDef(state.smartKey);
    return sd ? sd.files : [];
  }
  if (!state.chat) return [];
  return (state.chat.fileIds || []).map((id) => state.files[id]).filter(Boolean);
}

function detailVisibleFiles() {
  const all = detailAllFiles();
  if (state.qualityFilter === 'all') return all;
  return all.filter((f) => f.quality === state.qualityFilter);
}

function openChat(id) {
  const chat = state.chatById[id]; if (!chat) return;
  state.batchMode = false; state.selectedChats.clear();
  state.view = 'detail'; state.detailKind = 'chat'; state.chatId = id; state.chat = chat; state.smartKey = null;
  state.mode = 'month'; state.qualityFilter = 'all';
  state.selected = new Set(); state.groupOpen = {}; state.groupLimit = {}; state.groupAutoSel = {};
  enterDetailView(chat.name || chat.id);
}

function openSmart(key) {
  const sd = getSmartDef(key); if (!sd || !sd.files.length) return;
  state.batchMode = false; state.selectedChats.clear();
  state.view = 'detail'; state.detailKind = 'smart'; state.chatId = null; state.chat = null; state.smartKey = key;
  state.mode = sd.defaultMode || 'chat'; state.qualityFilter = 'all';
  state.selected = new Set(); state.groupOpen = {}; state.groupLimit = {}; state.groupAutoSel = {};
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
  renderDetail();
  updateSelectionUI();
  window.scrollTo({ top: 0, behavior: 'auto' });
}

function goHome() {
  closePreview(); closeDialog();
  state.view = 'home'; state.chatId = null; state.chat = null; state.smartKey = null;
  state.selected.clear(); state.groupAutoSel = {}; state.renderedGroups = [];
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

function renderDetail() {
  const files = detailAllFiles();
  if (!files.length) { goHome(); return; }
  const totalBytes = files.reduce((n, f) => n + (f.size || 0), 0);
  if (state.detailKind === 'smart') {
    const sd = getSmartDef(state.smartKey);
    setAvatar($('#detail-avatar'), { type: 'smart', color: sd.color, icon: sd.icon }, true);
    $('#detail-name').textContent = sd.title;
    $('#detail-meta').textContent = `${sd.desc} · 跨全部会话`;
    const badge = $('#detail-type-badge');
    badge.className = 'type-badge smart'; badge.textContent = '快捷专清';
    const chatSet = new Set();
    for (const f of files) {
      if (f.chats && f.chats.length) f.chats.forEach((c) => chatSet.add(c));
      else chatSet.add('other');
    }
    $('#detail-stats').innerHTML = `<div class="stat"><b>${files.length}</b><span>匹配文件</span></div>
      <div class="stat"><b>${fmtBytes(totalBytes)}</b><span>可释放空间</span></div>
      <div class="stat"><b>${chatSet.size}</b><span>涉及分类</span></div>`;
    $('#detail-tip').textContent = sd.key === 'raw' ? '仅含原图，缩略图不受影响' : '';
    $('#group-mode').innerHTML = `<button data-mode="chat" role="tab">按聊天</button><button data-mode="month" role="tab">按月份</button><button data-mode="size" role="tab">按大小</button><button data-mode="quality" role="tab">按类型</button>`;
  } else {
    const c = state.chat;
    setAvatar($('#detail-avatar'), c, true);
    $('#detail-name').textContent = c.name || c.id;
    let meta;
    if (c.type === 'group') meta = `群聊${c.memberCount ? ' · ' + c.memberCount + ' 人' : ''} · 缓存 ${files.length} 项`;
    else if (c.type === 'c2c') meta = `私聊${c.peerUin ? ' · QQ ' + c.peerUin : ''} · 缓存 ${files.length} 项`;
    else meta = '未被当前账号本地消息引用，可能是已删消息或其它账号/来源的缓存';
    $('#detail-meta').textContent = meta;
    const badge = $('#detail-type-badge');
    badge.className = 'type-badge ' + c.type; badge.textContent = typeLabel(c.type);
    const shared = files.filter((f) => f.chats && f.chats.length > 1).length;
    $('#detail-stats').innerHTML = `<div class="stat"><b>${files.length}</b><span>缓存文件</span></div>
      <div class="stat"><b>${fmtBytes(totalBytes)}</b><span>占用空间</span></div>
      <div class="stat"><b>${shared || '—'}</b><span>共享文件</span></div>`;
    $('#detail-tip').textContent = shared ? `${shared} 项被多个聊天共享` : '';
    $('#group-mode').innerHTML = `<button data-mode="month" role="tab">按月份</button><button data-mode="size" role="tab">按大小</button><button data-mode="quality" role="tab">按类型</button>`;
  }
  $$('#group-mode button').forEach((b) => b.classList.toggle('active', b.dataset.mode === state.mode));

  // Quality filter chips
  const qCounts = {};
  for (const f of files) qCounts[f.quality] = (qCounts[f.quality] || 0) + 1;
  const activeQualities = QUALITY_ORDER.filter((q) => qCounts[q] > 0);
  if (state.qualityFilter !== 'all' && !qCounts[state.qualityFilter]) state.qualityFilter = 'all';
  const qc = $('#quality-chips');
  if (activeQualities.length > 1) {
    qc.classList.remove('hidden');
    qc.innerHTML = `<button class="chip ${state.qualityFilter === 'all' ? 'active' : ''}" data-q="all">全部 ${files.length}</button>`
      + activeQualities.map((q) => `<button class="chip ${state.qualityFilter === q ? 'active' : ''}" data-q="${q}">${esc(qualityLabel(q))} ${qCounts[q]}</button>`).join('');
  } else {
    qc.classList.add('hidden');
  }
  $$('#view-switch button').forEach((b) => b.classList.toggle('active', b.dataset.v === state.itemView));
  renderGroups();
}

function currentGroups() {
  const items = detailVisibleFiles();
  if (state.mode === 'chat') {
    const map = new Map();
    for (const f of items) {
      const cid = (f.chats && f.chats.length) ? f.chats[0] : 'other';
      if (!map.has(cid)) map.set(cid, []);
      map.get(cid).push(f);
    }
    const groups = Array.from(map.entries()).map(([key, files]) => {
      const c = state.chatById[key];
      const bytes = files.reduce((n, f) => n + (f.size || 0), 0);
      return { key, label: c ? c.name : (key === 'other' ? '未归属缓存' : key), bytes, files: files.slice().sort((a, b) => (b.size - a.size) || (b.mtime - a.mtime)) };
    });
    groups.sort((a, b) => b.bytes - a.bytes);
    return groups;
  }
  if (state.mode === 'month') {
    const map = new Map();
    for (const f of items) {
      const k = monthKey(f.mtime);
      if (!map.has(k)) map.set(k, []);
      map.get(k).push(f);
    }
    const groups = Array.from(map.entries()).map(([key, files]) => ({
      key, label: monthLabel(key), files: files.slice().sort((a, b) => (b.mtime - a.mtime) || (b.size - a.size)),
    }));
    groups.sort((a, b) => b.key.localeCompare(a.key));
    return groups;
  }
  if (state.mode === 'quality') {
    const groups = [];
    for (const q of QUALITY_ORDER) {
      const files = items.filter((f) => f.quality === q).sort((a, b) => (b.size - a.size) || (b.mtime - a.mtime));
      if (files.length) groups.push({ key: q, label: qualityLabel(q), files });
    }
    return groups;
  }
  const groups = [];
  for (const t of SIZE_TIERS) {
    const files = items.filter((f) => f.size >= t.min && f.size < t.max).sort((a, b) => b.size - a.size);
    if (files.length) groups.push({ key: t.key, label: t.label, files });
  }
  return groups;
}

function groupDefLimit() { return state.itemView === 'grid' ? 24 : 20; }
function groupStepLimit() { return state.itemView === 'grid' ? 36 : 30; }

function groupHtml(g) {
  const selCount = g.files.reduce((n, f) => n + (state.selected.has(f.id) ? 1 : 0), 0);
  const all = selCount === g.files.length, some = selCount > 0 && !all;
  const open = state.groupOpen[g.key] !== false;
  const isGrid = state.itemView === 'grid';
  const defLimit = groupDefLimit();
  const limit = state.groupLimit[g.key] || defLimit;
  const shown = open ? g.files.slice(0, limit) : [];
  const total = g.files.reduce((n, f) => n + (f.size || 0), 0);
  const autoOn = !!state.groupAutoSel[g.key];
  const showVisBtn = g.files.length > defLimit || autoOn;
  const bodyInner = isGrid ? `<div class="grid-wrap">${shown.map(tileHtml).join('')}</div>` : `<div class="list-wrap">${shown.map(itemHtml).join('')}</div>`;
  return `<section class="group ${open ? 'open' : ''}" data-group="${esc(g.key)}">
    <div class="group-head">
      <button class="check ${all ? 'on' : (some ? 'partial' : '')}" data-group-check="${esc(g.key)}" aria-label="整组全选 ${esc(g.label)}" aria-checked="${all ? 'true' : (some ? 'mixed' : 'false')}"></button>
      ${showVisBtn ? `<button class="vis-sel-btn ${autoOn ? 'on' : ''}" data-vis-check="${esc(g.key)}" type="button" title="只全选当前已显示项；点显示更多时自动全选新展开项">${autoOn ? '已显全选 ✓' : '仅选已显'}</button>` : ''}
      <button class="group-toggle" data-group-toggle="${esc(g.key)}">
        <span class="group-title"><b>${esc(g.label)}</b><small>${g.files.length} 项 · ${fmtBytes(total)}${selCount ? ` · 已选 ${selCount}` : ''}</small></span>
        <span class="group-chevron">${ICON_CHEVRON}</span>
      </button>
    </div>
    <div class="group-body ${open ? '' : 'hidden'}">
      ${bodyInner}
      ${open && g.files.length > limit ? `<button class="group-more" data-more="${esc(g.key)}">显示更多（剩余 ${g.files.length - limit} 项）</button>` : ''}
    </div>
  </section>`;
}

function toggleGroupOpenInPlace(key) {
  const g = state.renderedGroups.find((x) => x.key === key); if (!g) return;
  const sec = $(`#groups .group[data-group="${CSS.escape(key)}"]`);
  if (!sec) { renderGroups(); return; }
  const nextOpen = state.groupOpen[key] === false;
  state.groupOpen[key] = nextOpen;
  sec.classList.toggle('open', nextOpen);
  const body = sec.querySelector('.group-body');
  if (!body) return;
  body.classList.toggle('hidden', !nextOpen);
  if (nextOpen) {
    const isGrid = state.itemView === 'grid';
    const wrap = body.querySelector(isGrid ? '.grid-wrap' : '.list-wrap');
    if (wrap && !wrap.children.length) {
      const limit = state.groupLimit[key] || groupDefLimit();
      const shown = g.files.slice(0, limit);
      wrap.innerHTML = shown.map(isGrid ? tileHtml : itemHtml).join('');
      const oldMore = body.querySelector('[data-more]');
      if (oldMore) oldMore.remove();
      if (g.files.length > limit) {
        body.insertAdjacentHTML('beforeend', `<button class="group-more" data-more="${esc(g.key)}">显示更多（剩余 ${g.files.length - limit} 项）</button>`);
      }
    }
  }
}

function appendGroupMoreInPlace(key) {
  const g = state.renderedGroups.find((x) => x.key === key); if (!g) return;
  const sec = $(`#groups .group[data-group="${CSS.escape(key)}"]`);
  if (!sec) { renderGroups(); return; }
  const prevLimit = state.groupLimit[key] || groupDefLimit();
  const nextLimit = Math.min(g.files.length, prevLimit + groupStepLimit());
  state.groupLimit[key] = nextLimit;
  const newlyShown = g.files.slice(prevLimit, nextLimit);
  if (state.groupAutoSel[key]) {
    for (const f of newlyShown) state.selected.add(f.id);
  }
  const isGrid = state.itemView === 'grid';
  const wrap = sec.querySelector(isGrid ? '.grid-wrap' : '.list-wrap');
  if (wrap && newlyShown.length) {
    wrap.insertAdjacentHTML('beforeend', newlyShown.map(isGrid ? tileHtml : itemHtml).join(''));
  }
  const moreBtn = sec.querySelector('[data-more]');
  if (moreBtn) {
    const rem = g.files.length - nextLimit;
    if (rem > 0) moreBtn.textContent = `显示更多（剩余 ${rem} 项）`;
    else moreBtn.remove();
  }
  updateSelectionUI();
}

function toggleGroupVisible(key) {
  const g = state.renderedGroups.find((x) => x.key === key); if (!g) return;
  const nextOn = !state.groupAutoSel[key];
  state.groupAutoSel[key] = nextOn;
  if (nextOn && state.groupOpen[key] === false) toggleGroupOpenInPlace(key);
  const limit = state.groupLimit[key] || groupDefLimit();
  const visible = g.files.slice(0, limit);
  for (const f of visible) {
    if (nextOn) state.selected.add(f.id);
    else state.selected.delete(f.id);
  }
  updateSelectionUI();
}

function previewUrlFor(f, full) {
  const pid = full ? (f.fullPreview || f.preview || '') : (f.preview || '');
  if (!pid) return '';
  const target = state.files[pid];
  if (!target || target.kind === 'video') return '';
  return `/api/preview?id=${encodeURIComponent(f.id)}${full ? '&full=1' : ''}&v=${target.mtime || f.mtime || 0}`;
}

function tileHtml(f) {
  const sel = state.selected.has(f.id);
  const isVideo = f.kind === 'video';
  const url = previewUrlFor(f, false);
  const img = url ? `<img loading="lazy" decoding="async" src="${url}" onerror="this.closest('.tile-media').classList.add('failed')" alt="">` : '';
  const ph = isVideo ? ICON_VIDEO : ICON_IMAGE;
  return `<div class="tile ${sel ? 'selected' : ''}" data-tile="${esc(f.id)}">
    <button class="tile-media" data-thumb="${esc(f.id)}" aria-label="预览"><span class="ph">${ph}</span>${img}</button>
    <span class="tile-q ${esc(f.quality)}">${esc(qualityShort(f.quality))}${isVideo && f.duration ? ' ' + fmtDur(f.duration) : ''}</span>
    <span class="tile-size">${fmtBytes(f.size)}</span>
    ${f.chats && f.chats.length > 1 ? '<span class="tile-shared">共享</span>' : ''}
    <button class="tile-check-hit" data-item-toggle="${esc(f.id)}" aria-label="选择"><span class="tile-check"></span></button>
  </div>`;
}

function itemHtml(f) {
  const sel = state.selected.has(f.id);
  const isVideo = f.kind === 'video';
  const url = previewUrlFor(f, false);
  const img = url ? `<img loading="lazy" decoding="async" src="${url}" onerror="this.closest('.thumb').classList.add('failed')" alt="">` : '';
  const ph = isVideo ? ICON_VIDEO : ICON_IMAGE;
  return `<div class="item ${sel ? 'selected' : ''}" data-item="${esc(f.id)}">
    <button class="thumb" data-thumb="${esc(f.id)}" aria-label="预览"><span class="ph">${ph}</span>${img}${isVideo ? `<span class="thumb-play">${ICON_PLAY_SM}</span>` : ''}</button>
    <div class="item-main">
      <div class="item-name">${esc(displayItemTitle(f))}</div>
      <div class="item-meta"><span class="q ${esc(f.quality)}">${esc(qualityLabel(f.quality))}</span>
        <span>${fmtBytes(f.size)}</span><span>${esc(fmtShortDate(f.mtime))}</span>
        ${f.chats && f.chats.length > 1 ? '<span class="shared">共享</span>' : ''}
      </div>
    </div>
    <span class="check ${sel ? 'on' : ''}"></span>
  </div>`;
}

function renderGroups() {
  const groups = currentGroups();
  state.renderedGroups = groups;
  const box = $('#groups');
  if (!groups.length) {
    box.innerHTML = `<div class="empty"><b>当前筛选下没有缓存</b><p>可切换上方的类型筛选或返回查看其它分类。</p></div>`;
  } else {
    box.innerHTML = groups.map(groupHtml).join('');
  }
  updateSelectionUI();
}

function selectionStats() {
  if (state.view === 'home' && state.batchMode) {
    const ids = new Set();
    for (const cid of state.selectedChats) {
      const c = state.chatById[cid];
      if (c && c.fileIds) c.fileIds.forEach((fid) => { if (state.files[fid]) ids.add(fid); });
    }
    let bytes = 0;
    for (const fid of ids) bytes += state.files[fid].size || 0;
    return { chatCount: state.selectedChats.size, count: ids.size, bytes, ids: Array.from(ids) };
  }
  let bytes = 0;
  for (const id of state.selected) { const f = state.files[id]; if (f) bytes += f.size || 0; }
  return { chatCount: 0, count: state.selected.size, bytes, ids: Array.from(state.selected) };
}

function updateSelectionUI() {
  const st = selectionStats();
  const bar = $('#selection-bar');
  const show = (state.view === 'detail' && st.count > 0) || (state.view === 'home' && state.batchMode);
  if (bar) bar.classList.toggle('hidden', !show);
  document.body.classList.toggle('has-selection', show);
  if (state.view === 'home' && state.batchMode) {
    $('#sel-count').textContent = `已选 ${st.chatCount} 个聊天 · ${st.count} 项`;
    $('#sel-size').textContent = fmtBytes(st.bytes);
    $('#sel-cancel-btn').classList.remove('hidden');
  } else {
    $('#sel-count').textContent = `已选 ${st.count} 项`;
    $('#sel-size').textContent = fmtBytes(st.bytes);
    $('#sel-cancel-btn').classList.add('hidden');
  }
  $('#sel-delete-btn').disabled = st.count === 0;

  if (state.view !== 'detail') return;
  const groups = state.renderedGroups || [];
  $$('#groups .item').forEach((el) => {
    const on = state.selected.has(el.dataset.item);
    el.classList.toggle('selected', on);
    const c = el.querySelector('.check');
    if (c) { c.classList.toggle('on', on); c.classList.remove('partial'); }
  });
  $$('#groups .tile').forEach((el) => {
    el.classList.toggle('selected', state.selected.has(el.dataset.tile));
  });
  $$('#groups .group').forEach((el) => {
    const g = groups.find((x) => x.key === el.dataset.group); if (!g) return;
    const selCount = g.files.reduce((n, f) => n + (state.selected.has(f.id) ? 1 : 0), 0);
    const all = selCount === g.files.length, some = selCount > 0 && !all;
    const c = el.querySelector('[data-group-check]');
    if (c) { c.classList.toggle('on', all); c.classList.toggle('partial', some); c.setAttribute('aria-checked', all ? 'true' : (some ? 'mixed' : 'false')); }
    const vb = el.querySelector('[data-vis-check]');
    if (vb) {
      const on = !!state.groupAutoSel[g.key];
      vb.classList.toggle('on', on);
      vb.textContent = on ? '已显全选 ✓' : '仅选已显';
    }
    const sm = el.querySelector('.group-title small');
    if (sm) {
      const total = g.files.reduce((n, f) => n + (f.size || 0), 0);
      sm.textContent = `${g.files.length} 项 · ${fmtBytes(total)}${selCount ? ` · 已选 ${selCount}` : ''}`;
    }
  });
  const visIds = groups.flatMap((g) => g.files.map((f) => f.id));
  const allSel = visIds.length > 0 && visIds.every((id) => state.selected.has(id));
  $('#select-all-btn').textContent = allSel ? '取消全选' : '全选当前';
  $('#clear-sel-btn').classList.toggle('hidden', state.selected.size === 0);
  if (state.previewOpen) updatePreviewSelectBtn();
}

function toggleItem(id) {
  if (state.selected.has(id)) state.selected.delete(id); else state.selected.add(id);
  updateSelectionUI();
}
function toggleGroup(key) {
  const g = state.renderedGroups.find((x) => x.key === key); if (!g) return;
  state.groupAutoSel[key] = false;
  const all = g.files.every((f) => state.selected.has(f.id));
  for (const f of g.files) { if (all) state.selected.delete(f.id); else state.selected.add(f.id); }
  updateSelectionUI();
}
function toggleAll() {
  state.groupAutoSel = {};
  const visIds = state.renderedGroups.flatMap((g) => g.files.map((f) => f.id));
  const all = visIds.length > 0 && visIds.every((id) => state.selected.has(id));
  for (const id of visIds) { if (all) state.selected.delete(id); else state.selected.add(id); }
  updateSelectionUI();
}

/* ---------- preview lightbox (swipe + pinch/double-tap zoom + video) ---------- */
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
  const b = lbBase();
  let nx = tx, ny = ty;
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
  const w = lbSize().w;
  const tr = $('#preview-track'); if (!tr) return;
  tr.style.transition = animate ? 'transform .22s ease' : 'none';
  tr.style.transform = `translateX(${-w + offset}px)`;
}
function lbToggleZoom(px, py) {
  const img = $('#preview-img');
  if (!img || !img.classList.contains('ready')) return;
  const b = lbBase(); if (b.w <= 1 || b.h <= 1) return;
  if (lb.scale > 1.05) { lbResetZoom(); return; }
  const fitOther = b.w > b.h ? (b.sh / b.h) * 1.1 : (b.sw / b.w) * 1.1;
  const s = Math.min(5, Math.max(2.6, fitOther));
  const mx = (px - b.left - lb.tx) / lb.scale;
  const my = (py - b.top - lb.ty) / lb.scale;
  const c = lbClamp(px - b.left - mx * s, py - b.top - my * s, s);
  lb.scale = s; lb.tx = c.tx; lb.ty = c.ty;
  lbApplyZoom(true);
  setTimeout(() => { if (img) img.style.transition = 'none'; }, 210);
}
function stopPreviewVideo() {
  const v = $('#preview-video');
  if (!v) return;
  try { v.pause(); } catch (e) {}
  v.removeAttribute('src'); v.load();
  v.classList.add('hidden');
}

function openPreview(id) {
  const groups = state.renderedGroups && state.renderedGroups.length ? state.renderedGroups : currentGroups();
  const order = [];
  for (const g of groups) for (const f of g.files) order.push(f.id);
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
  const w = lbSize().w;
  lbSetTrack(dir > 0 ? -w : w, true);
  setTimeout(() => { state.previewIdx = next; renderPreview(); }, 225);
}

function updatePreviewSelectBtn() {
  const id = state.previewIds[state.previewIdx];
  const on = id && state.selected.has(id);
  const btn = $('#preview-select-btn');
  btn.classList.toggle('on', !!on);
  $('#preview-select-text').textContent = on ? '已勾选删除' : '勾选此项';
}

function renderPreview() {
  stopPreviewVideo();
  lbResetZoom();
  lb.mode = null; lb.animating = false; lb.dragOffset = 0; lb.axis = null; lb.lastTap = 0;
  lbSetTrack(0, false);

  const id = state.previewIds[state.previewIdx];
  const f = state.files[id];
  if (!f) { closePreview(); return; }

  const setNeighbor = (el, idx) => {
    const nf = (idx >= 0 && idx < state.previewIds.length) ? state.files[state.previewIds[idx]] : null;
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
    if (f.kind !== 'video') {
      fb.classList.remove('hidden');
      fb.innerHTML = `${ICON_IMAGE}<div>此缓存无法预览</div>`;
    }
  }

  $('#preview-index').textContent = `${state.previewIdx + 1} / ${state.previewIds.length}`;
  $('#preview-prev').disabled = state.previewIdx <= 0;
  $('#preview-next').disabled = state.previewIdx >= state.previewIds.length - 1;
  updatePreviewSelectBtn();

  const chats = (f.chats || []).map((cid) => (state.chatById[cid] ? state.chatById[cid].name : cid));
  const dims = (f.w && f.h) ? `<span>${f.w}×${f.h}</span>` : '';
  const dur = f.duration ? `<span>时长 ${fmtDur(f.duration)}</span>` : '';
  const bits = [`<span class="q ${esc(f.quality)}">${esc(qualityLabel(f.quality))}</span>`, `<span>${fmtBytes(f.size)}</span>`, `<span>${esc(fmtDate(f.mtime))}</span>`, dims, dur].filter(Boolean);
  const crispPid = f.fullPreview || f.preview || '';
  const target = crispPid ? state.files[crispPid] : null;
  let note = '';
  if (url && crispPid && crispPid !== id && target) note = `当前预览的是同图${qualityLabel(target.quality)}；勾选清理目标为${qualityLabel(f.quality)}。`;
  if (!chats.length) note += (note ? ' ' : '') + '未被当前账号消息引用。';
  const shared = chats.length > 1 ? `<div class="pv-note">共享引用：${esc(chats.join('、'))}</div>` : (chats.length === 1 ? `<div class="pv-note">所属聊天：${esc(chats[0])}</div>` : '');
  $('#preview-info').innerHTML = `<div class="pv-name">${esc(f.origName || f.name)}</div>
    <div class="pv-meta">${bits.join('')}</div>
    <div class="pv-note">${esc(f.rel || '')}</div>${shared}${note ? `<div class="pv-note">${esc(note)}</div>` : ''}`;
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
      const mx = (lb.mid0.x - b.left - lb.tx0) / lb.s0;
      const my = (lb.mid0.y - b.top - lb.ty0) / lb.s0;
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
    if (!lb.axis) {
      if (Math.abs(dx) < 8 && Math.abs(dy) < 8) return;
      lb.axis = Math.abs(dx) >= Math.abs(dy) ? 'x' : 'y';
      lb.moved = true;
    }
    if (lb.axis === 'x') {
      e.preventDefault();
      let off = dx;
      if ((state.previewIdx === 0 && off > 0) || (state.previewIdx >= state.previewIds.length - 1 && off < 0)) off *= 0.28;
      lb.dragOffset = off;
      lbSetTrack(off, false);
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
          lb.lastTap = 0;
          lbToggleZoom(lb.startX - lb.stageLeft, lb.startY - lb.stageTop);
          if (mode === 'drag') { lb.dragOffset = 0; lbSetTrack(0, true); }
          return;
        }
        lb.lastTap = now; lb.lastTapX = lb.startX; lb.lastTapY = lb.startY;
      } else { lb.lastTap = 0; }
      if (mode === 'drag') {
        const w = lbSize().w, dx = lb.dragOffset, v = lb.vel;
        if (Math.abs(dx) > w * 0.28 || Math.abs(v) > 0.45) {
          const dir = (Math.abs(dx) > 8 ? dx : v) < 0 ? 1 : -1;
          stepPreview(dir);
        } else {
          lb.dragOffset = 0; lbSetTrack(0, true);
        }
      }
    }
  }, { passive: true });
  stage.addEventListener('touchcancel', () => {
    if (lb.mode === 'drag') { lb.dragOffset = 0; lbSetTrack(0, true); }
    lb.mode = null; lb.moved = false;
  }, { passive: true });
  window.addEventListener('resize', () => { if (state.previewOpen) { lbResetZoom(); lbSetTrack(0, false); } });
}

/* ---------- dialogs (delete confirm & account switch) ---------- */
function isSharedOutsideScope(f) {
  if (!f.chats || f.chats.length <= 1) return false;
  if (state.view === 'home' && state.batchMode) return f.chats.some((cid) => !state.selectedChats.has(cid));
  if (state.view === 'detail' && state.detailKind === 'chat') return f.chats.some((cid) => cid !== state.chatId);
  return true;
}

function openDeleteDialog() {
  const st = selectionStats();
  const files = st.ids.map((id) => state.files[id]).filter(Boolean);
  if (!files.length) { toast('所选缓存已不存在，请重新扫描'); return; }
  const sharedFiles = files.filter(isSharedOutsideScope);
  state.dialogPayload = { allFiles: files, sharedCount: sharedFiles.length, skipShared: false };
  renderDeleteDialog();
  state.dialogOpen = true;
  $('#dialog').classList.remove('hidden');
  document.body.classList.add('modal-open');
}

function renderDeleteDialog() {
  const dp = state.dialogPayload; if (!dp) return;
  const active = dp.skipShared ? dp.allFiles.filter((f) => !isSharedOutsideScope(f)) : dp.allFiles;
  const bytes = active.reduce((n, f) => n + (f.size || 0), 0);
  const quality = {};
  for (const f of active) quality[f.quality] = (quality[f.quality] || 0) + 1;
  const qbits = Object.entries(quality).map(([q, n]) => `<span>${esc(qualityLabel(q))} ${n}</span>`).join('');
  const warnHtml = dp.sharedCount > 0 ? `<div class="warn-box">
      其中 <b>${dp.sharedCount}</b> 个文件被其它聊天共享，删除后那些聊天里的同一张图/视频也会失去本地缓存。
      <label class="skip-shared-row"><input type="checkbox" id="skip-shared-chk" ${dp.skipShared ? 'checked' : ''}><span>跳过这 ${dp.sharedCount} 个共享文件（安全保留）</span></label>
    </div>` : '';
  $('#dialog-box').innerHTML = `<h3>清理所选缓存？</h3>
    <p>将从 QQ 缓存目录永久删除 <b>${active.length}</b> 个文件，释放 <b>${fmtBytes(bytes)}</b>。只删除媒体缓存，不会改动聊天记录或 QQ 数据库。</p>
    <div class="sum">${qbits || '<span>0 项</span>'}</div>
    ${warnHtml}
    <p style="margin-top:8px">清理后 QQ 需要时会重新下载；过期的旧缓存可能无法恢复。</p>
    <div class="dialog-actions"><button class="btn ghost" id="dialog-cancel">取消</button><button class="btn danger" id="dialog-confirm" ${active.length ? '' : 'disabled'}>永久清理</button></div>`;
}

function updateDebugIndicator() {
  const dot = $('#debug-dot');
  if (dot) dot.classList.toggle('hidden', !state.debugLog);
}

async function openDebugDialog() {
  $('#dialog-box').innerHTML = `<h3>调试与诊断日志</h3><p>正在读取诊断信息…</p>`;
  state.dialogOpen = true;
  $('#dialog').classList.remove('hidden');
  document.body.classList.add('modal-open');
  try {
    const r = await apiGet('/api/debug');
    state.debugLog = !!r.enabled;
    state.debugSummary = r.summary || '';
    updateDebugIndicator();
    renderDebugDialog(false);
  } catch (e) {
    $('#dialog-box').innerHTML = `<h3>调试与诊断日志</h3><p>读取失败：${esc(e.message || e)}</p><div class="dialog-actions"><button class="btn ghost" id="dialog-cancel">关闭</button></div>`;
  }
}

function renderDebugDialog(probing) {
  const sum = state.debugSummary || '暂无日志，点击下方「采集环境信息」或先执行一次扫描。';
  const canExport = !!(window.QQCacheBridge && window.QQCacheBridge.exportDebugLog);
  $('#dialog-box').innerHTML = `<h3>调试与诊断日志</h3>
    <p>用于定位扫描失败、空间不足或新版本 QQ 目录变动。仅记录版本、空间与目录占用及错误日志，不含聊天正文或密钥。</p>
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
      <button class="btn ghost" id="dialog-cancel">关闭</button>
    </div>`;
}

function openAccountDialog() {
  const accs = (state.index && Array.isArray(state.index.accounts)) ? state.index.accounts : [];
  if (accs.length <= 1) return;
  const curUin = state.index.account ? state.index.account.uin : '';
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

function closeDialog() {
  if (!state.dialogOpen && $('#dialog').classList.contains('hidden')) return;
  state.dialogOpen = false; state.dialogPayload = null;
  $('#dialog').classList.add('hidden');
  if (!state.previewOpen) document.body.classList.remove('modal-open');
}

async function confirmDelete() {
  const dp = state.dialogPayload;
  if (!dp) { closeDialog(); return; }
  const targetFiles = dp.skipShared ? dp.allFiles.filter((f) => !isSharedOutsideScope(f)) : dp.allFiles;
  const ids = targetFiles.map((f) => f.id);
  closeDialog();
  if (!ids.length) return;
  toast('正在清理…', 5000);
  try {
    const r = await apiPost('/api/delete', { ids });
    if (!r || !r.ok) throw new Error((r && r.error) || '清理失败');
    state.selected.clear();
    state.groupAutoSel = {};
    state.selectedChats.clear();
    state.batchMode = false;
    if (r.index) {
      applyIndex(r.index, true);
      toast(`已清理 ${r.deleted} 项，释放 ${fmtBytes(r.bytes || 0)}`, 2800);
    } else {
      state.afterScanToast = `已清理 ${r.deleted} 项，释放 ${fmtBytes(r.bytes || 0)}`;
      await startScan();
    }
  } catch (e) {
    toast('清理失败：' + (e.message || e), 3800);
  }
}

/* ---------- events ---------- */
function bindEvents() {
  $('#debug-btn').addEventListener('click', openDebugDialog);
  $('#theme-btn').addEventListener('click', () => { const dark = !state.dark; LS.set('dark', dark); applyTheme(dark); });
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
    LS.set('sort', state.sort);
    renderHome();
  });

  $('#batch-btn').addEventListener('click', () => {
    if (!state.index || !state.chats.length) return;
    state.batchMode = !state.batchMode;
    if (!state.batchMode) state.selectedChats.clear();
    renderHome();
  });
  $('#sel-cancel-btn').addEventListener('click', () => {
    state.batchMode = false; state.selectedChats.clear(); renderHome();
  });

  $('#chat-tabs').addEventListener('click', (e) => {
    const chip = e.target.closest('.chip'); if (!chip) return;
    state.tab = chip.dataset.type;
    $$('#chat-tabs .chip').forEach((c) => c.classList.toggle('active', c === chip));
    renderHome();
  });
  $('#chat-search').addEventListener('input', (e) => {
    state.query = e.target.value || '';
    if (state.index) { $('#chat-list').innerHTML = filteredChats().map(chatRowHtml).join(''); renderEmpty(); }
  });
  $('#chat-list').addEventListener('click', (e) => {
    const row = e.target.closest('.chat-row'); if (!row) return;
    const cid = row.dataset.chat;
    if (state.batchMode) {
      if (state.selectedChats.has(cid)) state.selectedChats.delete(cid); else state.selectedChats.add(cid);
      row.classList.toggle('selected', state.selectedChats.has(cid));
      const c = row.querySelector('.check');
      if (c) c.classList.toggle('on', state.selectedChats.has(cid));
      updateSelectionUI();
    } else {
      openChat(cid);
    }
  });

  $('#group-mode').addEventListener('click', (e) => {
    const b = e.target.closest('button[data-mode]'); if (!b || state.mode === b.dataset.mode) return;
    state.mode = b.dataset.mode; state.groupOpen = {}; state.groupLimit = {}; state.groupAutoSel = {};
    $$('#group-mode button').forEach((x) => x.classList.toggle('active', x === b));
    renderGroups();
  });
  $('#quality-chips').addEventListener('click', (e) => {
    const c = e.target.closest('[data-q]'); if (!c || state.qualityFilter === c.dataset.q) return;
    state.qualityFilter = c.dataset.q; state.groupOpen = {}; state.groupLimit = {}; state.groupAutoSel = {};
    $$('#quality-chips .chip').forEach((x) => x.classList.toggle('active', x === c));
    renderGroups();
  });
  $('#view-switch').addEventListener('click', (e) => {
    const b = e.target.closest('button[data-v]'); if (!b || state.itemView === b.dataset.v) return;
    state.itemView = b.dataset.v; LS.set('itemView', state.itemView);
    $$('#view-switch button').forEach((x) => x.classList.toggle('active', x === b));
    renderGroups();
  });

  $('#groups').addEventListener('click', (e) => {
    const gc = e.target.closest('[data-group-check]');
    if (gc) { e.stopPropagation(); toggleGroup(gc.dataset.groupCheck); return; }
    const vc = e.target.closest('[data-vis-check]');
    if (vc) { e.stopPropagation(); toggleGroupVisible(vc.dataset.visCheck); return; }
    const gt = e.target.closest('[data-group-toggle]');
    if (gt) { toggleGroupOpenInPlace(gt.dataset.groupToggle); return; }
    const more = e.target.closest('[data-more]');
    if (more) { appendGroupMoreInPlace(more.dataset.more); return; }
    const itog = e.target.closest('[data-item-toggle]');
    if (itog) { e.stopPropagation(); toggleItem(itog.dataset.itemToggle); return; }
    const thumb = e.target.closest('[data-thumb]');
    if (thumb) { e.stopPropagation(); openPreview(thumb.dataset.thumb); return; }
    const item = e.target.closest('[data-item]');
    if (item) toggleItem(item.dataset.item);
  });

  $('#select-all-btn').addEventListener('click', toggleAll);
  $('#clear-sel-btn').addEventListener('click', () => { state.selected.clear(); state.groupAutoSel = {}; updateSelectionUI(); });
  $('#sel-delete-btn').addEventListener('click', openDeleteDialog);

  $('#dialog').addEventListener('click', async (e) => {
    if (e.target === $('#dialog') || e.target.closest('#dialog-cancel')) { closeDialog(); return; }
    if (e.target.closest('#dialog-confirm')) { confirmDelete(); return; }
    if (e.target.closest('#debug-toggle-sw')) {
      try {
        const r = await apiPost('/api/debug', { enabled: !state.debugLog });
        state.debugLog = !!r.enabled;
        if (r.summary != null) state.debugSummary = r.summary;
        updateDebugIndicator();
        renderDebugDialog(false);
        toast(state.debugLog ? '已开启调试日志' : '已关闭调试日志');
      } catch (err) { toast('切换失败：' + (err.message || err)); }
      return;
    }
    if (e.target.closest('#debug-probe-btn')) {
      renderDebugDialog(true);
      try {
        const r = await apiPost('/api/debug', { action: 'probe' });
        state.debugSummary = r.summary || '';
        renderDebugDialog(false);
        toast('已更新环境与目录占用信息');
      } catch (err) {
        renderDebugDialog(false);
        toast('采集失败：' + (err.message || err));
      }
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
      try {
        const r = await apiPost('/api/debug', { action: 'clear' });
        state.debugSummary = r.summary || '';
        renderDebugDialog(false);
        toast('历史调试日志已清空');
      } catch (err) { toast('清空失败'); }
      return;
    }
    const acc = e.target.closest('[data-pick-uin]');
    if (acc) {
      const uin = acc.dataset.pickUin;
      closeDialog();
      if (state.index && state.index.account && state.index.account.uin === uin) return;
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
  $('#preview-select-btn').addEventListener('click', () => {
    const id = state.previewIds[state.previewIdx];
    if (id) toggleItem(id);
  });
  $('#preview-play-btn').addEventListener('click', () => {
    const id = state.previewIds[state.previewIdx];
    const f = state.files[id];
    if (!f || f.kind !== 'video') return;
    $('#preview-img').style.display = 'none';
    $('#preview-play-btn').classList.add('hidden');
    $('#preview-loader').classList.remove('hidden');
    const v = $('#preview-video');
    v.onloadeddata = () => { $('#preview-loader').classList.add('hidden'); };
    v.onerror = () => {
      $('#preview-loader').classList.add('hidden');
      stopPreviewVideo();
      $('#preview-play-btn').classList.remove('hidden');
      toast('视频播放失败（可能编码不支持或缓存损坏）', 3200);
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
  if (state.previewOpen) { closePreview(); return true; }
  if (state.dialogOpen) { closeDialog(); return true; }
  if (state.view === 'detail') { goHome(); return true; }
  if (state.batchMode) { state.batchMode = false; state.selectedChats.clear(); renderHome(); return true; }
  return false;
};

/* ---------- boot ---------- */
async function boot() {
  initTheme();
  bindEvents();
  let st = null, idx = null;
  try { st = await apiGet('/api/status'); } catch (e) {}
  if (st) {
    state.debugLog = !!st.debugLog;
    updateDebugIndicator();
  }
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
  try { idx = await apiGet('/api/index'); } catch (e) {}
  if (idx && !idx.empty) applyIndex(idx, false);
  else if (!(st && st.running)) {
    if (st && st.error && !st.hasIndex) {
      state.scanError = st.error;
      renderHome();
    } else {
      startScan();
    }
  }
}

window.addEventListener('DOMContentLoaded', boot);
