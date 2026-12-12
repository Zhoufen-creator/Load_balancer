// LTM LB dashboard: WebSocket /ws/admin → snapshots, events, acks; commands for algorithm, weights, rate limit.
(function () {
  'use strict';
  var COLORS = { A: '#1565c0', B: '#2e7d32', C: '#e65100', D: '#6a1b9a' };
  var ws = null, attempt = 0, cmdSeq = 0, pending = {};
  var $ = function (id) { return document.getElementById(id); };
  var algSel = $('algorithm');
  var cards = {};
  var HISTORY_MAX = 60;
  var LABEL_BAND = 14; // px reserved at the top of each sparkline canvas for the max label
  var history = {}; // backend id → last <=60 p95 values (null = no data)
  var rlDirty = false;
  var dwsActive = false;
  var swDirty = false;
  var token = new URLSearchParams(location.search).get('token');

  function connect() {
    var url = (location.protocol.indexOf('https') === 0 ? 'wss://' : 'ws://') + location.host + '/ws/admin' + (token ? '?token=' + encodeURIComponent(token) : '');
    ws = new WebSocket(url);
    ws.onopen = function () { attempt = 0; $('conn').className = 'conn on'; };
    ws.onclose = function () {
      $('conn').className = 'conn off';
      var delay = Math.random() * Math.min(8000, 500 * Math.pow(2, attempt++));
      setTimeout(connect, delay);
    };
    ws.onmessage = function (ev) {
      var m; try { m = JSON.parse(ev.data); } catch (e) { return; }
      if (m.type === 'hello') onHello(m);
      else if (m.type === 'snapshot') onSnapshot(m);
      else if (m.type === 'event') onEvent(m);
      else if (m.type === 'ack') onAck(m);
      else if (m.type === 'experiments') onExperiments(m);
    };
  }

  // hooks (optional): { onOk(result), onErr(text) } called on the matching ack.
  function send(action, params, label, hooks) {
    if (!ws || ws.readyState !== 1) {
      toast('Not connected', true);
      if (hooks && hooks.onErr) hooks.onErr('Not connected');
      return;
    }
    var id = 'c-' + (++cmdSeq);
    pending[id] = { label: label || action, hooks: hooks || null };
    ws.send(JSON.stringify({ type: 'command', id: id, action: action, params: params }));
  }

  function onAck(m) {
    var p = pending[m.id] || { label: m.id, hooks: null }; delete pending[m.id];
    if (m.ok) {
      toast('✔ ' + p.label);
      if (p.hooks && p.hooks.onOk) p.hooks.onOk(m.result);
    } else {
      var text = p.label + ': ' + (m.error ? m.error.code + ' – ' + m.error.message : 'failed');
      toast('✘ ' + text, true);
      if (p.hooks && p.hooks.onErr) p.hooks.onErr(text);
    }
  }

  var ALG_LABELS = { LEAST_ACTIVE_REQUESTS: 'Least Active Requests', DYNAMIC_WEIGHTED_SCORING: 'Dynamic Weighted Scoring' };

  var defaultAlg = null;

  function updateDefaultBtn(current) {
    $('alg-default').style.display = defaultAlg && current && current !== defaultAlg ? '' : 'none';
  }

  function onHello(m) {
    defaultAlg = typeof m.defaultAlgorithm === 'string' ? m.defaultAlgorithm : null;
    algSel.innerHTML = '';
    (m.algorithms || []).forEach(function (a) {
      var o = document.createElement('option'); o.value = a;
      o.textContent = (ALG_LABELS[a] || a) + (a === defaultAlg ? ' (default)' : '');
      algSel.appendChild(o);
    });
    updateDefaultBtn(algSel.value);
    $('events').innerHTML = '';
  }

  algSel.onchange = function () { send('set_algorithm', { algorithm: algSel.value }, 'algorithm → ' + algSel.value); };
  $('alg-default').onclick = function () {
    if (defaultAlg) send('set_algorithm', { algorithm: defaultAlg }, 'algorithm → ' + defaultAlg + ' (default)');
  };

  function fmtNum(n) { return n >= 10000 ? (n / 1000).toFixed(1) + 'k' : String(n); }

  function onSnapshot(s) {
    if (document.activeElement !== algSel) algSel.value = s.algorithm;
    updateDefaultBtn(s.algorithm);
    $('uptime').textContent = 'up ' + s.uptimeSec + ' s';
    var t = s.totals;
    $('t-rps').textContent = t.rps.toFixed(1);
    $('t-requests').textContent = fmtNum(t.requests);
    $('t-conns').textContent = t.activeConnections;
    $('t-active').textContent = t.activeRequests;
    $('t-tunnels').textContent = t.activeTunnels;
    $('t-limited').textContent = fmtNum(t.rateLimited);
    $('t-retries').textContent = fmtNum(t.retries);
    $('t-5xx').textContent = fmtNum(t.status5xx);
    dwsActive = s.algorithm === 'DYNAMIC_WEIGHTED_SCORING';
    if (s.scoring) renderScoringPanel(s.scoring);
    var seen = {};
    s.backends.forEach(function (b) { seen[b.id] = true; renderBackend(b); });
    Object.keys(cards).forEach(function (id) { if (!seen[id]) { cards[id].root.remove(); delete cards[id]; delete history[id]; } });
    if (!rlDirty) {
      $('rl-enabled').checked = s.rateLimit.enabled;
      $('rl-exempt').checked = s.rateLimit.exemptLoopback;
      $('rl-capacity').value = s.rateLimit.capacity;
      $('rl-refill').value = s.rateLimit.refillPerSecond;
    }
    $('rl-top').textContent = s.topRateLimited.length ? 'Top limited: ' + s.topRateLimited.map(function (o) { return o.ip + ' (' + o.denied + ')'; }).join(', ') : 'No client has been rate-limited.';
  }

  function el(tag, cls, text) { var e = document.createElement(tag); if (cls) e.className = cls; if (text !== undefined) e.textContent = text; return e; }

  // Draws p95 history; null entries break the line (gap), never plotted as 0. Y scale = max of visible values.
  function drawSpark(canvas, hist, color) {
    var dpr = window.devicePixelRatio || 1;
    var w = canvas.clientWidth, h = canvas.clientHeight;
    if (!w || !h) return;
    var pw = Math.round(w * dpr), ph = Math.round(h * dpr);
    if (canvas.width !== pw || canvas.height !== ph) { canvas.width = pw; canvas.height = ph; }
    var g = canvas.getContext('2d');
    g.setTransform(dpr, 0, 0, dpr, 0, 0);
    g.clearRect(0, 0, w, h);
    var max = 0, i;
    for (i = 0; i < hist.length; i++) if (hist[i] !== null && hist[i] > max) max = hist[i];
    // Top band (LABEL_BAND px) is reserved for the max label; the line is drawn only below it (D-029).
    var pad = 3, top = LABEL_BAND + pad, step = w / (HISTORY_MAX - 1);
    var x0 = w - (hist.length - 1) * step; // newest sample at right edge
    function px(k) { return x0 + k * step; }
    function py(v) { return max > 0 ? h - pad - (v / max) * (h - pad - top) : h - pad; }
    g.strokeStyle = color; g.fillStyle = color; g.lineWidth = 1.5; g.lineJoin = 'round';
    var run = 0;
    g.beginPath();
    for (i = 0; i <= hist.length; i++) {
      var v = i < hist.length ? hist[i] : null;
      if (v === null) {
        if (run === 1) { // isolated sample: draw a dot
          g.stroke(); g.beginPath();
          g.arc(px(i - 1), py(hist[i - 1]), 1.5, 0, 2 * Math.PI); g.fill(); g.beginPath();
        } else if (run > 1) { g.stroke(); g.beginPath(); }
        run = 0;
      } else {
        if (run === 0) g.moveTo(px(i), py(v)); else g.lineTo(px(i), py(v));
        run++;
      }
    }
    g.stroke();
    if (max > 0) {
      g.fillStyle = '#667085'; g.font = '10px system-ui, sans-serif'; g.textBaseline = 'top';
      g.fillText('max ' + max.toFixed(1) + ' ms', 2, 1);
    }
  }

  // ---- Scoring row (C, M, A, R bars + S) ----
  var SCORE_KEYS = [['C', 'CPU load'], ['M', 'Heap usage'], ['A', 'Active load L/K'], ['R', 'Latency']];

  function buildScoreRow() {
    var sc = { root: el('div', 'score'), rows: {} };
    SCORE_KEYS.forEach(function (k) {
      var row = el('div', 'sc-row');
      var lab = el('span', 'sc-k', k[0]); lab.title = k[1];
      var track = el('div', 'sc-track'), fill = el('div', 'sc-fill'); track.appendChild(fill);
      var val = el('span', 'sc-v', '–');
      var tag = el('span', 'sc-tag', '');
      row.appendChild(lab); row.appendChild(track); row.appendChild(val); row.appendChild(tag);
      sc.root.appendChild(row);
      sc.rows[k[0]] = { row: row, fill: fill, val: val, tag: tag };
    });
    var sRow = el('div', 'sc-s');
    sRow.appendChild(el('span', 'sc-k', 'S'));
    sc.s = el('b', 'sc-sv', '–'); sRow.appendChild(sc.s);
    sc.note = el('span', 'sc-note', ''); sRow.appendChild(sc.note);
    sc.root.appendChild(sRow);
    return sc;
  }

  function pct1(v) { return typeof v === 'number' ? (v * 100).toFixed(1) + '%' : 'n/a'; }

  function renderScore(sc, b) {
    var score = b.score, m = b.metrics || null;
    var supported = !m || m.supported !== false;
    var stale = (score && score.stale) || [];
    SCORE_KEYS.forEach(function (k) {
      var r = sc.rows[k[0]], v = score ? score[k[0]] : null;
      var has = typeof v === 'number';
      var isStale = stale.indexOf(k[0]) >= 0;
      r.fill.style.width = has ? (Math.max(0, Math.min(1, v)) * 100).toFixed(1) + '%' : '0%';
      r.val.textContent = has ? v.toFixed(2) : '–';
      r.tag.textContent = isStale ? 'stale' : '';
      r.row.className = 'sc-row' + (isStale ? ' stale' : '');
    });
    sc.s.textContent = score && typeof score.S === 'number' ? score.S.toFixed(3) : '–';
    sc.note.textContent = supported ? '' : 'no /metrics';
    var lat = b.latencyMsEwma;
    sc.root.title = 'cpu ' + (m ? pct1(m.cpu) : 'n/a') + ' · heap ' + (m ? pct1(m.mem) : 'n/a') +
      ' · L/K ' + (m && m.inFlight !== null && m.inFlight !== undefined ? m.inFlight : '?') + '/' +
      (m && m.capacity !== null && m.capacity !== undefined ? m.capacity : '?') +
      ' · latency ' + (typeof lat === 'number' ? lat.toFixed(1) + ' ms' : 'n/a') +
      (supported ? '' : ' · no /metrics') + (m && typeof m.ageMs === 'number' ? ' · age ' + m.ageMs + ' ms' : '');
  }

  // ---- Scoring panel ----
  var W_KEYS = ['cpu', 'mem', 'load', 'latency'];
  function showSwMsg(text, err) { var e = $('sw-msg'); e.textContent = text || ''; e.className = 'small ' + (err ? 'err-line' : 'muted'); }

  function renderScoringPanel(sc) {
    if (!swDirty && sc.weights) W_KEYS.forEach(function (k) { if (typeof sc.weights[k] === 'number') $('sw-' + k).value = sc.weights[k]; });
    var sel = sc.selection === 'BEST' ? 'BEST' : 'P2C';
    if (document.activeElement !== $('sel-' + sel)) $('sel-' + sel).checked = true;
  }

  $('sw-form').addEventListener('input', function () { swDirty = true; });
  $('sw-save').onclick = function () {
    var p = {};
    for (var i = 0; i < W_KEYS.length; i++) {
      var raw = $('sw-' + W_KEYS[i]).value, n = Number(raw);
      if (raw === '' || !isFinite(n) || n < 0) { showSwMsg('Weights must be numbers >= 0', true); return; }
      p[W_KEYS[i]] = n;
    }
    if (W_KEYS.every(function (k) { return p[k] === 0; })) { showSwMsg('Weights must not all be 0', true); return; }
    showSwMsg('Saving…');
    send('set_scoring_weights', p, 'scoring weights', {
      onOk: function (res) {
        var w = res && (res.weights || res);
        W_KEYS.forEach(function (k) { if (w && typeof w[k] === 'number') $('sw-' + k).value = w[k]; });
        swDirty = false;
        showSwMsg('Saved (normalized): ' + W_KEYS.map(function (k) { return w && typeof w[k] === 'number' ? k + ' ' + w[k].toFixed(3) : k + ' ?'; }).join(', '));
      },
      onErr: function (t) { showSwMsg(t, true); }
    });
  };
  ['P2C', 'BEST'].forEach(function (s) {
    $('sel-' + s).onchange = function () {
      if (!this.checked) return;
      showSwMsg('');
      send('set_scoring_selection', { selection: s }, 'selection → ' + s, { onErr: function (t) { showSwMsg(t, true); } });
    };
  });

  // ---- Add server ----
  function showAddMsg(text, err) { var e = $('add-msg'); e.textContent = text || ''; e.className = 'small ' + (err ? 'err-line' : 'muted'); }
  $('add-btn').onclick = function () {
    var id = $('add-id').value.trim(), host = $('add-host').value.trim();
    var port = Number($('add-port').value), weight = Number($('add-weight').value);
    if (!id || !host) { showAddMsg('id and host are required', true); return; }
    if (!(port >= 1 && port <= 65535) || port % 1 !== 0) { showAddMsg('port must be 1-65535', true); return; }
    if (!(weight >= 1 && weight <= 100) || weight % 1 !== 0) { showAddMsg('weight must be 1-100', true); return; }
    showAddMsg('Adding…');
    send('add_backend', { id: id, host: host, port: port, weight: weight }, 'add ' + id, {
      onOk: function () { showAddMsg('Added ' + id); $('add-id').value = ''; $('add-port').value = ''; },
      onErr: function (t) { showAddMsg(t, true); }
    });
  };

  // ---- Experiments panel ----
  var expGroups = [];      // grouped rows: scenario → label → algorithm
  var expScenario = '';    // currently selected scenario for the chart
  var BAR_COLORS = ['#1565c0', '#2e7d32', '#e65100', '#6a1b9a', '#00838f', '#ad1457'];

  function fx(v, d, unit) { return typeof v === 'number' && isFinite(v) ? v.toFixed(d) + (unit || '') : '–'; }
  function num(v) { return typeof v === 'number' && isFinite(v) ? v : null; }

  function meanOf(list, key) {
    var sum = 0, n = 0;
    for (var i = 0; i < list.length; i++) { var v = num(list[i][key]); if (v !== null) { sum += v; n++; } }
    return n ? sum / n : null;
  }

  function groupResults(results) {
    var map = {}, order = [];
    results.forEach(function (r) {
      if (!r) return;
      var key = [r.scenario, r.label, r.algorithm].join('\u0000');
      if (!map[key]) { map[key] = { scenario: String(r.scenario), label: String(r.label), algorithm: String(r.algorithm), runs: [] }; order.push(key); }
      map[key].runs.push(r);
    });
    var groups = order.map(function (k) { return map[k]; });
    groups.sort(function (a, b) {
      return a.scenario < b.scenario ? -1 : a.scenario > b.scenario ? 1 :
        a.label < b.label ? -1 : a.label > b.label ? 1 : a.algorithm < b.algorithm ? -1 : a.algorithm > b.algorithm ? 1 : 0;
    });
    groups.forEach(function (g) {
      var reqs = 0, errs = 0, sh = {}, shN = {};
      g.runs.forEach(function (r) {
        reqs += num(r.requests) || 0; errs += num(r.errors) || 0;
        if (r.share && typeof r.share === 'object') Object.keys(r.share).forEach(function (id) {
          var v = num(r.share[id]); if (v === null) return;
          sh[id] = (sh[id] || 0) + v; shN[id] = (shN[id] || 0) + 1;
        });
      });
      g.p95 = meanOf(g.runs, 'p95'); g.p50 = meanOf(g.runs, 'p50'); g.throughput = meanOf(g.runs, 'throughput');
      g.errorRate = reqs > 0 ? errs / reqs : null;
      g.share = Object.keys(sh).sort().map(function (id) { return id + ' ' + (sh[id] / shN[id] * 100).toFixed(1) + '%'; }).join(', ');
    });
    return groups;
  }

  function onExperiments(m) {
    var results = Array.isArray(m.results) ? m.results : [];
    expGroups = groupResults(results);
    renderExpTable();
    renderExpScenarios();
    drawExpChart();
  }

  function renderExpTable() {
    var body = $('exp-body');
    body.innerHTML = '';
    if (expGroups.length === 0) {
      var tr0 = el('tr'); var td0 = el('td', 'muted', 'No experiment results yet.'); td0.colSpan = 9;
      tr0.appendChild(td0); body.appendChild(tr0);
      return;
    }
    expGroups.forEach(function (g) {
      var tr = el('tr');
      [g.scenario, g.label, ALG_LABELS[g.algorithm] || g.algorithm, String(g.runs.length), fx(g.p95, 1, ' ms'), fx(g.p50, 1, ' ms'),
       fx(g.throughput, 1, ' req/s'), g.errorRate === null ? '–' : (g.errorRate * 100).toFixed(2) + '%', g.share || '–'
      ].forEach(function (t, i) { tr.appendChild(el('td', i >= 3 && i <= 7 ? 'n' : '', t)); });
      body.appendChild(tr);
    });
  }

  function renderExpScenarios() {
    var sel = $('exp-scenario');
    var names = [];
    expGroups.forEach(function (g) { if (names.indexOf(g.scenario) < 0) names.push(g.scenario); });
    sel.innerHTML = '';
    names.forEach(function (n) { var o = document.createElement('option'); o.value = n; o.textContent = n; sel.appendChild(o); });
    if (names.length === 0) { expScenario = ''; return; }
    if (names.indexOf(expScenario) < 0) expScenario = names[0];
    sel.value = expScenario;
  }

  // One bar per algorithm: mean p95 over all runs of the selected scenario.
  function drawExpChart() {
    var canvas = $('exp-chart');
    var w = canvas.clientWidth, h = canvas.clientHeight;
    if (!w || !h) return;
    var dpr = window.devicePixelRatio || 1;
    var pw = Math.round(w * dpr), ph = Math.round(h * dpr);
    if (canvas.width !== pw || canvas.height !== ph) { canvas.width = pw; canvas.height = ph; }
    var g = canvas.getContext('2d');
    g.setTransform(dpr, 0, 0, dpr, 0, 0);
    g.clearRect(0, 0, w, h);
    var byAlg = {}, algs = [];
    expGroups.forEach(function (grp) {
      if (grp.scenario !== expScenario) return;
      if (!byAlg[grp.algorithm]) { byAlg[grp.algorithm] = []; algs.push(grp.algorithm); }
      byAlg[grp.algorithm] = byAlg[grp.algorithm].concat(grp.runs);
    });
    g.font = '11px system-ui, sans-serif'; g.textBaseline = 'alphabetic';
    if (algs.length === 0) {
      g.fillStyle = '#98a2b3'; g.textAlign = 'center'; g.fillText('No data', w / 2, h / 2); return;
    }
    var vals = algs.map(function (a) { return meanOf(byAlg[a], 'p95'); });
    var max = 0;
    vals.forEach(function (v) { if (v !== null && v > max) max = v; });
    var padL = 8, padR = 8, padT = 20, padB = 34, slot = (w - padL - padR) / algs.length;
    var barW = Math.min(80, slot * 0.6), baseY = h - padB;
    g.strokeStyle = '#d0d5dd'; g.lineWidth = 1;
    g.beginPath(); g.moveTo(padL, baseY + 0.5); g.lineTo(w - padR, baseY + 0.5); g.stroke();
    g.textAlign = 'center';
    algs.forEach(function (a, i) {
      var cx = padL + slot * i + slot / 2, v = vals[i];
      var bh = v !== null && max > 0 ? (v / max) * (baseY - padT) : 0;
      g.fillStyle = BAR_COLORS[i % BAR_COLORS.length];
      g.fillRect(cx - barW / 2, baseY - bh, barW, bh);
      g.fillStyle = '#1d2330';
      g.fillText(fx(v, 1, ' ms'), cx, baseY - bh - 5);
      g.fillStyle = '#667085';
      g.fillText(ALG_LABELS[a] || a, cx, baseY + 14, Math.max(40, slot - 6));
    });
    g.fillStyle = '#667085'; g.textAlign = 'left';
    g.fillText('mean p95 (ms)', padL, 12);
  }

  $('exp-scenario').onchange = function () { expScenario = this.value; drawExpChart(); };
  window.addEventListener('resize', drawExpChart);

  // Clear with an in-page confirmation (no browser dialog).
  function expClearReset() { $('exp-clear-ask').style.display = 'none'; $('exp-clear').style.display = ''; }
  $('exp-clear').onclick = function () { $('exp-err').style.display = 'none'; $('exp-clear').style.display = 'none'; $('exp-clear-ask').style.display = ''; };
  $('exp-clear-no').onclick = expClearReset;
  $('exp-clear-yes').onclick = function () {
    expClearReset();
    send('clear_experiments', {}, 'clear experiments', {
      onErr: function (t) { var e = $('exp-err'); e.textContent = t; e.style.display = ''; }
    });
  };

  function renderBackend(b) {
    var c = cards[b.id];
    if (!c) {
      c = { root: el('div', 'card') };
      var head = el('div', 'head');
      c.id = el('span', 'id', b.id); c.id.style.color = COLORS[b.id] || '#1d2330';
      c.badge = el('span', 'badge');
      c.drainBadge = el('span', 'badge DRAINING', 'DRAINING'); c.drainBadge.style.display = 'none';
      var badges = el('span', 'badges');
      badges.appendChild(c.drainBadge); badges.appendChild(c.badge);
      head.appendChild(c.id); head.appendChild(badges);
      c.root.appendChild(head);
      c.addr = el('div', 'addr'); c.root.appendChild(c.addr);
      c.kv = el('div', 'kv'); c.root.appendChild(c.kv);
      c.fields = {};
      [['activeRequests', 'Active requests'], ['activeTunnels', 'WebSocket clients'], ['totalRequests', 'Total requests'],
       ['share', 'Share of traffic'], ['failures', 'Failures'], ['latency', 'Avg latency']].forEach(function (f) {
        c.kv.appendChild(el('span', '', f[1])); c.fields[f[0]] = el('b'); c.kv.appendChild(c.fields[f[0]]);
      });
      c.score = buildScoreRow(); c.root.appendChild(c.score.root);
      c.pct = el('div', 'pct');
      c.pctFields = {};
      [['p50', 'p50'], ['p95', 'p95'], ['p99', 'p99']].forEach(function (f) {
        var cell = el('span', 'pct-cell');
        cell.appendChild(el('span', 'pct-k', f[1]));
        c.pctFields[f[0]] = el('b', 'pct-v', '–');
        cell.appendChild(c.pctFields[f[0]]);
        c.pct.appendChild(cell);
      });
      c.root.appendChild(c.pct);
      c.spark = document.createElement('canvas');
      c.spark.className = 'spark';
      c.spark.title = 'p95 latency, last ' + HISTORY_MAX + ' snapshots';
      c.root.appendChild(c.spark);
      c.share = el('div', 'share'); c.shareBar = el('div'); c.share.appendChild(c.shareBar); c.root.appendChild(c.share);
      c.shareBar.style.background = COLORS[b.id] || '#1565c0';
      var w = el('div', 'weight');
      w.appendChild(el('span', '', 'Weight'));
      c.weight = document.createElement('input'); c.weight.type = 'number'; c.weight.min = 1; c.weight.max = 100;
      var set = el('button', '', 'Set');
      set.onclick = function () { send('set_weight', { backendId: b.id, weight: Number(c.weight.value) }, 'weight ' + b.id + ' → ' + c.weight.value); c.weight.dataset.dirty = ''; };
      c.weight.oninput = function () { c.weight.dataset.dirty = '1'; };
      c.weight.onkeydown = function (e) { if (e.key === 'Enter') set.onclick(); };
      w.appendChild(c.weight); w.appendChild(set);
      var ct = el('button', 'secondary', 'Close WS');
      ct.title = 'Close this backend\u2019s WebSocket tunnels (clients reconnect)';
      ct.onclick = function () { send('close_tunnels', { backendId: b.id }, 'close tunnels of ' + b.id); };
      w.appendChild(ct);
      c.root.appendChild(w);
      c.drainBtn = el('button', 'secondary drain', 'Drain');
      c.drainBtn.onclick = function () {
        var action = c.draining ? 'undrain' : 'drain';
        send(action, { backendId: b.id }, action + ' ' + b.id);
      };
      c.root.appendChild(c.drainBtn);
      // Remove with an in-page confirmation step (no browser dialog).
      c.rmBox = el('div', 'rm');
      c.rmBtn = el('button', 'secondary danger', 'Remove');
      c.rmAsk = el('span', 'rm-ask'); c.rmAsk.style.display = 'none';
      var rmYes = el('button', 'danger', 'Confirm remove');
      var rmNo = el('button', 'secondary', 'Cancel');
      c.rmAsk.appendChild(el('span', 'rm-q', 'Remove ' + b.id + '?'));
      c.rmAsk.appendChild(rmYes); c.rmAsk.appendChild(rmNo);
      c.rmErr = el('div', 'err-line'); c.rmErr.style.display = 'none';
      function rmReset() { c.rmAsk.style.display = 'none'; c.rmBtn.style.display = ''; }
      c.rmBtn.onclick = function () { c.rmErr.style.display = 'none'; c.rmBtn.style.display = 'none'; c.rmAsk.style.display = ''; };
      rmNo.onclick = rmReset;
      rmYes.onclick = function () {
        rmReset();
        send('remove_backend', { backendId: b.id }, 'remove ' + b.id, {
          onErr: function (t) { c.rmErr.textContent = t; c.rmErr.style.display = ''; }
        });
      };
      c.rmBox.appendChild(c.rmBtn); c.rmBox.appendChild(c.rmAsk);
      c.root.appendChild(c.rmBox); c.root.appendChild(c.rmErr);
      c.probe = el('div', 'probe'); c.root.appendChild(c.probe);
      cards[b.id] = c;
      $('backends').appendChild(c.root);
    }
    c.draining = b.draining === true;
    c.root.className = 'card ' + b.status + (c.draining ? ' draining' : '') + (dwsActive ? ' dws' : '');
    renderScore(c.score, b);
    c.badge.className = 'badge ' + b.status; c.badge.textContent = b.status;
    c.drainBadge.style.display = c.draining ? '' : 'none';
    c.drainBtn.textContent = c.draining ? 'Undrain' : 'Drain';
    c.addr.textContent = b.host + ':' + b.port;
    c.fields.activeRequests.textContent = b.activeRequests;
    c.fields.activeTunnels.textContent = b.activeTunnels;
    c.fields.totalRequests.textContent = fmtNum(b.totalRequests);
    c.fields.share.textContent = (b.share * 100).toFixed(1) + '%';
    c.fields.failures.textContent = b.failures;
    c.fields.latency.textContent = b.latencyMsEwma === null ? '–' : b.latencyMsEwma.toFixed(1) + ' ms';
    c.shareBar.style.width = (b.share * 100).toFixed(1) + '%';
    var lm = b.latencyMs;
    var hasLat = lm !== null && lm !== undefined && typeof lm.p95 === 'number';
    ['p50', 'p95', 'p99'].forEach(function (k) {
      c.pctFields[k].textContent = hasLat && typeof lm[k] === 'number' ? lm[k].toFixed(1) + ' ms' : '–';
    });
    var hist = history[b.id] || (history[b.id] = []);
    hist.push(hasLat ? lm.p95 : null);
    if (hist.length > HISTORY_MAX) hist.splice(0, hist.length - HISTORY_MAX);
    drawSpark(c.spark, hist, COLORS[b.id] || '#1565c0');
    if (!c.weight.dataset.dirty && document.activeElement !== c.weight) c.weight.value = b.weight;
    if (b.lastProbe) {
      c.probe.textContent = 'Last probe: ' + (b.lastProbe.ok ? 'OK' : 'FAIL' + (b.lastProbe.error ? ' (' + b.lastProbe.error + ')' : '')) +
        ' · ' + b.lastProbe.ms + ' ms · ' + b.lastProbe.at.substr(11, 8);
    } else c.probe.textContent = 'Last probe: –';
  }

  function onEvent(e) {
    var li = el('li', e.level);
    li.appendChild(el('span', 'ts', (e.ts || '').substr(11, 8)));
    li.appendChild(el('span', 'kind', e.kind));
    li.appendChild(document.createTextNode(e.message));
    var list = $('events');
    list.insertBefore(li, list.firstChild);
    while (list.children.length > 50) list.removeChild(list.lastChild);
  }

  ['rl-enabled', 'rl-exempt', 'rl-capacity', 'rl-refill'].forEach(function (id) { $(id).addEventListener('input', function () { rlDirty = true; }); });
  $('rl-apply').onclick = function () {
    send('set_rate_limit', {
      enabled: $('rl-enabled').checked, exemptLoopback: $('rl-exempt').checked,
      capacity: Number($('rl-capacity').value), refillPerSecond: Number($('rl-refill').value)
    }, 'rate limit');
    rlDirty = false;
  };

  var toastTimer = null;
  function toast(text, err) {
    var t = $('toast'); t.textContent = text; t.className = 'toast show' + (err ? ' err' : '');
    clearTimeout(toastTimer); toastTimer = setTimeout(function () { t.className = 'toast'; }, err ? 6000 : 2500);
  }

  connect();
})();
