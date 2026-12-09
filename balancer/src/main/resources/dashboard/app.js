// LTM LB dashboard: WebSocket /ws/admin → snapshots, events, acks; commands for algorithm, weights, rate limit.
(function () {
  'use strict';
  var COLORS = { A: '#1565c0', B: '#2e7d32', C: '#e65100', D: '#6a1b9a' };
  var ws = null, attempt = 0, cmdSeq = 0, pending = {};
  var $ = function (id) { return document.getElementById(id); };
  var algSel = $('algorithm');
  var cards = {};
  var rlDirty = false;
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
    };
  }

  function send(action, params, label) {
    if (!ws || ws.readyState !== 1) { toast('Not connected', true); return; }
    var id = 'c-' + (++cmdSeq);
    pending[id] = label || action;
    ws.send(JSON.stringify({ type: 'command', id: id, action: action, params: params }));
  }

  function onAck(m) {
    var label = pending[m.id] || m.id; delete pending[m.id];
    if (m.ok) toast('✔ ' + label);
    else toast('✘ ' + label + ': ' + (m.error ? m.error.code + ' – ' + m.error.message : 'failed'), true);
  }

  function onHello(m) {
    algSel.innerHTML = '';
    m.algorithms.forEach(function (a) {
      var o = document.createElement('option'); o.value = a; o.textContent = a; algSel.appendChild(o);
    });
    $('events').innerHTML = '';
  }

  algSel.onchange = function () { send('set_algorithm', { algorithm: algSel.value }, 'algorithm → ' + algSel.value); };

  function fmtNum(n) { return n >= 10000 ? (n / 1000).toFixed(1) + 'k' : String(n); }

  function onSnapshot(s) {
    if (document.activeElement !== algSel) algSel.value = s.algorithm;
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
    var seen = {};
    s.backends.forEach(function (b) { seen[b.id] = true; renderBackend(b); });
    Object.keys(cards).forEach(function (id) { if (!seen[id]) { cards[id].root.remove(); delete cards[id]; } });
    if (!rlDirty) {
      $('rl-enabled').checked = s.rateLimit.enabled;
      $('rl-exempt').checked = s.rateLimit.exemptLoopback;
      $('rl-capacity').value = s.rateLimit.capacity;
      $('rl-refill').value = s.rateLimit.refillPerSecond;
    }
    $('rl-top').textContent = s.topRateLimited.length ? 'Top limited: ' + s.topRateLimited.map(function (o) { return o.ip + ' (' + o.denied + ')'; }).join(', ') : 'No client has been rate-limited.';
  }

  function el(tag, cls, text) { var e = document.createElement(tag); if (cls) e.className = cls; if (text !== undefined) e.textContent = text; return e; }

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
      c.probe = el('div', 'probe'); c.root.appendChild(c.probe);
      cards[b.id] = c;
      $('backends').appendChild(c.root);
    }
    c.draining = b.draining === true;
    c.root.className = 'card ' + b.status + (c.draining ? ' draining' : '');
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
