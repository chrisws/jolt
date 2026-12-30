import { resolveAt, columnFromPoint, setCaret } from './nav-target.js';

const $menu = document.createElement('div');
$menu.className = 'context-menu';
$menu.style.display = 'none';
document.body.appendChild($menu);

let activeTarget = null;
let actionableItems = [];
let activeIndex = -1;
let menuShownAt = 0; // timestamp to prevent immediate dismissal

/* ── Menu rendering ─────────────────────────────── */

function showMenu(x, y, items) {
  $menu.innerHTML = '';
  actionableItems = [];
  activeIndex = -1;

  for (const item of items) {
    if (item.separator) {
      const sep = document.createElement('div');
      sep.className = 'context-menu-sep';
      $menu.appendChild(sep);
      continue;
    }

    const el = document.createElement('div');
    el.className = 'context-menu-item';
    if (item.disabled) el.classList.add('disabled');

    const label = document.createElement('span');
    label.className = 'context-menu-label';
    label.textContent = item.label;
    el.appendChild(label);

    if (item.shortcut) {
      const sc = document.createElement('span');
      sc.className = 'context-menu-shortcut';
      sc.textContent = item.shortcut;
      el.appendChild(sc);
    }

    if (!item.disabled) {
      actionableItems.push({ el, item });
      el.addEventListener('click', (e) => {
        e.stopPropagation();
        hideMenu();
        item.action();
      });
      el.addEventListener('mouseenter', () => {
        setActiveIndex(actionableItems.findIndex((a) => a.el === el));
      });
    }

    $menu.appendChild(el);
  }

  $menu.style.display = 'block';
  menuShownAt = Date.now();
  // Use requestAnimationFrame to ensure the menu is fully rendered before positioning
  requestAnimationFrame(() => positionMenu(x, y));
}

function positionMenu(x, y) {
  const rect = $menu.getBoundingClientRect();
  const menuW = rect.width || 240;
  const menuH = rect.height || 200;
  let px = x;
  let py = y;
  if (px + menuW > window.innerWidth) px = window.innerWidth - menuW - 4;
  if (py + menuH > window.innerHeight) py = window.innerHeight - menuH - 4;
  $menu.style.left = px + 'px';
  $menu.style.top = py + 'px';
}

function setActiveIndex(idx) {
  activeIndex = idx;
  for (const a of actionableItems) a.el.classList.remove('active');
  if (idx >= 0 && idx < actionableItems.length) {
    actionableItems[idx].el.classList.add('active');
    actionableItems[idx].el.scrollIntoView({ block: 'nearest' });
  }
}

function hideMenu() {
  // Prevent immediate dismissal (within 100ms of showing)
  if (Date.now() - menuShownAt < 100) return;
  $menu.style.display = 'none';
  activeTarget = null;
  actionableItems = [];
  activeIndex = -1;
}

function copyToClipboard(text) {
  navigator.clipboard.writeText(text).catch(() => {});
}

/* ── Code-viewer menu builder ───────────────────── */

function buildCodeMenuItems($viewer, target) {
  const items = [];

  items.push({
    label: 'Copy Selection',
    action: () => {
      const sel = window.getSelection();
      if (sel && sel.toString()) copyToClipboard(sel.toString());
    },
  });
  items.push({
    label: 'Copy All',
    action: () => copyToClipboard($viewer.innerText),
  });

  if (!target || target.kind === 'NONE' || !target.fqn) {
    return items;
  }

  const fqn = target.fqn;
  const filePath = target.filePath;
  const line = target.line;
  const name = target.name || '';

  items.push({ separator: true });
  items.push({
    label: 'Go to Definition',
    shortcut: 'Ctrl+Click',
    action: () => import('./file-viewer.js').then((m) => m.openAtLine(filePath, line)),
  });
  items.push({
    label: 'Peek Definition',
    action: () => import('./inspector.js').then((m) => m.showDefinition(fqn)),
  });
  items.push({
    label: 'Find References',
    shortcut: 'Alt+F7',
    action: () => import('./inspector.js').then((m) => m.showReferences(fqn)),
  });
  items.push({
    label: 'Go to Implementation',
    shortcut: 'Ctrl+Alt+B',
    action: () => import('./inspector.js').then((m) => m.showImplementations(fqn)),
  });

  items.push({ separator: true });
  items.push({
    label: 'Call Hierarchy',
    action: () => import('./inspector.js').then((m) => m.showCallHierarchy(fqn, 3)),
  });
  items.push({
    label: 'Who Calls Me',
    action: () => import('./inspector.js').then((m) => m.showCallers(fqn)),
  });
  if (target.kind === 'CLASS') {
    items.push({
      label: 'Type Hierarchy',
      shortcut: 'Ctrl+H',
      action: () => import('./inspector.js').then((m) => m.showHierarchy(fqn)),
    });
  }

  items.push({ separator: true });
  items.push({
    label: 'Open in New Tab',
    action: () => import('./tabs.js').then((m) => m.openTab(filePath)),
  });
  items.push({
    label: 'Copy FQN',
    action: () => copyToClipboard(fqn),
  });
  items.push({
    label: 'Copy Link to Symbol',
    action: () => {
      const url = location.origin + location.pathname +
        '?file=' + encodeURIComponent(filePath) +
        '&line=' + encodeURIComponent(line) +
        '&symbol=' + encodeURIComponent(name);
      copyToClipboard(url);
    },
  });
  items.push({
    label: 'Report Issue',
    action: () => import('./user-data.js').then((m) => m.reportCodeIssue(filePath, line)),
  });

  return items;
}

/* ── Init ───────────────────────────────────────── */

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
        { label: 'Open in Tab', action: () => import('./tabs.js').then((m) => m.openTab(path)) },
      ];

      // Only show Bookmark for files (non-directories)
      if (!item.querySelector('.tree-toggle')) {
        items.push({
          label: 'Bookmark',
          action: () => { if (window._joltAddBookmark) window._joltAddBookmark(path, 1); },
        });
      }

      showMenu(e.clientX, e.clientY, items);
    });
  }

  // ── Code viewer context menu ────────────────
  const $viewer = document.getElementById('code-viewer');
  if ($viewer) {
    $viewer.addEventListener('contextmenu', async (e) => {
      e.preventDefault();

      // Right-click on a breakpoint marker → breakpoint-specific menu.
      const bpMarker = e.target.closest('.bp-marker');
      if (bpMarker) {
        const bpLineEl = bpMarker.closest('.code-line');
        const bpLine = bpLineEl ? Number(bpLineEl.dataset.line) : null;
        const tabs = await import('./tabs.js');
        const bpPath = tabs.state.activeTab;
        const dbg = await import('./debug.js');
        const bpItems = [];
        if (bpPath && bpLine) {
          bpItems.push({
            label: 'Go to Breakpoint',
            action: () => import('./file-viewer.js').then((m) => m.openAtLine(bpPath, bpLine)),
          });
          bpItems.push({
            label: 'Remove Breakpoint',
            action: () => dbg.toggleBreakpointAt(bpPath, bpLine),
          });
        }
        showMenu(e.clientX, e.clientY, bpItems);
        return;
      }

      let target = null;
      let path = null;
      let line = null;
      const lineEl = e.target.closest('.code-line');

      if (lineEl) {
        line = Number(lineEl.dataset.line);
        const lineContent = lineEl.querySelector('.line-content') || lineEl;
        const col = columnFromPoint(lineContent, e.clientX, e.clientY);

        const tabs = await import('./tabs.js');
        path = tabs.state.activeTab;

        setCaret(path, line, col);
        target = await resolveAt(path, line, col);
      }

      const items = buildCodeMenuItems($viewer, target);

      // Toggle Breakpoint at the clicked line (always available).
      if (path && line) {
        const dbg = await import('./debug.js');
        items.push({ separator: true });
        items.push({
          label: 'Toggle Breakpoint',
          shortcut: 'Ctrl+F8',
          action: () => dbg.toggleBreakpointAt(path, line),
        });
      }

      showMenu(e.clientX, e.clientY, items);
    });

    // Double-click on a function signature line → call hierarchy
    $viewer.addEventListener('dblclick', async (e) => {
      const lineEl = e.target.closest('.code-line');
      if (!lineEl) return;
      const funcInfo = await detectLineFunction($viewer, Number(lineEl.dataset.line));
      if (funcInfo) {
        import('./inspector.js').then((m) => m.showCallHierarchy(funcInfo.fqn, 3));
      }
    });
  }

  // ── Global dismiss + arrow-key navigation ───
  document.addEventListener('click', (e) => {
    // Don't hide if clicking on the menu itself
    if (e.target.closest('.context-menu')) return;
    hideMenu();
  });
  document.addEventListener('contextmenu', (e) => {
    if (!e.target.closest('.tree-item') && !e.target.closest('#code-viewer') &&
        !e.target.closest('.context-menu')) {
      hideMenu();
    }
  });

  document.addEventListener('keydown', (e) => {
    if ($menu.style.display !== 'block') {
      if (e.key === 'Escape') hideMenu();
      return;
    }
    if (e.key === 'ArrowDown') {
      e.preventDefault();
      setActiveIndex(Math.min(activeIndex + 1, actionableItems.length - 1));
    } else if (e.key === 'ArrowUp') {
      e.preventDefault();
      setActiveIndex(Math.max(activeIndex - 1, 0));
    } else if (e.key === 'Enter') {
      e.preventDefault();
      if (activeIndex >= 0 && activeIndex < actionableItems.length) {
        const item = actionableItems[activeIndex].item;
        hideMenu();
        item.action();
      }
    } else if (e.key === 'Escape') {
      hideMenu();
    }
  });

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
