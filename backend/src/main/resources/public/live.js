// Demo page: shows which backend holds the live WebSocket and reconnects with full-jitter exponential backoff.
(function () {
  'use strict';
  var COLORS = { A: '#1565c0', B: '#2e7d32', C: '#e65100', D: '#6a1b9a' };
  var badge = document.getElementById('badge');
  var stateEl = document.getElementById('state');
  var tickEl = document.getElementById('tick');
  var historyEl = document.getElementById('history');
  var urlEl = document.getElementById('url');
  var attempt = 0;
  var lastServer = null;
  var disconnectedAt = null;
  var countdown = null;
  var everConnected = false;

  var proto = location.protocol === 'https:' ? 'wss://' : 'ws://';
  var url = proto + location.host + '/ws/live';
  urlEl.textContent = url;

  function hhmmss() {
    var d = new Date();
    return [d.getHours(), d.getMinutes(), d.getSeconds()].map(function (n) { return (n < 10 ? '0' : '') + n; }).join(':');
  }

  function log(text) {
    var li = document.createElement('li');
    li.textContent = hhmmss() + ' ' + text;
    historyEl.insertBefore(li, historyEl.firstChild);
    while (historyEl.children.length > 50) { historyEl.removeChild(historyEl.lastChild); }
  }

  function setState(text, cls) {
    stateEl.textContent = text;
    stateEl.className = 'state ' + (cls || '');
  }

  function showServer(id, color) {
    badge.textContent = id || '?';
    badge.style.background = color || COLORS[id] || '#9e9e9e';
  }

  function connect() {
    setState('CONNECTING…');
    var ws;
    try { ws = new WebSocket(url); } catch (e) { scheduleReconnect(1006); return; }
    ws.onopen = function () { attempt = 0; };
    ws.onmessage = function (ev) {
      var m;
      try { m = JSON.parse(ev.data); } catch (e) { return; }
      if (m.type === 'welcome') {
        showServer(m.server, m.color);
        setState('CONNECTED', 'ok');
        if (!everConnected) {
          log('connected to ' + m.server);
        } else {
          var after = disconnectedAt ? ((Date.now() - disconnectedAt) / 1000).toFixed(1) : '?';
          log('reconnected to ' + m.server + ' after ' + after + ' s');
        }
        everConnected = true;
        lastServer = m.server;
      } else if (m.type === 'tick') {
        tickEl.textContent = 'tick from ' + m.server + ' · uptime ' + m.uptimeSec + ' s · ' + m.clientsOnServer +
          ' clients on server · session ' + m.sessionAgeSec + ' s';
      }
    };
    ws.onclose = function (ev) { scheduleReconnect(ev.code); };
    ws.onerror = function () { /* onclose follows */ };
  }

  function scheduleReconnect(code) {
    if (disconnectedAt === null || everConnected) { disconnectedAt = Date.now(); }
    if (lastServer !== null) { log('disconnected from ' + lastServer + ' (' + code + ')'); lastServer = null; }
    showServer('…', '#9e9e9e');
    var delay = Math.random() * Math.min(8000, 500 * Math.pow(2, attempt));
    attempt++;
    var until = Date.now() + delay;
    clearInterval(countdown);
    countdown = setInterval(function () {
      var left = Math.max(0, until - Date.now());
      setState('RECONNECTING in ' + (left / 1000).toFixed(1) + ' s', 'bad');
      if (left <= 0) { clearInterval(countdown); }
    }, 100);
    setTimeout(function () { clearInterval(countdown); connect(); }, delay);
  }

  // "Send 10 HTTP requests": sequential fetches over the browser's keep-alive connection
  var btn = document.getElementById('send10');
  var answers = document.getElementById('answers');
  btn.onclick = async function () {
    btn.disabled = true;
    answers.innerHTML = '';
    for (var i = 1; i <= 10; i++) {
      var li = document.createElement('li');
      try {
        var r = await fetch('/api/info', { cache: 'no-store' });
        var by = r.headers.get('X-Served-By') || '?';
        li.textContent = '#' + i + ' → HTTP ' + r.status + ' served by';
        var s = document.createElement('span');
        s.textContent = by;
        s.style.background = COLORS[by] || '#455a64';
        li.appendChild(s);
      } catch (e) {
        li.textContent = '#' + i + ' → error ' + e;
      }
      answers.appendChild(li);
    }
    btn.disabled = false;
  };

  connect();
})();
