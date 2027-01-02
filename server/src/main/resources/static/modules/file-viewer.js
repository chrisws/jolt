import { authFetch } from './url-utils.js';
import { resolveAt, columnFromPoint, setCaret } from './nav-target.js';

const $viewer  = document.getElementById('code-viewer');
const $crumb   = document.getElementById('breadcrumb');

let _activePath = null;   // path of the file currently rendered
let _pendingNav = null;   // { path, line, onReady? } — scroll target after next load

function esc(s) { const d = document.createElement('div'); d.textContent = s; return d.innerHTML; }

let _mdMode = 'rendered'; // 'raw' | 'rendered'

export async function loadFile(path) {
  _activePath = path;
  // Clear lint/problems on file switch
  clearProblems();

  // Invalidate cached file structures (context-menu)
  import('./context-menu.js').then(m => m.invalidateStructureCache());

  // Show loading state
  $viewer.innerHTML = '<div class="loading-state"><span class="loading-spinner"></span> Loading…</div>';

  try {
    const res = await fetch('/api/file?path=' + encodeURIComponent(path));
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const data = await res.json();

    if (data.language === 'markdown') {
      renderMarkdown(data.content, path);
    } else {
      renderCode(data.content, data.language);
      hideMdToggle();
      highlightFunctionSignatures(path);
    }

    renderBreadcrumb(path);
    updateLintButtonVisibility(path);

    // Click line number → toggle breakpoint (handled by debug.js).
    $viewer.querySelectorAll('.line-num').forEach(el => {
      el.style.cursor = 'pointer';
    });

    $viewer.focus();

    // Scroll to a pending navigation target (go-to-definition / menu).
    if (_pendingNav && _pendingNav.path === path) {
      const ln = _pendingNav.line;
      const cb = _pendingNav.onReady;
      const noFlash = _pendingNav.noFlash;
      _pendingNav = null;
      gotoLine(ln, !noFlash);
      if (cb) cb();
    }
  } catch (err) {
    $viewer.innerHTML = '<div class="empty-state"><span>Failed: ' + esc(err.message) + '</span></div>';
  }
}

function renderMarkdown(content, path) {
  showMdToggle();

  if (_mdMode === 'rendered') {
    const html = marked.parse(content);
    $viewer.innerHTML = '<div class="md-rendered">' + html + '</div>';
  } else {
    renderCode(content, 'markdown');
  }
}

function showMdToggle() {
  let btn = document.getElementById('md-toggle-btn');
  if (!btn) {
    btn = document.createElement('button');
    btn.id = 'md-toggle-btn';
    btn.className = 'blame-toggle';
    btn.title = 'Toggle raw/rendered markdown';
    document.querySelector('.breadcrumb-bar').insertBefore(btn, document.getElementById('blame-toggle'));

    btn.addEventListener('click', () => {
      _mdMode = _mdMode === 'rendered' ? 'raw' : 'rendered';
      btn.textContent = _mdMode === 'rendered' ? 'Raw' : 'Rendered';
      // Re-render current file
      import('./tabs.js').then(m => {
        if (m.state.activeTab) loadFile(m.state.activeTab);
      });
    });
  }
  btn.style.display = '';
  btn.textContent = _mdMode === 'rendered' ? 'Raw' : 'Rendered';
}

function hideMdToggle() {
  const btn = document.getElementById('md-toggle-btn');
  if (btn) btn.style.display = 'none';
}

const MAX_RENDER_LINES = 2000;

export function renderCode(content, language) {
  const lines = content.split('\n');
  const isLarge = lines.length > MAX_RENDER_LINES;
  const renderCount = isLarge ? MAX_RENDER_LINES : lines.length;

  let html = '';
  for (let i = 0; i < renderCount; i++) {
    html += '<div class="code-line" data-line="' + (i + 1) + '">';
    html += '<span class="line-num">' + (i + 1) + '</span>';
    html += '<span class="line-content">' + esc(lines[i]) + '</span>';
    html += '</div>';
  }

  if (isLarge) {
    html += '<div class="code-line load-more-line"><button class="load-full-btn">Load full file (' + lines.length.toLocaleString() + ' lines)</button></div>';
  }

  $viewer.innerHTML = html;

  // Wire up "Load full file" button if present
  const loadBtn = $viewer.querySelector('.load-full-btn');
  if (loadBtn) {
    loadBtn.addEventListener('click', () => { renderCode(content, language); });
  }

  // Defer syntax highlighting to idle time for large files
  if (language && hljs.getLanguage(language)) {
    const doHighlight = () => {
      $viewer.querySelectorAll('.line-content').forEach((el, i) => {
        try { el.innerHTML = hljs.highlight(lines[i], { language }).value; } catch (_) {}
      });
    };
    if (typeof requestIdleCallback === 'function') {
      requestIdleCallback(doHighlight, { timeout: 2000 });
    } else {
      setTimeout(doHighlight, 100);
    }
  }

  $viewer.scrollTop = 0;
}

export function renderBreadcrumb(path) {
  const parts = path.split('/');
  let html = '';
  parts.forEach((part, i) => {
    if (i > 0) html += '<span class="sep">/</span>';
    const sub = parts.slice(0, i + 1).join('/');
    // Only file-like segments (contain a dot) are clickable
    const isFile = part.includes('.');
    html += isFile
      ? '<span data-path="' + esc(sub) + '" class="crumb-file">' + esc(part) + '</span>'
      : '<span class="crumb-dir">' + esc(part) + '</span>';
  });
  $crumb.innerHTML = html;
  $crumb.querySelectorAll('span.crumb-file').forEach(el => {
    el.addEventListener('click', () => { if (el.dataset.path !== path) import('./tabs.js').then(m => m.openTab(el.dataset.path)); });
  });
}

/* ── Git Blame Toggle ─────────────────────────── */

let blameActive = false;

export async function toggleBlame(filePath) {
  blameActive = !blameActive;

  const $btn = document.getElementById('blame-toggle');
  if ($btn) $btn.classList.toggle('active', blameActive);

  if (!blameActive) { removeBlameGutter(); return; }

  // If markdown is in rendered mode, switch to raw so .code-line elements exist
  if (_mdMode === 'rendered') {
    _mdMode = 'raw';
    const $mdBtn = document.getElementById('md-toggle-btn');
    if ($mdBtn) $mdBtn.textContent = 'Rendered';
    await loadFile(filePath);
  }

  try {
    const res = await fetch('/api/blame?path=' + encodeURIComponent(filePath));
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const lines = await res.json();

    const blameMap = {};
    for (const bl of lines) { blameMap[bl.line] = bl; }

    $viewer.querySelectorAll('.code-line').forEach(el => {
      const ln = Number(el.dataset.line);
      const bl = blameMap[ln];
      if (bl) {
        const span = document.createElement('span');
        span.className = 'blame-info';
        span.title = bl.author + ' — ' + bl.date + '\n' + bl.hash + ' ' + bl.summary;
        span.textContent = bl.author.split(' ')[0] + ' ' + (bl.date || '').slice(0, 10);
        el.insertBefore(span, el.querySelector('.line-num'));
      }
    });
  } catch (err) { console.error('Blame failed:', err); }
}

function removeBlameGutter() {
  $viewer.querySelectorAll('.blame-info').forEach(el => el.remove());
}

/* ── Lint / Problems Panel ─────────────────────────── */

let lintActive = false;

const LINTABLE_EXTS = ['.java', '.cpp', '.cc', '.cxx', '.c', '.h', '.hpp', '.hxx'];

function updateLintButtonVisibility(path) {
  const $btn = document.getElementById('lint-btn');
  if (!$btn) return;
  const lower = path.toLowerCase();
  const isLintable = LINTABLE_EXTS.some(ext => lower.endsWith(ext)) || lower.endsWith('pom.xml');
  $btn.style.display = isLintable ? '' : 'none';
}

export async function toggleLint(filePath) {
  const $panel = document.getElementById('problems-panel');
  const $btn = document.getElementById('lint-btn');
  const $main = document.getElementById('main-content');

  if (lintActive) {
    lintActive = false;
    if ($panel) $panel.style.display = 'none';
    if ($btn) $btn.classList.remove('active');
    if ($main) $main.classList.remove('lint-open');
    removeGutterDots();
    return;
  }

  if ($btn) $btn.classList.add('active');

  // For pom.xml, show the panel immediately with a scanning message
  const isPomXml = filePath.toLowerCase().endsWith('pom.xml');
  if (isPomXml && $panel) {
    const $list = document.getElementById('problems-list');
    const $count = document.getElementById('problems-count');
    if ($list) {
      $list.innerHTML = '<div class="problems-scanning">' +
        '<span class="loading-spinner"></span> Scanning for CVEs…</div>';
    }
    if ($count) $count.textContent = '';
    $panel.style.display = '';
    if ($main) $main.classList.add('lint-open');
  }

  try {
    const res = await authFetch('/api/file/lint?path=' + encodeURIComponent(filePath));
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const problems = await res.json();

    lintActive = true;
    renderProblems(problems);
    addGutterDots(problems);

    if ($panel) $panel.style.display = '';
    if ($main) $main.classList.add('lint-open');
  } catch (err) {
    console.error('Lint failed:', err);
    lintActive = false;
    if ($btn) $btn.classList.remove('active');
    if (isPomXml && $panel) {
      const $list = document.getElementById('problems-list');
      if ($list) {
        $list.innerHTML = '<div class="problems-empty">CVE scan failed: ' + esc(err.message) + '</div>';
      }
    } else {
      if ($panel) $panel.style.display = 'none';
      if ($main) $main.classList.remove('lint-open');
    }
  }
}

function renderProblems(problems) {
  const $list = document.getElementById('problems-list');
  const $count = document.getElementById('problems-count');

  if (!$list) return;

  if (problems.length === 0) {
    $list.innerHTML = '<div class="problems-empty">No problems found ✓</div>';
    if ($count) $count.textContent = '0';
    return;
  }

  let html = '';
  for (const p of problems) {
    const sevClass = p.severity === 'ERROR' ? 'prob-error' : 'prob-warning';
    const loc = p.line + ':' + (p.column || 1);
    html += '<div class="problem-item ' + sevClass + '" data-line="' + p.line + '">';
    html += '<span class="prob-loc">' + loc + '</span>';
    html += '<span class="prob-msg">' + esc(p.message) + '</span>';
    html += '<span class="prob-rule">' + esc(p.ruleId || '') + '</span>';
    html += '</div>';
  }

  $list.innerHTML = html;
  if ($count) $count.textContent = problems.length;

  // Click a problem → scroll to that line
  $list.querySelectorAll('.problem-item').forEach(el => {
    el.addEventListener('click', () => { gotoLine(Number(el.dataset.line)); });
  });
}

function addGutterDots(problems) {
  removeGutterDots(); // clear any existing dots first
  const lineMap = {}; // line → worst severity
  for (const p of problems) {
    const prev = lineMap[p.line];
    if (p.severity === 'ERROR' || !prev) lineMap[p.line] = p.severity;
  }

  for (const [line, severity] of Object.entries(lineMap)) {
    const el = $viewer.querySelector('.code-line[data-line="' + line + '"]');
    if (!el) continue;
    const dot = document.createElement('span');
    dot.className = 'lint-dot ' + (severity === 'ERROR' ? 'lint-dot-error' : 'lint-dot-warning');
    const $num = el.querySelector('.line-num');
    if ($num) $num.after(dot); else el.prepend(dot);
  }
}

function removeGutterDots() {
  $viewer.querySelectorAll('.lint-dot').forEach(el => el.remove());
}

export function clearProblems() {
  lintActive = false;
  const $panel = document.getElementById('problems-panel');
  const $btn = document.getElementById('lint-btn');
  const $main = document.getElementById('main-content');
  if ($panel) $panel.style.display = 'none';
  if ($btn) $btn.classList.remove('active');
  if ($main) $main.classList.remove('lint-open');
  removeGutterDots();
}

/* ── Function Signature Highlighting ─────────────── */

async function highlightFunctionSignatures(path) {
  try {
    const res = await fetch('/api/file/structure?path=' + encodeURIComponent(path));
    if (!res.ok) return;
    const outline = await res.json();

    if (!outline || outline.length === 0) return;

    // Collect all method lines with their FQNs
    const fnLines = new Map(); // line → fqn
    for (const cls of outline) {
      if (!cls.members) continue;
      for (const m of cls.members) {
        if (m.kind === 'METHOD' && m.line && m.fqn) {
          fnLines.set(m.line, m.fqn);
        }
      }
    }

    if (fnLines.size === 0) return;

    // Mark signature lines and wire click handlers
    for (const [line, fqn] of fnLines) {
      const el = $viewer.querySelector('.code-line[data-line="' + line + '"]');
      if (!el) continue;

      el.classList.add('code-line-fn');
      el.title = fqn + ' — click for call hierarchy';

      el.addEventListener('click', (e) => {
        // Only trigger on the line content area, not the line number
        if (e.target.classList.contains('line-num')) return;
        import('./inspector.js').then(m => m.showCallHierarchy(fqn, 1));
      });
    }
  } catch (_) { /* non-critical */ }
}

/* ── Go to Line ──────────────────────────────────── */

export function gotoLine(n, flash = true) {
  const el = $viewer.querySelector('.code-line[data-line="' + n + '"]');
  if (!el) return;

  el.scrollIntoView({ block: 'center', behavior: 'smooth' });

  if (flash) {
    el.classList.add('line-flash');
    setTimeout(() => el.classList.remove('line-flash'), 1200);
  }
}

/** Open a file in a tab and scroll to a specific line (go-to-definition). */
export function openAtLine(path, line, onReady) {
  import('./tabs.js').then(m => {
    const noFlash = !!onReady;
    if (m.state.activeTab === path) {
      // Tab already active: file is rendered, scroll and fire callback now.
      _pendingNav = null;
      gotoLine(line, !noFlash);
      if (onReady) onReady();
    } else {
      // New tab or switch: loadFile will scroll and fire onReady.
      _pendingNav = { path, line, onReady, noFlash };
      m.openTab(path);
    }
  });
}

export function initFileViewer() {
  const $btn = document.getElementById('blame-toggle');
  if ($btn) {
    $btn.addEventListener('click', () => {
      import('./tabs.js').then(tabs => {
        const path = tabs.state.activeTab;
        if (path) toggleBlame(path);
      });
    });
  }

  // Lint button
  const $lintBtn = document.getElementById('lint-btn');
  if ($lintBtn) {
    $lintBtn.addEventListener('click', () => {
      import('./tabs.js').then(tabs => {
        const path = tabs.state.activeTab;
        if (path) toggleLint(path);
      });
    });
  }

  // Close problems panel button
  const $close = document.getElementById('problems-close');
  if ($close) {
    $close.addEventListener('click', () => { clearProblems(); });
  }

  // Ctrl/Cmd+Click → go to definition of the symbol under the cursor.
  $viewer.addEventListener('click', (e) => {
    if (!(e.ctrlKey || e.metaKey)) return;
    const lineEl = e.target.closest('.code-line');
    if (!lineEl || !lineEl.dataset.line) return;
    e.preventDefault();
    const path = _activePath;
    if (!path) return;
    const line = Number(lineEl.dataset.line);
    const lineContent = lineEl.querySelector('.line-content');
    const col = lineContent ? columnFromPoint(lineContent, e.clientX, e.clientY) : 1;
    resolveAt(path, line, col).then(target => {
      if (target && target.filePath && target.line > 0) {
        openAtLine(target.filePath, target.line);
      }
    });
  });

  // Track the caret (hovered line + column) for keybinding-driven navigation.
  $viewer.addEventListener('mousemove', (e) => {
    const lineEl = e.target.closest('.code-line');
    if (!lineEl || !lineEl.dataset.line || !_activePath) return;
    const line = Number(lineEl.dataset.line);
    const lineContent = lineEl.querySelector('.line-content');
    const col = lineContent ? columnFromPoint(lineContent, e.clientX, e.clientY) : 1;
    setCaret(_activePath, line, col);
  });

  // Nav-mode affordance: highlight clickable lines while Ctrl/Meta is held.
  const setNavMode = (on) => document.body.classList.toggle('nav-mode', on);
  window.addEventListener('keydown', (e) => {
    if (e.key === 'Control' || e.key === 'Meta') setNavMode(true);
  });
  window.addEventListener('keyup', (e) => {
    if (e.key === 'Control' || e.key === 'Meta') setNavMode(false);
  });
  window.addEventListener('blur', () => setNavMode(false));

  // Clear blame gutter + problems when switching files
  window._joltClearBlame = removeBlameGutter;
}
