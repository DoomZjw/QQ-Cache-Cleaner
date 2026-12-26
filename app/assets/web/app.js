'use strict';
/* 群清 Web UI — served by the app's localhost HTTP server.
   No cache media is copied into the app: list/preview URLs are served by root cat from QQ's own cache. */

const $ = (s, r = document) => r.querySelector(s);
const $$ = (s, r = document) => Array.from(r.querySelectorAll(s));
const LS = {
  get(k, d) { try { const v = localStorage.getItem('qqcache:' + k); return v == null ? d : JSON.parse(v); } catch (e) { return d; } },
  set(k, v) { try { localStorage.setItem('qqcache:' + k, JSON.stringify(v)); } catch (e) {} },
};
const esc = (s) => String(s == null ? '' : s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
const KB = 1024, MB = 1024 * 1024, GB = MB * 1024;
const QUALITY = {
  raw: { label: '原图', color: 'var(--k-raw)' },
  img: { label: '压缩图', color: 'var(--k-img)' },
  thumb: { label: '缩略图', color: 'var(--k-thumb)' },
  video: { label: '视频', color: 'var(--k-video)' },
  video_thumb: { label: '视频封面', color: 'var(--k-vthumb)' },
};
const SIZE_TIERS = [
  { key: 'xl', label: '20 MB 以上', min: 20 * MB, max: Infinity },
  { key: 'lg', label: '5 – 20 MB', min: 5 * MB, max: 20 * MB },
  { key: 'md', label: '1 – 5 MB', min: 1 * MB, max: 5 * MB },
  { key: 'sm', label: '500 KB – 1 MB', min: 500 * KB, max: 1 * MB },
  { key: 'xs', label: '100 – 500 KB', min: 100 * KB, max: 500 * KB },
  { key: 'tiny', label: '小于 100 KB', min: 0, max: 100 * KB },
];
const AVATAR_COLORS = ['#6750a4', '#006a6a', '#7d5260', '#4c662b', '#8b5000', '#3c6e99', '#8a4f9e', '#00658f', '#9a5b2e', '#5b6b00'];
const ICON_IMAGE = '<svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="3" width="18" height="18" rx="2"/><circle cx="8.5" cy="8.5" r="1.5"/><polyline points="21 15 16 10 5 21"/></svg>';
const ICON_VIDEO = '<svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><rect x="2.5" y="5" width="19" height="14" rx="2.5"/><path d="M10 9.2l5 2.8-5 2.8z"/></svg>';
const ICON_CHEVRON = '<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><path d="M6 9l6 6 6-6"/></svg>';
const ICON_INBOX = '<svg viewBox="0 0 24 24" width="23" height="23" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M4 5h16v14H4z"/><path d="M4 13h4l2 2h4l2-2h4"/></svg>';
const ICON_SEARCH_EMPTY = '<svg viewBox="0 0 24 24" width="32" height="32" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round"><circle cx="11" cy="11" r="7"/><path d="M21 21l-4.35-4.35"/></svg>';

const state = {
  index: null, files: {}, chats: [], chatById: {},
  tab: 'all', query: '', view: 'home', chatId: null, chat: null,
  mode: 'month', selected: new Set(), groupOpen: {}, groupLimit: {},
  renderedGroups: [],
  scanning: false, polling: false, status: null, scanError: '',
  previewIds: [], previewIdx: -1, previewOpen: false, dialogOpen: false,
  dark: false, afterScanToast: '', toastTimer: null,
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
function typeLabel(type) { return type === 'group' ? '群聊' : type === 'c2c' ? '私聊' : '未归属'; }
function qualityLabel(q) { return (QUALITY[q] || { label: '缓存' }).label; }
function initials(name) {
  const s = String(name || '?').trim();
  return s ? s[0].toUpperCase() : '?';
}
function avatarColor(id) {
  let h = 0;
  for (const c of String(id || '')) h = (h * 31 + c.charCodeAt(0)) >>> 0;
  return AVATAR_COLORS[h % AVATAR_COLORS.length];
}
function setAvatar(el, chat, large) {
  if (!el) return;
  el.className = 'avatar' + (large ? ' lg' : '');
  if (chat.type === 'other') {
    el.classList.add('other');
    el.removeAttribute('style');
    el.innerHTML = ICON_INBOX;
  } else {
    el.style.background = avatarColor(chat.id);
    el.innerHTML = esc(initials(chat.name || chat.id));
  }
}
function avatarHtml(chat, large) {
  if (chat.type === 'other') return `<span class="avatar${large ? ' lg' : ''} other">${ICON_INBOX}</span>`;
  return `<span class="avatar${large ? ' lg' : ''}" style="background:${avatarColor(chat.id)}">${esc(initials(chat.name || chat.id))}</span>`;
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

/* ---------- toast ---------- */
function toast(msg, ms = 2300) {
  const el = $('#toast'); if (!el) return;
  el.textContent = msg;
  el.classList.remove('hidden');
  el.style.animation = 'none'; void el.offsetWidth; el.style.animation = '';
  clearTimeout(state.toastTimer);
  state.toastTimer = setTimeout(() => el.classList.add('hidden'), ms);
}

/* ---------- theme ---------- */
function applyTheme(dark) {
  state.dark = !!dark;
  document.body.dataset.mode = state.dark ? 'dark' : 'light';
  const meta = document.querySelector('meta[name="theme-color"]');
  if (meta) meta.setAttribute('content', state.dark ? '#141218' : '#f7f3f8');
  try { if (window.QQCacheBridge && window.QQCacheBridge.setSystemBars) window.QQCacheBridge.setSystemBars(state.dark); } catch (e) {}
}
function initTheme() {
  const saved = LS.get('dark', null);
  let dark;
  if (saved == null) dark = !!(window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches);
  else dark = !!saved;
  applyTheme(dark);
}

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
  const heroBtn = $('#hero-scan-btn'), scanBtn = $('#scan-btn');
  if (scanBtn) scanBtn.disabled = state.scanning;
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

async function startScan() {
  if (state.scanning) return;
  state.scanning = true; state.scanError = '';
  updateScanUI();
  setScanBanner('准备扫描…', '');
  try {
    const r = await apiPost('/api/scan', {});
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
        if (st.error) {
          state.scanError = st.error;
          toast('扫描失败：' + st.error, 4000);
        } else {
          state.scanError = '';
        }
        const idx = await apiGet('/api/index').catch(() => null);
        if (idx && !idx.empty) applyIndex(idx);
        else if (state.view === 'home') renderHome();
        if (state.afterScanToast) { toast(state.afterScanToast, 2800); state.afterScanToast = ''; }
        updateScanUI();
        return;
      }
      await sleep(520);
    }
    state.scanning = false; hideScanBanner(); updateScanUI();
  } finally {
    state.polling = false;
  }
}

/* ---------- index / home ---------- */
function applyIndex(idx) {
  state.index = idx;
  state.files = idx.files || {};
  for (const fid of Object.keys(state.files)) state.files[fid].id = fid;
  state.chats = idx.chats || [];
  state.chatById = {};
  for (const c of state.chats) state.chatById[c.id] = c;
  state.selected.clear();
  state.scanError = '';
  if (state.view === 'detail' && state.chatId) {
    const c = state.chatById[state.chatId];
    if (c) {
      state.chat = c; state.groupOpen = {}; state.groupLimit = {};
      renderDetail();
    } else {
      toast('该聊天的缓存已清空');
      goHome();
    }
  } else {
    renderHome();
  }
}

function filteredChats() {
  let list = (state.index && state.index.chats ? state.index.chats : []).slice();
  if (state.tab !== 'all') list = list.filter((c) => c.type === state.tab);
  const q = state.query.trim().toLowerCase();
  if (q) list = list.filter((c) => String(c.name || '').toLowerCase().includes(q) || String(c.peerUin || '').includes(q) || String(c.id || '').toLowerCase().includes(q));
  list.sort((a, b) => {
    const ao = a.type === 'other' ? 1 : 0, bo = b.type === 'other' ? 1 : 0;
    if (ao !== bo) return ao - bo;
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
    bar.innerHTML = ''; legend.innerHTML = ''; chip.textContent = '';
    return;
  }
  totalEl.textContent = fmtBytes(idx.totalBytes || 0);
  const chatsCount = state.chats.filter((c) => c.type !== 'other').length;
  const other = state.chatById['other'];
  metaEl.textContent = `${Number(idx.totalFiles || 0).toLocaleString('zh-CN')} 个缓存文件 · ${chatsCount} 个聊天` + (other ? ` · 未归属 ${fmtBytes(other.totalBytes)}` : '');
  const account = idx.account || {};
  chip.textContent = `QQ ${account.uin || '—'}` + (account.nickname ? ` · ${account.nickname}` : '');
  const sums = {}; let total = 0;
  for (const f of Object.values(state.files)) {
    const q = f.quality || 'other';
    sums[q] = (sums[q] || 0) + (f.size || 0);
    total += f.size || 0;
  }
  const order = ['raw', 'img', 'thumb', 'video', 'video_thumb'];
  bar.innerHTML = ''; legend.innerHTML = '';
  if (total > 0) {
    for (const q of order) {
      const b = sums[q] || 0; if (!b) continue;
      const info = QUALITY[q] || { label: '其它', color: 'var(--accent)' };
      const seg = document.createElement('span');
      seg.style.width = Math.max(0.6, (b / total) * 100) + '%';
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

function renderHome() {
  if (!state.index) {
    $('#chat-list').innerHTML = '';
    renderHero(); renderEmpty(); updateScanUI();
  } else {
    renderHero();
    const list = filteredChats();
    $('#chat-list').innerHTML = list.map(chatRowHtml).join('');
    renderEmpty();
    updateScanUI();
  }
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
  return `<button class="chat-row" data-chat="${esc(c.id)}">
    ${avatarHtml(c)}
    <span class="chat-main"><span class="chat-name">${esc(c.name || c.id)}</span><span class="chat-sub">${subBits.join(' · ')}</span></span>
    <span class="chat-side"><b>${fmtBytes(c.totalBytes || 0)}</b><small>${c.lastMtime ? esc(fmtMonth(c.lastMtime)) : ''}</small></span>
  </button>`;
}

function renderEmpty() {
  const el = $('#empty-state');
  let show = false, html = '';
  if (state.scanning) {
    show = false;
  } else if (!state.index) {
    show = true;
    if (state.scanError) {
      html = `<div class="empty-icon">${ICON_INBOX}</div><b>扫描失败</b><p>${esc(state.scanError)}</p><button class="btn filled" id="empty-scan-btn">重试扫描</button>`;
    } else {
      html = `<div class="empty-icon">${ICON_INBOX}</div><b>还没有扫描</b><p>扫描只读取 QQ 数据库与缓存目录，不会把图片或视频复制进 App。</p><button class="btn filled" id="empty-scan-btn">扫描 QQ 缓存</button>`;
    }
  } else if (filteredChats().length === 0) {
    show = true;
    html = `<div class="empty-icon">${ICON_SEARCH_EMPTY}</div><b>没有匹配的聊天</b><p>换个关键词，或切换上方的聊天类型。</p>`;
  }
  el.innerHTML = html;
  el.classList.toggle('hidden', !show);
  const b = $('#empty-scan-btn');
  if (b) b.addEventListener('click', () => { if (state.scanError || !state.index) startScan(); else startScan(); });
}

/* ---------- detail / groups ---------- */
function currentChatFiles() {
  if (!state.chat) return [];
  return (state.chat.fileIds || []).map((id) => state.files[id]).filter(Boolean);
}

function openChat(id) {
  const chat = state.chatById[id]; if (!chat) return;
  state.view = 'detail'; state.chatId = id; state.chat = chat;
  state.mode = 'month'; state.selected = new Set(); state.groupOpen = {}; state.groupLimit = {};
  document.body.dataset.view = 'detail';
  $('#home-view').classList.add('hidden');
  $('#detail-view').classList.remove('hidden');
  $('#back-btn').classList.remove('hidden');
  $('#app-mark').classList.add('hidden');
  $('#page-title').textContent = '缓存明细';
  $('#page-sub').textContent = chat.name || chat.id;
  renderDetail();
  updateSelectionUI();
  window.scrollTo({ top: 0, behavior: 'instant' in window ? 'instant' : 'auto' });
}

function goHome() {
  closePreview(); closeDialog();
  state.view = 'home'; state.chatId = null; state.chat = null; state.selected.clear(); state.renderedGroups = [];
  document.body.dataset.view = 'home';
  $('#detail-view').classList.add('hidden');
  $('#home-view').classList.remove('hidden');
  $('#back-btn').classList.add('hidden');
  $('#app-mark').classList.remove('hidden');
  $('#page-title').textContent = '群清';
  $('#page-sub').textContent = 'QQ 媒体缓存清理';
  updateSelectionUI();
  renderHome();
  window.scrollTo({ top: 0, behavior: 'instant' in window ? 'instant' : 'auto' });
}

function renderDetail() {
  if (!state.chat) { goHome(); return; }
  const c = state.chat;
  const files = currentChatFiles();
  setAvatar($('#detail-avatar'), c, true);
  $('#detail-name').textContent = c.name || c.id;
  let meta;
  if (c.type === 'group') meta = `群聊${c.memberCount ? ' · ' + c.memberCount + ' 人' : ''} · 缓存 ${files.length} 项`;
  else if (c.type === 'c2c') meta = `私聊${c.peerUin ? ' · QQ ' + c.peerUin : ''} · 缓存 ${files.length} 项`;
  else meta = '未被聊天消息引用，可能是已删除消息、嵌套转发或其它会话的缓存';
  $('#detail-meta').textContent = meta;
  const badge = $('#detail-type-badge');
  badge.className = 'type-badge ' + c.type;
  badge.textContent = typeLabel(c.type);
  const shared = files.filter((f) => f.chats && f.chats.length > 1).length;
  $('#detail-stats').innerHTML = `<div class="stat"><b>${files.length}</b><span>缓存文件</span></div>
    <div class="stat"><b>${fmtBytes(c.totalBytes || 0)}</b><span>占用空间</span></div>
    <div class="stat"><b>${shared || '—'}</b><span>共享文件</span></div>`;
  $('#detail-tip').textContent = shared ? `${shared} 项被多个聊天共享` : '';
  $$('#group-mode button').forEach((b) => b.classList.toggle('active', b.dataset.mode === state.mode));
  renderGroups();
}

function currentGroups() {
  const items = currentChatFiles();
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
  const groups = [];
  for (const t of SIZE_TIERS) {
    const files = items.filter((f) => f.size >= t.min && f.size < t.max).sort((a, b) => b.size - a.size);
    if (files.length) groups.push({ key: t.key, label: t.label, files });
  }
  return groups;
}

function groupHtml(g) {
  const selCount = g.files.reduce((n, f) => n + (state.selected.has(f.id) ? 1 : 0), 0);
  const all = selCount === g.files.length, some = selCount > 0 && !all;
  const open = state.groupOpen[g.key] !== false;
  const limit = state.groupLimit[g.key] || 18;
  const shown = open ? g.files.slice(0, limit) : [];
  const total = g.files.reduce((n, f) => n + (f.size || 0), 0);
  return `<section class="group ${open ? 'open' : ''}" data-group="${esc(g.key)}">
    <div class="group-head">
      <button class="check ${all ? 'on' : (some ? 'partial' : '')}" data-group-check="${esc(g.key)}" aria-label="选择 ${esc(g.label)}" aria-checked="${all ? 'true' : (some ? 'mixed' : 'false')}"></button>
      <button class="group-toggle" data-group-toggle="${esc(g.key)}">
        <span class="group-title"><b>${esc(g.label)}</b><small>${g.files.length} 项 · ${fmtBytes(total)}</small></span>
        <span class="group-chevron">${ICON_CHEVRON}</span>
      </button>
    </div>
    <div class="group-body ${open ? '' : 'hidden'}">
      ${shown.map(itemHtml).join('')}
      ${open && g.files.length > limit ? `<button class="group-more" data-more="${esc(g.key)}">显示更多（剩余 ${g.files.length - limit} 项）</button>` : ''}
    </div>
  </section>`;
}

function itemHtml(f) {
  const sel = state.selected.has(f.id);
  const isVideo = f.kind === 'video';
  const previewId = f.preview || '';
  const target = previewId ? state.files[previewId] : null;
  const canImage = target && target.kind !== 'video';
  const img = canImage ? `<img loading="lazy" decoding="async" src="/api/preview?id=${encodeURIComponent(previewId)}&v=${f.mtime || 0}" onerror="this.closest('.thumb').classList.add('failed')" alt="">` : '';
  const ph = isVideo ? ICON_VIDEO : ICON_IMAGE;
  return `<div class="item ${sel ? 'selected' : ''}" data-item="${esc(f.id)}">
    <button class="thumb" data-thumb="${esc(f.id)}" aria-label="预览 ${esc(f.name)}"><span class="ph">${ph}</span>${img}</button>
    <div class="item-main">
      <div class="item-name">${esc(f.name)}</div>
      <div class="item-meta"><span class="q ${esc(f.quality)}">${esc(qualityLabel(f.quality))}</span>
        <span>${fmtBytes(f.size)}</span><span>${esc(fmtDate(f.mtime))}</span>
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
    box.innerHTML = `<div class="empty"><b>这里没有缓存了</b><p>该聊天的缓存文件已被删除，或还没有被扫描到。</p></div>`;
  } else {
    box.innerHTML = groups.map(groupHtml).join('');
  }
  updateSelectionUI();
}

function selectionStats() {
  let bytes = 0;
  for (const id of state.selected) { const f = state.files[id]; if (f) bytes += f.size || 0; }
  return { count: state.selected.size, bytes };
}

function updateSelectionUI() {
  const { count, bytes } = selectionStats();
  const bar = $('#selection-bar');
  const show = count > 0 && state.view === 'detail';
  if (bar) bar.classList.toggle('hidden', !show);
  document.body.classList.toggle('has-selection', show);
  $('#sel-count').textContent = `已选 ${count} 项`;
  $('#sel-size').textContent = fmtBytes(bytes);
  $('#sel-delete-btn').disabled = count === 0;
  const groups = state.renderedGroups || [];
  $$('#groups .item').forEach((el) => {
    const on = state.selected.has(el.dataset.item);
    el.classList.toggle('selected', on);
    const c = el.querySelector('.check');
    if (c) { c.classList.toggle('on', on); c.classList.remove('partial'); }
  });
  $$('#groups .group').forEach((el) => {
    const g = groups.find((x) => x.key === el.dataset.group); if (!g) return;
    const selCount = g.files.reduce((n, f) => n + (state.selected.has(f.id) ? 1 : 0), 0);
    const all = selCount === g.files.length, some = selCount > 0 && !all;
    const c = el.querySelector('[data-group-check]');
    if (c) { c.classList.toggle('on', all); c.classList.toggle('partial', some); c.setAttribute('aria-checked', all ? 'true' : (some ? 'mixed' : 'false')); }
  });
  const allIds = groups.flatMap((g) => g.files.map((f) => f.id));
  const allSel = allIds.length > 0 && allIds.every((id) => state.selected.has(id));
  $('#select-all-btn').textContent = allSel ? '取消全选' : '全选';
}

function toggleItem(id) {
  if (state.selected.has(id)) state.selected.delete(id); else state.selected.add(id);
  updateSelectionUI();
}
function toggleGroup(key) {
  const g = state.renderedGroups.find((x) => x.key === key); if (!g) return;
  const all = g.files.every((f) => state.selected.has(f.id));
  for (const f of g.files) { if (all) state.selected.delete(f.id); else state.selected.add(f.id); }
  updateSelectionUI();
}
function toggleAll() {
  const allIds = state.renderedGroups.flatMap((g) => g.files.map((f) => f.id));
  const all = allIds.length > 0 && allIds.every((id) => state.selected.has(id));
  if (all) state.selected.clear(); else for (const id of allIds) state.selected.add(id);
  updateSelectionUI();
}

/* ---------- preview ---------- */
function openPreview(id) {
  const files = currentChatFiles();
  const order = [];
  const groups = state.renderedGroups && state.renderedGroups.length ? state.renderedGroups : currentGroups();
  for (const g of groups) for (const f of g.files) order.push(f.id);
  let ids = Array.from(new Set(order));
  if (!ids.includes(id)) ids = Array.from(new Set([...ids, id]));
  state.previewIds = ids;
  state.previewIdx = Math.max(0, ids.indexOf(id));
  state.previewOpen = true;
  $('#preview').classList.remove('hidden');
  document.body.classList.add('modal-open');
  renderPreview();
}
function closePreview() {
  if (!state.previewOpen && $('#preview').classList.contains('hidden')) return;
  state.previewOpen = false;
  $('#preview').classList.add('hidden');
  const img = $('#preview-img'); img.removeAttribute('src'); img.classList.remove('ready'); $('#preview-loader').classList.remove('hidden');
  $('#preview-fallback').classList.add('hidden');
  state.previewIds = []; state.previewIdx = -1;
  if (!state.dialogOpen) document.body.classList.remove('modal-open');
}
function renderPreview() {
  const id = state.previewIds[state.previewIdx];
  const f = state.files[id];
  if (!f) { closePreview(); return; }
  const previewId = f.preview || '';
  const target = previewId ? state.files[previewId] : null;
  const canImage = target && target.kind !== 'video';
  const img = $('#preview-img'), loader = $('#preview-loader'), fb = $('#preview-fallback');
  img.classList.remove('ready'); img.style.display = 'none'; img.removeAttribute('src');
  fb.classList.add('hidden'); fb.innerHTML = '';
  if (canImage) {
    loader.classList.remove('hidden');
    img.style.display = 'block';
    img.onload = () => { loader.classList.add('hidden'); img.classList.add('ready'); };
    img.onerror = () => { loader.classList.add('hidden'); img.style.display = 'none'; fb.classList.remove('hidden'); fb.innerHTML = `${ICON_VIDEO}<div>预览读取失败</div>`; };
    img.src = `/api/preview?id=${encodeURIComponent(previewId)}&v=${f.mtime || 0}`;
  } else {
    loader.classList.add('hidden');
    fb.classList.remove('hidden');
    fb.innerHTML = `${ICON_VIDEO}<div>${f.kind === 'video' ? '这个视频缓存没有封面预览' : '此缓存无法预览'}</div>`;
  }
  $('#preview-index').textContent = `${state.previewIdx + 1} / ${state.previewIds.length}`;
  $('#preview-prev').disabled = state.previewIdx <= 0;
  $('#preview-next').disabled = state.previewIdx >= state.previewIds.length - 1;
  const chats = (f.chats || []).map((cid) => (state.chatById[cid] ? state.chatById[cid].name : cid));
  const bits = [`<span class="q ${esc(f.quality)}">${esc(qualityLabel(f.quality))}</span>`, `<span>${fmtBytes(f.size)}</span>`, `<span>${esc(fmtDate(f.mtime))}</span>`];
  let note = '';
  if (canImage && previewId !== id) note = `为加快预览，这里显示的是同图的 ${esc(qualityLabel(target.quality))}；待删除文件是 ${esc(qualityLabel(f.quality))}。`;
  if (!chats.length) note += (note ? ' ' : '') + '未被任何聊天消息引用。';
  const shared = chats.length > 1 ? `<div class="pv-note">共享引用：${esc(chats.join('、'))}（删除会影响这些聊天的缓存）</div>` : '';
  $('#preview-info').innerHTML = `<div class="pv-name">${esc(f.name)}</div>
    <div class="pv-meta">${bits.join('')}</div>
    <div class="pv-note">${esc(f.rel || '')}</div>${shared}${note ? `<div class="pv-note">${note}</div>` : ''}`;
}

/* ---------- delete dialog ---------- */
function openDeleteDialog() {
  const ids = Array.from(state.selected);
  if (!ids.length) return;
  const files = ids.map((id) => state.files[id]).filter(Boolean);
  if (!files.length) { toast('所选缓存已不存在，请重新扫描'); return; }
  const bytes = files.reduce((n, f) => n + (f.size || 0), 0);
  const shared = files.filter((f) => f.chats && f.chats.length > 1).length;
  const chatIds = new Set();
  const quality = {};
  for (const f of files) { quality[f.quality] = (quality[f.quality] || 0) + 1; for (const c of (f.chats || [])) chatIds.add(c); }
  const qbits = Object.entries(quality).map(([q, n]) => `<span>${esc(qualityLabel(q))} ${n}</span>`).join('');
  $('#dialog-box').innerHTML = `<h3>删除所选缓存？</h3>
    <p>将从 QQ 缓存目录永久删除 <b>${files.length}</b> 个文件，共 <b>${fmtBytes(bytes)}</b>。只删除缓存文件，不会改动聊天记录和 QQ 数据库。</p>
    <div class="sum">${qbits}${chatIds.size > 1 ? `<span>涉及 ${chatIds.size} 个聊天</span>` : ''}</div>
    ${shared ? `<div class="warn-box">其中 ${shared} 个文件被多个聊天共享，删除后其它聊天里的同一张图片/视频也会失去缓存。</div>` : ''}
    <p style="margin-top:10px">删除后 QQ 需要时会重新下载；某些旧图可能因缓存过期无法再显示。</p>
    <div class="dialog-actions"><button class="btn ghost" id="dialog-cancel">取消</button><button class="btn danger" id="dialog-confirm">永久删除</button></div>`;
  state.dialogOpen = true;
  $('#dialog').classList.remove('hidden');
  document.body.classList.add('modal-open');
}
function closeDialog() {
  if (!state.dialogOpen && $('#dialog').classList.contains('hidden')) return;
  state.dialogOpen = false;
  $('#dialog').classList.add('hidden');
  if (!state.previewOpen) document.body.classList.remove('modal-open');
}
async function confirmDelete() {
  const ids = Array.from(state.selected);
  closeDialog();
  if (!ids.length) return;
  toast('正在删除…', 5000);
  try {
    const r = await apiPost('/api/delete', { ids });
    if (!r || !r.ok) throw new Error((r && r.error) || '删除失败');
    state.afterScanToast = `已删除 ${r.deleted} 项，释放 ${fmtBytes(r.bytes || 0)}`;
    state.selected.clear();
    updateSelectionUI();
    await startScan();
  } catch (e) {
    toast('删除失败：' + (e.message || e), 3800);
  }
}

/* ---------- events ---------- */
function bindEvents() {
  $('#theme-btn').addEventListener('click', () => {
    const dark = !state.dark;
    LS.set('dark', dark);
    applyTheme(dark);
  });
  $('#scan-btn').addEventListener('click', () => { if (!state.scanning) startScan(); });
  $('#hero-scan-btn').addEventListener('click', () => { if (!state.scanning) startScan(); });
  $('#back-btn').addEventListener('click', () => { if (state.view === 'detail') goHome(); });
  $('#chat-tabs').addEventListener('click', (e) => {
    const chip = e.target.closest('.chip'); if (!chip) return;
    state.tab = chip.dataset.type;
    $$('#chat-tabs .chip').forEach((c) => c.classList.toggle('active', c === chip));
    renderHome();
  });
  $('#chat-search').addEventListener('input', (e) => { state.query = e.target.value || ''; if (state.index) { $('#chat-list').innerHTML = filteredChats().map(chatRowHtml).join(''); renderEmpty(); } });
  $('#chat-list').addEventListener('click', (e) => {
    const row = e.target.closest('.chat-row'); if (row) openChat(row.dataset.chat);
  });
  $('#group-mode').addEventListener('click', (e) => {
    const b = e.target.closest('button[data-mode]'); if (!b) return;
    if (state.mode === b.dataset.mode) return;
    state.mode = b.dataset.mode; state.groupOpen = {}; state.groupLimit = {};
    $$('#group-mode button').forEach((x) => x.classList.toggle('active', x === b));
    renderGroups();
  });
  $('#groups').addEventListener('click', (e) => {
    const gc = e.target.closest('[data-group-check]');
    if (gc) { e.stopPropagation(); toggleGroup(gc.dataset.groupCheck); return; }
    const gt = e.target.closest('[data-group-toggle]');
    if (gt) { const k = gt.dataset.groupToggle; const open = state.groupOpen[k] !== false; state.groupOpen[k] = !open; renderGroups(); return; }
    const more = e.target.closest('[data-more]');
    if (more) { const k = more.dataset.more; state.groupLimit[k] = (state.groupLimit[k] || 18) + 30; renderGroups(); return; }
    const thumb = e.target.closest('[data-thumb]');
    if (thumb) { e.stopPropagation(); openPreview(thumb.dataset.thumb); return; }
    const item = e.target.closest('[data-item]');
    if (item) toggleItem(item.dataset.item);
  });
  $('#select-all-btn').addEventListener('click', toggleAll);
  $('#clear-sel-btn').addEventListener('click', () => { state.selected.clear(); updateSelectionUI(); });
  $('#sel-delete-btn').addEventListener('click', openDeleteDialog);
  $('#dialog').addEventListener('click', (e) => {
    if (e.target === $('#dialog')) { closeDialog(); return; }
    if (e.target.closest('#dialog-cancel')) { closeDialog(); return; }
    if (e.target.closest('#dialog-confirm')) confirmDelete();
  });
  $('#preview-close').addEventListener('click', closePreview);
  $('#preview-prev').addEventListener('click', () => {
    if (state.previewIdx > 0) { state.previewIdx--; renderPreview(); }
  });
  $('#preview-next').addEventListener('click', () => {
    if (state.previewIdx < state.previewIds.length - 1) { state.previewIdx++; renderPreview(); }
  });
  document.addEventListener('keydown', (e) => {
    if (state.previewOpen) {
      if (e.key === 'Escape') closePreview();
      else if (e.key === 'ArrowLeft' && state.previewIdx > 0) { state.previewIdx--; renderPreview(); }
      else if (e.key === 'ArrowRight' && state.previewIdx < state.previewIds.length - 1) { state.previewIdx++; renderPreview(); }
      return;
    }
    if (e.key === 'Escape' && state.dialogOpen) closeDialog();
  });
}

window.qqcacheBack = function () {
  if (state.previewOpen) { closePreview(); return true; }
  if (state.dialogOpen) { closeDialog(); return true; }
  if (state.view === 'detail') { goHome(); return true; }
  return false;
};

/* ---------- boot ---------- */
async function boot() {
  initTheme();
  bindEvents();
  let st = null, idx = null;
  try { st = await apiGet('/api/status'); } catch (e) {}
  if (st && st.running) {
    state.scanning = true;
    setScanBanner(st.phase || '正在扫描…', statusDetail(st));
    updateScanUI();
    pollScan();
  }
  try { idx = await apiGet('/api/index'); } catch (e) {}
  if (idx && !idx.empty) applyIndex(idx);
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
