/* ── Debug session state, REST actions, and debug UI ────── */

import { getCaret } from './nav-target.js';
import { authFetch } from './url-utils.js';

let activeSessionId = null;
let sessionStatus = '';
const breakpointsByFile = new Map(); // filePath -> Map<line, bpId>

export function setActiveSession(id) { activeSessionId = id || null; }
export function getActiveSession() { return activeSessionId; }
export function clearActiveSession() { activeSessionId = null; }

async function postDebug(path, extra) {
  if (!activeSessionId) return null;
  try {
    const res = await authFetch(path, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ sessionId: activeSessionId, ...(extra || {}) })
    });
    return await res.json();
  } catch (err) { console.error('[debug] request failed:', err); return null; }
}

export function stepOver() { return postDebug('/api/debug/step', { mode: 'over' }); }
export function stepInto() { return postDebug('/api/debug/step', { mode: 'into' }); }
export function stepOut() { return postDebug('/api/debug/step', { mode: 'out' }); }
export function resume() { return postDebug('/api/debug/continue'); }
export function pause() { return postDebug('/api/debug/pause'); }

export function stop() {
  const id = activeSessionId;
  activeSessionId = null;
  sessionStatus = '';
  breakpointsByFile.clear();
  renderBreakpoints();
  updateToolbar();
  if (!id) return Promise.resolve(null);
  return authFetch('/api/debug/stop', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ sessionId: id })
  }).then(r => r.json()).catch(err => { console.error('[debug] stop failed:', err); return null; });
}

/** Open the Debug sidebar section so the user can configure a session. */
export function run() {
  openDebugSection();
  return Promise.resolve(null);
}

/** Expand the Debug sidebar section and focus its first control. */
function openDebugSection() {
  const section = document.getElementById('debug-section');
  if (!section) return;
  document.querySelectorAll('.sidebar, .sidebar-section').forEach(s => {
    s.classList.add('collapsed');
    s.querySelector('.section-label')?.classList.add('collapsed');
  });
  section.classList.remove('collapsed');
  section.querySelector('.section-label')?.classList.remove('collapsed');
  const first = section.querySelector('select, input, button');
  if (first) first.focus();
}

/** Start a debug session and adopt it as the active one. */
export async function startSession(opts) {
  try {
    const r = await authFetch('/api/debug/start', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(opts)
    });
    const data = await r.json();
    if (data && data.sessionId) {
      setActiveSession(data.sessionId);
      sessionStatus = data.status || '';
      ingestBreakpoints(data.breakpoints || []);
      updateToolbar();
      openDebugPanel();
      refreshState();
    } else if (data && data.error) {
      console.error('[debug] start failed:', data.error);
    }
    return data;
  } catch (err) { console.error('[debug] start failed:', err); return null; }
}

/** Add/remove a breakpoint at the caret line in the active file. */
export function toggleBreakpoint() {
  if (!activeSessionId) return Promise.resolve(null);
  return import('./tabs.js').then(tabs => {
    const path = tabs.state.activeTab;
    if (!path) return null;
    const caret = getCaret();
    const line = (caret.path === path) ? caret.line : caretLine();
    if (!line) return null;
    return toggleBreakpointAt(path, line);
  });
}

/** Toggle a breakpoint at an explicit (path, line). */
export async function toggleBreakpointAt(path, line) {
  const fileMap = breakpointsByFile.get(path);
  if (fileMap && fileMap.has(line)) {
    const bpId = fileMap.get(line);
    fileMap.delete(line);
    renderBreakpoints();
    return authFetch('/api/debug/breakpoint/remove', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ sessionId: activeSessionId, id: bpId })
    }).then(r => r.json()).catch(() => null);
  }
  const data = await postDebug('/api/debug/breakpoint', { filePath: path, line });
  if (data && data.breakpoints) ingestBreakpoints(data.breakpoints);
  renderBreakpoints();
  return data;
}

function ingestBreakpoints(list) {
  breakpointsByFile.clear();
  for (const bp of list) {
    if (!bp.filePath) continue;
    if (!breakpointsByFile.has(bp.filePath)) breakpointsByFile.set(bp.filePath, new Map());
    breakpointsByFile.get(bp.filePath).set(bp.line, bp.id);
  }
}

/** First visible line in the code viewer (caret fallback). */
function caretLine() {
  const $viewer = document.getElementById('code-viewer');
  if (!$viewer) return null;
  const lines = $viewer.querySelectorAll('.code-line');
  const top = $viewer.scrollTop;
  for (const el of lines) {
    if (el.offsetTop >= top) return parseInt(el.dataset.line, 10);
  }
  return lines.length ? parseInt(lines[0].dataset.line, 10) : null;
}

/* ── State refresh ─────────────────────────────────────── */

export async function refreshState() {
  if (!activeSessionId) return;
  try {
    const res = await authFetch('/api/debug/state?sessionId=' + encodeURIComponent(activeSessionId));
    if (!res.ok) return;
    const data = await res.json();
    sessionStatus = data.status || '';
    ingestBreakpoints(data.breakpoints || []);
    updateToolbar();
    renderBreakpoints();
    if (data.currentFile && data.currentLine) {
      highlightCurrent(data.currentFile, data.currentLine);
    }
    refreshVariables();
  } catch (err) { console.error('[debug] state refresh failed:', err); }
}

async function refreshVariables() {
  if (!activeSessionId) return;
  const $vars = document.getElementById('debug-variables');
  const $frames = document.getElementById('debug-frames');
  try {
    const res = await authFetch('/api/debug/variables?sessionId=' + encodeURIComponent(activeSessionId) + '&frame=0');
    const vars = res.ok ? await res.json() : [];
    renderVariables($vars, vars);
  } catch (_) { if ($vars) $vars.innerHTML = '<div class="debug-empty">unavailable</div>'; }
  try {
    const fres = await authFetch('/api/debug/frames?sessionId=' + encodeURIComponent(activeSessionId));
    const frames = fres.ok ? await fres.json() : [];
    renderFrames($frames, frames);
  } catch (_) { if ($frames) $frames.innerHTML = '<div class="debug-empty">unavailable</div>'; }
}

function renderVariables($el, vars) {
  if (!$el) return;
  if (!vars || !vars.length) { $el.innerHTML = '<div class="debug-empty">no variables</div>'; return; }
  $el.innerHTML = vars.map(v =>
    '<div class="debug-var-row">' +
    '<span class="debug-var-name">' + esc(v.name) + '</span>' +
    '<span class="debug-var-type">' + esc(v.type || '') + '</span>' +
    '<span class="debug-var-value">' + esc(v.value || '') + '</span>' +
    '</div>').join('');
}

function renderFrames($el, frames) {
  if (!$el) return;
  if (!frames || !frames.length) { $el.innerHTML = '<div class="debug-empty">no frames</div>'; return; }
  $el.innerHTML = frames.map(f =>
    '<div class="debug-frame-row" data-file="' + esc(f.filePath || '') + '" data-line="' + (f.lineNumber || 0) + '">' +
    '<span>' + esc(f.className || '') + '.' + esc(f.methodName || '') + '</span>' +
    '<span class="debug-frame-loc">' + esc(shortPath(f.filePath)) + ':' + (f.lineNumber || 0) + '</span>' +
    '</div>').join('');
  $el.querySelectorAll('.debug-frame-row').forEach(el => {
    el.addEventListener('click', () => {
      const file = el.dataset.file;
      const line = Number(el.dataset.line);
      if (file && line) import('./file-viewer.js').then(m => m.openAtLine(file, line));
    });
  });
}

async function evaluateExpr(expr) {
  if (!activeSessionId || !expr) return;
  const $out = document.getElementById('debug-eval-result');
  try {
    const res = await authFetch('/api/debug/evaluate?sessionId=' + encodeURIComponent(activeSessionId) +
      '&expr=' + encodeURIComponent(expr));
    const data = await res.ok ? await res.json() : null;
    if ($out) $out.textContent = data ? String(data.result) : 'error';
  } catch (err) { if ($out) $out.textContent = 'error'; }
}

/* ── WS event handling ─────────────────────────────────── */

export function handleDebugEvent(data) {
  if (!data || data.sessionId !== activeSessionId) return;
  const type = data.event;
  if (type === 'breakpoint_hit' || type === 'step_complete') {
    if (data.filePath && data.line) {
      import('./tabs.js').then(tabs => {
        if (tabs.state.activeTab !== data.filePath) tabs.openTab(data.filePath);
      });
      import('./file-viewer.js').then(m => m.openAtLine(data.filePath, data.line));
    }
    openDebugPanel();
    refreshState();
  } else if (type === 'paused') {
    sessionStatus = 'paused';
    updateToolbar();
  } else if (type === 'resumed') {
    sessionStatus = 'running';
    updateToolbar();
  } else if (type === 'terminated') {
    activeSessionId = null;
    sessionStatus = '';
    breakpointsByFile.clear();
    renderBreakpoints();
    updateToolbar();
  }
}

/* ── Gutter rendering ──────────────────────────────────── */

function renderBreakpoints() {
  const $viewer = document.getElementById('code-viewer');
  if (!$viewer) return;
  $viewer.querySelectorAll('.bp-marker').forEach(el => el.remove());
  $viewer.querySelectorAll('.code-line.bp-hit').forEach(el => el.classList.remove('bp-hit'));
  if (!activeSessionId) return;
  import('./tabs.js').then(tabs => {
    const path = tabs.state.activeTab;
    if (!path) return;
    const fileMap = breakpointsByFile.get(path);
    if (!fileMap) return;
    for (const line of fileMap.keys()) {
      const el = $viewer.querySelector('.code-line[data-line="' + line + '"]');
      if (!el) continue;
      const marker = document.createElement('span');
      marker.className = 'bp-marker';
      marker.title = 'Breakpoint — click to remove';
      marker.addEventListener('click', (e) => { e.stopPropagation(); toggleBreakpointAt(path, line); });
      const num = el.querySelector('.line-num');
      if (num) num.before(marker); else el.prepend(marker);
    }
  });
}

function highlightCurrent(file, line) {
  import('./tabs.js').then(tabs => {
    if (tabs.state.activeTab !== file) return;
    const $viewer = document.getElementById('code-viewer');
    if (!$viewer) return;
    $viewer.querySelectorAll('.code-line.bp-hit').forEach(el => el.classList.remove('bp-hit'));
    const el = $viewer.querySelector('.code-line[data-line="' + line + '"]');
    if (el) el.classList.add('bp-hit');
  });
}

/* ── Toolbar ───────────────────────────────────────────── */

function updateToolbar() {
  const active = !!activeSessionId;
  const controlIds = ['dbg-step-over-btn', 'dbg-step-into-btn', 'dbg-step-out-btn',
    'dbg-resume-btn', 'dbg-pause-btn', 'dbg-bp-btn', 'dbg-stop-btn-panel'];
  for (const id of controlIds) {
    const btn = document.getElementById(id);
    if (btn) btn.disabled = !active;
  }
  const startBtn = document.getElementById('dbg-start-btn');
  const stopBtn = document.getElementById('dbg-stop-btn');
  if (startBtn) startBtn.disabled = active;
  if (stopBtn) stopBtn.disabled = !active;
  const $status = document.getElementById('debug-status');
  if ($status) {
    $status.textContent = active ? sessionStatus : '';
    $status.className = 'debug-status' + (sessionStatus === 'paused' ? ' debug-paused' :
      active ? ' debug-running' : '');
  }
}

function openDebugPanel() {
  const $panel = document.getElementById('debug-panel');
  if ($panel) $panel.classList.add('open');
}

/* ── Setup (sidebar form) ──────────────────────────────── */

function initDebugSetup() {
  const modeEl = document.getElementById('dbg-mode');
  if (!modeEl) return;
  modeEl.addEventListener('change', syncModeFields);
  const startBtn = document.getElementById('dbg-start-btn');
  if (startBtn) startBtn.addEventListener('click', submitSetup);
  const stopBtn = document.getElementById('dbg-stop-btn');
  if (stopBtn) stopBtn.addEventListener('click', () => stop().then(updateToolbar));
  const panelBtn = document.getElementById('dbg-panel-btn');
  if (panelBtn) panelBtn.addEventListener('click', () => {
    const $panel = document.getElementById('debug-panel');
    if ($panel) $panel.classList.toggle('open');
  });
  authFetch('/api/settings').then(r => r.json()).then(s => {
    const hostEl = document.getElementById('dbg-host');
    const portEl = document.getElementById('dbg-port');
    if (hostEl && s['debug.attach.host']) hostEl.value = s['debug.attach.host'];
    if (portEl && s['debug.attach.port']) portEl.value = s['debug.attach.port'];
  }).catch(() => {});
  syncModeFields();
}

function syncModeFields() {
  const mode = document.getElementById('dbg-mode');
  const attach = document.getElementById('dbg-attach-fields');
  const port = document.getElementById('dbg-port-row');
  const launch = document.getElementById('dbg-launch-fields');
  const isAttach = !mode || mode.value === 'attach';
  if (attach) attach.style.display = isAttach ? '' : 'none';
  if (port) port.style.display = isAttach ? '' : 'none';
  if (launch) launch.style.display = isAttach ? 'none' : '';
}

async function submitSetup() {
  const mode = document.getElementById('dbg-mode').value;
  const language = document.getElementById('dbg-lang').value;
  const $status = document.getElementById('dbg-setup-status');
  let opts;
  if (mode === 'attach') {
    const host = document.getElementById('dbg-host').value.trim() || 'localhost';
    const port = Number(document.getElementById('dbg-port').value) || 5005;
    opts = { mode: 'attach', host, port, language };
    authFetch('/api/settings', {
      method: 'PUT', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ 'debug.attach.host': host, 'debug.attach.port': port })
    }).catch(() => {});
  } else {
    const target = document.getElementById('dbg-target').value.trim();
    if (!target) { if ($status) $status.textContent = 'Target required'; return; }
    opts = { mode: 'launch', target, language };
  }
  if ($status) $status.textContent = 'Starting…';
  const data = await startSession(opts);
  if (data && data.sessionId) {
    if ($status) $status.textContent = 'Session active';
  } else if ($status) {
    $status.textContent = (data && data.error) || 'Failed to start';
  }
}

/* ── Init ──────────────────────────────────────────────── */

export function initDebug() {
  initDebugSetup();
  buildDebugPanel();

  // Line-number click toggles breakpoint when a session is active.
  document.getElementById('code-viewer').addEventListener('click', (e) => {
    if (!activeSessionId) return;
    const num = e.target.closest('.line-num');
    if (!num) return;
    const lineEl = num.closest('.code-line');
    if (!lineEl || !lineEl.dataset.line) return;
    import('./tabs.js').then(tabs => {
      const path = tabs.state.activeTab;
      if (path) toggleBreakpointAt(path, Number(lineEl.dataset.line));
    });
  });

  // Re-render gutter markers when the active tab changes.
  window.addEventListener('jolt:tab-changed', renderBreakpoints);
  updateToolbar();
}

function buildDebugPanel() {
  if (document.getElementById('debug-panel')) return;
  const panel = document.createElement('aside');
  panel.className = 'debug-panel';
  panel.id = 'debug-panel';
  panel.setAttribute('aria-label', 'Debug');
  panel.innerHTML =
    '<div class="panel-header"><h2>Debug</h2>' +
    '<button id="debug-panel-close" aria-label="Close debug">&times;</button></div>' +
    '<div class="debug-controls" id="debug-controls">' +
    '<button id="dbg-step-over-btn" title="Step Over (F8)">&#x2B0A;</button>' +
    '<button id="dbg-step-into-btn" title="Step Into (F7)">&#x2193;</button>' +
    '<button id="dbg-step-out-btn" title="Step Out (Shift+F8)">&#x2B08;</button>' +
    '<button id="dbg-resume-btn" title="Resume (F9)">&#x25B6;&#x25B6;</button>' +
    '<button id="dbg-pause-btn" title="Pause (Ctrl+F9)">&#x23F8;</button>' +
    '<button id="dbg-bp-btn" title="Toggle Breakpoint (Ctrl+F8)">&#x25CF;</button>' +
    '<button id="dbg-stop-btn-panel" title="Stop (Shift+F9)">&#x25A0;</button>' +
    '<span class="debug-status" id="debug-status"></span>' +
    '</div>' +
    '<div class="debug-section"><h3>Variables</h3><div id="debug-variables">' +
    '<div class="debug-empty">no session</div></div></div>' +
    '<div class="debug-section"><h3>Stack</h3><div id="debug-frames">' +
    '<div class="debug-empty">no session</div></div></div>' +
    '<div class="debug-section"><h3>Evaluate</h3>' +
    '<div class="debug-eval-row"><input type="text" id="debug-eval-input" placeholder="expr…">' +
    '<button id="debug-eval-btn">=</button></div>' +
    '<div class="debug-eval-result" id="debug-eval-result"></div></div>';
  document.body.appendChild(panel);
  document.getElementById('debug-panel-close').addEventListener('click', () => {
    panel.classList.remove('open');
  });
  document.getElementById('dbg-step-over-btn').addEventListener('click', () => stepOver().then(refreshState));
  document.getElementById('dbg-step-into-btn').addEventListener('click', () => stepInto().then(refreshState));
  document.getElementById('dbg-step-out-btn').addEventListener('click', () => stepOut().then(refreshState));
  document.getElementById('dbg-resume-btn').addEventListener('click', () => resume().then(refreshState));
  document.getElementById('dbg-pause-btn').addEventListener('click', () => pause());
  document.getElementById('dbg-bp-btn').addEventListener('click', () => toggleBreakpoint());
  document.getElementById('dbg-stop-btn-panel').addEventListener('click', () => stop().then(updateToolbar));
  document.getElementById('debug-eval-btn').addEventListener('click', () => {
    evaluateExpr(document.getElementById('debug-eval-input').value.trim());
  });
  document.getElementById('debug-eval-input').addEventListener('keydown', (e) => {
    if (e.key === 'Enter') evaluateExpr(e.target.value.trim());
  });
}

function shortPath(p) {
  if (!p) return '';
  const parts = p.split('/');
  return parts.length > 2 ? parts.slice(-2).join('/') : p;
}

function esc(s) {
  const d = document.createElement('div');
  d.textContent = s == null ? '' : String(s);
  return d.innerHTML;
}