/* ── Debug session state, REST actions, and debug UI ────── */

import { getCaret } from './nav-target.js';

let activeSessionId = null;
let sessionStatus = '';
const breakpointsByFile = new Map(); // filePath -> Map<line, bpId>

export function setActiveSession(id) { activeSessionId = id || null; }
export function getActiveSession() { return activeSessionId; }
export function clearActiveSession() { activeSessionId = null; }

async function postDebug(path, extra) {
  if (!activeSessionId) return null;
  try {
    const res = await fetch(path, {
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
  return fetch('/api/debug/stop', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ sessionId: id })
  }).then(r => r.json()).catch(err => { console.error('[debug] stop failed:', err); return null; });
}

/** Start an attach session using the persisted debug.attach.* settings. */
export async function run() {
  try {
    const res = await fetch('/api/settings');
    const s = await res.json();
    const host = s['debug.attach.host'] || 'localhost';
    const port = Number(s['debug.attach.port'] || 5005);
    return await startSession({ mode: 'attach', host, port, language: 'java' });
  } catch (err) { console.error('[debug] run failed:', err); return null; }
}

/** Start a debug session and adopt it as the active one. */
export async function startSession(opts) {
  try {
    const r = await fetch('/api/debug/start', {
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
    return fetch('/api/debug/breakpoint/remove', {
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
    const res = await fetch('/api/debug/state?sessionId=' + encodeURIComponent(activeSessionId));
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
    const res = await fetch('/api/debug/variables?sessionId=' + encodeURIComponent(activeSessionId) + '&frame=0');
    const vars = res.ok ? await res.json() : [];
    renderVariables($vars, vars);
  } catch (_) { if ($vars) $vars.innerHTML = '<div class="debug-empty">unavailable</div>'; }
  try {
    const fres = await fetch('/api/debug/frames?sessionId=' + encodeURIComponent(activeSessionId));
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
    const res = await fetch('/api/debug/evaluate?sessionId=' + encodeURIComponent(activeSessionId) +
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
  const ids = ['dbg-step-over-btn', 'dbg-step-into-btn', 'dbg-step-out-btn', 'dbg-resume-btn',
    'dbg-pause-btn', 'dbg-bp-btn', 'dbg-stop-btn'];
  for (const id of ids) {
    const btn = document.getElementById(id);
    if (btn) btn.disabled = !active;
  }
  const $status = document.getElementById('debug-status');
  if ($status) {
    $status.textContent = active ? sessionStatus : '';
    $status.className = 'debug-status' + (sessionStatus === 'paused' ? ' debug-paused' :
      active ? ' debug-running' : '');
  }
  const $panel = document.getElementById('debug-panel');
  if ($panel) $panel.classList.toggle('open', active);
}

/* ── Setup modal ───────────────────────────────────────── */

function openSetup() {
  const $modal = document.getElementById('debug-setup-modal');
  if (!$modal) return;
  fetch('/api/settings').then(r => r.json()).then(s => {
    const hostEl = document.getElementById('dbg-host');
    const portEl = document.getElementById('dbg-port');
    if (hostEl) hostEl.value = s['debug.attach.host'] || 'localhost';
    if (portEl) portEl.value = s['debug.attach.port'] || 5005;
  }).catch(() => {});
  $modal.style.display = '';
  syncModeFields();
}

function closeSetup() {
  const $modal = document.getElementById('debug-setup-modal');
  if ($modal) $modal.style.display = 'none';
}

function syncModeFields() {
  const mode = document.getElementById('dbg-mode');
  const attach = document.getElementById('dbg-attach-fields');
  const port = document.getElementById('dbg-attach-port');
  const launch = document.getElementById('dbg-launch-fields');
  const isAttach = !mode || mode.value === 'attach';
  if (attach) attach.style.display = isAttach ? '' : 'none';
  if (port) port.style.display = isAttach ? '' : 'none';
  if (launch) launch.style.display = isAttach ? 'none' : '';
}

async function submitSetup() {
  const mode = document.getElementById('dbg-mode').value;
  const $status = document.getElementById('dbg-setup-status');
  let opts;
  if (mode === 'attach') {
    const host = document.getElementById('dbg-host').value.trim() || 'localhost';
    const port = Number(document.getElementById('dbg-port').value) || 5005;
    opts = { mode: 'attach', host, port, language: 'java' };
    // Persist for next time
    fetch('/api/settings', {
      method: 'PUT', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ 'debug.attach.host': host, 'debug.attach.port': port })
    }).catch(() => {});
  } else {
    const target = document.getElementById('dbg-target').value.trim();
    if (!target) { if ($status) $status.textContent = 'Target required'; return; }
    opts = { mode: 'launch', target, language: 'java' };
  }
  if ($status) $status.textContent = 'Starting…';
  const data = await startSession(opts);
  if (data && data.sessionId) closeSetup();
  else if ($status) $status.textContent = (data && data.error) || 'Failed to start';
}

/* ── Init ──────────────────────────────────────────────── */

export function initDebug() {
  buildToolbar();
  buildSetupModal();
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
}

function buildToolbar() {
  const bar = document.querySelector('.breadcrumb-bar');
  if (!bar || document.getElementById('debug-toolbar')) return;
  const tb = document.createElement('div');
  tb.className = 'debug-toolbar';
  tb.id = 'debug-toolbar';
  const buttons = [
    ['dbg-run-btn', '▶', 'Run / Attach (Shift+F10)', () => openSetup()],
    ['dbg-step-over-btn', '⤵', 'Step Over (F8)', () => stepOver().then(refreshState)],
    ['dbg-step-into-btn', '↓', 'Step Into (F7)', () => stepInto().then(refreshState)],
    ['dbg-step-out-btn', '⤴', 'Step Out (Shift+F8)', () => stepOut().then(refreshState)],
    ['dbg-resume-btn', '▶▶', 'Resume (F9)', () => resume().then(refreshState)],
    ['dbg-pause-btn', '⏸', 'Pause (Ctrl+F9)', () => pause()],
    ['dbg-bp-btn', '●', 'Toggle Breakpoint (Ctrl+F8)', () => toggleBreakpoint()],
    ['dbg-stop-btn', '■', 'Stop (Shift+F9)', () => stop()]
  ];
  for (const [id, glyph, title, fn] of buttons) {
    const b = document.createElement('button');
    b.id = id;
    b.textContent = glyph;
    b.title = title;
    b.addEventListener('click', fn);
    tb.appendChild(b);
  }
  const status = document.createElement('span');
  status.className = 'debug-status';
  status.id = 'debug-status';
  tb.appendChild(status);
  bar.appendChild(tb);
  updateToolbar();
}

function buildSetupModal() {
  if (document.getElementById('debug-setup-modal')) return;
  const modal = document.createElement('div');
  modal.className = 'modal-backdrop';
  modal.id = 'debug-setup-modal';
  modal.style.display = 'none';
  modal.innerHTML =
    '<div class="modal-content" role="dialog" aria-modal="true" aria-label="Debug setup">' +
    '<div class="panel-header"><h2>Debug Setup</h2></div>' +
    '<div class="setting-row"><label for="dbg-mode">Mode</label>' +
    '<select id="dbg-mode"><option value="attach">Attach (remote JVM)</option>' +
    '<option value="launch">Launch</option></select></div>' +
    '<div class="setting-row" id="dbg-attach-fields"><label for="dbg-host">Host</label>' +
    '<input type="text" id="dbg-host" value="localhost"></div>' +
    '<div class="setting-row" id="dbg-attach-port"><label for="dbg-port">Port</label>' +
    '<input type="number" id="dbg-port" value="5005"></div>' +
    '<div class="setting-row" id="dbg-launch-fields" style="display:none">' +
    '<label for="dbg-target">Target (class/jar)</label>' +
    '<input type="text" id="dbg-target"></div>' +
    '<div class="modal-actions">' +
    '<button type="button" class="modal-cancel-btn" id="dbg-setup-cancel">Cancel</button>' +
    '<button type="button" class="settings-save-btn" id="dbg-setup-start">Start</button></div>' +
    '<div id="dbg-setup-status"></div></div>';
  document.body.appendChild(modal);
  document.getElementById('dbg-mode').addEventListener('change', syncModeFields);
  document.getElementById('dbg-setup-cancel').addEventListener('click', closeSetup);
  document.getElementById('dbg-setup-start').addEventListener('click', submitSetup);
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