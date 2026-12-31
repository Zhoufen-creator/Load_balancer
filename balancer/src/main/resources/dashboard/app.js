// LTM load balancer dashboard. Live data: WebSocket /ws/admin (hello, snapshot, event, ack, experiments).
// Pages: overview, servers, settings, experiments (hash routing). The demo drawer talks to demo-console (:8090) if it runs.
(function () {
  'use strict';
  var $ = function (id) { return document.getElementById(id); };
  var params = new URLSearchParams(location.search);
  var token = params.get('token');

  // ------------------------------------------------------------------ helpers
  function el(tag, cls, text) {
    var e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text != null) e.textContent = text;
    return e;
  }
  function isNum(v) { return typeof v === 'number' && isFinite(v); }
  function fmt(v, d) { return isNum(v) ? v.toFixed(d == null ? 0 : d) : '–'; }
  function fmtInt(v) { return isNum(v) ? Math.round(v).toLocaleString('vi-VN') : '–'; }
  function fmtMs(v) { return isNum(v) ? (v < 10 ? v.toFixed(1) : Math.round(v)) + ' ms' : '–'; }
  function fmtPct(r) { return isNum(r) ? (r * 100 < 10 ? (r * 100).toFixed(1) : Math.round(r * 100)) + '%' : '–'; }
  function clock(iso) { var t = Date.parse(iso); return isNaN(t) ? '' : new Date(t).toLocaleTimeString('vi-VN', { hour12: false }); }
  function hhmmss(ms) { return new Date(ms).toLocaleTimeString('vi-VN', { hour12: false }); }

  var toastTimer;
  function toast(msg, err) {
    var t = $('toast');
    t.textContent = msg;
    t.className = 'toast show' + (err ? ' err' : '');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { t.className = 'toast' + (err ? ' err' : ''); }, err ? 5000 : 2200);
  }

  // Series colors follow the server, assigned once in order of first appearance (never by rank).
  var SLOTS = ['var(--s1)', 'var(--s2)', 'var(--s3)', 'var(--s4)', 'var(--s5)', 'var(--s6)', 'var(--s7)', 'var(--s8)'];
  var colorMap = {}, colorNext = 0;
  function colorOf(id) {
    if (!colorMap[id]) colorMap[id] = SLOTS[colorNext++ % SLOTS.length];
    return colorMap[id];
  }

  var ALG = {
    ROUND_ROBIN: ['Round Robin', 'Lần lượt từng server: A → B → C → A…'],
    WEIGHTED_ROUND_ROBIN: ['Weighted Round Robin', 'Lần lượt, nhưng server có trọng số cao nhận nhiều request hơn.'],
    LEAST_ACTIVE_REQUESTS: ['Least Active Requests', 'Gửi cho server đang xử lý ít request nhất.'],
    IP_HASH: ['IP Hash', 'Cùng một client (địa chỉ IP) luôn được gửi tới cùng một server.'],
    DYNAMIC_WEIGHTED_SCORING: ['Dynamic Weighted Scoring', 'Chấm điểm từng server theo CPU, RAM, số request và độ trễ; ưu tiên server nhẹ hơn.']
  };
  function algName(a) { return ALG[a] ? ALG[a][0] : a; }

  // ------------------------------------------------------------------ routing
  var PAGES = {
    overview: ['Tổng quan', 'Tình trạng load balancer và các server'],
    servers: ['Server', 'Tài nguyên, độ trễ và thao tác trên từng server'],
    settings: ['Cấu hình', 'Thuật toán chia tải, giới hạn request, tinh chỉnh DWS'],
    experiments: ['Thí nghiệm', 'Kết quả đo so sánh các thuật toán']
  };
  var page = 'overview';
  function route() {
    var p = location.hash.replace('#', '');
    page = PAGES[p] ? p : 'overview';
    Object.keys(PAGES).forEach(function (k) { $('page-' + k).hidden = k !== page; });
    document.querySelectorAll('.nav a').forEach(function (a) { a.classList.toggle('on', a.dataset.page === page); });
    $('page-title').textContent = PAGES[page][0];
    $('page-sub').textContent = PAGES[page][1];
    document.title = PAGES[page][0] + ' · Load Balancer';
    redrawCharts();
  }
  window.addEventListener('hashchange', route);

  // ------------------------------------------------------------------ WebSocket
  var ws = null, attempt = 0, cmdSeq = 0, pending = {};
  var hello = null, snap = null;

  function connect() {
    var url = (location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/ws/admin' + (token ? '?token=' + encodeURIComponent(token) : '');
    ws = new WebSocket(url);
    ws.onopen = function () { attempt = 0; setConn(true); };
    ws.onclose = function () {
      setConn(false);
      Object.keys(pending).forEach(function (id) { var p = pending[id]; delete pending[id]; if (p.reject) p.reject('Mất kết nối'); });
      setTimeout(connect, Math.random() * Math.min(8000, 500 * Math.pow(2, attempt++)));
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
  function setConn(on) {
    $('conn').className = 'conn ' + (on ? 'on' : 'off');
    $('conn-text').textContent = on ? 'Đã kết nối LB' : 'Mất kết nối LB';
  }

  /** Sends one admin command; resolves with ack.result, rejects with a readable message. */
  function send(action, p) {
    return new Promise(function (resolve, reject) {
      if (!ws || ws.readyState !== 1) { reject('Chưa kết nối tới load balancer'); return; }
      var id = 'c-' + (++cmdSeq);
      pending[id] = { resolve: resolve, reject: reject };
      ws.send(JSON.stringify({ type: 'command', id: id, action: action, params: p || {} }));
    });
  }
  function onAck(m) {
    var p = pending[m.id];
    if (!p) return;
    delete pending[m.id];
    if (m.ok) p.resolve(m.result);
    else p.reject(m.error ? m.error.message + ' (' + m.error.code + ')' : 'thất bại');
  }
  function run(action, p, okText) {
    return send(action, p).then(function (r) { if (okText) toast(okText); return r; },
      function (e) { toast('Không thực hiện được: ' + e, true); throw e; });
  }

  function onHello(m) {
    hello = m;
    $('events').innerHTML = '';
    eventCount = 0;
    var q = $('alg-quick');
    q.innerHTML = '';
    (m.algorithms || []).forEach(function (a) {
      var o = el('option', null, algName(a) + (a === m.defaultAlgorithm ? ' (mặc định)' : ''));
      o.value = a; q.appendChild(o);
    });
    buildAlgList();
  }

  // ------------------------------------------------------------------ history (sampled once a second)
  var hist = [];            // {t, v: {id: {rps, cpu, mem, p95, inflight}}, e5xx}
  var lastTotals = null;    // {t, req: {id: totalRequests}}
  var HIST_MS = 60000;

  function sample(s) {
    var t = Date.now();
    if (lastTotals && t - lastTotals.t < 950) return;
    var req = {}, v = {};
    s.backends.forEach(function (b) {
      req[b.id] = b.totalRequests;
      var m = b.metrics || {};
      var rps = 0;
      if (lastTotals && lastTotals.req[b.id] != null) rps = Math.max(0, (b.totalRequests - lastTotals.req[b.id]) * 1000 / (t - lastTotals.t));
      v[b.id] = {
        rps: lastTotals ? rps : null,
        cpu: isNum(m.cpu) ? m.cpu * 100 : null,
        mem: isNum(m.mem) ? m.mem * 100 : null,
        p95: b.status === 'UP' && b.latencyMs && isNum(b.latencyMs.p95) ? b.latencyMs.p95 : null,
        inflight: b.activeRequests
      };
    });
    if (lastTotals) hist.push({ t: t, v: v, e5xx: s.totals.status5xx });
    lastTotals = { t: t, req: req };
    while (hist.length && t - hist[0].t > HIST_MS + 5000) hist.shift();
  }
  function shareOf(id, secs) {
    var w = hist.slice(-secs), mine = 0, all = 0;
    w.forEach(function (h) { Object.keys(h.v).forEach(function (k) { var r = h.v[k].rps || 0; all += r; if (k === id) mine += r; }); });
    return all > 0 ? mine / all : null;
  }

  // ------------------------------------------------------------------ snapshot
  function onSnapshot(s) {
    snap = s;
    s.backends.forEach(function (b) { colorOf(b.id); });
    sample(s);
    $('uptime').textContent = 'Đã chạy ' + uptimeText(s.uptimeSec);
    var q = $('alg-quick');
    if (document.activeElement !== q) q.value = s.algorithm;
    renderKpis(s);
    renderOverviewServers(s);
    renderScores(s);
    renderDetailCards(s);
    renderSettings(s);
    redrawCharts();
  }
  function uptimeText(sec) {
    if (sec < 60) return sec + ' giây';
    if (sec < 3600) return Math.floor(sec / 60) + ' phút';
    return Math.floor(sec / 3600) + ' giờ ' + Math.floor(sec % 3600 / 60) + ' phút';
  }

  function renderKpis(s) {
    var t = s.totals;
    $('k-rps').textContent = t.rps < 10 ? fmt(t.rps, 1) : fmt(t.rps, 0);
    $('k-total').textContent = fmtInt(t.requests);
    $('k-5xx').textContent = fmtInt(t.status5xx);
    var old = hist.length > 10 ? hist[hist.length - 11].e5xx : (hist.length ? hist[0].e5xx : t.status5xx);
    var recent = t.status5xx - old;
    $('kpi-5xx').classList.toggle('bad', recent > 0);
    $('k-5xx-h').textContent = recent > 0 ? '+' + fmtInt(recent) + ' trong 10 giây qua' : 'mã 5xx: không có lỗi mới';
    $('k-retry').textContent = fmtInt(t.retries);
    $('k-conns').textContent = fmtInt(t.activeConnections);
    $('k-conns-h').textContent = 'WebSocket đang mở: ' + fmtInt(t.activeTunnels);
    var up = s.backends.filter(function (b) { return b.status === 'UP' && !b.draining; }).length;
    var n = s.backends.length;
    $('k-up').textContent = n ? up + ' / ' + n : '–';
    $('kpi-up').classList.toggle('bad', n > 0 && up === 0);
    $('kpi-up').classList.toggle('warn', up > 0 && up < n);
    $('k-up-h').textContent = !n ? 'chưa có server' : up === n ? 'tất cả đang nhận request' : up === 0 ? 'không server nào nhận request' : 'đang chia cho ' + up + ' server còn lại';
  }

  function statusPill(b) {
    var p = el('span', 'pill ');
    var cls, text;
    if (b.status === 'UP' && b.draining) { cls = 'warn'; text = 'Đang rút tải'; }
    else if (b.status === 'UP') { cls = 'good'; text = 'Hoạt động'; }
    else if (b.status === 'DOWN') { cls = 'crit'; text = 'Ngừng nhận'; }
    else { cls = 'neutral'; text = 'Đang kiểm tra'; }
    p.className = 'pill ' + cls;
    p.appendChild(el('span', 'dot'));
    p.appendChild(document.createTextNode(text));
    return p;
  }
  function replace(slot, node) { slot.innerHTML = ''; slot.appendChild(node); }

  // keyed card lists: build once per id, update in place, drop removed ids
  function sync(container, map, list, build, update) {
    var seen = {};
    list.forEach(function (b) {
      seen[b.id] = true;
      if (!map[b.id]) { map[b.id] = build(b); container.appendChild(map[b.id].root); }
      update(map[b.id], b);
    });
    Object.keys(map).forEach(function (id) { if (!seen[id]) { map[id].root.remove(); delete map[id]; } });
  }

  // ---- overview cards
  var ovCards = {};
  function renderOverviewServers(s) {
    sync($('ov-servers'), ovCards, s.backends, function (b) {
      var c = { root: el('article', 'srv') };
      c.root.style.setProperty('--c', colorOf(b.id));
      c.root.title = 'Xem chi tiết server ' + b.id;
      c.root.onclick = function () { location.hash = '#servers'; };
      var head = el('div', 'srv-head'), name = el('div', 'srv-name');
      name.appendChild(el('div', 'badge-id', b.id));
      var tt = el('div'); tt.appendChild(el('div', 'srv-title', 'Server ' + b.id)); c.addr = el('div', 'srv-addr'); tt.appendChild(c.addr);
      name.appendChild(tt); head.appendChild(name);
      c.pill = el('span'); head.appendChild(c.pill);
      c.root.appendChild(head);
      var sh = el('div', 'srv-share'); c.big = el('span', 'big', '–'); sh.appendChild(c.big); sh.appendChild(el('span', 'cap', 'lưu lượng 10 giây qua'));
      c.root.appendChild(sh);
      var bar = el('div', 'bar'); c.bar = el('div'); bar.appendChild(c.bar); c.root.appendChild(bar);
      var st = el('div', 'mini-stats');
      function stat(k) { var d = el('div'); d.appendChild(el('div', 'k', k)); var v = el('div', 'v', '–'); d.appendChild(v); st.appendChild(d); return v; }
      c.rps = stat('Request/s'); c.cpu = stat('CPU'); c.mem = stat('RAM'); c.lat = stat('Độ trễ TB');
      c.root.appendChild(st);
      return c;
    }, function (c, b) {
      var down = b.status !== 'UP';
      c.root.classList.toggle('down', down);
      c.addr.textContent = b.host + ':' + b.port;
      replace(c.pill, statusPill(b));
      var share = shareOf(b.id, 10);
      c.big.textContent = share == null ? '–' : Math.round(share * 100) + '%';
      c.bar.style.width = ((share || 0) * 100).toFixed(1) + '%';
      var last = hist.length ? hist[hist.length - 1].v[b.id] : null;
      c.rps.textContent = last && isNum(last.rps) ? fmt(last.rps, 0) : '–';
      var m = b.metrics || {};
      c.cpu.textContent = down ? '–' : fmtPct(m.cpu);
      c.mem.textContent = down ? '–' : fmtPct(m.mem);
      c.lat.textContent = down ? '–' : fmtMs(b.latencyMsEwma);
    });
  }

  // ---- server detail cards
  var dCards = {};
  function meter(parent, label) {
    var m = { root: el('div', 'meter') };
    m.root.appendChild(el('span', 'k', label));
    var tr = el('div', 'track'); m.fill = el('div'); tr.appendChild(m.fill); m.root.appendChild(tr);
    m.v = el('span', 'v', '–'); m.root.appendChild(m.v);
    parent.appendChild(m.root);
    return m;
  }
  function setMeter(m, ratio, text) {
    var has = isNum(ratio);
    m.root.className = 'meter' + (!has ? ' na' : ratio >= 0.9 ? ' crit' : ratio >= 0.7 ? ' hi' : '');
    m.fill.style.width = has ? (Math.max(0, Math.min(1, ratio)) * 100).toFixed(1) + '%' : '0%';
    m.v.textContent = has ? text : 'chưa có số liệu';
  }
  function cells(parent, cls, labels) {
    var box = el('div', cls), out = {};
    labels.forEach(function (l) { var d = el('div'); d.appendChild(el('div', 'k', l[1])); out[l[0]] = el('div', 'v', '–'); d.appendChild(out[l[0]]); box.appendChild(d); });
    parent.appendChild(box);
    return out;
  }

  var scoreRows = Object.create(null);
  var components = ['C', 'M', 'A', 'R'];
  function renderScores(s) {
    var cfg = s.scoring;
    $('dws-card').hidden = !cfg || !s.backends.length;
    if (!cfg) return;
    var w = cfg.exactWeights || cfg.weights;
    var weights = [w.cpu, w.mem, w.load, w.latency];
    $('dws-mode').textContent = s.algorithm !== 'DYNAMIC_WEIGHTED_SCORING'
      ? 'Điểm tham khảo khi đang dùng ' + algName(s.algorithm)
      : cfg.selection === 'P2C'
        ? 'P2C · So sánh hai ứng viên ngẫu nhiên. Điểm thấp hơn được ưu tiên.'
        : 'BEST · Ưu tiên điểm thấp nhất trong các server đủ điều kiện.';
    sync($('dws-rows'), scoreRows, s.backends, function (b) {
      var row = el('tr');
      row.appendChild(el('th', null, b.id)).scope = 'row';
      var total = row.appendChild(el('td', 'n score'));
      var cells = components.map(function () {
        var td = row.appendChild(el('td', 'n'));
        return { td: td, value: td.appendChild(el('span')), weight: td.appendChild(el('small')) };
      });
      return { root: row, total: total, cells: cells, note: row.appendChild(el('td', 'muted')) };
    }, function (row, b) {
      var sc = b.score || {};
      var notes = [];
      if (b.status !== 'UP') notes.push(b.status);
      if (b.draining) notes.push('Đang rút tải');
      var effective = components.map(function (key, i) {
        return isNum(sc[key]) && (sc.stale || []).indexOf(key) < 0 ? weights[i] : 0;
      });
      var sum = effective.reduce(function (a, v) { return a + v; }, 0);
      // ScoreCalculator falls back to A when no fresh component has positive weight.
      if (!sum && isNum(sc.A)) {
        effective[2] = sum = 1;
        notes.push('Dùng tải A dự phòng');
      }
      row.total.textContent = fmt(sc.S, 3);
      row.cells.forEach(function (cell, i) {
        var key = components[i];
        var missing = !isNum(sc[key]);
        var stale = (sc.stale || []).indexOf(key) >= 0;
        cell.td.classList.toggle('omitted', missing || stale);
        cell.value.textContent = missing ? 'Chưa đo' : stale ? 'Đã cũ' : fmt(sc[key], 3);
        cell.weight.textContent = missing || stale ? 'Loại khỏi S' : fmt(100 * effective[i] / sum, 2) + '%';
      });
      row.note.textContent = notes.join(' · ') || '–';
    });
  }

  function renderDetailCards(s) {
    sync($('sv-cards'), dCards, s.backends, function (b) {
      var id = b.id;
      var c = { root: el('article', 'dcard') };
      c.root.style.setProperty('--c', colorOf(id));
      var head = el('div', 'srv-head'), name = el('div', 'srv-name');
      name.appendChild(el('div', 'badge-id', id));
      var tt = el('div'); tt.appendChild(el('div', 'srv-title', 'Server ' + id)); c.addr = el('div', 'srv-addr'); tt.appendChild(c.addr);
      name.appendChild(tt); head.appendChild(name);
      c.tags = el('div', 'tags'); head.appendChild(c.tags);
      c.root.appendChild(head);

      var ms = el('div', 'meters');
      c.cpu = meter(ms, 'CPU'); c.mem = meter(ms, 'RAM (heap)'); c.load = meter(ms, 'Tải');
      c.root.appendChild(ms);
      c.lat = cells(c.root, 'lat', [['avg', 'Độ trễ TB'], ['p50', 'p50'], ['p95', 'p95'], ['p99', 'p99']]);
      c.cnt = cells(c.root, 'counters', [['active', 'Đang xử lý'], ['tunnels', 'WebSocket'], ['total', 'Tổng request'], ['fail', 'Lỗi']]);
      c.probe = el('div', 'probe'); c.root.appendChild(c.probe);

      var acts = el('div', 'dactions');
      c.drain = el('button', 'btn sm');
      c.drain.onclick = function () {
        var on = !c.draining;
        c.drain.disabled = true;
        run(on ? 'drain' : 'undrain', { backendId: id }, on ? 'Server ' + id + ' ngừng nhận request mới' : 'Server ' + id + ' nhận request trở lại')
          .catch(function () {}).then(function () { c.drain.disabled = false; });
      };
      acts.appendChild(c.drain);
      var wb = el('label', 'weight-box'); wb.title = 'Trọng số: dùng cho Weighted Round Robin';
      wb.appendChild(document.createTextNode('Trọng số'));
      c.weight = el('input'); c.weight.type = 'number'; c.weight.min = 1; c.weight.max = 100;
      c.weight.oninput = function () { c.weight.dataset.dirty = '1'; c.wSave.hidden = false; };
      c.weight.onkeydown = function (e) { if (e.key === 'Enter') c.wSave.onclick(); };
      wb.appendChild(c.weight);
      c.wSave = el('button', 'btn sm', 'Lưu'); c.wSave.hidden = true;
      c.wSave.onclick = function () {
        var w = Number(c.weight.value);
        if (!(w >= 1 && w <= 100 && w % 1 === 0)) { toast('Trọng số phải là số nguyên 1–100', true); return; }
        run('set_weight', { backendId: id, weight: w }, 'Trọng số ' + id + ' = ' + w)
          .then(function () { delete c.weight.dataset.dirty; c.wSave.hidden = true; }, function () {});
      };
      wb.appendChild(c.wSave);
      acts.appendChild(wb);
      c.closeWs = el('button', 'btn sm quiet', 'Đóng WS');
      c.closeWs.title = 'Đóng các kết nối WebSocket qua server này (client sẽ tự kết nối lại server khác)';
      c.closeWs.onclick = function () { run('close_tunnels', { backendId: id }, 'Đã đóng WebSocket của ' + id).catch(function () {}); };
      acts.appendChild(c.closeWs);
      acts.appendChild(el('span', 'spacer'));
      var conf = el('span', 'confirm');
      c.rm = el('button', 'btn sm quiet danger', 'Xoá');
      var ask = el('span', 'ask'); ask.hidden = true;
      ask.appendChild(document.createTextNode('Xoá ' + id + '?'));
      var yes = el('button', 'btn sm danger-solid', 'Xoá'), no = el('button', 'btn sm', 'Huỷ');
      ask.appendChild(yes); ask.appendChild(no);
      c.rm.onclick = function () { c.rm.hidden = true; ask.hidden = false; };
      no.onclick = function () { ask.hidden = true; c.rm.hidden = false; };
      yes.onclick = function () {
        ask.hidden = true; c.rm.hidden = false;
        run('remove_backend', { backendId: id }, 'Đang xoá ' + id + ' (chờ xử lý xong request đang chạy)').then(function () { c.root.classList.add('removing'); }, function () {});
      };
      conf.appendChild(c.rm); conf.appendChild(ask);
      acts.appendChild(conf);
      c.root.appendChild(acts);
      return c;
    }, function (c, b) {
      var down = b.status !== 'UP';
      c.root.classList.toggle('down', down);
      c.addr.textContent = b.host + ':' + b.port;
      c.tags.innerHTML = '';
      c.tags.appendChild(statusPill(b));
      var m = b.metrics || {};
      if (m.supported === false) c.tags.appendChild(el('span', 'tag', 'không có /metrics'));
      setMeter(c.cpu, down ? null : m.cpu, fmtPct(m.cpu));
      setMeter(c.mem, down ? null : m.mem, fmtPct(m.mem));
      var inflight = isNum(m.inFlight) ? m.inFlight : b.activeRequests;
      var cap = isNum(m.capacity) ? m.capacity : null;
      setMeter(c.load, down || cap == null ? null : inflight / cap, fmtInt(inflight) + ' / ' + fmtInt(cap) + ' luồng');
      var lm = b.latencyMs || {};
      c.lat.avg.textContent = fmtMs(b.latencyMsEwma);
      c.lat.p50.textContent = fmtMs(lm.p50); c.lat.p95.textContent = fmtMs(lm.p95); c.lat.p99.textContent = fmtMs(lm.p99);
      c.cnt.active.textContent = fmtInt(b.activeRequests);
      c.cnt.tunnels.textContent = fmtInt(b.activeTunnels);
      c.cnt.total.textContent = fmtInt(b.totalRequests);
      c.cnt.fail.textContent = fmtInt(b.failures);
      c.probe.innerHTML = '';
      c.probe.appendChild(document.createTextNode('Health check:'));
      var p = b.lastProbe;
      if (!p) c.probe.appendChild(el('span', null, 'chưa kiểm tra'));
      else {
        c.probe.appendChild(el('span', p.ok ? 'ok' : 'fail', p.ok ? '✓ OK' : '✕ Thất bại'));
        c.probe.appendChild(document.createTextNode((p.error ? '(' + p.error + ') ' : '') + '· ' + p.ms + ' ms · lúc ' + clock(p.at)));
      }
      c.draining = b.draining === true;
      c.drain.textContent = c.draining ? 'Nhận request lại' : 'Ngừng nhận mới';
      c.drain.title = c.draining ? 'Cho server nhận request mới trở lại' : 'Rút tải: không gửi request mới, request đang chạy vẫn xử lý xong (dùng trước khi bảo trì)';
      c.drain.className = 'btn sm' + (c.draining ? ' on' : '');
      if (!c.weight.dataset.dirty && document.activeElement !== c.weight) c.weight.value = b.weight;
      c.closeWs.disabled = !b.activeTunnels;
    });
  }

  // ------------------------------------------------------------------ charts
  var NS = 'http://www.w3.org/2000/svg';
  function svg(tag, attrs, parent) {
    var e = document.createElementNS(NS, tag);
    for (var k in attrs) e.setAttribute(k, attrs[k]);
    if (parent) parent.appendChild(e);
    return e;
  }
  // 4 gridline steps of 1, 2 or 5 x 10^k (integer ticks), at least `floor`
  function niceMax(v, floor) {
    var raw = Math.max(1, Math.max(v, floor || 0) / 4);
    var p = Math.pow(10, Math.floor(Math.log10(raw)));
    var m = [1, 2, 5, 10].find(function (s) { return s * p >= raw; });
    return 4 * m * p;
  }

  /** Time-series line chart over `hist`. opts: key, unit, digits, floor, empty. One y-axis, lines direct-labelled. */
  function LineChart(wrap) {
    var root = svg('svg', { role: 'img' }, wrap);
    var tip = el('div', 'tip'); tip.hidden = true; wrap.appendChild(tip);
    var hoverX = null, geom = null, opts = null;
    wrap.addEventListener('mousemove', function (e) { hoverX = e.clientX - root.getBoundingClientRect().left; draw(); });
    wrap.addEventListener('mouseleave', function () { hoverX = null; tip.hidden = true; draw(); });

    function val(p, id) { var x = p.v[id]; return x ? x[opts.key] : null; }
    function draw(o) {
      if (o) opts = o;
      if (!opts || !wrap.offsetParent) return;
      var w = root.clientWidth, h = root.clientHeight;
      while (root.firstChild) root.removeChild(root.firstChild);
      root.setAttribute('aria-label', opts.label || '');
      var ids = snap ? snap.backends.map(function (b) { return b.id; }) : [];
      var pad = { l: 44, r: 54, t: 12, b: 26 }, pw = w - pad.l - pad.r, ph = h - pad.t - pad.b;
      var tNow = Date.now();
      var pts = hist.filter(function (p) { return tNow - p.t <= HIST_MS; });
      var maxV = 0;
      pts.forEach(function (p) { ids.forEach(function (id) { var v = val(p, id); if (isNum(v)) maxV = Math.max(maxV, v); }); });
      var yMax = niceMax(maxV * 1.1, opts.floor);
      var X = function (t) { return pad.l + pw * (1 - (tNow - t) / HIST_MS); };
      var Y = function (v) { return pad.t + ph * (1 - v / yMax); };
      geom = { X: X, Y: Y, pad: pad, ph: ph, pts: pts, ids: ids, tNow: tNow };
      for (var i = 0; i <= 4; i++) {
        var v = yMax * i / 4, y = Y(v);
        svg('line', { x1: pad.l, x2: pad.l + pw, y1: y, y2: y, class: i === 0 ? 'baseline' : 'gridline' }, root);
        svg('text', { x: pad.l - 8, y: y + 4, 'text-anchor': 'end', class: 'tick' }, root).textContent = Math.round(v);
      }
      [60, 45, 30, 15, 0].forEach(function (s) {
        svg('text', { x: X(tNow - s * 1000), y: h - 6, 'text-anchor': s === 0 ? 'end' : 'middle', class: 'tick' }, root)
          .textContent = s === 0 ? 'bây giờ' : '-' + s + ' s';
      });
      var any = pts.length >= 2 && pts.some(function (p) { return ids.some(function (id) { return isNum(val(p, id)); }); });
      if (!any) {
        svg('text', { x: pad.l + pw / 2, y: pad.t + ph / 2, 'text-anchor': 'middle', class: 'empty' }, root).textContent = opts.empty;
        tip.hidden = true;
        return;
      }
      var ends = [];
      ids.forEach(function (id) {
        var d = '', pen = false, last = null;
        pts.forEach(function (p) {
          var v = val(p, id);
          if (!isNum(v)) { pen = false; return; }   // gap, never plotted as 0
          d += (pen ? 'L' : 'M') + X(p.t).toFixed(1) + ',' + Y(v).toFixed(1);
          pen = true; last = { x: X(p.t), v: v };
        });
        if (d) svg('path', { d: d, class: 'line', stroke: colorOf(id) }, root);
        if (last && tNow - pts[pts.length - 1].t < 3000 && isNum(val(pts[pts.length - 1], id))) ends.push({ id: id, y: Y(last.v), v: last.v, x: last.x });
      });
      ends.sort(function (a, b) { return a.y - b.y; });
      for (var j = 1; j < ends.length; j++) if (ends[j].y - ends[j - 1].y < 14) ends[j].y = ends[j - 1].y + 14;
      var over = ends.length ? ends[ends.length - 1].y - (pad.t + ph) : 0;
      if (over > 0) ends.forEach(function (e) { e.y -= over; });
      ends.forEach(function (e) {
        svg('text', { x: e.x + 6, y: e.y + 4, class: 'endlabel' }, root).textContent = e.id + ' ' + fmt(e.v, opts.digits || 0);
      });
      if (hoverX != null) drawHover();
    }
    function drawHover() {
      var g = geom, best = null, bd = Infinity;
      g.pts.forEach(function (p) { var dx = Math.abs(g.X(p.t) - hoverX); if (dx < bd) { bd = dx; best = p; } });
      if (!best || bd > 40) { tip.hidden = true; return; }
      var x = g.X(best.t);
      svg('line', { x1: x, x2: x, y1: g.pad.t, y2: g.pad.t + g.ph, class: 'cross' }, root);
      g.ids.forEach(function (id) {
        var v = val(best, id);
        if (isNum(v)) svg('circle', { cx: x, cy: g.Y(v), r: 4, fill: colorOf(id), stroke: '#fff', 'stroke-width': 2 }, root);
      });
      tip.innerHTML = '';
      tip.appendChild(el('div', 't', Math.max(0, Math.round((g.tNow - best.t) / 1000)) + ' giây trước'));
      g.ids.slice().sort(function (a, b) { return (val(best, b) || 0) - (val(best, a) || 0); }).forEach(function (id) {
        var v = val(best, id), r = el('div', 'r'), s = el('span'), i = el('i');
        i.style.setProperty('--c', colorOf(id));
        s.appendChild(i); s.appendChild(document.createTextNode('Server ' + id)); r.appendChild(s);
        r.appendChild(el('b', null, isNum(v) ? fmt(v, opts.digits || 0) + ' ' + opts.unit : '–'));
        tip.appendChild(r);
      });
      tip.hidden = false;
      var left = x + 14; if (left + 160 > wrap.clientWidth) left = x - 170;
      tip.style.left = left + 'px'; tip.style.top = (g.pad.t + 4) + 'px';
    }
    return { draw: draw };
  }

  function legend(box) {
    var ids = snap ? snap.backends.map(function (b) { return b.id; }) : [];
    var sig = ids.join(',');
    if (box.dataset.sig === sig) return;
    box.dataset.sig = sig;
    box.innerHTML = '';
    ids.forEach(function (id) {
      var s = el('span'), i = el('i'); i.style.setProperty('--c', colorOf(id));
      s.appendChild(i); s.appendChild(document.createTextNode('Server ' + id)); box.appendChild(s);
    });
  }

  var METRICS = {
    rps: { key: 'rps', unit: 'req/s', digits: 0, floor: 4, title: 'Lưu lượng từng server', sub: 'request / giây, 60 giây gần nhất', empty: 'Chưa có lưu lượng' },
    cpu: { key: 'cpu', unit: '%', digits: 1, floor: 4, title: 'CPU từng server', sub: '% CPU của tiến trình server (làm mịn), 60 giây gần nhất', empty: 'Server chưa gửi số liệu CPU' },
    mem: { key: 'mem', unit: '%', digits: 0, floor: 20, title: 'RAM từng server', sub: '% heap Java đang dùng, 60 giây gần nhất', empty: 'Server chưa gửi số liệu RAM' },
    p95: { key: 'p95', unit: 'ms', digits: 1, floor: 4, title: 'Độ trễ p95 từng server', sub: '95% request nhanh hơn mức này (đo tại LB), 60 giây gần nhất', empty: 'Chưa có request nào để đo độ trễ' },
    inflight: { key: 'inflight', unit: 'req', digits: 0, floor: 4, title: 'Request đang xử lý', sub: 'số request đang chờ server trả lời, 60 giây gần nhất', empty: 'Chưa có số liệu' }
  };
  var svMetric = 'rps';
  var ovChart = LineChart($('ov-chart'));
  var svChart = LineChart($('sv-chart'));
  document.querySelectorAll('#sv-metric button').forEach(function (b) {
    b.onclick = function () {
      svMetric = b.dataset.m;
      document.querySelectorAll('#sv-metric button').forEach(function (x) { x.classList.toggle('on', x === b); });
      redrawCharts();
    };
  });
  function redrawCharts() {
    if (page === 'overview') {
      legend($('ov-legend'));
      var o = METRICS.rps;
      ovChart.draw({ key: o.key, unit: o.unit, digits: 0, floor: 4, label: 'Request mỗi giây của từng server', empty: 'Chưa có lưu lượng: gửi request qua cổng 8080 hoặc mở "Công cụ demo"' });
    } else if (page === 'servers') {
      legend($('sv-legend'));
      var m = METRICS[svMetric];
      $('sv-chart-title').textContent = m.title;
      $('sv-chart-sub').textContent = m.sub;
      svChart.draw({ key: m.key, unit: m.unit, digits: m.digits, floor: m.floor, label: m.title, empty: m.empty });
    } else if (page === 'experiments') {
      drawExpChart();
    }
  }
  window.addEventListener('resize', redrawCharts);

  // ------------------------------------------------------------------ events
  var eventCount = 0;
  function eventText(e) {
    var d = e.data || {}, id = e.backendId;
    switch (e.kind) {
      case 'BACKEND_UP': return ['Server ' + id + (/again/.test(e.message) ? ' hoạt động trở lại' : ' sẵn sàng nhận request'), 'good'];
      case 'BACKEND_DOWN': return ['Server ' + id + ' ngừng nhận request: health check thất bại (' + (d.reason || 'unhealthy') + ')', 'critical'];
      case 'ALL_BACKENDS_DOWN': return ['Tất cả server đều ngừng: client nhận lỗi 503', 'critical'];
      case 'ALGORITHM_CHANGED': return ['Đổi thuật toán: ' + algName(d.from) + ' → ' + algName(d.to), 'info'];
      case 'WEIGHT_CHANGED': return ['Trọng số server ' + id + ': ' + d.from + ' → ' + d.to, 'info'];
      case 'BACKEND_DRAINING': return ['Server ' + id + ' đang rút tải: không nhận request mới', 'serious'];
      case 'BACKEND_UNDRAINED': return ['Server ' + id + ' nhận request trở lại', 'good'];
      case 'BACKEND_REGISTERED': return ['Thêm server ' + id + (d.host ? ' (' + d.host + ':' + d.port + ')' : ''), 'info'];
      case 'BACKEND_REMOVED': return ['Đã xoá server ' + id, 'info'];
      case 'RATE_LIMITED': return ['Client ' + d.ip + ' bị chặn ' + d.denied + ' lần trong ' + d.windowSec + ' giây (gửi quá nhanh)', 'serious'];
      case 'RATE_LIMIT_CHANGED': return ['Đổi cấu hình giới hạn request', 'info'];
      case 'SCORING_CHANGED': return ['Đổi cấu hình DWS', 'info'];
      case 'EXPERIMENT_RECORDED': return ['Ghi kết quả thí nghiệm ' + (d.scenario || ''), 'info'];
      case 'EXPERIMENTS_CLEARED': return ['Đã xoá kết quả thí nghiệm', 'info'];
      default: return [e.message, e.level === 'ERROR' ? 'critical' : e.level === 'WARN' ? 'serious' : 'info'];
    }
  }
  function onEvent(e) {
    var list = $('events'), tx = eventText(e);
    var li = el('li', tx[1]);
    li.title = e.message;
    li.appendChild(el('span', 'time', clock(e.ts)));
    li.appendChild(el('span', null, tx[0]));
    list.insertBefore(li, list.firstChild);
    while (list.children.length > 60) list.removeChild(list.lastChild);
    eventCount++;
  }

  // ------------------------------------------------------------------ settings
  $('alg-quick').onchange = function () {
    var a = this.value;
    run('set_algorithm', { algorithm: a }, 'Thuật toán: ' + algName(a)).catch(function () { if (snap) $('alg-quick').value = snap.algorithm; });
    this.blur();
  };
  function buildAlgList() {
    var box = $('alg-list');
    box.innerHTML = '';
    (hello.algorithms || []).forEach(function (a) {
      var b = el('button', 'alg');
      b.type = 'button'; b.dataset.alg = a; b.setAttribute('role', 'radio');
      var t = el('div', 't'); t.appendChild(el('span', 'radio')); t.appendChild(document.createTextNode(algName(a)));
      if (a === hello.defaultAlgorithm) t.appendChild(el('span', 'tag', 'mặc định'));
      b.appendChild(t);
      b.appendChild(el('div', 'd', ALG[a] ? ALG[a][1] : ''));
      b.onclick = function () { if (!b.classList.contains('on')) run('set_algorithm', { algorithm: a }, 'Thuật toán: ' + algName(a)).catch(function () {}); };
      box.appendChild(b);
    });
  }
  var rlDirty = false, swDirty = false, selection = 'P2C';
  ['rl-enabled', 'rl-exempt', 'rl-capacity', 'rl-refill'].forEach(function (id) { $(id).addEventListener('input', function () { rlDirty = true; }); });
  ['sw-cpu', 'sw-mem', 'sw-load', 'sw-latency'].forEach(function (id) { $(id).addEventListener('input', function () { swDirty = true; }); });
  function msg(id, text, cls) { var e = $(id); e.textContent = text || ''; e.className = 'form-msg' + (cls ? ' ' + cls : ''); }

  function renderSettings(s) {
    document.querySelectorAll('#alg-list .alg').forEach(function (b) {
      var on = b.dataset.alg === s.algorithm; b.classList.toggle('on', on); b.setAttribute('aria-checked', on);
    });
    if (!rlDirty) {
      $('rl-enabled').checked = s.rateLimit.enabled;
      $('rl-exempt').checked = s.rateLimit.exemptLoopback;
      $('rl-capacity').value = s.rateLimit.capacity;
      $('rl-refill').value = s.rateLimit.refillPerSecond;
    }
    var top = s.topRateLimited || [];
    $('rl-top').textContent = top.length ? 'Bị chặn nhiều nhất: ' + top.map(function (o) { return o.ip + ' (' + o.denied + ' lần)'; }).join(', ') : 'Chưa có client nào bị chặn.';
    if (s.scoring) {
      if (!swDirty) ['cpu', 'mem', 'load', 'latency'].forEach(function (k) { $('sw-' + k).value = s.scoring.weights[k]; });
      selection = s.scoring.selection;
      document.querySelectorAll('#sel-seg button').forEach(function (b) { b.classList.toggle('on', b.dataset.sel === selection); });
    }
  }
  $('rl-form').onsubmit = function (e) {
    e.preventDefault();
    var cap = Number($('rl-capacity').value), refill = Number($('rl-refill').value);
    if (!(cap >= 1) || !(refill > 0)) { msg('rl-msg', 'Số request dồn ≥ 1 và hồi lại > 0', 'err'); return; }
    send('set_rate_limit', { enabled: $('rl-enabled').checked, exemptLoopback: $('rl-exempt').checked, capacity: cap, refillPerSecond: refill })
      .then(function () { rlDirty = false; msg('rl-msg', 'Đã áp dụng', 'ok'); }, function (err) { msg('rl-msg', err, 'err'); });
  };
  $('sw-form').onsubmit = function (e) {
    e.preventDefault();
    var p = {}, bad = false;
    ['cpu', 'mem', 'load', 'latency'].forEach(function (k) { var v = Number($('sw-' + k).value); if ($('sw-' + k).value === '' || !(v >= 0)) bad = true; p[k] = v; });
    if (bad || !(p.cpu + p.mem + p.load + p.latency > 0)) { msg('sw-msg', 'Nhập số ≥ 0, không được đều bằng 0', 'err'); return; }
    send('set_scoring_weights', p).then(function () { swDirty = false; msg('sw-msg', 'Đã lưu (đã chuẩn hoá về tổng 1)', 'ok'); }, function (err) { msg('sw-msg', err, 'err'); });
  };
  document.querySelectorAll('#sel-seg button').forEach(function (b) {
    b.onclick = function () {
      if (b.dataset.sel === selection) return;
      send('set_scoring_selection', { selection: b.dataset.sel }).then(function () { msg('sw-msg', 'Đã đổi cách chọn server', 'ok'); }, function (err) { msg('sw-msg', err, 'err'); });
    };
  });

  $('add-form').onsubmit = function (e) {
    e.preventDefault();
    var id = $('add-id').value.trim(), host = $('add-host').value.trim();
    var port = Number($('add-port').value), weight = Number($('add-weight').value);
    if (!/^[A-Za-z0-9_-]{1,16}$/.test(id)) { msg('add-msg', 'ID gồm chữ, số, - hoặc _ (tối đa 16 ký tự)', 'err'); return; }
    if (!host) { msg('add-msg', 'Nhập địa chỉ server', 'err'); return; }
    if (!(port >= 1 && port <= 65535 && port % 1 === 0)) { msg('add-msg', 'Cổng phải từ 1 đến 65535', 'err'); return; }
    if (!(weight >= 1 && weight <= 100 && weight % 1 === 0)) { msg('add-msg', 'Trọng số phải từ 1 đến 100', 'err'); return; }
    msg('add-msg', 'Đang thêm…');
    send('add_backend', { id: id, host: host, port: port, weight: weight }).then(function () {
      msg('add-msg', 'Đã thêm ' + id + '. LB sẽ gửi request khi health check đạt.', 'ok');
      $('add-id').value = ''; $('add-port').value = '';
    }, function (err) { msg('add-msg', err, 'err'); });
  };

  // ------------------------------------------------------------------ experiments
  var expGroups = [], expScenario = '';
  function mean(list, key) {
    var s = 0, n = 0;
    list.forEach(function (r) { if (isNum(r[key])) { s += r[key]; n++; } });
    return n ? s / n : null;
  }
  function onExperiments(m) {
    var map = {}, order = [];
    (m.results || []).forEach(function (r) {
      if (!r) return;
      var k = [r.scenario, r.label, r.algorithm].join('\u0000');
      if (!map[k]) { map[k] = { scenario: String(r.scenario), label: String(r.label), algorithm: String(r.algorithm), runs: [] }; order.push(k); }
      map[k].runs.push(r);
    });
    expGroups = order.map(function (k) { return map[k]; }).sort(function (a, b) {
      return a.scenario.localeCompare(b.scenario) || a.label.localeCompare(b.label) || a.algorithm.localeCompare(b.algorithm);
    });
    expGroups.forEach(function (g) {
      var req = 0, err = 0, sh = {}, shN = {};
      g.runs.forEach(function (r) {
        req += r.requests || 0; err += r.errors || 0;
        Object.keys(r.share || {}).forEach(function (id) { if (isNum(r.share[id])) { sh[id] = (sh[id] || 0) + r.share[id]; shN[id] = (shN[id] || 0) + 1; } });
      });
      g.p95 = mean(g.runs, 'p95'); g.p50 = mean(g.runs, 'p50'); g.tp = mean(g.runs, 'throughput');
      g.errRate = req ? err / req : null;
      g.share = Object.keys(sh).sort().map(function (id) { return id + ' ' + Math.round(sh[id] / shN[id] * 100) + '%'; }).join(' · ');
    });
    var body = $('exp-body');
    body.innerHTML = '';
    if (!expGroups.length) {
      var tr0 = el('tr'), td0 = el('td', 'empty', 'Chưa có kết quả. Chạy loadgen experiment để ghi kết quả vào đây.'); td0.colSpan = 9; tr0.appendChild(td0); body.appendChild(tr0);
    }
    expGroups.forEach(function (g) {
      var tr = el('tr');
      [g.scenario, g.label, algName(g.algorithm), String(g.runs.length), fmtMs(g.p95), fmtMs(g.p50), isNum(g.tp) ? fmt(g.tp, 0) + ' req/s' : '–',
        g.errRate == null ? '–' : (g.errRate * 100).toFixed(2) + '%', g.share || '–'].forEach(function (t, i) {
        tr.appendChild(el('td', i >= 3 && i <= 7 ? 'n' : '', t));
      });
      body.appendChild(tr);
    });
    var names = [];
    expGroups.forEach(function (g) { if (names.indexOf(g.scenario) < 0) names.push(g.scenario); });
    var sel = $('exp-scenario');
    sel.innerHTML = '';
    names.forEach(function (n) { var o = el('option', null, n); o.value = n; sel.appendChild(o); });
    if (names.indexOf(expScenario) < 0) expScenario = names[0] || '';
    sel.value = expScenario;
    sel.parentNode.hidden = !names.length;
    if (page === 'experiments') drawExpChart();
  }
  $('exp-scenario').onchange = function () { expScenario = this.value; drawExpChart(); };

  var expRoot = svg('svg', { role: 'img', 'aria-label': 'Độ trễ p95 trung bình theo thuật toán' }, $('exp-chart'));
  function drawExpChart() {
    var root = expRoot, w = root.clientWidth, h = root.clientHeight;
    if (!w) return;
    while (root.firstChild) root.removeChild(root.firstChild);
    var byAlg = {}, algs = [];
    expGroups.forEach(function (g) {
      if (g.scenario !== expScenario) return;
      if (!byAlg[g.algorithm]) { byAlg[g.algorithm] = []; algs.push(g.algorithm); }
      byAlg[g.algorithm] = byAlg[g.algorithm].concat(g.runs);
    });
    var pad = { l: 44, r: 12, t: 22, b: 28 }, pw = w - pad.l - pad.r, ph = h - pad.t - pad.b;
    if (!algs.length) {
      svg('text', { x: w / 2, y: h / 2, 'text-anchor': 'middle', class: 'empty' }, root).textContent = 'Chưa có kết quả thí nghiệm';
      return;
    }
    var vals = algs.map(function (a) { return mean(byAlg[a], 'p95'); });
    var yMax = niceMax(Math.max.apply(null, vals.map(function (v) { return v || 0; })) * 1.1, 4);
    var Y = function (v) { return pad.t + ph * (1 - v / yMax); };
    for (var i = 0; i <= 4; i++) {
      var v = yMax * i / 4;
      svg('line', { x1: pad.l, x2: pad.l + pw, y1: Y(v), y2: Y(v), class: i === 0 ? 'baseline' : 'gridline' }, root);
      svg('text', { x: pad.l - 8, y: Y(v) + 4, 'text-anchor': 'end', class: 'tick' }, root).textContent = Math.round(v);
    }
    var slot = pw / algs.length, bw = Math.min(64, slot * 0.5);
    algs.forEach(function (a, k) {
      var cx = pad.l + slot * k + slot / 2, v = vals[k] || 0, y = Y(v), bh = pad.t + ph - y;
      var r = Math.min(4, bh / 2);
      // rounded top, square base anchored to the baseline
      var d = 'M' + (cx - bw / 2) + ',' + (pad.t + ph) + 'V' + (y + r) + 'Q' + (cx - bw / 2) + ',' + y + ' ' + (cx - bw / 2 + r) + ',' + y +
        'H' + (cx + bw / 2 - r) + 'Q' + (cx + bw / 2) + ',' + y + ' ' + (cx + bw / 2) + ',' + (y + r) + 'V' + (pad.t + ph) + 'Z';
      var bar = svg('path', { d: d, class: 'bar-rect' }, root);
      svg('title', {}, bar).textContent = algName(a) + ': p95 trung bình ' + fmtMs(vals[k]) + ' (' + byAlg[a].length + ' lần chạy)';
      svg('text', { x: cx, y: y - 6, 'text-anchor': 'middle', class: 'barlabel' }, root).textContent = fmtMs(vals[k]);
      svg('text', { x: cx, y: h - 8, 'text-anchor': 'middle', class: 'tick' }, root).textContent = algName(a);
    });
  }
  (function () {
    var box = $('exp-clear-box'), btn = $('exp-clear'), ask = box.querySelector('.ask');
    btn.onclick = function () { btn.hidden = true; ask.hidden = false; };
    $('exp-clear-no').onclick = function () { ask.hidden = true; btn.hidden = false; };
    $('exp-clear-yes').onclick = function () { ask.hidden = true; btn.hidden = false; run('clear_experiments', {}, 'Đã xoá kết quả thí nghiệm').catch(function () {}); };
  })();

  // ------------------------------------------------------------------ demo drawer (demo-console API)
  var DEMO = params.get('demo') && params.get('demo').indexOf('http') === 0 ? params.get('demo').replace(/\/$/, '') : location.protocol + '//' + location.hostname + ':8090';
  var demoOpen = false, demoTimer = null, demoState = null, demoBusy = {};
  function setDrawer(open) {
    demoOpen = open;
    $('drawer').hidden = !open;
    $('app').classList.toggle('drawer-open', open);
    $('demo-toggle').classList.toggle('on', open);
    try { localStorage.setItem('lb.demoOpen', open ? '1' : ''); } catch (e) { /* private mode */ }
    clearTimeout(demoTimer);
    if (open) demoPoll();
    setTimeout(redrawCharts, 220);
  }
  $('demo-toggle').onclick = function () { setDrawer(!demoOpen); };
  $('drawer-close').onclick = function () { setDrawer(false); };
  document.addEventListener('keydown', function (e) { if (e.key === 'Escape' && demoOpen) setDrawer(false); });

  function demoPoll() {
    fetch(DEMO + '/api/state', { cache: 'no-store' }).then(function (r) { return r.json(); })
      .then(function (s) { demoState = s; renderDemo(s); }, function () { demoState = null; renderDemo(null); })
      .then(function () { if (demoOpen) demoTimer = setTimeout(demoPoll, 800); });
  }
  function demoAct(body, btn) {
    if (['hit', 'load', 'burst'].includes(body.action)) {
      body.task = $('d-task').value;
      body.mode = $('d-mode').value;
    }
    var key = JSON.stringify(body);
    if (demoBusy[key]) return Promise.resolve(null);
    demoBusy[key] = true;
    if (btn) btn.disabled = true;
    return fetch(DEMO + '/api/action', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: key })
      .then(function (r) { return r.text().then(function (t) { var j; try { j = JSON.parse(t); } catch (e) { j = { ok: false, error: t }; } if (!r.ok || j.ok === false) throw new Error(j.error || t || r.status); return j; }); })
      .then(function (j) { clearTimeout(demoTimer); demoPoll(); return j; })
      .catch(function (e) { toast('Không thực hiện được: ' + e.message, true); return null; })
      .finally(function () { demoBusy[key] = false; if (btn) btn.disabled = false; });
  }

  $('d-hit').onclick = function () {
    var box = $('d-hit-result');
    demoAct({ action: 'hit', n: 9 }, this).then(function (j) {
      if (!j) return;
      box.innerHTML = '';
      j.sequence.forEach(function (s, i) {
        var c = el('span', 'seqchip' + (s.ok ? '' : ' fail'), s.ok ? s.by : '✕');
        if (s.by) c.style.setProperty('--c', colorOf(s.by));
        c.style.animationDelay = (i * 45) + 'ms';
        c.title = s.ok ? 'Server ' + s.by + ' · ' + s.task + ' · ' + s.ms + ' ms' : 'Thất bại';
        box.appendChild(c);
      });
    });
  };
  document.querySelectorAll('#d-load button').forEach(function (b) { b.onclick = function () { demoAct({ action: 'load', rps: Number(b.dataset.rps) }, b); }; });
  $('d-burst').onclick = function () { demoAct({ action: 'burst', n: 2000, concurrency: 16 }, this); };
  document.querySelectorAll('#d-weak button').forEach(function (b) {
    b.onclick = function () { demoAct({ action: 'weak', id: b.dataset.id }, b).then(function (j) { if (j) toast('Server ' + b.dataset.id + ' giờ là server yếu'); }); };
  });
  $('d-reset').onclick = function () { demoAct({ action: 'reset' }, this).then(function (j) { if (j) toast('Đã khôi phục tất cả server'); }); };
  $('d-clear').onclick = function () { $('d-hit-result').innerHTML = ''; demoAct({ action: 'clear' }, this); };

  var fRows = {};
  function renderDemo(s) {
    $('demo-off').hidden = !!s;
    $('demo-on').hidden = !s;
    $('demo-status').textContent = s ? 'tạo tải và gây sự cố để xem LB xử lý' : 'không kết nối được ' + DEMO;
    if (!s) return;
    var st = $('d-stats');
    st.innerHTML = '';
    [['Thành công', fmtInt(s.client.ok), false], ['Thất bại', fmtInt(s.client.failed), s.client.failed > 0], ['p95 (10 giây)', fmtMs(s.client.p95), false]].forEach(function (x) {
      var d = el('div', x[2] ? 'bad' : ''); d.appendChild(el('div', 'k', x[0])); d.appendChild(el('div', 'v', x[1])); st.appendChild(d);
    });
    document.querySelectorAll('#d-load button').forEach(function (b) { b.classList.toggle('on', Number(b.dataset.rps) === s.client.loadRps); });
    renderBurst(s.burst);
    sync($('d-faults'), fRows, s.backends, function (b) {
      var id = b.id, r = { root: el('div', 'frow') };
      r.root.style.setProperty('--c', colorOf(id));
      r.root.appendChild(el('div', 'badge-id', id));
      var right = el('div');
      r.state = el('div', 'fstate'); right.appendChild(r.state);
      var btns = el('div', 'fbtns');
      r.kill = el('button', 'btn'); r.slow = el('button', 'btn'); r.sick = el('button', 'btn');
      r.kill.title = 'Tắt đột ngột container của server (như máy chủ bị sập)';
      r.slow.title = 'Mỗi request chờ thêm 300 ms';
      r.sick.title = 'Server vẫn chạy nhưng báo health check thất bại';
      btns.appendChild(r.kill); btns.appendChild(r.slow); btns.appendChild(r.sick);
      right.appendChild(btns); r.root.appendChild(right);
      r.kill.onclick = function () { demoAct({ action: r.off ? 'revive' : 'kill', id: id }, r.kill); };
      r.slow.onclick = function () { demoAct(r.slowOn ? { action: 'fast', id: id } : { action: 'slow', id: id, ms: 300 }, r.slow); };
      r.sick.onclick = function () { demoAct({ action: r.sickOn ? 'heal' : 'sick', id: id }, r.sick); };
      return r;
    }, function (r, b) {
      var f = b.faults || {};
      r.off = b.container === false;
      r.slowOn = f.delayMs >= 100;
      r.sickOn = f.healthy === false;
      var txt = [], cls = '';
      if (r.off) { txt.push('Container đã tắt'); cls = 'bad'; }
      else {
        if (r.sickOn) { txt.push('Health check hỏng'); cls = 'bad'; }
        if (f.cpuWorkMs >= 10) { txt.push('CPU nặng ' + f.cpuWorkMs + ' ms/request'); cls = cls || 'warn'; }
        if (r.slowOn) { txt.push('Chậm +' + f.delayMs + ' ms'); cls = cls || 'warn'; }
      }
      r.root.classList.toggle('off', r.off);
      r.state.className = 'fstate ' + cls;
      r.state.textContent = txt.length ? txt.join(' · ') : (b.container == null ? 'Không rõ trạng thái container' : 'Bình thường');
      r.kill.textContent = r.off ? 'Bật lại' : 'Tắt';
      r.kill.className = 'btn ' + (r.off ? 'revive' : 'danger');
      r.slow.textContent = r.slowOn ? 'Bỏ chậm' : 'Làm chậm';
      r.slow.className = 'btn' + (r.slowOn ? ' on' : '');
      r.sick.textContent = r.sickOn ? 'Chữa health' : 'Hỏng health';
      r.sick.className = 'btn' + (r.sickOn ? ' on' : '');
      r.slow.disabled = r.sick.disabled = r.off;
    });
    var ol = $('d-events'), list = s.events || [];
    var sig = list.length ? list[0].t + ':' + list.length : 'empty';
    if (ol.dataset.sig !== sig) {
      ol.dataset.sig = sig;
      ol.innerHTML = '';
      if (!list.length) ol.appendChild(el('li', 'none', 'Chưa có thao tác nào.'));
      list.forEach(function (e) { var li = el('li', e.kind); li.appendChild(el('span', 'time', hhmmss(e.t))); li.appendChild(el('span', null, e.text)); ol.appendChild(li); });
    }
  }
  function renderBurst(b) {
    var prog = $('d-burst-progress'), box = $('d-burst-result'), btn = $('d-burst');
    if (!b) { prog.hidden = true; box.innerHTML = ''; delete box.dataset.at; btn.textContent = 'Chạy tải mạnh'; btn.disabled = false; return; }
    if (b.running) {
      prog.hidden = false; prog.firstChild.style.width = (100 * b.done / b.n) + '%';
      btn.textContent = 'Đang chạy… ' + b.done + ' / ' + b.n; btn.disabled = true;
      return;
    }
    prog.hidden = true; btn.textContent = 'Chạy tải mạnh'; btn.disabled = false;
    if (box.dataset.at === String(b.at)) return;
    box.dataset.at = b.at;
    box.innerHTML = '';
    var l1 = el('div', 'line1');
    l1.appendChild(el('span', null, (b.failed ? '⚠ ' : '✓ ') + fmtInt(b.ok) + '/' + fmtInt(b.n) + ' thành công · ' + b.seconds + ' s'));
    l1.appendChild(el('span', null, algName(b.algorithm || '')));
    box.appendChild(l1);
    var pc = el('div', 'pcts');
    [['p50', b.p50], ['p95', b.p95], ['p99', b.p99]].forEach(function (p) {
      var d = el('div'); d.appendChild(el('div', 'k', 'Độ trễ ' + p[0])); d.appendChild(el('div', 'v', fmtMs(p[1]))); pc.appendChild(d);
    });
    box.appendChild(pc);
    if (b.taskP95) {
      box.appendChild(el('div', 'small', b.task + ' · ' + b.mode + ' · P95'));
      Object.entries(b.taskP95).forEach(function (entry) {
        box.appendChild(el('div', 'small muted', entry[0] + ' · ' + fmtMs(entry[1])));
      });
    }
    var st = el('div', 'stack');
    st.title = 'Tỉ lệ request mỗi server nhận';
    Object.keys(b.share || {}).sort().forEach(function (id) {
      var v = b.share[id];
      if (!v) return;
      var d = el('div', null, id + ' ' + Math.round(v) + '%');
      d.style.setProperty('--c', colorOf(id)); d.style.flex = String(v);
      st.appendChild(d);
    });
    box.appendChild(st);
  }

  // ------------------------------------------------------------------ start
  route();
  connect();
  var wantDemo = params.get('demo') != null;
  try { wantDemo = wantDemo || localStorage.getItem('lb.demoOpen') === '1'; } catch (e) { /* private mode */ }
  if (wantDemo) setDrawer(true);
  setInterval(function () { if (snap) redrawCharts(); }, 1000);
})();
