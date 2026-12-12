package dd.p4u1.photowall.desktop

/**
 * The PC frame: a page for a current browser on a laptop (`/pc` on the web frame port). Unlike the
 * iPad's page it is a full frame: it speaks the control protocol itself over a WebSocket
 * (`/ws/control`), plays this device's H.264 stream through the browser's own video player
 * (`/ws/stream?id=`, repackaged by [Fmp4Stream]) and has the arrange editor.
 */
object PcFrame {
    const val PATH = "/pc"
    const val CONTROL_PATH = "/ws/control"
    const val STREAM_PATH = "/ws/stream"
    const val PLATFORM = "web"
    /** Bridges (control and stream connections together) open at once. */
    const val MAX_BRIDGES = 16
    /** A page that has sent nothing for this long is gone (it pings every 5 s and reports every second). */
    const val SILENT_MS = 30_000

    /** The page. It must not contain a dollar sign: this is a Kotlin string. */
    val page: String = """
<!DOCTYPE html>
<html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Photo Wall</title>
<style>
html,body{margin:0;padding:0;background:#000;overflow:hidden;width:100%;height:100%;font:14px system-ui,Segoe UI,Helvetica,Arial,sans-serif;color:#ddd}
#root{position:absolute;overflow:hidden;background:#000;transform-origin:50% 50%}
#root.photo{cursor:none}
video,canvas{position:absolute;left:0;top:0;width:100%;height:100%;display:block}
video{object-fit:fill;background:#000}
#panel,#fx{position:absolute;left:0;right:0;background:rgba(20,20,20,.92);padding:8px 10px;box-sizing:border-box}
#panel{bottom:0}
#fx{top:0}
.row{display:flex;flex-wrap:wrap;align-items:center;gap:6px;margin:4px 0}
.row span.l{color:#999;margin-left:8px}
.row span.v{min-width:44px;text-align:center}
button,select,input{font:inherit;color:#eee;background:#333;border:1px solid #555;border-radius:4px;padding:5px 10px}
button:active{background:#555}
input[type=text]{flex:1;min-width:120px}
label{display:inline-flex;align-items:center;gap:4px;margin-right:8px}
#msg{position:absolute;left:0;right:0;top:45%;text-align:center;color:#888;pointer-events:none}
.hide{display:none !important}
</style></head>
<body><div id="root" class="photo">
<video id="video" muted playsinline></video>
<canvas id="map" class="hide"></canvas>
<div id="fx" class="hide"></div>
<div id="panel" class="hide">
  <div class="row" id="selRow">
    <b id="selName"></b>
    <span class="l">Scale</span><button data-step="scale" data-by="-0.01">−</button><span class="v" id="vScale"></span><button data-step="scale" data-by="0.01">+</button>
    <span class="l">Bezel X</span><button data-step="bezelX" data-by="-0.5">−</button><span class="v" id="vBezelX"></span><button data-step="bezelX" data-by="0.5">+</button>
    <span class="l">Bezel Y</span><button data-step="bezelY" data-by="-0.5">−</button><span class="v" id="vBezelY"></span><button data-step="bezelY" data-by="0.5">+</button>
    <button id="rotate">Rotate</button><button id="forget">Forget</button>
  </div>
  <div class="row">
    <input type="text" id="url" placeholder="Image URL"><button id="setUrl">Set</button>
    <span class="l">Brightness</span><button data-step="brightness" data-by="-0.05">−</button><span class="v" id="vBright"></span><button data-step="brightness" data-by="0.05">+</button>
    <button id="fxBtn">FX</button><button id="full">Full screen</button><button id="done">Done</button>
  </div>
</div>
<div id="msg">Connecting…</div>
</div>
<script>
(function () {
  'use strict';
  var MM_PER_PX = 25.4 / 96, SNAP_MM = 2, LONG_PRESS_MS = 800;
  var COLORS = ['#E6194B', '#3CB44B', '#4363D8', '#F58231', '#911EB4', '#42D4F4', '#F032E6', '#BFEF45', '#FABED4', '#469990'];
  var TRANSITIONS = ['fade', 'wipe', 'wipe-left', 'wipe-down', 'wipe-up', 'slide', 'zoom', 'circle', 'random', 'none'], OVERLAYS = ['none', 'snow', 'rain', 'fireflies', 'sweep'];
  function el(i) { return document.getElementById(i); }
  var root = el('root'), video = el('video'), map = el('map'), panel = el('panel'), fx = el('fx'), msg = el('msg');

  var id = null;
  try { id = window.localStorage.getItem('photowallPcId'); } catch (e) {}
  if (!id || /[^A-Za-z0-9-]/.test(id) || id.length > 64) {
    id = 'pc-';
    for (var i = 0; i < 24; i++) id += '0123456789abcdef'.charAt(Math.floor(Math.random() * 16));
    try { window.localStorage.setItem('photowallPcId', id); } catch (e) {}
  }

  var state = null, me = null, rot = 0, rw = 0, rh = 0;
  var offset = 0, samples = [];
  var ctl = null, attempts = 0, lastHeard = 0, errorUntil = 0;

  // ---- layout: the page is drawn upright for the screen as mounted
  function layout() {
    var land = rot === 90 || rot === 270;
    rw = land ? window.innerHeight : window.innerWidth;
    rh = land ? window.innerWidth : window.innerHeight;
    root.style.width = rw + 'px';
    root.style.height = rh + 'px';
    root.style.left = (window.innerWidth - rw) / 2 + 'px';
    root.style.top = (window.innerHeight - rh) / 2 + 'px';
    root.style.transform = 'rotate(' + (-rot) + 'deg)';
    var dpr = window.devicePixelRatio || 1;
    map.width = Math.round(rw * dpr);
    map.height = Math.round(rh * dpr);
    draw();
  }
  /** A pointer position in the root's own axes. */
  function local(e) {
    var dx = e.clientX - window.innerWidth / 2, dy = e.clientY - window.innerHeight / 2;
    var a = rot * Math.PI / 180, c = Math.cos(a), s = Math.sin(a);
    return { x: dx * c - dy * s + rw / 2, y: dx * s + dy * c + rh / 2 };
  }

  // ---- control channel
  function send(o) {
    if (ctl && ctl.readyState === 1) ctl.send(JSON.stringify(o));
  }
  function sendHello() {
    var dpr = window.devicePixelRatio || 1;
    send({ type: 'hello', id: id, name: 'PC (web)', platform: 'web',
      widthPx: Math.round(rw * dpr), heightPx: Math.round(rh * dpr), widthMm: rw * MM_PER_PX, heightMm: rh * MM_PER_PX });
  }
  function ping() { send({ type: 'ping', t: performance.now() }); }
  function connect() {
    var ws = new WebSocket('ws://' + window.location.host + '/ws/control');
    ctl = ws;
    ws.onopen = function () {
      attempts = 0;
      lastHeard = Date.now();
      samples = [];
      sendHello();
      ping();
      setTimeout(ping, 200);
      setTimeout(ping, 400);
      show();
    };
    ws.onmessage = function (ev) {
      lastHeard = Date.now();
      var m;
      try { m = JSON.parse(ev.data); } catch (e) { return; }
      if (m.type === 'pong') onPong(m);
      else if (m.type === 'state') onState(m);
      else if (m.type === 'error') { msg.textContent = String(m.message || 'Error'); errorUntil = Date.now() + 3000; show(); setTimeout(show, 3100); }
    };
    ws.onclose = function () {
      if (ctl !== ws) return;
      ctl = null;
      show();
      var waits = [1, 2, 4, 8, 10];
      setTimeout(connect, 1000 * waits[Math.min(attempts++, waits.length - 1)]);
    };
  }
  setInterval(function () {
    if (!ctl || ctl.readyState !== 1) return;
    if (Date.now() - lastHeard > 15000) { ctl.close(); return; }
    ping();
  }, 5000);
  function onPong(m) {
    if (typeof m.t !== 'number' || typeof m.host !== 'number') return;
    var rtt = performance.now() - m.t;
    samples.push({ rtt: rtt, offset: m.host + rtt / 2 - Date.now() });
    if (samples.length > 8) samples.shift();
    var best = samples[0];
    for (var i = 1; i < samples.length; i++) if (samples[i].rtt < best.rtt) best = samples[i];
    offset = best.offset;
  }
  function wall() { return Date.now() + offset; }

  function device(i) {
    if (!state) return null;
    for (var k = 0; k < state.devices.length; k++) if (state.devices[k].id === i) return state.devices[k];
    return null;
  }
  function onState(m) {
    if (!m.devices) return;
    if (drag && drag.moved) { // the screen being dragged stays under the pointer
      for (var k = 0; k < m.devices.length; k++) if (m.devices[k].id === drag.id) { m.devices[k].x = drag.x; m.devices[k].y = drag.y; }
    }
    state = m;
    me = device(id);
    var r = me && (me.rotation === 90 || me.rotation === 180 || me.rotation === 270) ? me.rotation : 0;
    if (r !== rot) {
      rot = r;
      layout();
      sendHello();
    }
    if (selected && !device(selected)) selected = null;
    loadPicture();
    show();
    streamCheck();
  }
  function show() {
    var arrange = !!state && state.mode === 'arrange';
    root.className = arrange ? '' : 'photo';
    map.className = arrange ? '' : 'hide';
    panel.className = arrange ? '' : 'hide';
    if (!arrange) fxOpen = false;
    fx.className = arrange && fxOpen ? '' : 'hide';
    video.style.visibility = arrange ? 'hidden' : 'visible';
    var connected = ctl && ctl.readyState === 1 && state;
    if (Date.now() < errorUntil) msg.className = '';
    else if (!connected) { msg.textContent = 'Connecting…'; msg.className = ''; }
    else if (!arrange && !playing) { msg.textContent = state.stream ? 'Waiting for the picture…' : 'This host does not stream.'; msg.className = ''; }
    else msg.className = 'hide';
    if (arrange) { fillPanel(); fillFx(); draw(); }
  }

  // ---- the stream, through the browser's own player
  var sws = null, ms = null, sb = null, queue = [], queued = 0, base = 0, safety = 0.05, playing = false, srcUrl = null;
  var lastTotal = 0, lastDropped = 0;
  function streamCheck() {
    if (sws || !state || !state.stream || !me || !ctl || ctl.readyState !== 1) return;
    if (!window.MediaSource) { msg.textContent = 'This browser cannot play the stream.'; return; }
    var ws = new WebSocket('ws://' + window.location.host + '/ws/stream?id=' + id);
    ws.binaryType = 'arraybuffer';
    sws = ws;
    ws.onmessage = function (ev) {
      if (typeof ev.data === 'string') {
        var m;
        try { m = JSON.parse(ev.data); } catch (e) { return; }
        if (m.type === 'init') startMedia(String(m.codec), Number(m.base));
      } else if (ms) {
        queue.push(new Uint8Array(ev.data));
        queued += ev.data.byteLength;
        if (queued > 16 * 1024 * 1024) { ws.close(); return; } // the player has stopped taking data
        pump();
      }
    };
    ws.onclose = function () {
      if (sws !== ws) return;
      sws = null;
      stopMedia();
      setTimeout(streamCheck, 1000);
    };
  }
  function stopMedia() {
    ms = null; sb = null; queue = []; queued = 0; playing = false;
    if (srcUrl) { try { URL.revokeObjectURL(srcUrl); } catch (e) {} srcUrl = null; }
    video.removeAttribute('src');
    try { video.load(); } catch (e) {}
    show();
  }
  function startMedia(codec, at) {
    stopMedia();
    var mime = 'video/mp4; codecs="' + codec + '"';
    if (!MediaSource.isTypeSupported(mime)) { msg.textContent = 'This browser cannot play H.264.'; return; }
    var source = new MediaSource();
    ms = source;
    base = at;
    lastTotal = 0; lastDropped = 0;
    srcUrl = URL.createObjectURL(source);
    video.src = srcUrl;
    source.addEventListener('sourceopen', function () {
      if (ms !== source || sb) return;
      try {
        sb = source.addSourceBuffer(mime);
        sb.mode = 'segments';
        sb.addEventListener('updateend', pump);
      } catch (e) { if (sws) sws.close(); return; }
      pump();
    });
  }
  function pump() {
    if (!sb || sb.updating || !ms || ms.readyState !== 'open') return;
    try {
      if (queue.length) {
        var all = new Uint8Array(queued), at = 0;
        for (var i = 0; i < queue.length; i++) { all.set(queue[i], at); at += queue[i].length; }
        queue = []; queued = 0;
        sb.appendBuffer(all);
      } else if (video.buffered.length && video.buffered.start(0) < video.currentTime - 10) {
        sb.remove(0, video.currentTime - 5);
      }
    } catch (e) {
      if (sws) sws.close();
    }
  }
  video.addEventListener('waiting', function () { safety = Math.min(0.5, safety + 0.03); });
  video.addEventListener('error', function () { if (sws) sws.close(); });
  // keep the player on the wall's clock, or as close behind it as the data that has arrived allows
  setInterval(function () {
    if (!sb || !video.buffered.length) return;
    var end = video.buffered.end(video.buffered.length - 1);
    var target = Math.min((wall() - base) / 1000, end - safety);
    if (target < 0) return;
    var err = target - video.currentTime;
    if (Math.abs(err) > 0.4) {
      video.currentTime = target;
      video.playbackRate = 1;
    } else {
      video.playbackRate = 1 + Math.max(-0.1, Math.min(0.1, err));
    }
    if (video.paused) { var p = video.play(); if (p && p.catch) p.catch(function () {}); }
    if (!playing && video.readyState >= 2) { playing = true; show(); }
  }, 200);
  setInterval(function () {
    if (!sws || sws.readyState !== 1 || !sb || !video.getVideoPlaybackQuality) return;
    var q = video.getVideoPlaybackQuality();
    var total = q.totalVideoFrames - lastTotal, dropped = q.droppedVideoFrames - lastDropped;
    lastTotal = q.totalVideoFrames; lastDropped = q.droppedVideoFrames;
    if (total < 0 || dropped < 0) return;
    sws.send(JSON.stringify({ type: 'streamStats', shown: Math.max(0, total - dropped), late: 0, dropped: dropped, queue: queue.length }));
  }, 1000);

  // ---- arrange mode
  var selected = null, drag = null, fxOpen = false, picture = null, pictureRev = -1, view = null, fxKey = '';
  function loadPicture() {
    var im = state && state.image;
    if (!im) { picture = null; pictureRev = -1; return; }
    if (im.rev === pictureRev) return;
    pictureRev = im.rev;
    var p = new Image();
    p.onload = function () { if (pictureRev === im.rev) { picture = p; draw(); } };
    p.src = 'http://' + window.location.hostname + ':' + im.port + '/image/' + im.rev;
  }
  function size(d) { return { w: d.widthMm * d.scale, h: d.heightMm * d.scale }; }
  function outer(d, x, y) {
    var s = size(d);
    if (x === undefined) { x = d.x; y = d.y; }
    return { l: x - d.bezelX, t: y - d.bezelY, r: x + s.w + d.bezelX, b: y + s.h + d.bezelY };
  }
  function bounds() {
    var b = null;
    for (var k = 0; k < state.devices.length; k++) {
      var o = outer(state.devices[k]);
      b = b ? { l: Math.min(b.l, o.l), t: Math.min(b.t, o.t), r: Math.max(b.r, o.r), b: Math.max(b.b, o.b) } : o;
    }
    return b;
  }
  /** World mm to root pixels: scaled to fit above the panel. Frozen while a screen is dragged. */
  function fit() {
    if (drag && drag.view) return drag.view;
    var b = bounds();
    if (!b) return null;
    var top = fxOpen ? fx.offsetHeight : 0, bottom = panel.offsetHeight, pad = 24;
    var w = Math.max(50, rw - 2 * pad), h = Math.max(50, rh - top - bottom - 2 * pad);
    var k = Math.min(w / Math.max(1, b.r - b.l), h / Math.max(1, b.b - b.t));
    return { k: k, x: pad + (w - (b.r - b.l) * k) / 2 - b.l * k, y: top + pad + (h - (b.b - b.t) * k) / 2 - b.t * k, b: b };
  }
  function draw() {
    if (!state || state.mode !== 'arrange' || !rw) return;
    var g = map.getContext('2d'), dpr = window.devicePixelRatio || 1;
    g.setTransform(dpr, 0, 0, dpr, 0, 0);
    g.fillStyle = '#111';
    g.fillRect(0, 0, rw, rh);
    var v = fit();
    view = v;
    if (!v) return;
    var b = v.b;
    if (picture && state.image) {
      var s = Math.max((b.r - b.l) / picture.width, (b.b - b.t) / picture.height);
      var pw = picture.width * s, ph = picture.height * s;
      g.save();
      g.beginPath();
      g.rect(v.x + b.l * v.k, v.y + b.t * v.k, (b.r - b.l) * v.k, (b.b - b.t) * v.k);
      g.clip();
      g.globalAlpha = 0.3;
      g.drawImage(picture, v.x + ((b.l + b.r) / 2 - pw / 2) * v.k, v.y + ((b.t + b.b) / 2 - ph / 2) * v.k, pw * v.k, ph * v.k);
      g.restore();
    }
    for (var k = 0; k < state.devices.length; k++) {
      var d = state.devices[k], sz = size(d), o = outer(d);
      var x = v.x + d.x * v.k, y = v.y + d.y * v.k, w = sz.w * v.k, h = sz.h * v.k;
      g.globalAlpha = d.online ? 0.85 : 0.3;
      g.fillStyle = COLORS[(Math.max(1, d.order) - 1) % COLORS.length];
      g.fillRect(x, y, w, h);
      if (!d.online) { // hatched
        g.save();
        g.beginPath(); g.rect(x, y, w, h); g.clip();
        g.strokeStyle = '#000'; g.lineWidth = 1; g.globalAlpha = 0.6;
        for (var q = -h; q < w; q += 8) { g.beginPath(); g.moveTo(x + q, y); g.lineTo(x + q + h, y + h); g.stroke(); }
        g.restore();
      }
      g.globalAlpha = 1;
      g.lineWidth = d.id === selected ? 3 : d.id === id ? 2 : 1;
      g.strokeStyle = d.id === selected ? '#fff' : d.id === id ? '#ffd54a' : '#888';
      g.strokeRect(v.x + o.l * v.k, v.y + o.t * v.k, (o.r - o.l) * v.k, (o.b - o.t) * v.k);
      g.fillStyle = '#fff';
      g.font = 'bold ' + Math.max(11, Math.min(w, h) * (d.id === id ? 0.6 : 0.4)) + 'px sans-serif';
      g.textAlign = 'center';
      g.textBaseline = 'middle';
      g.fillText(String(d.order), x + w / 2, y + h / 2);
    }
  }
  function hit(p) {
    if (!view) return null;
    for (var k = state.devices.length - 1; k >= 0; k--) {
      var d = state.devices[k], o = outer(d);
      var mx = (p.x - view.x) / view.k, my = (p.y - view.y) / view.k;
      if (mx >= o.l && mx <= o.r && my >= o.t && my <= o.b) return d;
    }
    return null;
  }
  /** The dragged screen's position, pulled to other screens' outer edges within SNAP_MM. */
  function snap(d, x, y) {
    var o = outer(d, x, y), bx = SNAP_MM, by = SNAP_MM, sx = 0, sy = 0;
    for (var k = 0; k < state.devices.length; k++) {
      var e = state.devices[k];
      if (e.id === d.id) continue;
      var t = outer(e), xs = [t.l - o.l, t.r - o.l, t.l - o.r, t.r - o.r], ys = [t.t - o.t, t.b - o.t, t.t - o.b, t.b - o.b];
      for (var n = 0; n < 4; n++) {
        if (Math.abs(xs[n]) < bx) { bx = Math.abs(xs[n]); sx = xs[n]; }
        if (Math.abs(ys[n]) < by) { by = Math.abs(ys[n]); sy = ys[n]; }
      }
    }
    return { x: x + sx, y: y + sy };
  }
  map.addEventListener('pointerdown', function (e) {
    if (!state) return;
    var p = local(e), d = hit(p);
    if (!d) { selected = null; fillPanel(); draw(); return; }
    drag = { id: d.id, px: p.x, py: p.y, ox: d.x, oy: d.y, x: d.x, y: d.y, moved: false, view: null, sent: 0 };
    try { map.setPointerCapture(e.pointerId); } catch (err) {}
  });
  map.addEventListener('pointermove', function (e) {
    if (!drag || !view) return;
    var p = local(e), d = device(drag.id);
    if (!d) return;
    if (!drag.moved && Math.abs(p.x - drag.px) + Math.abs(p.y - drag.py) < 5) return;
    if (!drag.moved) { drag.moved = true; drag.view = view; }
    var s = snap(d, drag.ox + (p.x - drag.px) / view.k, drag.oy + (p.y - drag.py) / view.k);
    drag.x = d.x = s.x; drag.y = d.y = s.y;
    var now = Date.now();
    if (now - drag.sent >= 100) { drag.sent = now; send({ type: 'moveDevice', id: d.id, x: d.x, y: d.y }); }
    draw();
  });
  function endDrag() {
    if (!drag) return;
    var d = drag;
    drag = null;
    if (d.moved) send({ type: 'moveDevice', id: d.id, x: d.x, y: d.y });
    else selected = d.id;
    fillPanel();
    draw();
  }
  map.addEventListener('pointerup', endDrag);
  map.addEventListener('pointercancel', endDrag);

  function fillPanel() {
    var d = selected ? device(selected) : null;
    el('selRow').style.visibility = d ? 'visible' : 'hidden';
    if (d) {
      el('selName').textContent = d.order + ' · ' + d.name + (d.online ? '' : ' (offline)');
      el('vScale').textContent = d.scale.toFixed(2);
      el('vBezelX').textContent = d.bezelX.toFixed(1);
      el('vBezelY').textContent = d.bezelY.toFixed(1);
      el('forget').className = d.online ? 'hide' : '';
    }
    if (state) el('vBright').textContent = Number(state.brightness).toFixed(2);
  }
  function clamp(v, lo, hi) { return Math.max(lo, Math.min(hi, v)); }
  function step(what, by) {
    if (!state) return;
    if (what === 'brightness') {
      state.brightness = clamp(Math.round((state.brightness + by) * 100) / 100, 0.05, 1);
      send({ type: 'setBrightness', value: state.brightness });
    } else {
      var d = selected ? device(selected) : null;
      if (!d) return;
      var m = { type: 'setDevice', id: d.id };
      if (what === 'scale') d.scale = m.scale = clamp(Math.round((d.scale + by) * 100) / 100, 0.25, 4);
      else d[what] = m[what] = clamp(Math.round((d[what] + by) * 10) / 10, 0, 50);
      send(m);
    }
    fillPanel();
    draw();
  }
  // − and + repeat while held
  var repeat = null;
  function stopRepeat() { if (repeat) { clearTimeout(repeat); clearInterval(repeat); repeat = null; } }
  var steppers = panel.querySelectorAll('button[data-step]');
  for (var n = 0; n < steppers.length; n++) (function (b) {
    var what = b.getAttribute('data-step'), by = Number(b.getAttribute('data-by'));
    b.addEventListener('pointerdown', function () {
      stopRepeat();
      step(what, by);
      repeat = setTimeout(function () { repeat = setInterval(function () { step(what, by); }, 80); }, 400);
    });
    b.addEventListener('pointerup', stopRepeat);
    b.addEventListener('pointerleave', stopRepeat);
    b.addEventListener('pointercancel', stopRepeat);
  })(steppers[n]);
  el('rotate').addEventListener('click', function () {
    var d = selected ? device(selected) : null;
    if (d) send({ type: 'setDevice', id: d.id, rotation: ((d.rotation || 0) + 90) % 360 });
  });
  el('forget').addEventListener('click', function () { if (selected) send({ type: 'forget', id: selected }); });
  function setUrl() {
    var u = el('url').value.trim();
    if (u) { send({ type: 'setImage', url: u }); el('url').value = ''; }
  }
  el('setUrl').addEventListener('click', setUrl);
  el('url').addEventListener('keydown', function (e) { if (e.key === 'Enter') setUrl(); });
  el('done').addEventListener('click', function () { send({ type: 'setMode', mode: 'photo' }); });
  el('fxBtn').addEventListener('click', function () { fxOpen = !fxOpen; fxKey = ''; show(); });
  function fullScreen() {
    if (document.fullscreenElement) document.exitFullscreen();
    else if (document.documentElement.requestFullscreen) document.documentElement.requestFullscreen();
  }
  el('full').addEventListener('click', fullScreen);

  /** The FX settings, built from whatever effects the host reports. */
  function fillFx() {
    if (!fxOpen || !state || !state.effects) return;
    var key = JSON.stringify(state.effects);
    if (key === fxKey) return;
    fxKey = key;
    fx.textContent = '';
    var row = document.createElement('div');
    row.className = 'row';
    fx.appendChild(row);
    function effect(name, value) { var m = { type: 'setEffects' }; m[name] = value; send(m); }
    function choice(name, options) {
      var l = document.createElement('label'), s = document.createElement('select');
      l.appendChild(document.createTextNode(name + ' '));
      for (var k = 0; k < options.length; k++) {
        var o = document.createElement('option');
        o.value = o.textContent = options[k];
        s.appendChild(o);
      }
      s.value = state.effects[name];
      s.addEventListener('change', function () { effect(name, s.value); });
      l.appendChild(s);
      row.appendChild(l);
    }
    for (var name in state.effects) {
      var v = state.effects[name];
      if (name === 'transition') choice(name, TRANSITIONS);
      else if (name === 'overlay') choice(name, OVERLAYS);
      else if (typeof v === 'boolean') (function (name, v) {
        var l = document.createElement('label'), c = document.createElement('input');
        c.type = 'checkbox';
        c.checked = v;
        c.addEventListener('change', function () { effect(name, c.checked); });
        l.appendChild(c);
        l.appendChild(document.createTextNode(name));
        row.appendChild(l);
      })(name, v);
    }
    var reset = document.createElement('button');
    reset.textContent = 'Reset view';
    reset.addEventListener('click', function () { send({ type: 'setView', zoom: 1, cx: 0.5, cy: 0.5 }); });
    row.appendChild(reset);
  }

  // ---- photo mode: a long press opens arrange mode, a double click toggles full screen
  var press = null;
  video.addEventListener('pointerdown', function (e) {
    var x = e.clientX, y = e.clientY;
    clearTimeout(press);
    press = setTimeout(function () { press = null; send({ type: 'setMode', mode: 'arrange' }); }, LONG_PRESS_MS);
    video.onpointermove = function (m) { if (Math.abs(m.clientX - x) + Math.abs(m.clientY - y) > 10) { clearTimeout(press); press = null; } };
  });
  function release() { clearTimeout(press); press = null; video.onpointermove = null; }
  video.addEventListener('pointerup', release);
  video.addEventListener('pointercancel', release);
  video.addEventListener('pointerleave', release);
  video.addEventListener('dblclick', fullScreen);
  video.addEventListener('contextmenu', function (e) { e.preventDefault(); });

  window.addEventListener('resize', function () { layout(); sendHello(); });
  layout();
  connect();
})();
</script></body></html>
""".trimStart()
}
