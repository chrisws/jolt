/* ── Debug session state, REST actions, and debug UI ────── */

import { getCaret } from './nav-target.js';
import { authFetch } from './url-utils.js';

let activeSessionId = null;
let sessionStatus = '';
const breakpointsByFile = new Map(); // filePath -> Map<line, bpId>
const pendingBpIds = new Set(); // set of breakpoint IDs that are pending (no session)
let debugConfigs = []; // list of saved configurations
let selectedConfigId = null; // currently selected config

export function setActiveSession(id) { activeSessionId = id || null; }
export function getActiveSession() { return activeSessionId; }
export function clearActiveSession() { activeSessionId = null; }

/** Load all debug configurations from server. */
export async function loadConfigs() {
  try {
    const res = await authFetch('/api/debug/configs');
    if (res.ok) {
      debugConfigs = await res.json();
      updateConfigDropdown();
    }
  } catch (err) { console.error('[debug] failed to load configs:', err); }
}

/** Update the configuration dropdown in the sidebar. */
function updateConfigDropdown() {
  const select = document.getElementById('dbg-config-select');
  if (!select) return;
  select.innerHTML = '<option value="">New configuration</option>';
  for (const config of debugConfigs) {
    const opt = document.createElement('option');
    opt.value = config.id;
    opt.textContent = config.name;
    select.appendChild(opt);
  }
  if (selectedConfigId) select.value = selectedConfigId;
  renderConfigBreakpoints();
}

/** Get the currently selected configuration. */
function getSelectedConfig() {
  if (!selectedConfigId) return null;
  return debugConfigs.find(c => c.id === selectedConfigId);
}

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
  pendingBpIds.clear();
  renderBreakpoints();
  updateToolbar();
  if (!id) { loadPendingBreakpoints(); return Promise.resolve(null); }
  return authFetch('/api/debug/stop', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ sessionId: id })
  }).then(r => r.json()).then(data => { loadPendingBreakpoints(); return data; }).catch(err => { console.error('[debug] stop failed:', err); loadPendingBreakpoints(); return null; });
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
  return import('./tabs.js').then(tabs => {
    const path = tabs.state.activeTab;
    if (!path) return null;
    const caret = getCaret();
    const line = (caret.path === path) ? caret.line : caretLine();
    if (!line) return null;
    return toggleBreakpointAt(path, line);
  });
}

/** Toggle a breakpoint at an explicit (path, line); see the exported wrapper below. */
async function toggleBreakpointAtRaw(path, line) {
  const fileMap = breakpointsByFile.get(path);
  if (fileMap && fileMap.has(line)) {
    const bpId = fileMap.get(line);
    fileMap.delete(line);
    pendingBpIds.delete(bpId);
    renderBreakpoints();
    if (activeSessionId) {
      return authFetch('/api/debug/breakpoint/remove', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ sessionId: activeSessionId, id: bpId })
      }).then(r => r.json()).catch(() => null);
    }
    // Remove from pending list
    return authFetch('/api/debug/breakpoint/pending/remove', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ id: bpId })
    }).then(r => r.json()).catch(() => null);
  }
  if (activeSessionId) {
    const data = await postDebug('/api/debug/breakpoint', { filePath: path, line });
    if (data && data.breakpoints) {
      ingestBreakpoints(data.breakpoints);
    } else if (data && data.pending) {
      // Session was null or backend failed — breakpoint added as pending
      ingestBreakpoints(data.pending, true);
    }
    renderBreakpoints();
    return data;
  }
  // No session — use pending breakpoint API
  const res = await authFetch('/api/debug/breakpoint/pending', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ filePath: path, line })
  });
  const data = await res.json();
  if (data && data.pending) ingestBreakpoints(data.pending, true);
  renderBreakpoints();
  return data;
}

/** Toggle a breakpoint, then mirror the result into the active configuration. */
export async function toggleBreakpointAt(path, line) {
  const result = await toggleBreakpointAtRaw(path, line);
  await syncConfigBreakpoints();
  return result;
}

/**
 * Mirror the gutter breakpoint set into the active configuration so the panel
 * list and the gutter cannot drift apart. Skips the write when the set is
 * unchanged, since every toggle would otherwise hit the server.
 */
async function syncConfigBreakpoints() {
  const config = getSelectedConfig();
  if (!config) return;
  const current = config.breakpoints || [];
  const bps = [];
  for (const [filePath, fileMap] of breakpointsByFile) {
    for (const line of fileMap.keys()) {
      const existing = current.find(bp => bp.filePath === filePath && bp.line === line);
      bps.push({
        filePath,
        line,
        enabled: existing ? existing.enabled : true,
        hitCount: existing ? existing.hitCount : 0
      });
    }
  }
  bps.sort((a, b) => (a.filePath === b.filePath ? a.line - b.line : a.filePath.localeCompare(b.filePath)));
  const same = current.length === bps.length && current.every((bp, i) =>
    bp.filePath === bps[i].filePath && bp.line === bps[i].line);
  if (same) return;
  await saveConfigBreakpoints({ ...config, breakpoints: bps });
}

function ingestBreakpoints(list, isPending = false) {
  if (isPending) {
    for (const bp of list) {
      if (bp.id) pendingBpIds.add(bp.id);
    }
  }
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

let _lastRenderedState = null;

export async function refreshState() {
  if (!activeSessionId) return;
  try {
    const res = await authFetch('/api/debug/state?sessionId=' + encodeURIComponent(activeSessionId));
    if (!res.ok) return;
    const data = await res.json();

    // Skip render if nothing changed (React shouldComponentUpdate)
    const snapshot = JSON.stringify([
      data.status || '',
      data.breakpoints || [],
      data.currentFile || '',
      data.currentLine || 0,
    ]);
    if (snapshot === _lastRenderedState) return;
    _lastRenderedState = snapshot;

    sessionStatus = data.status || '';
    ingestBreakpoints(data.breakpoints || []);

    // Batch synchronous DOM updates into one frame
    requestAnimationFrame(() => {
      updateToolbar();
      renderBreakpoints();
      if (data.currentFile && data.currentLine) {
        highlightCurrent(data.currentFile, data.currentLine);
      }
    });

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
    openDebugPanel();
    if (data.filePath && data.line) {
      resolveSourcePath(data.filePath).then(path => {
        if (!path) { refreshState(); return; }
        // openAtLine handles tab activation and navigation in one call;
        // onReady fires after the file DOM is populated, so refreshState
        // sees a fully rendered viewer (no retry loop needed).
        import('./file-viewer.js').then(m => m.openAtLine(path, data.line, () => {
          refreshState();
        }));
      });
    } else {
      refreshState();
    }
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
    pendingBpIds.clear();
    renderBreakpoints();
    updateToolbar();
    loadPendingBreakpoints();
  }
}

/* ── Gutter rendering ──────────────────────────────────── */

function renderBreakpoints() {
  const $viewer = document.getElementById('code-viewer');
  if (!$viewer) return;
  import('./tabs.js').then(tabs => {
    const path = tabs.state.activeTab;
    if (!path) return;
    const fileMap = breakpointsByFile.get(path) || new Map();

    // Build current state: line -> marker element
    const current = new Map();
    $viewer.querySelectorAll('.bp-marker').forEach(el => {
      const lineEl = el.parentElement;
      const ln = Number(lineEl && lineEl.dataset.line);
      if (ln) current.set(ln, el);
    });

    // Remove markers that are no longer desired
    for (const [ln, el] of current) {
      if (!fileMap.has(ln)) el.remove();
    }

    // Add or update markers
    for (const [ln, bpId] of fileMap.entries()) {
      const lineEl = $viewer.querySelector('.code-line[data-line="' + ln + '"]');
      if (!lineEl) continue;
      const isPending = pendingBpIds.has(bpId);
      const cls = 'bp-marker' + (isPending ? ' pending' : '');
      const title = isPending ? 'Pending breakpoint — click to remove' : 'Breakpoint — click to remove';
      const existing = current.get(ln);
      if (existing) {
        if (existing.className !== cls || existing.title !== title) {
          existing.className = cls;
          existing.title = title;
        }
      } else {
        const marker = document.createElement('span');
        marker.className = cls;
        marker.title = title;
        marker.addEventListener('click', (e) => { e.stopPropagation(); toggleBreakpointAt(path, ln); });
        const num = lineEl.querySelector('.line-num');
        if (num) num.before(marker); else lineEl.prepend(marker);
      }
    }
  });
}

/**
 * Render the breakpoint list for the active configuration.
 *
 * <p>Breakpoints live on the configuration rather than the session, so this list
 * survives across runs and is the set a session is seeded with. Clicking a row
 * opens the source at that line; the remove button drops it from the config.
 */
function renderConfigBreakpoints() {
  const $list = document.getElementById('debug-breakpoints');
  if (!$list) return;
  const config = getSelectedConfig();
  if (!config) {
    $list.innerHTML = '<div class="debug-empty">no configuration</div>';
    return;
  }
  const bps = config.breakpoints || [];
  if (bps.length === 0) {
    $list.innerHTML = '<div class="debug-empty">no breakpoints</div>';
    return;
  }
  $list.innerHTML = '';
  for (const bp of bps) {
    const row = document.createElement('div');
    row.className = 'debug-bp-row' + (bp.enabled === false ? ' disabled' : '');

    const toggle = document.createElement('button');
    toggle.className = 'debug-bp-toggle';
    toggle.type = 'button';
    toggle.textContent = bp.enabled === false ? '\u2610' : '\u2611';
    toggle.title = bp.enabled === false ? 'Enable breakpoint' : 'Disable breakpoint';
    toggle.addEventListener('click', () => toggleConfigBreakpoint(bp));

    const goto = document.createElement('button');
    goto.className = 'debug-bp-goto';
    goto.type = 'button';
    goto.textContent = shortPath(bp.filePath) + ':' + bp.line;
    goto.title = bp.filePath + ':' + bp.line;
    goto.addEventListener('click', () => jumpTo(bp.filePath, bp.line));

    const remove = document.createElement('button');
    remove.className = 'debug-bp-remove';
    remove.type = 'button';
    remove.textContent = '\u00D7';
    remove.title = 'Remove breakpoint';
    remove.addEventListener('click', () => removeConfigBreakpoint(bp));

    row.appendChild(toggle);
    row.appendChild(goto);
    row.appendChild(remove);
    $list.appendChild(row);
  }
}

/** Open {@code path} in a tab and scroll to {@code line}. */
function jumpTo(path, line) {
  import('./tabs.js').then(tabs => {
    if (tabs.state.activeTab !== path) tabs.activateTab(path);
  });
  import('./file-viewer.js').then(m => m.openAtLine(path, line));
}

/** Drop a breakpoint from the active configuration and persist the change. */
async function removeConfigBreakpoint(bp) {
  const config = getSelectedConfig();
  if (!config) return;
  const remaining = (config.breakpoints || [])
    .filter(b => !(b.filePath === bp.filePath && b.line === bp.line));
  await saveConfigBreakpoints({ ...config, breakpoints: remaining });
}

/** Flip the enabled flag on a config breakpoint and persist the change. */
async function toggleConfigBreakpoint(bp) {
  const config = getSelectedConfig();
  if (!config) return;
  const updated = (config.breakpoints || []).map(b =>
    (b.filePath === bp.filePath && b.line === bp.line)
      ? { ...b, enabled: !b.enabled }
      : b
  );
  await saveConfigBreakpoints({ ...config, breakpoints: updated });
}

/** Persist a configuration, replacing its stored copy on the server. */
async function saveConfigBreakpoints(config) {
  try {
    await authFetch('/api/debug/configs', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(config)
    });
    await loadConfigs();
    renderConfigBreakpoints();
  } catch (err) { console.error('[debug] failed to save breakpoints:', err); }
}

function highlightCurrent(file, line) {
  import('./tabs.js').then(tabs => {
    // JDI reports the source name baked into the class file (usually a bare
    // basename), while a tab holds the path the file was opened from. Compare
    // basenames — same tolerance the backend uses for breakpoint matching.
    if (baseName(tabs.state.activeTab) !== baseName(file)) return;
    const $viewer = document.getElementById('code-viewer');
    if (!$viewer) return;
    $viewer.querySelectorAll('.code-line.bp-hit').forEach(el => el.classList.remove('bp-hit'));
    const el = $viewer.querySelector('.code-line[data-line="' + line + '"]');
    if (el) el.classList.add('bp-hit');
  });
}

/** Last path segment of {@code p}, or '' when {@code p} is nullish. */
function baseName(p) {
  if (!p) return '';
  const parts = String(p).split('/');
  return parts[parts.length - 1];
}

/**
 * Map a debuggee source name onto a path Jolt can open. JDI reports the source
 * name baked into the class file (usually a bare basename), so prefer an
 * already-open tab with the same basename; fall back to the reported name.
 */
function resolveSourcePath(sourceName) {
  if (!sourceName) return Promise.resolve(null);
  return import('./tabs.js').then(tabs => {
    const hit = tabs.state.tabs.find(t => baseName(t.path) === baseName(sourceName));
    return hit ? hit.path : sourceName;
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
  
  // Configuration dropdown
  const configSelect = document.getElementById('dbg-config-select');
  if (configSelect) {
    configSelect.addEventListener('change', () => {
      selectedConfigId = configSelect.value || null;
      loadConfigBreakpointsToGutter();
      loadConfigIntoForm();
    });
  }
  
  // Edit configuration button
  const editBtn = document.getElementById('dbg-config-edit-btn');
  if (editBtn) {
    editBtn.addEventListener('click', () => openConfigEditor(selectedConfigId));
  }
  
  // New configuration button
  const newBtn = document.getElementById('dbg-config-new-btn');
  if (newBtn) {
    newBtn.addEventListener('click', () => openConfigEditor(null));
  }
  
  authFetch('/api/settings').then(r => r.json()).then(s => {
    const hostEl = document.getElementById('dbg-host');
    const portEl = document.getElementById('dbg-port');
    if (hostEl && s['debug.attach.host']) hostEl.value = s['debug.attach.host'];
    if (portEl && s['debug.attach.port']) portEl.value = s['debug.attach.port'];
  }).catch(() => {});
  syncModeFields();
}

/** Load selected configuration into the form fields. */
/** Populate the gutter from a config's breakpoints (no active session). */
function loadConfigBreakpointsToGutter() {
  if (activeSessionId) return;
  breakpointsByFile.clear();
  pendingBpIds.clear();
  const config = getSelectedConfig();
  if (config) {
    for (const bp of (config.breakpoints || [])) {
      const bpId = 'cfg-' + bp.filePath + ':' + bp.line;
      if (!breakpointsByFile.has(bp.filePath)) {
        breakpointsByFile.set(bp.filePath, new Map());
      }
      breakpointsByFile.get(bp.filePath).set(bp.line, bpId);
      pendingBpIds.add(bpId);
    }
  }
  renderBreakpoints();
}

function loadConfigIntoForm() {
  const config = getSelectedConfig();
  if (!config) return;
  
  const langEl = document.getElementById('dbg-lang');
  const modeEl = document.getElementById('dbg-mode');
  const targetEl = document.getElementById('dbg-target');
  const hostEl = document.getElementById('dbg-host');
  const portEl = document.getElementById('dbg-port');
  
  if (langEl) langEl.value = config.language;
  if (modeEl) modeEl.value = config.mode;
  if (targetEl) targetEl.value = config.target;
  if (hostEl) hostEl.value = config.host;
  if (portEl) portEl.value = config.port;
  
  syncModeFields();
  renderConfigBreakpoints();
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
  // Carry the active configuration so the server can seed its stored breakpoints.
  if (selectedConfigId) opts.configId = selectedConfigId;
  if ($status) $status.textContent = 'Starting…';
  const data = await startSession(opts);
  if (data && data.sessionId) {
    if ($status) $status.textContent = 'Session active';
  } else if ($status) {
    $status.textContent = (data && data.error) || 'Failed to start';
  }
}

/** Load pending breakpoints from server and render them. */
async function loadPendingBreakpoints() {
  try {
    const res = await authFetch('/api/debug/breakpoint/pending');
    if (res.ok) {
      const data = await res.json();
      if (data && data.pending) {
        ingestBreakpoints(data.pending, true);
        renderBreakpoints();
      }
    }
  } catch (err) { console.error('[debug] failed to load pending breakpoints:', err); }
}

/* ── State polling ─────────────────────────────────────── */

let statePollTimer = null;

function startStatePolling() {
  if (statePollTimer) return;
  statePollTimer = setInterval(() => {
    if (activeSessionId) refreshState();
  }, 1500);
}

/* ── Init ──────────────────────────────────────────────── */

export function initDebug() {
  initDebugSetup();
  buildDebugPanel();
  loadConfigs();
  loadPendingBreakpoints();
  startStatePolling();

  // Line-number click toggles breakpoint (works with or without a session).
  document.getElementById('code-viewer').addEventListener('click', (e) => {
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
  document.addEventListener('jolt:tab-activated', renderBreakpoints);
  updateToolbar();
}

/** Open the configuration editor popup. */
function openConfigEditor(configId = null) {
  const config = configId ? debugConfigs.find(c => c.id === configId) : null;
  const modal = document.createElement('div');
  modal.className = 'debug-config-modal';
  modal.innerHTML = `
    <div class="debug-config-dialog">
      <h3>${config ? 'Edit' : 'New'} Debug Configuration</h3>
      <div class="setting-row">
        <label>Name</label>
        <input type="text" id="cfg-name" value="${config ? config.name : ''}">
      </div>
      <div class="setting-row">
        <label>Language</label>
        <select id="cfg-lang">
          <option value="java" ${config?.language === 'java' ? 'selected' : ''}>Java</option>
          <option value="cpp" ${config?.language === 'cpp' ? 'selected' : ''}>C/C++</option>
        </select>
      </div>
      <div class="setting-row">
        <label>Mode</label>
        <select id="cfg-mode">
          <option value="launch" ${config?.mode === 'launch' ? 'selected' : ''}>Launch</option>
          <option value="attach" ${config?.mode === 'attach' ? 'selected' : ''}>Attach</option>
        </select>
      </div>
      <div class="setting-row" id="cfg-target-row">
        <label>Target</label>
        <input type="text" id="cfg-target" value="${config?.target || ''}">
      </div>
      <div class="setting-row" id="cfg-host-row" style="display:none">
        <label>Host</label>
        <input type="text" id="cfg-host" value="${config?.host || 'localhost'}">
      </div>
      <div class="setting-row" id="cfg-port-row" style="display:none">
        <label>Port</label>
        <input type="number" id="cfg-port" value="${config?.port || 5005}">
      </div>
      <div class="debug-config-actions">
        <button id="cfg-save">Save</button>
        <button id="cfg-cancel">Cancel</button>
        ${config ? '<button id="cfg-delete">Delete</button>' : ''}
      </div>
    </div>
  `;
  document.body.appendChild(modal);

  const modeSelect = modal.querySelector('#cfg-mode');
  const targetRow = modal.querySelector('#cfg-target-row');
  const hostRow = modal.querySelector('#cfg-host-row');
  const portRow = modal.querySelector('#cfg-port-row');

  function syncModeFields() {
    const isAttach = modeSelect.value === 'attach';
    targetRow.style.display = isAttach ? 'none' : '';
    hostRow.style.display = isAttach ? '' : 'none';
    portRow.style.display = isAttach ? '' : 'none';
  }
  modeSelect.addEventListener('change', syncModeFields);
  syncModeFields();

  modal.querySelector('#cfg-cancel').addEventListener('click', () => modal.remove());
  modal.querySelector('#cfg-save').addEventListener('click', async () => {
    const name = modal.querySelector('#cfg-name').value.trim();
    if (!name) { alert('Name is required'); return; }
    
    const configData = {
      id: config?.id || crypto.randomUUID(),
      name,
      language: modal.querySelector('#cfg-lang').value,
      mode: modal.querySelector('#cfg-mode').value,
      target: modal.querySelector('#cfg-target').value.trim(),
      host: modal.querySelector('#cfg-host').value.trim(),
      port: Number(modal.querySelector('#cfg-port').value) || 5005,
      args: config?.args || [],
      // Preserve the stored breakpoint set: the POST route deserialises straight
      // into DebugConfig, so omitting this field would silently clear it.
      breakpoints: config?.breakpoints || []
    };

    try {
      await authFetch('/api/debug/configs', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(configData)
      });
      await loadConfigs();
      selectedConfigId = configData.id;
      updateConfigDropdown();
      modal.remove();
    } catch (err) {
      console.error('[debug] failed to save config:', err);
      alert('Failed to save configuration');
    }
  });

  if (config) {
    modal.querySelector('#cfg-delete').addEventListener('click', async () => {
      if (!confirm('Delete this configuration?')) return;
      try {
        await authFetch(`/api/debug/configs/${config.id}`, { method: 'DELETE' });
        await loadConfigs();
        if (selectedConfigId === config.id) selectedConfigId = null;
        updateConfigDropdown();
        modal.remove();
      } catch (err) {
        console.error('[debug] failed to delete config:', err);
      }
    });
  }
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
