import { setFocusReturn, restoreFocus } from './focus-manager.js';

const $panel  = document.getElementById('inspector-panel');
const $header = document.getElementById('inspector-title');
const $body   = document.getElementById('inspector-body');

function esc(s) { const d = document.createElement('div'); d.textContent = s; return d.innerHTML; }

export function openInspector(title) {
  $header.textContent = title;
  $body.innerHTML = '<div class="loading">Loading…</div>';
  $panel.removeAttribute('inert');
  $panel.setAttribute('aria-hidden', 'false');
  $panel.classList.add('open');
  document.documentElement.style.setProperty('--inspector-width', '420px');
  const firstFocusable = $panel.querySelector('input, select, textarea, button, [tabindex]:not([tabindex="-1"])');
  if (firstFocusable) firstFocusable.focus();
}

export function closeInspector() {
  $panel.classList.remove('open');
  $panel.setAttribute('aria-hidden', 'true');
  $panel.setAttribute('inert', '');
  document.documentElement.style.setProperty('--inspector-width', '0px');
  restoreFocus();
}

/* ── Go-to-Definition ─────────────────────────── */

export async function showDefinition(symbol) {
  openInspector('Definition: ' + symbol);
  try {
    const res = await fetch('/api/definition?symbol=' + encodeURIComponent(symbol));
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const d = await res.json();

    let html = '<div class="insp-section">';
    html += '<div class="insp-row"><span class="insp-label">Symbol</span><span class="insp-val">' + esc(d.symbol) + '</span></div>';
    html += '<div class="insp-row"><span class="insp-label">Kind</span><span class="insp-val">' + esc(d.kind) + '</span></div>';
    html += '<div class="insp-row"><span class="insp-label">File</span><a class="insp-link" data-path="' + esc(d.filePath) + '" data-line="' + d.lineStart + '">' + esc(d.filePath) + ':' + d.lineStart + '</a></div>';
    if (d.superClass) html += '<div class="insp-row"><span class="insp-label">Extends</span><span class="insp-val">' + esc(d.superClass) + '</span></div>';
    html += '</div>';

    if (d.members && d.members.length > 0) {
      html += '<div class="insp-section"><h4>Members</h4><div class="insp-member-list">';
      for (const m of d.members) {
        html += '<div class="insp-member" data-path="' + esc(d.filePath) + '" data-line="' + m.lineStart + '">';
        html += '<span class="insp-kind ' + esc(m.kind) + '">' + esc(m.kind) + '</span>';
        html += '<span class="insp-name">' + esc(m.name) + '</span>';
        if (m.signature) html += '<span class="insp-sig muted">' + esc(m.signature) + '</span>';
        if (m.type) html += '<span class="insp-sig muted">' + esc(m.type) + '</span>';
        html += '</div>';
      }
      html += '</div></div>';
    }

    $body.innerHTML = html;
    wireInspectorLinks();
  } catch (err) { $body.innerHTML = '<div class="empty-state"><span>' + esc(err.message) + '</span></div>'; }
}

/* ── Find References ──────────────────────────── */

export async function showReferences(symbol) {
  openInspector('References: ' + symbol);
  try {
    const res = await fetch('/api/references?symbol=' + encodeURIComponent(symbol));
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const refs = await res.json();

    if (!refs || refs.length === 0) { $body.innerHTML = '<div class="empty-state"><span>No references found</span></div>'; return; }

    let html = '<div class="insp-section"><h4>' + refs.length + ' reference(s)</h4><div class="insp-member-list">';
    for (const r of refs) {
      html += '<div class="insp-member" data-path="' + esc(r.filePath) + '" data-line="' + r.line + '">';
      html += '<span class="insp-file">' + esc(r.filePath) + '</span>';
      html += '<span class="insp-line">:' + r.line + '</span>';
      html += '</div>';
    }
    html += '</div></div>';

    $body.innerHTML = html;
    wireInspectorLinks();
  } catch (err) { $body.innerHTML = '<div class="empty-state"><span>' + esc(err.message) + '</span></div>'; }
}

/* ── Class Hierarchy ──────────────────────────── */

export async function showHierarchy(cls) {
  openInspector('Hierarchy: ' + cls);
  try {
    const res = await fetch('/api/hierarchy?class=' + encodeURIComponent(cls));
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const d = await res.json();

    let html = '';

    if (d.superClasses && d.superClasses.length > 0) {
      html += '<div class="insp-section"><h4>Super Classes</h4><div class="insp-tree">';
      for (const sc of d.superClasses) {
        html += '<div class="insp-tree-item">' + esc(sc) + '</div>';
      }
      html += '</div></div>';
    }

    if (d.interfaces && d.interfaces.length > 0) {
      html += '<div class="insp-section"><h4>Interfaces</h4><div class="insp-tree">';
      for (const iface of d.interfaces) {
        html += '<div class="insp-tree-item">' + esc(iface) + '</div>';
      }
      html += '</div></div>';
    }

    if (d.subTypes && d.subTypes.length > 0) {
      html += '<div class="insp-section"><h4>Sub Types (' + d.subTypes.length + ')</h4><div class="insp-tree">';
      for (const st of d.subTypes) {
        html += '<div class="insp-tree-item">' + esc(st) + '</div>';
      }
      html += '</div></div>';
    }

    if (!html) html = '<div class="empty-state"><span>No hierarchy info</span></div>';
    $body.innerHTML = html;
  } catch (err) { $body.innerHTML = '<div class="empty-state"><span>' + esc(err.message) + '</span></div>'; }
}

/* ── Call Graph (flat table, legacy) ──────────── */

export async function showCallGraph(method, depth) {
  openInspector('Call Graph: ' + method);
  try {
    const qs = new URLSearchParams({ method });
    if (depth) qs.set('depth', String(depth));

    const res = await fetch('/api/call-graph?' + qs.toString());
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const d = await res.json();

    if (!d.edges || d.edges.length === 0) { $body.innerHTML = '<div class="empty-state"><span>No call edges found</span></div>'; return; }

    let html = '<div class="insp-section"><h4>' + d.edgeCount + ' edge(s), depth ' + d.depth + '</h4><table class="insp-table"><thead><tr><th>Caller</th><th>Callee</th><th>Line</th></tr></thead><tbody>';
    for (const e of d.edges) {
      html += '<tr><td>' + esc(e.caller) + '</td><td>' + esc(e.callee) + (e.receiver ? ' <span class="muted">(' + esc(e.receiver) + ')</span>' : '') + '</td><td>' + e.line + '</td></tr>';
    }
    html += '</tbody></table></div>';

    $body.innerHTML = html;
  } catch (err) { $body.innerHTML = '<div class="empty-state"><span>' + esc(err.message) + '</span></div>'; }
}

/* ── Call Hierarchy (tree view) ───────────────── */

export async function showCallHierarchy(methodFqn, depth) {
  openInspector('Call Hierarchy: ' + shortName(methodFqn));
  $body.innerHTML = '<div class="loading">Loading…</div>';

  try {
    const qs = new URLSearchParams({ method: methodFqn });
    if (depth) qs.set('depth', String(depth));

    const res = await fetch('/api/call-hierarchy?' + qs.toString());
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const d = await res.json();

    let html = '';

    // ── Callers section ──
    if (d.callers && d.callers.length > 0) {
      html += '<div class="ch-section">';
      html += '<div class="ch-section-header" data-toggle="callers">';
      html += '<span class="ch-arrow">&#x25BC;</span>';
      html += '<span class="ch-section-title">Callers (' + d.callers.length + ')</span>';
      html += '</div>';
      html += '<div class="ch-section-body" id="ch-callers">';
      for (const c of d.callers) {
        html += chNode(c, 'caller');
      }
      html += '</div></div>';
    }

    // ── Root node ──
    html += '<div class="ch-root">';
    html += '<span class="ch-root-icon">&#x25A0;</span>';
    html += '<span class="ch-root-name">' + esc(shortName(d.method)) + '</span>';
    if (d.root && d.root.signature) {
      html += '<span class="ch-root-sig muted">' + esc(d.root.signature) + '</span>';
    }
    if (d.root && d.root.filePath) {
      html += '<a class="ch-link" data-path="' + esc(d.root.filePath) + '" data-line="' + (d.root.line || 0) + '">' + esc(d.root.filePath.split('/').pop()) + ':' + (d.root.line || '?') + '</a>';
    }
    html += '</div>';

    // ── Callees section ──
    if (d.callees && d.callees.length > 0) {
      html += '<div class="ch-section">';
      html += '<div class="ch-section-header" data-toggle="callees">';
      html += '<span class="ch-arrow">&#x25BC;</span>';
      html += '<span class="ch-section-title">Callees (' + d.callees.length + ')</span>';
      html += '</div>';
      html += '<div class="ch-section-body" id="ch-callees">';
      for (const c of d.callees) {
        html += chNode(c, 'callee');
      }
      html += '</div></div>';
    }

    if (!d.callers?.length && !d.callees?.length) {
      html = '<div class="empty-state"><span>No call edges found for this method</span></div>';
    }

    $body.innerHTML = html;

    // Wire up section toggles
    $body.querySelectorAll('.ch-section-header').forEach(h => {
      h.addEventListener('click', () => {
        const body = h.nextElementSibling;
        const arrow = h.querySelector('.ch-arrow');
        if (body.style.display === 'none') {
          body.style.display = '';
          arrow.textContent = '\u25BC';
        } else {
          body.style.display = 'none';
          arrow.textContent = '\u25B6';
        }
      });
    });

    // Wire up clickable nodes (navigate to file:line)
    wireInspectorLinks();

    // Wire up expand buttons for lazy depth loading
    wireChExpand();

  } catch (err) {
    $body.innerHTML = '<div class="empty-state"><span>' + esc(err.message) + '</span></div>';
  }
}

function chNode(item, direction) {
  const name = shortName(item.fqn || item.name || '?');
  const fqn = item.fqn || '';
  let html = '<div class="ch-node ch-node-' + direction + '" data-fqn="' + esc(fqn) + '" data-expanded="false">';
  html += '<button class="ch-expand-btn" title="Expand">&#x25B6;</button>';
  html += '<span class="ch-node-icon">' + (direction === 'caller' ? '\u2191' : '\u2193') + '</span>';
  html += '<span class="ch-node-name">' + esc(name) + '</span>';

  if (item.receiver) {
    html += '<span class="ch-node-receiver muted">(' + esc(item.receiver) + ')</span>';
  }

  if (item.filePath) {
    html += '<a class="ch-link" data-path="' + esc(item.filePath) + '" data-line="' + (item.line || item.callLine || 0) + '">' + esc(item.filePath.split('/').pop()) + ':' + (item.line || item.callLine || '?') + '</a>';
  }

  html += '<div class="ch-children"></div>';
  html += '</div>';
  return html;
}

async function expandChNode($node) {
  const fqn = $node.dataset.fqn;
  if (!fqn) return;

  const $children = $node.querySelector(':scope > .ch-children');
  const $btn = $node.querySelector(':scope > .ch-expand-btn');

  // Toggle: if already expanded, collapse
  if ($node.dataset.expanded === 'true') {
    $node.dataset.expanded = 'false';
    $children.innerHTML = '';
    $btn.innerHTML = '\u25B6';
    return;
  }

  // Show loading state
  $btn.innerHTML = '<span class="loading-spinner"></span>';
  $children.innerHTML = '<div class="ch-loading">Loading…</div>';

  try {
    const res = await fetch('/api/call-hierarchy?method=' + encodeURIComponent(fqn) + '&depth=1');
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const d = await res.json();

    let html = '';

    if (d.callers && d.callers.length > 0) {
      html += '<div class="ch-sub-label">Callers (' + d.callers.length + ')</div>';
      for (const c of d.callers) { html += chNode(c, 'caller'); }
    }

    if (d.callees && d.callees.length > 0) {
      html += '<div class="ch-sub-label">Callees (' + d.callees.length + ')</div>';
      for (const c of d.callees) { html += chNode(c, 'callee'); }
    }

    if (!html) html = '<div class="ch-empty">No further calls</div>';

    $children.innerHTML = html;
    $node.dataset.expanded = 'true';
    $btn.innerHTML = '\u25BC';

    // Recursively wire expand buttons in newly added children
    wireChExpand($children);
  } catch (err) {
    $children.innerHTML = '<div class="ch-empty">Failed: ' + esc(err.message) + '</div>';
    $btn.innerHTML = '\u25B6';
  }
}

function wireChExpand($scope) {
  ($scope || $body).querySelectorAll('.ch-expand-btn').forEach(btn => {
    if (btn._wired) return;
    btn._wired = true;
    btn.addEventListener('click', (e) => {
      e.stopPropagation();
      const $node = btn.closest('.ch-node');
      if ($node) expandChNode($node);
    });
  });
}

function shortName(fqn) {
  if (!fqn) return '?';
  // "com.foo.Bar#doWork" → "Bar#doWork"
  const parts = fqn.split('.');
  const cls = parts.length > 1 ? parts[parts.length - 1] : fqn;
  return cls;
}

/* ── Who Calls Me ─────────────────────────────── */

export async function showCallers(method) {
  openInspector('Callers of: ' + method);
  try {
    const res = await fetch('/api/call-graph/callers?method=' + encodeURIComponent(method));
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const d = await res.json();

    if (!d.callers || d.callers.length === 0) { $body.innerHTML = '<div class="empty-state"><span>No callers found</span></div>'; return; }

    let html = '<div class="insp-section"><h4>' + d.callers.length + ' caller(s)</h4><div class="insp-tree">';
    for (const c of d.callers) {
      html += '<div class="insp-tree-item">' + esc(c) + '</div>';
    }
    html += '</div></div>';

    $body.innerHTML = html;
  } catch (err) { $body.innerHTML = '<div class="empty-state"><span>' + esc(err.message) + '</span></div>'; }
}

/* ── JSP Parse ────────────────────────────────── */

export async function showJspParse(path) {
  openInspector('JSP: ' + path.split('/').pop());
  try {
    const res = await fetch('/api/jsp/parse?path=' + encodeURIComponent(path));
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const d = await res.json();

    let html = '';

    if (d.elements && d.elements.length > 0) {
      html += '<div class="insp-section"><h4>Elements (' + d.elements.length + ')</h4><table class="insp-table"><thead><tr><th>Type</th><th>Name</th><th>Line</th><th>Content</th></tr></thead><tbody>';
      for (const e of d.elements) {
        html += '<tr><td><span class="insp-kind JSP">' + esc(e.type) + '</span></td><td>' + esc(e.name || '') + '</td><td>' + e.line + '</td><td class="insp-sig">' + esc(e.content || '') + '</td></tr>';
      }
      html += '</tbody></table></div>';
    }

    if (d.includedFiles && d.includedFiles.length > 0) {
      html += '<div class="insp-section"><h4>Included Files</h4><div class="insp-tree">';
      for (const f of d.includedFiles) {
        html += '<div class="insp-tree-item">' + esc(f) + '</div>';
      }
      html += '</div></div>';
    }

    if (d.tagLibUris && d.tagLibUris.length > 0) {
      html += '<div class="insp-section"><h4>Tag Lib URIs</h4><div class="insp-tree">';
      for (const u of d.tagLibUris) {
        html += '<div class="insp-tree-item">' + esc(u) + '</div>';
      }
      html += '</div></div>';
    }

    if (!html) html = '<div class="empty-state"><span>No JSP elements found</span></div>';
    $body.innerHTML = html;
  } catch (err) { $body.innerHTML = '<div class="empty-state"><span>' + esc(err.message) + '</span></div>'; }
}

/* ── Spring Beans ─────────────────────────────── */

export async function showSpringBeans(path) {
  openInspector('Spring: ' + path.split('/').pop());
  try {
    const res = await fetch('/api/spring/beans?path=' + encodeURIComponent(path));
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const d = await res.json();

    let html = '';

    if (d.beans && d.beans.length > 0) {
      html += '<div class="insp-section"><h4>Beans (' + d.beans.length + ')</h4><table class="insp-table"><thead><tr><th>ID</th><th>Class</th><th>Scope</th><th>Depends On</th></tr></thead><tbody>';
      for (const b of d.beans) {
        html += '<tr><td>' + esc(b.id) + '</td><td class="insp-sig">' + esc(b.class || '') + '</td><td>' + esc(b.scope || 'singleton') + '</td><td>' + esc(b.dependsOn || '') + '</td></tr>';
      }
      html += '</tbody></table></div>';
    }

    if (d.componentScanPaths && d.componentScanPaths.length > 0) {
      html += '<div class="insp-section"><h4>Component Scan</h4><div class="insp-tree">';
      for (const p of d.componentScanPaths) {
        html += '<div class="insp-tree-item">' + esc(p) + '</div>';
      }
      html += '</div></div>';
    }

    if (d.imports && d.imports.length > 0) {
      html += '<div class="insp-section"><h4>Imports</h4><div class="insp-tree">';
      for (const i of d.imports) {
        html += '<div class="insp-tree-item">' + esc(i) + '</div>';
      }
      html += '</div></div>';
    }

    if (!html) html = '<div class="empty-state"><span>No beans found</span></div>';
    $body.innerHTML = html;
  } catch (err) { $body.innerHTML = '<div class="empty-state"><span>' + esc(err.message) + '</span></div>'; }
}

/* ── Wiring: web.xml ────────────────────────────── */

export async function showWiringWebXml() {
  openInspector('Wiring: web.xml');
  try {
    const res = await fetch('/api/wiring/webxml');
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const d = await res.json();

    if (!d.found) { $body.innerHTML = '<div class="empty-state"><span>No web.xml found in project</span></div>'; return; }

    let html = '';

    if (d.servlets && d.servlets.length > 0) {
      html += '<div class="insp-section"><h4>Servlets (' + d.servlets.length + ')</h4><table class="insp-table"><thead><tr><th>Name</th><th>Class</th><th>URL Pattern</th></tr></thead><tbody>';
      for (const s of d.servlets) {
        html += '<tr><td>' + esc(s.name) + '</td><td class="insp-sig">' + esc(s.class) + '</td><td>' + esc(s.urlPattern || '') + '</td></tr>';
      }
      html += '</tbody></table></div>';
    }

    if (d.filters && d.filters.length > 0) {
      html += '<div class="insp-section"><h4>Filters (' + d.filters.length + ')</h4><table class="insp-table"><thead><tr><th>Name</th><th>Class</th><th>URL Patterns</th></tr></thead><tbody>';
      for (const f of d.filters) {
        html += '<tr><td>' + esc(f.name) + '</td><td class="insp-sig">' + esc(f.class) + '</td><td>' + esc((f.urlPatterns || []).join(', ')) + '</td></tr>';
      }
      html += '</tbody></table></div>';
    }

    if (!html) html = '<div class="empty-state"><span>No servlets or filters found</span></div>';
    $body.innerHTML = html;
  } catch (err) { $body.innerHTML = '<div class="empty-state"><span>' + esc(err.message) + '</span></div>'; }
}

/* ── Wiring: persistence.xml ────────────────────── */

export async function showWiringPersistence() {
  openInspector('Wiring: Persistence');
  try {
    const res = await fetch('/api/wiring/persistence');
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const d = await res.json();

    if (!d.found) { $body.innerHTML = '<div class="empty-state"><span>No persistence.xml found in project</span></div>'; return; }

    let html = '';

    if (d.entities && d.entities.length > 0) {
      html += '<div class="insp-section"><h4>Entities (' + d.entities.length + ')</h4><table class="insp-table"><thead><tr><th>Entity</th><th>Table</th><th>Fields</th></tr></thead><tbody>';
      for (const e of d.entities) {
        html += '<tr><td class="insp-sig">' + esc(e.entity) + '</td><td>' + esc(e.table || '') + '</td><td>' + esc((e.fields || []).join(', ')) + '</td></tr>';
      }
      html += '</tbody></table></div>';
    }

    if (!html) html = '<div class="empty-state"><span>No entities found</span></div>';
    $body.innerHTML = html;
  } catch (err) { $body.innerHTML = '<div class="empty-state"><span>' + esc(err.message) + '</span></div>'; }
}

/* ── Wiring: Annotations ────────────────────────── */

export async function showWiringAnnotations() {
  openInspector('Wiring: Annotations');
  try {
    const res = await fetch('/api/wiring/annotations');
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const d = await res.json();

    let html = '';

    if (d.ejbs && d.ejbs.length > 0) {
      html += '<div class="insp-section"><h4>EJB Components (' + d.ejbs.length + ')</h4><table class="insp-table"><thead><tr><th>Class</th><th>Type</th><th>File</th></tr></thead><tbody>';
      for (const e of d.ejbs) {
        html += '<tr><td class="insp-sig">' + esc(e.class) + '</td><td><span class="insp-kind EJB">' + esc(e.type) + '</span></td><td>' + esc(e.file) + '</td></tr>';
      }
      html += '</tbody></table></div>';
    }

    if (d.wiring && d.wiring.length > 0) {
      html += '<div class="insp-section"><h4>DI Wiring (' + d.wiring.length + ')</h4><table class="insp-table"><thead><tr><th>From</th><th>Field</th><th>To</th></tr></thead><tbody>';
      for (const w of d.wiring) {
        html += '<tr><td class="insp-sig">' + esc(w.from) + '</td><td>' + esc(w.field) + '</td><td class="insp-sig">' + esc(w.to) + '</td></tr>';
      }
      html += '</tbody></table></div>';
    }

    if (!html) html = '<div class="empty-state"><span>No EJB or DI annotations found</span></div>';
    $body.innerHTML = html;
  } catch (err) { $body.innerHTML = '<div class="empty-state"><span>' + esc(err.message) + '</span></div>'; }
}

/* ── Wiring Graph ───────────────────────── */

export async function showWiringGraph() {
  openInspector('Wiring Graph');
  try {
    const res = await fetch('/api/wiring/graph');
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const d = await res.json();

    if (!d.edges || d.edges.length === 0) { $body.innerHTML = '<div class="empty-state"><span>No wiring edges found</span></div>'; return; }

    let html = '<div class="insp-section"><h4>' + d.nodeCount + ' nodes, ' + d.edgeCount + ' edges</h4><table class="insp-table"><thead><tr><th>From</th><th>To</th></tr></thead><tbody>';
    for (const e of d.edges) {
      html += '<tr><td class="insp-sig">' + esc(e.from) + '</td><td class="insp-sig">' + esc(e.to) + '</td></tr>';
    }
    html += '</tbody></table></div>';

    $body.innerHTML = html;
  } catch (err) { $body.innerHTML = '<div class="empty-state"><span>' + esc(err.message) + '</span></div>'; }
}

/* ── File Structure (Ctrl+F12) ────────────────── */

export async function showFileStructure(path) {
  openInspector('Structure: ' + path.split('/').pop());
  try {
    const res = await fetch('/api/file/structure?path=' + encodeURIComponent(path));
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const outline = await res.json();

    if (!outline || outline.length === 0) { $body.innerHTML = '<div class="empty-state"><span>No types found in this file</span></div>'; return; }

    let html = '';
    for (const cls of outline) {
      html += '<div class="insp-section">';
      html += '<div class="insp-member" data-path="' + esc(path) + '" data-line="' + cls.line + '">';
      html += '<span class="insp-kind ' + esc(cls.kind) + '">' + esc(cls.kind) + '</span>';
      html += '<span class="insp-name">' + esc(cls.name) + '</span>';
      html += '</div>';

      if (cls.members && cls.members.length > 0) {
        html += '<div class="insp-member-list">';
        for (const m of cls.members) {
          html += '<div class="insp-member" data-path="' + esc(path) + '" data-line="' + m.line + '">';
          html += '<span class="insp-kind ' + esc(m.kind) + '">' + esc(m.kind.charAt(0)) + '</span>';
          html += '<span class="insp-name">' + esc(m.name) + '</span>';
          html += '</div>';
        }
        html += '</div>';
      }
      html += '</div>';
    }

    $body.innerHTML = html;
    wireInspectorLinks();
  } catch (err) { $body.innerHTML = '<div class="empty-state"><span>' + esc(err.message) + '</span></div>'; }
}

/* ── Go to Implementation (Ctrl+Alt+B) ────────── */

export async function showImplementations(symbol) {
  openInspector('Implementations: ' + symbol);
  try {
    const res = await fetch('/api/hierarchy?class=' + encodeURIComponent(symbol));
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const d = await res.json();

    let html = '';

    if (d.subTypes && d.subTypes.length > 0) {
      html += '<div class="insp-section"><h4>Sub Types (' + d.subTypes.length + ')</h4><div class="insp-tree">';
      for (const st of d.subTypes) {
        html += '<div class="insp-tree-item insp-link" data-symbol="' + esc(st) + '">' + esc(st) + '</div>';
      }
      html += '</div></div>';
    }

    if (!html) html = '<div class="empty-state"><span>No implementations found</span></div>';
    $body.innerHTML = html;

    // Wire sub-type clicks to show definition
    $body.querySelectorAll('[data-symbol]').forEach(el => {
      el.addEventListener('click', () => showDefinition(el.dataset.symbol));
    });
  } catch (err) { $body.innerHTML = '<div class="empty-state"><span>' + esc(err.message) + '</span></div>'; }
}

/* ── Super Method (Ctrl+U) ────────────────────── */

export async function showSuperMethod(symbol, methodName) {
  openInspector('Super: ' + methodName);
  try {
    const res = await fetch('/api/hierarchy?class=' + encodeURIComponent(symbol));
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const d = await res.json();

    if (!d.superClasses || d.superClasses.length === 0) {
      $body.innerHTML = '<div class="empty-state"><span>No super class found</span></div>'; return;
    }

    const superFqn = d.superClasses[0];
    const superSymbol = superFqn + '#' + methodName;

    const defRes = await fetch('/api/definition?symbol=' + encodeURIComponent(superSymbol));
    if (!defRes.ok) { $body.innerHTML = '<div class="empty-state"><span>Method not found in ' + esc(superFqn) + '</span></div>'; return; }

    const def = await defRes.json();

    let html = '<div class="insp-section">';
    html += '<div class="insp-row"><span class="insp-label">Super</span><span class="insp-val">' + esc(superFqn) + '</span></div>';
    html += '<div class="insp-row"><span class="insp-label">Method</span><a class="insp-link" data-path="' + esc(def.filePath) + '" data-line="' + def.lineStart + '">' + esc(def.filePath) + ':' + def.lineStart + '</a></div>';
    html += '</div>';

    $body.innerHTML = html;
    wireInspectorLinks();
  } catch (err) { $body.innerHTML = '<div class="empty-state"><span>' + esc(err.message) + '</span></div>'; }
}

/* ── Shared: wire click-to-open-file links ────── */

function wireInspectorLinks() {
  $body.querySelectorAll('[data-path]').forEach(el => {
    el.addEventListener('click', () => {
      const line = parseInt(el.dataset.line, 10) || 0;
      import('./file-viewer.js').then(m => m.openAtLine(el.dataset.path, line));
      closeInspector();
    });
  });
}

export function initInspector() {
  document.getElementById('inspector-close').addEventListener('click', closeInspector);
}
