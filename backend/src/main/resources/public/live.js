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

  const get = id => document.getElementById(id);
  const task = get('task'), mode = get('mode'), target = get('target');
  const result = get('task-result'), image = get('resized');
  const sizes = {light: ['512 × 512', '256x256'], medium: ['1920 × 1080', '640x360'], heavy: ['2560 × 1440', '1280x720']};
  let objectURL;
  function resetOutput() {
    if (objectURL) URL.revokeObjectURL(objectURL);
    objectURL = null;
    image.removeAttribute('src');
    image.hidden = true;
    get('output-caption').textContent = 'Chọn Xử lý ảnh để so sánh';
    result.textContent = '';
  }
  function configure() {
    resetOutput();
    const resize = task.value === 'image/resize';
    get('previews').hidden = get('target-field').hidden = !resize;
    get('mode-field').hidden = task.value === 'info';
    get('run-task').textContent = resize ? 'Xử lý ảnh' : 'Gửi yêu cầu';
    if (resize) {
      const [label, size] = sizes[mode.value];
      target.value = size;
      get('source-caption').textContent = 'Ảnh gốc · ' + label;
      get('original').src = '/api/image/resize?output=original&mode=' + mode.value;
    }
  }
  task.onchange = mode.onchange = configure;
  target.onchange = resetOutput;
  configure();
  get('task-form').onsubmit = async function (event) {
    event.preventDefault();
    resetOutput();
    const controls = Array.from(this.elements);
    controls.forEach(c => c.disabled = true);
    result.textContent = 'Đang xử lý…';
    try {
      const resize = task.value === 'image/resize';
      const url = '/api/' + task.value + '?mode=' + mode.value + (resize ? '&output=image&target=' + target.value : '');
      const start = performance.now();
      const response = await fetch(url, {cache: 'no-store'});
      if (!response.ok) throw Error('HTTP ' + response.status);
      let detail;
      if (resize) {
        const blob = await response.blob();
        objectURL = URL.createObjectURL(blob);
        image.src = objectURL;
        await image.decode();
        image.hidden = false;
        get('output-caption').textContent = 'Ảnh đích · ' + image.naturalWidth + ' × ' + image.naturalHeight;
        detail = (blob.size / 1024).toFixed(1) + ' KiB';
      } else {
        const data = await response.json();
        detail = task.value === 'prime' ? data.primeCount + ' số nguyên tố ≤ ' + data.limit + ' · Lớn nhất ' + data.maxPrime
          : task.value === 'sleep' ? 'Chờ ' + data.sleptMs + ' ms' : data.requestCount + ' request đã nhận';
      }
      const by = response.headers.get('X-Backend-Id') || response.headers.get('X-Served-By');
      const ms = response.headers.get('X-Processing-Time-Ms');
      result.textContent = 'Server ' + by + ' · ' + detail + (ms ? ' · Xử lý ' + ms + ' ms' : '')
        + ' · Tổng ' + (performance.now() - start).toFixed(1) + ' ms';
    } catch (error) {
      resetOutput();
      result.textContent = 'Yêu cầu thất bại · ' + error.message;
    } finally {
      controls.forEach(c => c.disabled = false);
    }
  };
  connect();
})();
