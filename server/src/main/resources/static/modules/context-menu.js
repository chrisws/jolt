const $menu = document.createElement('div');
$menu.className = 'context-menu';
$menu.style.display = 'none';
document.body.appendChild($menu);

let activeTarget = null;

function showMenu(x, y, items) {
  $menu.innerHTML = '';
  for (const item of items) {
    const el = document.createElement('div');
    el.className = 'context-menu-item';
    el.textContent = item.label;
    el.addEventListener('click', (e) => {
      e.stopPropagation();
      hideMenu();
      item.action();
    });
    $menu.appendChild(el);
  }

  // Position: keep within viewport
  const rect = $menu.getBoundingClientRect();
  const menuW = 180;
  const menuH = items.length * 32;
  let px = x;
  let py = y;
  if (px + menuW > window.innerWidth) px = window.innerWidth - menuW - 4;
  if (py + menuH > window.innerHeight) py = window.innerHeight - menuH - 4;

  $menu.style.left = px + 'px';
  $menu.style.top = py + 'px';
  $menu.style.display = 'block';
}

function hideMenu() {
  $menu.style.display = 'none';
  activeTarget = null;
}

function copyToClipboard(text) {
  navigator.clipboard.writeText(text).catch(() => {});
}

export function initContextMenu() {

  // ── File tree context menu ──────────────────
  const $tree = document.getElementById('file-tree');
  if ($tree) {
    $tree.addEventListener('contextmenu', (e) => {
      e.preventDefault();
      const item = e.target.closest('.tree-item');
      if (!item || !item.dataset.path) { hideMenu(); return; }

      activeTarget = item;
      const path = item.dataset.path;

      const items = [
        { label: 'Copy Path', action: () => copyToClipboard(path) },
        { label: 'Open in Tab', action: () => import('./tabs.js').then(m => m.openTab(path)) },
      ];

      // Only show Bookmark for files (non-directories)
      if (!item.querySelector('.tree-toggle')) {
        items.push({ label: 'Bookmark', action: () => import('./user-data.js').then(m => m.addBookmark(path)) });
      }

      showMenu(e.clientX, e.clientY, items);
    });
  }

  // ── Code viewer context menu ────────────────
  const $viewer = document.getElementById('code-viewer');
  if ($viewer) {
    $viewer.addEventListener('contextmenu', async (e) => {
      e.preventDefault();

      const items = [
        { label: 'Copy Selection', action: () => {
          const sel = window.getSelection();
          if (sel.toString()) copyToClipboard(sel.toString());
        }},
        { label: 'Copy All', action: () => {
          copyToClipboard($viewer.innerText);
        }},
      ];

      // Detect enclosing function from selection → add Call Hierarchy option
      const funcInfo = await detectEnclosingFunction($viewer);
      if (funcInfo) {
        items.push({ label: '─', action: () => {} }); // separator visual
        items.push({ label: 'Show Call Hierarchy', action: () => {
          import('./inspector.js').then(m => m.showCallHierarchy(funcInfo.fqn, 3));
        }});
        items.push({ label: 'Who Calls Me', action: () => {
          import('./inspector.js').then(m => m.showCallers(funcInfo.fqn));
        }});
      }

      showMenu(e.clientX, e.clientY, items);
    });

    // Also support double-click on a function signature line to open call hierarchy
    $viewer.addEventListener('dblclick', async (e) => {
      const lineEl = e.target.closest('.code-line');
      if (!lineEl) return;

      const funcInfo = await detectLineFunction($viewer, Number(lineEl.dataset.line));
      if (funcInfo) {
        import('./inspector.js').then(m => m.showCallHierarchy(funcInfo.fqn, 3));
      }
    });
  }

  // ── Global dismiss ──────────────────────────
  document.addEventListener('click', hideMenu);
  document.addEventListener('contextmenu', (e) => {
    if (!e.target.closest('.tree-item') && !e.target.closest('#code-viewer')) {
      hideMenu();
    }
  });
  document.addEventListener('keydown', (e) => { if (e.key === 'Escape') hideMenu(); });

  // Scroll also dismisses
  window.addEventListener('scroll', hideMenu, true);
}

/* ── Function detection from code selection ───────── */

// Cache: filePath → file structure (array of {name, members: [{name, line, lineEnd, fqn}]})
const _structCache = new Map();

async function getFileStructure(path) {
  if (_structCache.has(path)) return _structCache.get(path);
  try {
    const res = await fetch('/api/file/structure?path=' + encodeURIComponent(path));
    if (!res.ok) return null;
    const data = await res.json();
    _structCache.set(path, data);
    return data;
  } catch (_) { return null; }
}

/** Invalidate cache when a new file is opened (called from file-viewer). */
export function invalidateStructureCache() { _structCache.clear(); }

/**
 * Detect which function the current text selection falls within.
 * Returns { fqn, name, line, lineEnd } or null.
 */
async function detectEnclosingFunction($viewer) {
  const sel = window.getSelection();
  if (!sel || sel.isCollapsed) return null;

  // Find the line range of the selection within the code viewer
  const range = sel.getRangeAt(0);
  const startEl = range.startContainer;
  const endEl = range.endContainer;

  const startLineEl = startEl.closest?.('.code-line') || startEl.parentElement?.closest?.('.code-line');
  const endLineEl = endEl.closest?.('.code-line') || endEl.parentElement?.closest?.('.code-line');

  if (!startLineEl || !endLineEl) return null;

  const startLine = Number(startLineEl.dataset.line);
  const endLine = Number(endLineEl.dataset.line);

  // Get active file path
  const tabs = await import('./tabs.js');
  const path = tabs.state.activeTab;
  if (!path) return null;

  // Fetch file structure (cached)
  const structure = await getFileStructure(path);
  if (!structure) return null;

  // Find the method whose [line, lineEnd] range contains the selection
  for (const cls of structure) {
    if (!cls.members) continue;
    for (const m of cls.members) {
      if (m.kind !== 'METHOD' || !m.fqn) continue;
      if (m.line <= startLine && (m.lineEnd || m.line) >= endLine) {
        return { fqn: m.fqn, name: m.name, line: m.line, lineEnd: m.lineEnd };
      }
    }
  }

  // Fallback: find the method whose start line is closest above the selection
  let best = null;
  for (const cls of structure) {
    if (!cls.members) continue;
    for (const m of cls.members) {
      if (m.kind !== 'METHOD' || !m.fqn) continue;
      if (m.line <= startLine && (!best || m.line > best.line)) {
        best = { fqn: m.fqn, name: m.name, line: m.line, lineEnd: m.lineEnd };
      }
    }
  }

  return best;
}

/** Detect function at a specific line number (for double-click). */
async function detectLineFunction($viewer, lineNum) {
  const tabs = await import('./tabs.js');
  const path = tabs.state.activeTab;
  if (!path) return null;

  const structure = await getFileStructure(path);
  if (!structure) return null;

  for (const cls of structure) {
    if (!cls.members) continue;
    for (const m of cls.members) {
      if (m.kind !== 'METHOD' || !m.fqn) continue;
      if (m.line <= lineNum && (m.lineEnd || m.line) >= lineNum) {
        return { fqn: m.fqn, name: m.name, line: m.line, lineEnd: m.lineEnd };
      }
    }
  }

  // Fallback: closest method above
  let best = null;
  for (const cls of structure) {
    if (!cls.members) continue;
    for (const m of cls.members) {
      if (m.kind !== 'METHOD' || !m.fqn) continue;
      if (m.line <= lineNum && (!best || m.line > best.line)) {
        best = { fqn: m.fqn, name: m.name, line: m.line, lineEnd: m.lineEnd };
      }
    }
  }

  return best;
}
