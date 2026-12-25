/* ── In-file search (Ctrl+F) ────────────────────────────────
 * File-scoped find-in-file with match highlighting and
 * prev/next navigation. Distinct from search.js (project-wide).
 * ─────────────────────────────────────────────────────────── */

const $viewer = document.getElementById('code-viewer');
const $bar    = document.getElementById('file-search-bar');
const $input  = document.getElementById('file-search-input');
const $count  = document.getElementById('file-search-count');
const $prev   = document.getElementById('file-search-prev');
const $next   = document.getElementById('file-search-next');
const $close  = document.getElementById('file-search-close');

let hits = [];          // .fs-hit spans in document order
let activeIdx = -1;     // index of the active hit
let isOpen = false;
let currentQuery = '';

/* ── Open / close ─────────────────────────────────────────── */

export function openFileSearch() {
  if (!$bar) return;
  isOpen = true;
  $bar.style.display = 'flex';

  // Prefill with the current single-line selection, if any.
  const sel = window.getSelection();
  const selText = sel ? sel.toString() : '';
  if (selText && !selText.includes('\n')) {
    $input.value = selText;
  }

  $input.focus();
  $input.select();
  if ($input.value) {
    currentQuery = $input.value;
    runSearch(currentQuery);
  }
}

export function closeFileSearch() {
  if (!$bar) return;
  isOpen = false;
  $bar.style.display = 'none';
  clearHighlights();
  hits = [];
  activeIdx = -1;
  currentQuery = '';
  $count.textContent = '';
  $input.value = '';
  if ($viewer) $viewer.focus();
}

/* ── Search + highlight ───────────────────────────────────── */

export function runSearch(query) {
  currentQuery = query || '';
  clearHighlights();
  hits = [];
  activeIdx = -1;

  if (!currentQuery) { updateCount(); return; }

  const needle = currentQuery.toLowerCase();
  const lineContents = $viewer.querySelectorAll('.code-line .line-content');
  for (const lc of lineContents) {
    highlightTextNodeMatches(lc, needle, currentQuery.length);
  }

  hits = Array.from($viewer.querySelectorAll('.fs-hit'));
  if (hits.length > 0) {
    setActive(0);
  }
  updateCount();
}

/** Walk text nodes under `root`, wrapping case-insensitive matches in .fs-hit. */
function highlightTextNodeMatches(root, needle, matchLen) {
  const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, null);
  const textNodes = [];
  let node;
  while ((node = walker.nextNode())) textNodes.push(node);

  for (const tn of textNodes) {
    const text = tn.nodeValue.toLowerCase();
    let idx = text.indexOf(needle);
    if (idx === -1) continue;

    const frag = document.createDocumentFragment();
    let last = 0;
    while (idx !== -1) {
      if (idx > last) frag.appendChild(document.createTextNode(tn.nodeValue.slice(last, idx)));
      const span = document.createElement('span');
      span.className = 'fs-hit';
      span.textContent = tn.nodeValue.slice(idx, idx + matchLen);
      frag.appendChild(span);
      last = idx + matchLen;
      idx = text.indexOf(needle, last);
    }
    if (last < tn.nodeValue.length) frag.appendChild(document.createTextNode(tn.nodeValue.slice(last)));
    tn.parentNode.replaceChild(frag, tn);
  }
}

function clearHighlights() {
  if (!$viewer) return;
  $viewer.querySelectorAll('.fs-hit').forEach(span => {
    const parent = span.parentNode;
    if (!parent) return;
    parent.replaceChild(document.createTextNode(span.textContent), span);
    parent.normalize();
  });
}

/* ── Navigation ───────────────────────────────────────────── */

function setActive(idx) {
  if (hits.length === 0) return;
  hits.forEach((h, i) => h.classList.toggle('fs-hit-active', i === idx));
  activeIdx = idx;
  hits[idx].scrollIntoView({ block: 'center', behavior: 'smooth' });
  updateCount();
}

export function navigate(dir) {
  if (hits.length === 0) return;
  const next = (activeIdx + dir + hits.length) % hits.length;
  setActive(next);
}

function updateCount() {
  if (!$count) return;
  if (!currentQuery) { $count.textContent = ''; return; }
  if (hits.length === 0) { $count.textContent = 'No results'; return; }
  $count.textContent = (activeIdx + 1) + '/' + hits.length;
}

/* ── Init ─────────────────────────────────────────────────── */

export function initFileSearch() {
  if (!$bar) return;

  let timer = null;
  $input.addEventListener('input', () => {
    clearTimeout(timer);
    timer = setTimeout(() => runSearch($input.value), 150);
  });

  $input.addEventListener('keydown', e => {
    if (e.key === 'Enter') {
      e.preventDefault();
      e.stopPropagation();
      navigate(e.shiftKey ? -1 : 1);
    } else if (e.key === 'Escape') {
      e.preventDefault();
      e.stopPropagation();
      closeFileSearch();
    }
  });

  $prev.addEventListener('click', () => navigate(-1));
  $next.addEventListener('click', () => navigate(1));
  $close.addEventListener('click', closeFileSearch);

  // Close on tab switch (viewer content is replaced, highlights are gone).
  document.addEventListener('jolt:tab-activated', () => {
    if (isOpen) closeFileSearch();
  });
}