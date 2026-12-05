'use strict';

// ---------- helpers ----------
const $ = (sel) => document.querySelector(sel);
const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
const num = (v) => (v === null || v === undefined || v === '' ? null : Number(v));
const fmtInt = (v) => (num(v) === null ? '-' : Math.round(num(v)).toLocaleString('en-US'));
const fmtPct = (v) => (num(v) === null ? '-' : `${num(v).toFixed(1)}%`);
const fmtUsd = (v) => (num(v) === null ? '-' : `$${num(v).toFixed(num(v) < 1 ? 3 : 2)}`);
const fmtMs = (v) => (num(v) === null ? '-' : num(v) >= 1000 ? `${(num(v) / 1000).toFixed(1)} s` : `${Math.round(num(v))} ms`);

async function api(path, options = {}) {
  const res = await fetch(path, { headers: { 'Content-Type': 'application/json' }, ...options });
  const body = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(body.error || `${res.status} ${res.statusText}`);
  return body;
}

// Fixed colour per variant: sorted variant names take the categorical slots in order, never cycled.
const SLOT_VARS = ['--series-1', '--series-2', '--series-3'];
const variantColor = (variant, all) => {
  const i = [...all].sort().indexOf(variant);
  return i >= 0 && i < SLOT_VARS.length ? `var(${SLOT_VARS[i]})` : 'var(--text-secondary)';
};

const VARIANT_INFO = {
  none: 'Remembers only the current session',
  full: 'Sends every earlier session with each request',
  smart: 'Current session plus the top-k facts extracted after each session',
  'cc-mem': 'Claude Code with CLAUDE.md and auto-memory',
  'cc-nomem': 'Claude Code with memory switched off',
};

// Tiny, escaping Markdown renderer for answers: fences, headings, bullets, inline code and bold.
function md(text) {
  const parts = String(text ?? '').split(/```[^\n]*\n?/);
  return parts.map((part, i) => {
    if (i % 2 === 1) return `<pre><code>${esc(part.replace(/\n$/, ''))}</code></pre>`;
    const inline = (s) => esc(s).replace(/`([^`]+)`/g, '<code>$1</code>').replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>');
    const out = [];
    let list = [];
    const flush = () => { if (list.length) { out.push(`<ul>${list.join('')}</ul>`); list = []; } };
    for (const line of part.split('\n')) {
      const t = line.trim();
      if (!t) { flush(); continue; }
      const bullet = t.match(/^[-*]\s+(.*)/);
      if (bullet) { list.push(`<li>${inline(bullet[1])}</li>`); continue; }
      flush();
      const h = t.match(/^#{1,6}\s+(.*)/);
      out.push(h ? `<h4>${inline(h[1])}</h4>` : `<p>${inline(t)}</p>`);
    }
    flush();
    return out.join('');
  }).join('');
}

const tooltip = $('#tooltip');
function showTip(html, x, y) {
  tooltip.innerHTML = html;
  tooltip.hidden = false;
  const r = tooltip.getBoundingClientRect();
  const left = Math.min(x + 14, window.innerWidth - r.width - 8);
  const top = y - r.height - 12 < 8 ? y + 16 : y - r.height - 12;
  tooltip.style.left = `${left}px`;
  tooltip.style.top = `${top}px`;
}
const hideTip = () => { tooltip.hidden = true; };

// ---------- state ----------
const state = { runs: [], runId: null, data: null, variants: [], selectedTurn: null };

// ---------- tabs ----------
const TABS = ['results', 'turns', 'chat'];
function selectTab(name) {
  for (const t of TABS) {
    $(`#tab-${t}`).setAttribute('aria-selected', String(t === name));
    $(`#view-${t}`).hidden = t !== name;
  }
  $('.run-pick').style.visibility = name === 'chat' ? 'hidden' : 'visible';
  history.replaceState(null, '', `#${name}`);
  if (name === 'results' && state.data) renderTokenChart();
}
TABS.forEach((t) => $(`#tab-${t}`).addEventListener('click', () => selectTab(t)));
$('.tabs').addEventListener('keydown', (e) => {
  if (e.key !== 'ArrowRight' && e.key !== 'ArrowLeft') return;
  const i = TABS.findIndex((t) => $(`#tab-${t}`).getAttribute('aria-selected') === 'true');
  const next = TABS[(i + (e.key === 'ArrowRight' ? 1 : TABS.length - 1)) % TABS.length];
  selectTab(next);
  $(`#tab-${next}`).focus();
});

// ---------- runs ----------
async function loadRuns() {
  try {
    state.runs = await api('/api/runs');
  } catch (e) {
    $('#verdict').textContent = `Can't read results: ${e.message}. Check that Postgres is running and DB_URL points at it.`;
    return;
  }
  const sel = $('#run');
  if (!state.runs.length) {
    sel.innerHTML = '<option>No runs yet</option>';
    $('#verdict').textContent = 'No benchmark runs in this database yet. Run the benchmark (make bench, or the mock run in the README), then reload.';
    return;
  }
  sel.innerHTML = state.runs.map((r) =>
    `<option value="${esc(r.run_id)}">${esc(r.run_id)}  (${esc(r.variants.replaceAll(',', ', '))}; ${r.scored} turns${r.config_hash ? `; settings ${esc(r.config_hash)}` : ''})</option>`).join('');
  const fromHash = new URLSearchParams(location.search).get('run');
  const preferred = state.runs.find((r) => r.run_id === fromHash)
    || state.runs.find((r) => !/mock/i.test(r.run_id) && r.scored > 0)
    || state.runs[0];
  sel.value = preferred.run_id;
  await loadRun(preferred.run_id);
}
$('#run').addEventListener('change', (e) => loadRun(e.target.value));

async function loadRun(runId) {
  state.runId = runId;
  state.data = await api(`/api/runs/${encodeURIComponent(runId)}`);
  state.variants = state.data.summary.map((r) => r.variant);
  state.selectedTurn = null;
  const scenarios = [...new Set(state.data.tokens.map((t) => t.scenario))].sort();
  $('#token-scenario').innerHTML = ['<option value="">All scenarios (average)</option>',
    ...scenarios.map((s) => `<option value="${esc(s)}">${esc(s)}</option>`)].join('');
  $('#turn-scenario').innerHTML = scenarios.map((s) => `<option value="${esc(s)}">${esc(s)}</option>`).join('');
  const reps = [...new Set(state.data.events.map((e) => e.repetition))].sort((a, b) => a - b);
  $('#turn-rep').innerHTML = reps.map((r) => `<option value="${r}">Repetition ${r}</option>`).join('');
  renderVerdict();
  renderTokenChart();
  renderScorecard();
  renderCategories();
  renderFailures();
  renderSettings();
  renderTurns();
}

// ---------- results: categories ----------
const CATEGORY_ORDER = ['control', 'baseline', 'recall', 'combine', 'update', 'history', 'procedural', 'abstention', 'uncategorized'];
const CATEGORY_INFO = {
  control: 'Said moments earlier in the same session',
  baseline: 'A task that needs no memory',
  recall: 'One fact from an earlier session',
  combine: 'Facts from several sessions together',
  update: 'A fact that changed; the new value is needed',
  history: 'The value before a change',
  procedural: 'Apply a rule or convention while doing a task',
  abstention: 'Never told; must say so instead of inventing',
  uncategorized: 'Runs from before categories were recorded',
};
function renderCategories() {
  const rows = state.data.categories || [];
  if (!rows.length) { $('#categories').innerHTML = '<p class="empty">No scored turns.</p>'; return; }
  const cats = [...new Set(rows.map((r) => r.category))].sort((a, b) => CATEGORY_ORDER.indexOf(a) - CATEGORY_ORDER.indexOf(b));
  const cell = (cat, v) => rows.find((r) => r.category === cat && r.variant === v);
  $('#categories').innerHTML = `<table><thead><tr><th>Category</th>${state.variants.map((v) => `<th><i class="swatch" style="background:${variantColor(v, state.variants)}"></i> ${esc(v)}</th>`).join('')}</tr></thead>
    <tbody>${cats.map((cat) => `<tr><td><strong>${esc(cat)}</strong><div class="spread">${esc(CATEGORY_INFO[cat] || '')}</div></td>${state.variants.map((v) => {
      const c = cell(cat, v);
      if (!c || !num(c.judged)) return '<td class="muted">-</td>';
      const pct = (100 * num(c.passed)) / num(c.judged);
      return `<td><span class="cat-cell"><span class="meter"><span class="track"><span class="fill" style="width:${pct}%;background:${variantColor(v, state.variants)}"></span></span>${fmtPct(pct)}</span><span class="n">${c.passed} of ${c.judged}</span></span></td>`;
    }).join('')}</tr>`).join('')}</tbody></table>`;
}

// ---------- results: run settings ----------
function renderSettings() {
  const s = state.data.settings;
  if (!s) {
    $('#settings-sub').textContent = 'Not recorded for this run (it predates saved settings).';
    $('#settings').innerHTML = '';
    return;
  }
  const same = state.runs.filter((r) => r.config_hash === s.config_hash && r.run_id !== state.runId).map((r) => r.run_id);
  $('#settings-sub').textContent = `Settings ${s.config_hash}. ${same.length ? `Same settings as ${same.join(', ')}.` : 'No other run has exactly these settings.'}`;
  let pretty = s.config;
  try { pretty = JSON.stringify(JSON.parse(s.config), null, 2); } catch (e) { /* keep raw */ }
  $('#settings').innerHTML = `<dl>
      <dt>Settings hash</dt><dd>${esc(s.config_hash)}</dd>
      <dt>Code version</dt><dd>${esc(s.git_sha || 'unknown')}</dd>
      <dt>Scenario files</dt><dd>${esc(s.scenarios_sha256)}</dd>
      <dt>Judge prompt</dt><dd>${esc(s.judge_prompt_sha256)}</dd>
    </dl><pre>${esc(pretty)}</pre>`;
}

// ---------- results: verdict ----------
function lastSessionTokens() {
  const series = tokenSeries('');
  const out = {};
  for (const [v, pts] of Object.entries(series)) if (pts.length) out[v] = pts[pts.length - 1];
  return out;
}

function renderVerdict() {
  const rows = state.data.summary.filter((r) => num(r.scored_turns) > 0);
  if (!rows.length) { $('#verdict').textContent = 'This run has no scored turns yet.'; return; }
  const last = lastSessionTokens();
  const parts = rows.map((r) => {
    const tok = last[r.variant] ? `, ${fmtInt(last[r.variant].y)} input tokens per request by session ${last[r.variant].x}` : '';
    return `<strong>${esc(r.variant)}</strong> passed ${fmtPct(r.pass_pct)} of ${r.scored_turns} scored turns for ${fmtUsd(r.cost_usd)}${tok}`;
  });
  const reps = Math.max(...rows.map((r) => num(r.reps) || 1));
  const noise = reps < 2 ? ' One repetition only, so small gaps between variants may be noise.' : '';
  $('#verdict').innerHTML = `In run ${esc(state.runId)}: ${parts.join('; ')}.${noise}`;
}

// ---------- results: token chart ----------
function tokenSeries(scenario) {
  const bySession = {};
  for (const t of state.data.tokens) {
    if (scenario && t.scenario !== scenario) continue;
    const key = `${t.variant}|${t.session_idx}`;
    (bySession[key] ||= []).push(num(t.avg_input_tokens));
  }
  const series = {};
  for (const v of state.variants) series[v] = [];
  for (const [key, vals] of Object.entries(bySession)) {
    const [v, s] = key.split('|');
    if (!series[v]) series[v] = [];
    series[v].push({ x: Number(s), y: vals.reduce((a, b) => a + b, 0) / vals.length });
  }
  for (const v of Object.keys(series)) series[v].sort((a, b) => a.x - b.x);
  return series;
}

function niceMax(v) {
  if (v <= 0) return 10;
  const p = 10 ** Math.floor(Math.log10(v));
  return [1, 2, 2.5, 5, 10].map((m) => m * p).find((m) => m >= v);
}

function renderTokenChart() {
  const el = $('#token-chart');
  const series = tokenSeries($('#token-scenario').value);
  const variants = Object.keys(series).filter((v) => series[v].length);
  const W = el.clientWidth || 900, H = el.clientHeight || 340;
  const m = { l: 56, r: 92, t: 12, b: 36 };
  const xs = [...new Set(variants.flatMap((v) => series[v].map((p) => p.x)))].sort((a, b) => a - b);
  if (!xs.length) { el.innerHTML = '<p class="empty">No chat rows in this run.</p>'; return; }
  const yMax = niceMax(Math.max(...variants.flatMap((v) => series[v].map((p) => p.y))) * 1.05);
  const xMin = xs[0], xMax = xs[xs.length - 1];
  const X = (x) => m.l + (xMax === xMin ? (W - m.l - m.r) / 2 : ((x - xMin) / (xMax - xMin)) * (W - m.l - m.r));
  const Y = (y) => H - m.b - (y / yMax) * (H - m.t - m.b);
  const ticks = [0, 0.25, 0.5, 0.75, 1].map((f) => f * yMax);

  // direct end labels, nudged apart so they never overlap
  const ends = variants.map((v) => ({ v, y: Y(series[v][series[v].length - 1].y) })).sort((a, b) => a.y - b.y);
  for (let i = 1; i < ends.length; i++) if (ends[i].y - ends[i - 1].y < 15) ends[i].y = ends[i - 1].y + 15;

  el.innerHTML = `<svg viewBox="0 0 ${W} ${H}" preserveAspectRatio="none">
    <g class="grid">${ticks.map((t) => `<line x1="${m.l}" x2="${W - m.r}" y1="${Y(t)}" y2="${Y(t)}"/>`).join('')}</g>
    <g class="axis">
      ${ticks.map((t) => `<text x="${m.l - 8}" y="${Y(t) + 4}" text-anchor="end">${fmtInt(t)}</text>`).join('')}
      ${xs.map((x) => `<text x="${X(x)}" y="${H - m.b + 18}" text-anchor="middle">${x}</text>`).join('')}
    </g>
    <text class="axis-title" x="${m.l}" y="${H - 2}">Session</text>
    <line class="crosshair" id="crosshair" y1="${m.t}" y2="${H - m.b}" visibility="hidden"/>
    ${variants.map((v) => `<g class="series" style="--c:${variantColor(v, state.variants)}">
        <path d="${series[v].map((p, i) => `${i ? 'L' : 'M'}${X(p.x)},${Y(p.y)}`).join(' ')}" stroke="${variantColor(v, state.variants)}"/>
        ${series[v].map((p) => `<circle cx="${X(p.x)}" cy="${Y(p.y)}" r="4" fill="${variantColor(v, state.variants)}"/>`).join('')}
      </g>`).join('')}
    ${ends.map((e) => `<text class="end-label" x="${W - m.r + 10}" y="${e.y + 4}">${esc(e.v)}</text>`).join('')}
    <rect id="hover-zone" x="${m.l}" y="${m.t}" width="${W - m.l - m.r}" height="${H - m.t - m.b}" fill="transparent"/>
  </svg>`;

  $('#token-legend').innerHTML = variants.map((v) =>
    `<span><i class="swatch line" style="background:${variantColor(v, state.variants)}"></i>${esc(v)}: ${esc(VARIANT_INFO[v] || '')}</span>`).join('');

  const zone = el.querySelector('#hover-zone');
  const cross = el.querySelector('#crosshair');
  zone.addEventListener('mousemove', (ev) => {
    const box = el.getBoundingClientRect();
    const px = ((ev.clientX - box.left) / box.width) * W;
    const x = xs.reduce((best, cur) => (Math.abs(X(cur) - px) < Math.abs(X(best) - px) ? cur : best), xs[0]);
    cross.setAttribute('x1', X(x)); cross.setAttribute('x2', X(x)); cross.setAttribute('visibility', 'visible');
    const rows = variants.map((v) => ({ v, p: series[v].find((p) => p.x === x) })).filter((r) => r.p).sort((a, b) => b.p.y - a.p.y);
    showTip(`<div class="tt-title">Session ${x}</div>${rows.map((r) =>
      `<div class="tt-row"><span><i class="swatch" style="background:${variantColor(r.v, state.variants)}"></i>${esc(r.v)}</span><span>${fmtInt(r.p.y)}</span></div>`).join('')}`,
    ev.clientX, ev.clientY);
  });
  zone.addEventListener('mouseleave', () => { cross.setAttribute('visibility', 'hidden'); hideTip(); });

  // table view of the same numbers
  $('#token-table').innerHTML = `<table><thead><tr><th>Session</th>${variants.map((v) => `<th>${esc(v)}</th>`).join('')}</tr></thead>
    <tbody>${xs.map((x) => `<tr><td>${x}</td>${variants.map((v) => `<td>${fmtInt(series[v].find((p) => p.x === x)?.y)}</td>`).join('')}</tr>`).join('')}</tbody></table>`;
}
$('#token-scenario').addEventListener('change', renderTokenChart);
$('#token-table-toggle').addEventListener('click', (e) => {
  const on = e.currentTarget.getAttribute('aria-pressed') !== 'true';
  e.currentTarget.setAttribute('aria-pressed', String(on));
  e.currentTarget.textContent = on ? 'Hide table' : 'Show table';
  $('#token-table').hidden = !on;
});
let resizeTimer;
window.addEventListener('resize', () => { clearTimeout(resizeTimer); resizeTimer = setTimeout(() => state.data && renderTokenChart(), 120); });

// ---------- results: scorecard ----------
function renderScorecard() {
  const rows = state.data.summary;
  const hasTurns = rows.some((r) => num(r.avg_turns) !== null);
  const hasVerify = rows.some((r) => num(r.verify_checks) > 0);
  const reps = Math.max(1, ...rows.map((r) => num(r.reps) || 1));
  $('#score-sub').textContent = `${reps} repetition${reps > 1 ? 's' : ''}. The range under pass rate is the lowest and highest repetition.`;
  const meter = (v, color) => `<span class="meter"><span class="track"><span class="fill" style="width:${Math.max(0, Math.min(100, num(v) || 0))}%;background:${color}"></span></span>${fmtPct(v)}</span>`;
  $('#scorecard').innerHTML = `<table>
    <thead><tr><th>Variant</th><th>Pass rate</th><th>Context complete</th><th>Asked for known info</th><th>Write checks</th>${hasVerify ? '<th>Change requests verified</th>' : ''}
      <th>Answer tokens in / out</th><th>Memory upkeep tokens</th><th>Cost</th><th>Avg latency</th>${hasTurns ? '<th>Round trips</th>' : ''}</tr></thead>
    <tbody>${rows.map((r) => {
      const c = variantColor(r.variant, state.variants);
      const spread = num(r.reps) > 1 ? `<div class="spread">${fmtPct(r.min_pct)} to ${fmtPct(r.max_pct)}</div>` : '';
      const wc = num(r.write_checks) > 0 ? `${r.write_pass} of ${r.write_checks}` : '<span class="muted">no store</span>';
      return `<tr>
        <td class="variant"><i class="swatch" style="background:${c}"></i>${esc(r.variant)}</td>
        <td>${meter(r.pass_pct, c)}${spread}</td>
        <td>${r.ctx_pct === null ? '<span class="muted">not measured</span>' : fmtPct(r.ctx_pct)}</td>
        <td>${fmtInt(r.asked_known)}</td>
        <td>${wc}</td>
        ${hasVerify ? `<td>${num(r.verify_checks) > 0 ? `${r.verify_pass} of ${r.verify_checks}` : '-'}</td>` : ''}
        <td>${fmtInt(r.chat_in)} / ${fmtInt(r.chat_out)}</td>
        <td>${fmtInt(r.memory_tokens)}</td>
        <td>${fmtUsd(r.cost_usd)}</td>
        <td>${fmtMs(r.avg_latency_ms)}</td>
        ${hasTurns ? `<td>${r.avg_turns ?? '-'}</td>` : ''}
      </tr>`;
    }).join('')}</tbody></table>`;
}

// ---------- results: failure breakdown ----------
const CAUSES = [
  { key: 'never', label: 'Never stored', color: 'var(--cause-1)' },
  { key: 'notRetrieved', label: 'Not retrieved', color: 'var(--cause-2)' },
  { key: 'missing', label: 'Missing from context', color: 'var(--cause-3)' },
  { key: 'stale', label: 'Stale value too', color: 'var(--cause-4)', ink: '#14202e' },
  { key: 'answer', label: 'Answer wrong', color: 'var(--cause-5)', ink: '#14202e' },
  { key: 'unclassified', label: 'Failed, not classified', cls: 'unclassified' },
];

function renderFailures() {
  const rows = state.data.summary.filter((r) => num(r.scored_turns) > 0);
  const maxScored = Math.max(...rows.map((r) => num(r.scored_turns)));
  const used = new Set();
  $('#failures').innerHTML = rows.map((r) => {
    const memFail = num(r.mem_fail) || 0;
    const counts = {
      never: num(r.write_fail) || 0,
      notRetrieved: num(r.read_fail) || 0,
      missing: memFail - (num(r.write_fail) || 0) - (num(r.read_fail) || 0),
      stale: num(r.stale_fail) || 0,
      answer: (num(r.ans_fail) || 0) + (num(r.abstain_fail) || 0),
      unclassified: num(r.unclassified_fail) || 0,
    };
    const passed = num(r.passed_turns) || 0;
    const segs = CAUSES.filter((c) => counts[c.key] > 0).map((c) => {
      used.add(c.key);
      const look = c.cls ? `class="seg ${c.cls}" style="flex:${counts[c.key]}"` : `class="seg" style="flex:${counts[c.key]};background:${c.color};color:${c.ink || '#ffffff'}"`;
      return `<div ${look} data-tip="${esc(c.label)}: ${counts[c.key]} turn${counts[c.key] > 1 ? 's' : ''}">${counts[c.key]}</div>`;
    });
    if (passed) segs.push(`<div class="seg passed" style="flex:${passed}" data-tip="Passed: ${passed} turns">${passed}</div>`);
    const errors = num(r.judge_errors) || 0;
    const rest = maxScored - passed - Object.values(counts).reduce((a, b) => a + b, 0);
    return `<div class="fail-row">
      <div class="name"><i class="swatch" style="background:${variantColor(r.variant, state.variants)}"></i>${esc(r.variant)}</div>
      <div class="stack">${segs.join('')}${rest > 0 ? `<div style="flex:${rest}"></div>` : ''}</div>
      <div class="total">${r.scored_turns} turns${errors ? `, ${errors} unjudged` : ''}</div>
    </div>`;
  }).join('');
  $('#failure-legend').innerHTML = [...CAUSES.filter((c) => used.has(c.key)), { label: 'Passed', color: 'var(--neutral-fill)' }]
    .map((c) => `<span><i class="swatch ${c.cls || ''}" style="${c.color ? `background:${c.color}` : ''}"></i>${c.label}</span>`).join('')
    + (used.has('unclassified') ? '<p class="note">Some failed turns list no memory facts (runs from before completeness scoring, or change requests that need no memory), so they can\'t be split by cause.</p>' : '');
  $('#failures').querySelectorAll('[data-tip]').forEach((seg) => {
    seg.addEventListener('mousemove', (ev) => showTip(esc(seg.dataset.tip), ev.clientX, ev.clientY));
    seg.addEventListener('mouseleave', hideTip);
  });
}

// ---------- turns ----------
const turnKey = (e) => `${e.scenario}|${e.repetition}|${e.session_idx}|${e.turn_idx}`;

function verdictChip(e) {
  if (!e) return '<span class="muted">-</span>';
  if (e.passed === true) return '<span class="verdict-chip pass">&#10003; Pass</span>';
  if (e.passed === false) return '<span class="verdict-chip fail">&#10007; Fail</span>';
  return '<span class="verdict-chip unknown">? Unjudged</span>';
}
const ctxLabel = (c) => ({ COMPLETE: 'all facts', CONFLICTED: 'facts + stale', PARTIAL: 'some missing', INSUFFICIENT: 'facts missing' }[c] || '');
function retrievedList(json) {
  if (!json) return '';
  let list = [];
  try { list = JSON.parse(json); } catch (e) { return ''; }
  if (!list.length) return '<p class="facts-line">Retrieved facts: none</p>';
  return `<details class="facts-line"><summary>Retrieved facts (${list.length})</summary><ul>${list.map((f) => `<li>${esc(f)}</li>`).join('')}</ul></details>`;
}
const ctxLong = (c) => ({ COMPLETE: 'all needed facts in context', CONFLICTED: 'all facts, plus a stale value', PARTIAL: 'some needed facts missing', INSUFFICIENT: 'needed facts missing' }[c] || '');

function renderTurns() {
  const scenario = $('#turn-scenario').value;
  const rep = Number($('#turn-rep').value || 1);
  const scored = state.data.events.filter((e) => e.event_type === 'chat' && e.scored && e.scenario === scenario && e.repetition === rep);
  const turns = new Map();
  for (const e of scored) {
    const k = turnKey(e);
    if (!turns.has(k)) turns.set(k, { key: k, session: e.session_id, sessionIdx: e.session_idx, q: e.question, byVariant: {} });
    turns.get(k).byVariant[e.variant] = e;
  }
  const list = [...turns.values()].sort((a, b) => a.sessionIdx - b.sessionIdx || a.key.localeCompare(b.key, undefined, { numeric: true }));
  let lastSession = null;
  const body = list.map((t) => {
    const header = t.session !== lastSession
      ? `<tr class="session-row"><td colspan="${state.variants.length + 1}">Session ${esc(t.session)}</td></tr>` : '';
    lastSession = t.session;
    return `${header}<tr class="turn" tabindex="0" data-key="${esc(t.key)}" aria-selected="${state.selectedTurn === t.key}">
      <td><span class="q" title="${esc(t.q)}">${esc(t.q)}</span></td>
      ${state.variants.map((v) => `<td>${verdictChip(t.byVariant[v])}<span class="ctx">${esc(ctxLabel(t.byVariant[v]?.context_completeness))}</span></td>`).join('')}
    </tr>`;
  }).join('');
  $('#turn-matrix').innerHTML = list.length
    ? `<table class="matrix"><thead><tr><th>Question</th>${state.variants.map((v) => `<th><i class="swatch" style="background:${variantColor(v, state.variants)}"></i> ${esc(v)}</th>`).join('')}</tr></thead><tbody>${body}</tbody></table>`
    : '<p class="empty">No scored turns for this scenario and repetition.</p>';
  $('#turn-matrix').querySelectorAll('tr.turn').forEach((row) => {
    const open = () => { state.selectedTurn = row.dataset.key; renderTurns(); renderTurnDetail(turns.get(row.dataset.key)); };
    row.addEventListener('click', open);
    row.addEventListener('keydown', (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); open(); } });
  });
  if (!state.selectedTurn) $('#turn-detail').innerHTML = '<p class="empty">Select a turn on the left.</p>';
}
$('#turn-scenario').addEventListener('change', () => { state.selectedTurn = null; renderTurns(); });
$('#turn-rep').addEventListener('change', () => { state.selectedTurn = null; renderTurns(); });

function renderTurnDetail(t) {
  if (!t) return;
  const anyE = Object.values(t.byVariant)[0];
  const memRows = state.data.events.filter((e) => e.event_type === 'memory' && e.scenario === anyE.scenario
    && e.repetition === anyE.repetition && e.session_idx < anyE.session_idx && (e.write_check || e.unindexed_files));
  const facts = (label, value) => (value ? `<p class="facts-line">${label}: ${value.split('; ').map((f) => `<code>${esc(f)}</code>`).join(' ')}</p>` : '');
  const cards = state.variants.map((v) => {
    const e = t.byVariant[v];
    if (!e) return '';
    const long = (e.answer || '').length > 900;
    const answer = `<div class="md">${md(e.answer)}</div>`;
    return `<div class="answer-card">
      <h3><i class="swatch" style="background:${variantColor(v, state.variants)}"></i>${esc(v)} ${verdictChip(e)}
        <span class="ctx">${esc(ctxLong(e.context_completeness))}${e.stored_completeness ? `; store: ${esc(e.stored_completeness.toLowerCase())}` : ''}</span></h3>
      ${e.category ? `<p class="facts-line">Category: ${esc(e.category)}</p>` : ''}
      ${facts('Missing from context', e.missing_facts)}
      ${facts('Stale value in context', e.stale_facts)}
      ${facts('Failed checks', e.failed_checks)}
      ${e.judge_reason ? `<p class="facts-line">Judge: ${esc(e.judge_reason)}</p>` : ''}
      ${e.verify_passed === null || e.verify_passed === undefined ? '' : `<details class="facts-line"><summary>Checks in the working copy: <strong>${e.verify_passed ? 'passed' : 'failed'}</strong> (${fmtMs(e.verify_ms)})</summary><div class="md"><pre><code>${esc(e.verify_output)}</code></pre></div></details>`}
      <p class="facts-line">${fmtInt(e.input_tokens)} tokens in, ${fmtInt(e.output_tokens)} out, ${fmtMs(e.latency_ms)}${e.retrieved_facts ? `, ${e.retrieved_facts} facts retrieved` : ''}</p>
      ${retrievedList(e.retrieved)}
      ${e.read_completeness ? `<p class="facts-line">Memory the agent actually read: ${esc(ctxLong(e.read_completeness))}${e.memory_files_read ? `; opened ${e.memory_files_read.split('; ').map((f) => `<code>${esc(f)}</code>`).join(' ')}` : '; opened no memory files'}</p>` : ''}
      <div class="answer">${long ? `<details><summary>Show answer</summary>${answer}</details>` : answer}</div>
    </div>`;
  }).join('');
  const writes = memRows.length ? `<div class="answer-card"><h3>Write checks before this turn</h3>${memRows.map((m) =>
    `<p class="facts-line">${esc(m.variant)}, end of session ${esc(m.session_id)}: ${m.write_check ? `<strong>${m.write_check === 'PASS' ? 'passed' : 'failed'}</strong>` : ''}${m.write_check_failures ? ` ${m.write_check_failures.split('; ').map((f) => `<code>${esc(f)}</code>`).join(' ')}` : ''}${m.unindexed_files ? ` Not in MEMORY.md, never loaded: ${m.unindexed_files.split('; ').map((f) => `<code>${esc(f)}</code>`).join(' ')}` : ''}</p>`).join('')}</div>` : '';
  $('#turn-detail').innerHTML = `<p class="detail-q">${esc(t.q)}</p>
    <p class="detail-meta">${esc(anyE.scenario)}, session ${esc(t.session)}, repetition ${anyE.repetition}</p>${cards}${writes}`;
}

// ---------- live chat ----------
const DEMO_SCRIPT = [
  { session: 1, text: "Hi, I'm Marko. I'm building Ledgerly, an invoicing service. Stack: Java 21, Spring Boot, PostgreSQL. Conventions: DTOs are records, no Lombok, money is BigDecimal with HALF_EVEN, migrations use Flyway." },
  { session: 1, text: "Quick check: what type do we use for money?" },
  { end: true },
  { session: 2, text: "Team decision today: we're dropping Flyway and switching to Liquibase with YAML changelogs." },
  { end: true },
  { session: 3, text: 'Write the database migration that creates the customer table.' },
  { session: 3, text: "What's my name, and which migration tool are we using now?" },
];
const chat = { userId: null, session: 1, agents: {}, totals: {}, busy: false, step: 0 };
const newUserId = () => `demo-${Date.now().toString(36)}`;

async function initChat() {
  chat.userId = newUserId();
  $('#chat-user').textContent = chat.userId;
  let health = {};
  try { health = await api('/api/agents'); } catch (e) { health = {}; }
  chat.agents = health;
  const variants = Object.keys(health).sort();
  $('#chat-columns').style.setProperty('--cols', Math.max(1, variants.length));
  $('#chat-columns').innerHTML = variants.length ? variants.map((v) => {
    const info = health[v] || {};
    const down = info.error;
    chat.totals[v] = { in: 0, out: 0, mem: 0 };
    const model = info.chatModel ? `${info.chatModel}${info.mode === 'SMART' ? `, top-${info.topK} facts` : ''}` : '';
    return `<section class="chat-col" style="--c:${variantColor(v, variants)}" data-variant="${esc(v)}">
      <header><h3>${esc(v)}</h3><p>${esc(VARIANT_INFO[v] || '')}${model ? `. ${esc(model)}` : ''}</p>
        <div class="totals" id="totals-${esc(v)}">${down ? '' : '0 tokens so far'}</div></header>
      <div class="chat-log" id="log-${esc(v)}">${down ? `<div class="msg error">${esc(info.error)}</div>` : ''}</div>
      ${info.mode === 'SMART' ? `<div class="facts-box" id="facts-${esc(v)}"><h4>Long-term facts</h4><ul><li>None yet. Facts are extracted when a session ends.</li></ul></div>` : ''}
    </section>`;
  }).join('') : '<p class="empty">No agents configured. Set AGENT_NONE_URL, AGENT_FULL_URL and AGENT_SMART_URL.</p>';
  renderSteps();
}

function renderSteps() {
  $('#script-steps').innerHTML = DEMO_SCRIPT.map((s, i) => {
    const cls = i < chat.step ? 'done' : i === chat.step ? 'next' : '';
    if (s.end) return `<button type="button" class="${cls}" data-step="${i}" title="End session ${DEMO_SCRIPT[i - 1].session}">End session</button>`;
    const short = s.text.length > 34 ? `${s.text.slice(0, 32)}...` : s.text;
    return `<button type="button" class="${cls}" data-step="${i}" title="${esc(s.text)}">${esc(short)}</button>`;
  }).join('');
  $('#script-steps').querySelectorAll('button').forEach((b) => b.addEventListener('click', async () => {
    const i = Number(b.dataset.step);
    const s = DEMO_SCRIPT[i];
    chat.step = i + 1;
    renderSteps();
    if (s.end) await endSession(); else await send(s.text);
  }));
}

function appendMsg(variant, cls, html) {
  const log = document.getElementById(`log-${variant}`);
  if (!log) return null;
  const div = document.createElement('div');
  div.className = `msg ${cls}`;
  div.innerHTML = html;
  log.appendChild(div);
  log.scrollTop = log.scrollHeight;
  return div;
}

function updateTotals(v) {
  const t = chat.totals[v];
  const el = document.getElementById(`totals-${v}`);
  if (el) el.textContent = `${fmtInt(t.in)} in, ${fmtInt(t.out)} out${t.mem ? `, ${fmtInt(t.mem)} memory upkeep` : ''} tokens so far`;
}

function setBusy(on) {
  chat.busy = on;
  for (const id of ['#send', '#end-session', '#reset-user']) $(id).disabled = on;
  $('#script-steps').querySelectorAll('button').forEach((b) => { b.disabled = on; });
}

async function send(text) {
  if (chat.busy || !text.trim()) return;
  setBusy(true);
  const live = Object.keys(chat.agents).filter((v) => !chat.agents[v].error);
  const pending = {};
  for (const v of live) {
    appendMsg(v, 'user', esc(text));
    pending[v] = appendMsg(v, 'agent thinking', 'Thinking...');
  }
  try {
    const res = await api('/api/chat', { method: 'POST', body: JSON.stringify({ userId: chat.userId, sessionId: `s${chat.session}`, message: text }) });
    for (const v of live) {
      const r = res[v] || {};
      const el = pending[v];
      if (r.error) { el.className = 'msg error'; el.textContent = r.error; continue; }
      chat.totals[v].in += r.inputTokens || 0;
      chat.totals[v].out += r.outputTokens || 0;
      updateTotals(v);
      el.className = 'msg agent';
      el.innerHTML = `<div class="md">${md(r.answer)}</div><div class="meta">${fmtInt(r.inputTokens)} tokens in, ${fmtInt(r.outputTokens)} out, ${fmtMs(r.latencyMs)}${chat.agents[v].mode === 'SMART' ? `, ${r.retrievedFacts} facts retrieved` : ''}</div>`;
      el.parentElement.scrollTop = el.parentElement.scrollHeight;
    }
  } catch (e) {
    for (const v of live) { pending[v].className = 'msg error'; pending[v].textContent = e.message; }
  } finally {
    setBusy(false);
  }
}

async function endSession() {
  if (chat.busy) return;
  setBusy(true);
  const ending = chat.session;
  try {
    const res = await api('/api/sessions/end', { method: 'POST', body: JSON.stringify({ userId: chat.userId, sessionId: `s${ending}` }) });
    const facts = await api(`/api/users/${encodeURIComponent(chat.userId)}/facts`);
    chat.session += 1;
    $('#chat-session').textContent = `Session ${chat.session}`;
    for (const v of Object.keys(chat.agents)) {
      if (chat.agents[v].error) continue;
      const r = res[v] || {};
      const upkeep = (r.inputTokens || 0) + (r.outputTokens || 0);
      if (upkeep) { chat.totals[v].mem += upkeep; updateTotals(v); }
      appendMsg(v, 'system', `Session ${ending} ended${upkeep ? `. ${fmtInt(upkeep)} tokens to extract ${r.factsStored} facts` : ''}. Session ${chat.session} starts.`);
      const box = document.getElementById(`facts-${v}`);
      const list = facts[v]?.facts;
      if (box && Array.isArray(list)) {
        box.innerHTML = `<h4>Long-term facts (${list.length})</h4><ul>${list.length ? list.map((f) => `<li>${esc(f)}</li>`).join('') : '<li>None stored.</li>'}</ul>`;
      }
    }
  } catch (e) {
    for (const v of Object.keys(chat.agents)) appendMsg(v, 'error', `Couldn't end the session: ${esc(e.message)}`);
  } finally {
    setBusy(false);
  }
}

$('#composer').addEventListener('submit', async (e) => {
  e.preventDefault();
  const text = $('#message').value;
  $('#message').value = '';
  await send(text);
});
$('#message').addEventListener('keydown', (e) => {
  if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); $('#composer').requestSubmit(); }
});
$('#end-session').addEventListener('click', endSession);
$('#reset-user').addEventListener('click', async () => {
  if (chat.busy) return;
  const old = chat.userId;
  api(`/api/users/${encodeURIComponent(old)}`, { method: 'DELETE' }).catch(() => {});
  chat.session = 1;
  chat.step = 0;
  $('#chat-session').textContent = 'Session 1';
  await initChat();
});

// ---------- boot ----------
selectTab(TABS.includes(location.hash.slice(1)) ? location.hash.slice(1) : 'results');
loadRuns();
initChat();
