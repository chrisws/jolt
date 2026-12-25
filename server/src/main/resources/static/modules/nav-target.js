/*
 * nav-target.js
 *
 * Cached client wrapper over the server's /api/nav/target resolver, plus
 * caret-position tracking for the code viewer. Backs Ctrl+Click
 * go-to-definition and the right-click navigation menu.
 */

const _cache = new Map();
const CACHE_MAX = 256;

// Tracked caret: the last hovered/clicked position in the code viewer.
let _caret = { path: null, line: 1, col: 1 };

export function setCaret(path, line, col) {
  _caret = { path, line: line || 1, col: col || 1 };
}

export function getCaret() {
  return { ..._caret };
}

export function clearCache() {
  _cache.clear();
}

/**
 * Resolve the navigation target at (path, line, col). Results are cached.
 * Returns the target object { kind, fqn, name, filePath, line, ambiguous,
 * candidates } or null on failure.
 */
export async function resolveAt(path, line, col) {
  if (!path) return null;
  const key = path + ':' + line + ':' + col;
  if (_cache.has(key)) return _cache.get(key);

  try {
    const qs = 'path=' + encodeURIComponent(path) +
      '&line=' + encodeURIComponent(line) +
      '&col=' + encodeURIComponent(col);
    const res = await fetch('/api/nav/target?' + qs);
    if (!res.ok) return null;
    const target = await res.json();
    if (_cache.size >= CACHE_MAX) {
      _cache.delete(_cache.keys().next().value);
    }
    _cache.set(key, target);
    return target;
  } catch (_) {
    return null;
  }
}

/** Resolve at the tracked caret position. */
export function resolveCaret() {
  return resolveAt(_caret.path, _caret.line, _caret.col);
}

/**
 * Compute the 1-based column within a .line-content element for a viewport
 * point (x, y), using the browser caret APIs. Falls back to a monospace
 * estimate when those APIs are unavailable.
 */
export function columnFromPoint(lineContentEl, x, y) {
  let range = null;
  if (typeof document.caretRangeFromPoint === 'function') {
    range = document.caretRangeFromPoint(x, y);
  } else if (typeof document.caretPositionFromPoint === 'function') {
    const pos = document.caretPositionFromPoint(x, y);
    if (pos) {
      range = document.createRange();
      range.setStart(pos.offsetNode, pos.offset);
      range.collapse(true);
    }
  }
  if (!range || !lineContentEl.contains(range.startContainer)) {
    return estimateColumn(lineContentEl, x);
  }

  // Count characters from the start of the line to the caret using a Range.
  // This correctly handles nested highlight.js <span> wrappers; a manual
  // previousSibling walk undercounts text in earlier sibling spans, which
  // lands the column on leading whitespace and resolves to no symbol.
  const pre = document.createRange();
  pre.selectNodeContents(lineContentEl);
  pre.setEnd(range.startContainer, range.startOffset);
  return pre.toString().length + 1;
}

function estimateColumn(lineContentEl, x) {
  const rect = lineContentEl.getBoundingClientRect();
  return Math.max(1, Math.round((x - rect.left) / measureCharWidth()) + 1);
}

let _charWidth = 0;
function measureCharWidth() {
  if (_charWidth > 0) return _charWidth;
  const viewer = document.getElementById('code-viewer');
  const font = viewer ? getComputedStyle(viewer).fontFamily : 'monospace';
  const probe = document.createElement('span');
  probe.style.cssText =
    'position:absolute;visibility:hidden;white-space:pre;font-family:' + font + ';';
  probe.textContent = '0'.repeat(50);
  document.body.appendChild(probe);
  _charWidth = probe.getBoundingClientRect().width / 50 || 7.2;
  probe.remove();
  return _charWidth;
}