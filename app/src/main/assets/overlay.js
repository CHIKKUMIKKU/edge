/* Snagly Browser overlay: video-card download buttons, bulk checkboxes and in-player button.
   Card detection is a port of the desktop extension's bulk-select heuristics. */
(function () {
  if (window.__snagly && window.__snagly.alive) { window.__snagly.rescan(); return; }
  var N = window.SnaglyNative;
  if (!N) return;
  var HOST = location.hostname.replace(/^www\./, '');
  if (/(^|\.)(x\.com|twitter\.com|reddit\.com)$/i.test(HOST)) return;

  var AD_RE = /(^|[\/._\-])(ads?|adserver|adserve|advert|vast|vmap|preroll|midroll|postroll|promo|sponsor|doubleclick|googlesyndication|exoclick|juicyads|trafficjunky|popads)([\/._\-]|$)/i;
  var BAD_PATH = /^\/(login|signin|signup|register|logout|privacy|terms|contact|about|pricing|support|help|faq|cart|checkout|account|settings|dmca|cookie|genre|genres|category|categories|tag|tags|search|filter|sort|archive|feed|rss)(\/|$)/i;
  var VIDEO_PATH = /\/(v|f|d|e|video|videos|watch|play|player|stream|embed|view|media|clip|clips|file|files|item|items|episode|episodes|ep|movie|movies|film|reel|reels|short|shorts)(\/|$)/i;
  var VIDEO_QS = /[?&](v|f|id|vid|video|file|item|ep|episode|clip|media|play|watch)=/i;
  var IMG_EXT = /\.(jpe?g|png|gif|webp|avif|svg|bmp|ico|tiff?)(\?|#|$)/i;
  var DURATION = /(?:^|\s)(?:\d{1,2}:)?\d{1,2}:\d{2}(?:\s|$)/;
  var NAV_LABEL = /^(next|prev|previous|older|newer|first|last|more|load more|show more|see all|view all|back|home|menu|close|cancel|share|like|dislike|report|comment|comments|reply|login|log in|sign in|sign up|register|download|subscribe|follow|sort|filter|all|none|«|»|‹|›|<|>|\.\.\.)$/i;
  var EP_TEXT = /\b(episode|ep\.?|eps\.?|part|pt\.?|chapter|ch\.?|season|vol\.?|ova|ona|special|movie|film)\b|\bs\d+\s*e\d+\b|\be\d{1,4}\b/i;
  var CARD_SEL = "article, li, [class*='card' i], [class*='item' i], [class*='tile' i], [class*='thumb' i], [class*='video' i], [class*='media' i], [class*='post' i], [class*='entry' i], [class*='cell' i], [class*='col' i], [role='listitem']";
  var PAGER = "[class*='paginat' i], [class*='pager' i], [aria-label*='pagination' i], [aria-label*='page' i]";
  var NAV_BOX = "header, nav, footer, [role='navigation'], [role='banner'], [role='contentinfo']";
  var LINK_SEL = "a[href], [data-href], [data-url], [data-link]";

  var bulk = false, auto = false, selected = {}, entries = new Map(), videoEntries = new Map();
  var rafPending = false, scanTimer = 0, host, root, layer, requested = {};

  function strip(u) { var i = u.indexOf('#'); return i < 0 || /^#!?\//.test(u.slice(i)) ? u : u.slice(0, i); }
  function reg(h) { return h.replace(/^www\./, '').split('.').slice(-2).join('.'); }
  function txt(e) { return ((e && (e.innerText || e.textContent)) || '').replace(/\s+/g, ' ').trim(); }
  function hrefOf(e) { return e.getAttribute('href') || (e.dataset && (e.dataset.href || e.dataset.url || e.dataset.link)) || ''; }

  function validLink(href) {
    if (!href || href[0] === '#' || /^(javascript|mailto|tel):/i.test(href)) return null;
    var u; try { u = new URL(href, location.href); } catch (e) { return null; }
    if (!/^https?:$/.test(u.protocol)) return null;
    if (AD_RE.test(u.hostname + u.pathname) || BAD_PATH.test(u.pathname)) return null;
    var n = strip(u.href);
    if ((u.pathname === '/' && !u.search) || n === strip(location.href)) return null;
    if (IMG_EXT.test(u.pathname) && !VIDEO_QS.test(u.search)) return null;
    if (u.pathname === location.pathname && /^[?&](page|p|offset|cursor)=\d+$/i.test(u.search)) return null;
    var looksVideo = VIDEO_PATH.test(u.pathname) || VIDEO_QS.test(u.search);
    return (reg(u.hostname) === reg(location.hostname) || looksVideo) ? n : null;
  }

  function mediaIn(e) {
    if (!e) return null;
    var list = e.querySelectorAll("img, video, picture, canvas, [style*='background-image']");
    for (var i = 0; i < list.length; i++) { var r = list[i].getBoundingClientRect(); if (r.width >= 32 && r.height >= 24) return list[i]; }
    var t = e.querySelector("[class*='thumb' i], [class*='poster' i], [class*='preview' i]");
    if (t) { var r2 = t.getBoundingClientRect(); if (r2.width >= 32 && r2.height >= 24) return t; }
    return null;
  }
  function hasDuration(e) {
    if (!e) return false;
    if (e.hasAttribute && e.hasAttribute('data-duration')) return true;
    if (e.querySelector("[data-duration], time, [class*='duration' i], [class*='length' i]")) return true;
    var l = e.querySelectorAll('span, div, small, time, em, b');
    for (var i = 0; i < l.length; i++) {
      if (l[i].children.length > 1) continue;
      var s = (l[i].textContent || '').trim();
      if (s && s.length <= 16 && DURATION.test(s)) return true;
    }
    return false;
  }
  function titleOf(a, card, url) {
    var t = (a.getAttribute('title') || a.getAttribute('aria-label') || (a.querySelector('img') && a.querySelector('img').alt) || txt(a) || '').trim().split('\n')[0].slice(0, 120);
    if (t && !DURATION.test(t) && !/^\d{1,4}$/.test(t)) return t;
    if (card) {
      var c = card.querySelectorAll("[class*='title' i], [class*='name' i], [class*='caption' i], h1, h2, h3, h4, h5, a[title], img[alt]");
      for (var i = 0; i < c.length; i++) {
        var s = (c[i].getAttribute('title') || c[i].getAttribute('alt') || txt(c[i]) || '').trim().split('\n')[0].slice(0, 120);
        if (s && !DURATION.test(s)) return s;
      }
    }
    try { var f = decodeURIComponent(new URL(url).pathname.split('/').filter(Boolean).pop() || ''); if (f) return f.slice(0, 120); } catch (e) {}
    return t || 'video';
  }
  function boxed(e) {
    try {
      var cs = getComputedStyle(e), d = cs.display || '';
      var bg = parseFloat(cs.borderTopWidth) > 0 || (cs.backgroundColor && cs.backgroundColor !== 'rgba(0, 0, 0, 0)' && cs.backgroundColor !== 'transparent');
      return d === 'block' || d === 'flex' || d === 'inline-flex' || d === 'grid' || (d === 'inline-block' && !!bg);
    } catch (e2) { return false; }
  }
  function bucketOf(e) { var p = e.parentElement; return p ? (((p.tagName === 'LI' || p.children.length === 1) && p.parentElement) || p) : null; }
  function prefixOf(u) { try { var x = new URL(u), p = x.pathname.split('/').filter(Boolean); return x.origin + '/' + p.slice(0, Math.max(0, p.length - 1)).join('/'); } catch (e) { return ''; } }

  /* ---- card detection ---- */
  function findCards() {
    var out = new Map();
    function put(url, keyEl, mediaEl, title, tile) {
      if (!url || !keyEl || !mediaEl) return;
      var r = mediaEl.getBoundingClientRect();
      if (tile ? (r.width < 36 || r.height < 22 || r.height > 260) : (r.width < 88 || r.height < 50)) return;
      var area = r.width * r.height, old = out.get(url);
      if (!old || (!tile && old.tile) || (old.tile === tile && area > old.area)) out.set(url, { key: keyEl, media: mediaEl, url: url, title: title || titleOf(keyEl, null, url), area: area, tile: tile });
    }
    var all = document.querySelectorAll(LINK_SEL), textCand = [];
    for (var i = 0; i < all.length; i++) {
      var a = all[i], url = validLink(hrefOf(a));
      if (!url) continue;
      var m = mediaIn(a);
      if (m && !a.closest(NAV_BOX)) { var r = m.getBoundingClientRect(); if (r.width >= 88 && r.height >= 50) { put(url, a, m, titleOf(a, a.closest(CARD_SEL), url), false); continue; } }
      if (out.has(url)) continue;
      var br = a.getBoundingClientRect();
      if (br.width < 36 || br.height < 22 || br.height > 260) continue;
      var t = txt(a);
      if (!t || t.length > 140 || NAV_LABEL.test(t) || !/[a-z0-9\u00C0-\u024F\u0400-\u04FF\u4E00-\u9FFF\u3040-\u30FF\uAC00-\uD7AF]/i.test(t)) continue;
      if (a.closest(NAV_BOX)) { var cl = a.closest(NAV_BOX); var lab = ((cl.getAttribute('aria-label') || '') + ' ' + cl.className + ' ' + cl.id).toLowerCase(); if (!/\b(episode|episodes|ep|season|chapter|playlist|video|videos|part|parts)\b/.test(lab) && EP_TEXT.test(t) === false) continue; }
      if (a.closest('p') && !boxed(a)) continue;
      var u; try { u = new URL(url); } catch (e) { continue; }
      textCand.push({ el: a, url: url, txt: t, boxed: boxed(a), hasEp: EP_TEXT.test(t), isNum: /^\d{1,4}$/.test(t),
        hasVid: (/\/(watch|video|videos|v|play|player|stream|embed|episode|episodes|ep|eps|chapter|chapters|movie|movies|film|clip|clips|show|shows|series|anime|vod|view)\b/i.test(u.pathname) || /[?&](v|id|vid|video|ep|episode|chapter|play|watch|stream)=/i.test(u.search)) && (u.pathname.split('/').filter(Boolean).length >= 2 || /\d/.test(u.pathname + u.search)),
        bucket: bucketOf(a), prefix: prefixOf(url), title: titleOf(a, null, url) });
    }
    var byBucket = new Map();
    textCand.forEach(function (c) { if (c.bucket) { if (!byBucket.has(c.bucket)) byBucket.set(c.bucket, []); byBucket.get(c.bucket).push(c); } });
    textCand.forEach(function (c) {
      if (out.has(c.url)) return;
      var sib = byBucket.get(c.bucket) || [];
      var samePrefix = c.prefix ? sib.filter(function (x) { return x.prefix === c.prefix; }).length : 0;
      var strong = sib.filter(function (x) { return x.hasEp || x.isNum || x.hasVid; }).length;
      var cls = c.bucket ? ((c.bucket.className || '') + ' ' + (c.bucket.id || '')).toLowerCase() : '';
      var epList = /\b(ep|eps|episode|episodes|playlist|chapters|parts|video-list|videos-list|server|watch-list)\b/.test(cls);
      if (c.hasEp || c.hasVid || (sib.length >= 2 && (strong >= 2 || samePrefix >= 2 || (epList && (c.boxed || c.isNum || c.hasEp))))) put(c.url, c.el, c.el, c.title, true);
    });
    if (out.size > 0) return Array.from(out.values());
    return fallbackCards();
  }

  function fallbackCards() {
    var list = [], links = document.querySelectorAll(LINK_SEL);
    for (var i = 0; i < links.length; i++) {
      var t = links[i];
      if (t.closest(PAGER) || t.closest("[class*='ad-' i]")) continue;
      var url = validLink(hrefOf(t)); if (!url) continue;
      var u; try { u = new URL(url); } catch (e) { continue; }
      var tx = txt(t); if (tx && (tx.length > 180 || NAV_LABEL.test(tx))) continue;
      if (t.closest(NAV_BOX)) continue;
      var card = t.closest(CARD_SEL);
      if (card) { var set = {}, n = 0, as = card.querySelectorAll('a[href]'); for (var k = 0; k < as.length && n <= 4; k++) { var h = (as[k].getAttribute('href') || '').split('#')[0]; if (h && h[0] !== '#' && !set[h]) { set[h] = 1; n++; } } if (n > 4) card = null; }
      var media = mediaIn(t) || (card && mediaIn(card)) || null;
      if (!media && t.closest('p') && !boxed(t)) continue;   // inline text links in paragraphs are not cards
      var dur = hasDuration(t) || (card && hasDuration(card));
      var play = !!(t.querySelector("[class*='play' i], [data-icon*='play' i]") || (card && card.querySelector("[class*='play' i], [data-icon*='play' i]")));
      var viewer = VIDEO_PATH.test(u.pathname) || VIDEO_QS.test(u.search);
      var place = media || t;
      if (!media && card) { var cr = card.getBoundingClientRect(); if (cr.width >= 24 && cr.height >= 14 && cr.height <= 360) place = card; }
      var r = place.getBoundingClientRect();
      if (r.width < 24 || r.height < 14 || r.height > 440) continue;
      try { var cs = getComputedStyle(place); if (cs.display === 'none' || cs.visibility === 'hidden') continue; } catch (e) {}
      list.push({ el: t, place: place, card: card, url: url, title: titleOf(t, card, url), media: media, dur: dur, play: play, viewer: viewer,
        bucket: (card && card.parentElement) || bucketOf(t), prefix: prefixOf(url), area: r.width * r.height });
    }
    var byBucket = new Map(), byPrefix = new Map();
    list.forEach(function (c) { if (c.bucket) { if (!byBucket.has(c.bucket)) byBucket.set(c.bucket, []); byBucket.get(c.bucket).push(c); } if (c.prefix) byPrefix.set(c.prefix, (byPrefix.get(c.prefix) || 0) + 1); });
    var res = new Map();
    list.forEach(function (c) {
      var sib = (c.bucket && byBucket.get(c.bucket)) || [];
      var sp = c.prefix ? sib.filter(function (x) { return x.prefix === c.prefix; }).length : 0;
      var gp = (c.prefix && byPrefix.get(c.prefix)) || 0;
      var mediaCount = sib.filter(function (x) { return x.media || x.dur || x.play; }).length;
      var viewerCount = sib.filter(function (x) { return x.viewer; }).length;
      var grouped = (sib.length >= 2 && (sp >= 2 || mediaCount >= 2 || viewerCount >= 2)) || (c.viewer && gp >= 2);
      var strong = (c.viewer && (c.media || c.dur || c.play)) || (!!c.media && (c.dur || c.play));
      if (!grouped && !strong) return;
      var old = res.get(c.url);
      if (!old || (!old.media && c.media) || (!!old.media === !!c.media && c.area > old.area)) res.set(c.url, c);
    });
    return Array.from(res.values()).map(function (c) {
      return { key: c.el, media: c.place, url: c.url, title: c.title, area: c.area, tile: !c.media || c.area < 4400 };
    });
  }

  /* ---- overlay UI ---- */
  function ensureRoot() {
    if (host && host.isConnected) return;
    host = document.createElement('snagly-overlay');
    host.style.cssText = 'all:initial;position:fixed;inset:0;z-index:2147483647;pointer-events:none;';
    root = host.attachShadow({ mode: 'closed' });
    root.innerHTML = '<style>*{box-sizing:border-box;font-family:system-ui,sans-serif}' +
      '#l{position:fixed;inset:0;pointer-events:none}' +
      '.b{position:fixed;display:none;pointer-events:auto;height:30px;min-width:30px;padding:0 9px;border-radius:15px;border:1.5px solid rgba(255,255,255,.85);' +
      'background:rgba(37,99,235,.95);color:#fff;font:700 12px/27px system-ui,sans-serif;text-align:center;box-shadow:0 2px 8px rgba(0,0,0,.45);white-space:nowrap;touch-action:manipulation}' +
      '.b.busy{background:rgba(100,116,139,.95)}.b.ok{background:rgba(22,163,74,.95)}.b.err{background:rgba(220,38,38,.95)}' +
      '.b.video{height:36px;border-radius:18px;font-size:13px;line-height:33px;padding:0 14px}' +
      '.c{position:fixed;display:none;pointer-events:auto;width:30px;height:30px;border-radius:8px;border:2px solid rgba(255,255,255,.9);background:rgba(15,23,42,.78);' +
      'color:#fff;font:800 17px/26px system-ui,sans-serif;text-align:center;box-shadow:0 2px 8px rgba(0,0,0,.45);touch-action:manipulation}' +
      '.c.sm{width:22px;height:22px;font-size:13px;line-height:18px;border-radius:6px}.c.on{background:#2563eb}</style><div id="l"></div>';
    layer = root.getElementById('l');
    document.documentElement.appendChild(host);
  }

  function cardPill(e) {
    var b = document.createElement('div'); b.className = 'b'; b.textContent = '\u2B07';
    b.addEventListener('click', function (ev) {
      ev.preventDefault(); ev.stopPropagation();
      b.className = 'b busy'; b.textContent = '\u2026';
      N.cardDownload(e.url, e.title || '');
    });
    layer.appendChild(b); return b;
  }
  function cardCheck(e) {
    var c = document.createElement('div'); c.className = 'c' + (e.tile ? ' sm' : ''); c.textContent = '\u2713';
    c.addEventListener('click', function (ev) { ev.preventDefault(); ev.stopPropagation(); N.toggle(e.url, e.title || ''); });
    layer.appendChild(c); return c;
  }

  function scan() {
    if (document.hidden) return;
    ensureRoot();
    var cards = findCards(), keep = new Set();
    cards.forEach(function (c) { keep.add(c.key); });
    entries.forEach(function (v, k) { if (!keep.has(k) || !k.isConnected) { v.pill.remove(); v.check.remove(); entries.delete(k); } });
    cards.forEach(function (c) {
      var v = entries.get(c.key);
      if (v && v.url === c.url) { v.media = c.media; v.tile = c.tile; v.title = c.title; return; }
      if (v) { v.pill.remove(); v.check.remove(); }
      var e = { url: c.url, title: c.title, media: c.media, tile: c.tile };
      if (!c.tile) e.pill = cardPill(e); else e.pill = document.createElement('div');
      e.check = cardCheck(e);
      entries.set(c.key, e);
    });
    scanVideos();
    position();
  }

  function scanVideos() {
    var vids = document.querySelectorAll('video'), seen = new Set();
    for (var i = 0; i < vids.length; i++) {
      var v = vids[i]; seen.add(v);
      try {
        var s = v.currentSrc || v.src;
        if (s && /^https?:/i.test(s) && !requested['v' + s]) { requested['v' + s] = 1; N.reportMedia(s); }
      } catch (e) {}
      if (videoEntries.has(v)) continue;
      var b = document.createElement('div'); b.className = 'b video'; b.textContent = '\u2B07 Download';
      b.addEventListener('click', function (ev) { ev.preventDefault(); ev.stopPropagation(); N.videoDownload(); });
      layer.appendChild(b); videoEntries.set(v, b);
    }
    videoEntries.forEach(function (b, v) { if (!seen.has(v) || !v.isConnected) { b.remove(); videoEntries.delete(v); } });
  }

  function inView(r, minW, minH) { return r.width >= minW && r.height >= minH && r.bottom > 0 && r.top < innerHeight && r.right > 0 && r.left < innerWidth; }

  function position() {
    rafPending = false;
    entries.forEach(function (e, k) {
      if (!k.isConnected || !e.media.isConnected) { e.pill.style.display = e.check.style.display = 'none'; return; }
      var r = e.media.getBoundingClientRect();
      if (!inView(r, e.tile ? 36 : 60, e.tile ? 22 : 40)) { e.pill.style.display = e.check.style.display = 'none'; return; }
      var on = !!selected[e.url];
      e.check.className = 'c' + (e.tile ? ' sm' : '') + (on ? ' on' : '');
      e.check.style.display = bulk ? 'block' : 'none';
      e.check.style.top = Math.max(r.top + (e.tile && r.height < 54 ? (r.height - 22) / 2 : 8), 4) + 'px';
      e.check.style.left = Math.max(r.left + 8, 4) + 'px';
      if (!e.tile && !bulk) {
        e.pill.style.display = 'block';
        e.pill.style.top = Math.max(r.top + 8, 4) + 'px';
        e.pill.style.left = Math.max(Math.min(r.right - 8 - (e.pill.offsetWidth || 32), innerWidth - (e.pill.offsetWidth || 32) - 4), 4) + 'px';
        if (auto && !requested['c' + e.url] && inView(r, 80, 50) && r.top >= 0 && r.bottom <= innerHeight) {
          requested['c' + e.url] = 1;
          if (!N.cardDetect(e.url, e.title || '')) delete requested['c' + e.url];
          else if (e.pill.className === 'b') { e.pill.className = 'b busy'; e.pill.textContent = '\u2026'; }
        }
      } else { e.pill.style.display = 'none'; }
    });
    videoEntries.forEach(function (b, v) {
      var r = v.getBoundingClientRect();
      var inCard = false;
      entries.forEach(function (e) { if (e.media && (e.media === v || e.media.contains(v))) inCard = true; });
      if (inCard || bulk || !inView(r, 200, 110)) { b.style.display = 'none'; return; }
      b.style.display = 'block';
      b.style.top = Math.max(r.top + 10, 4) + 'px';
      b.style.left = Math.max(Math.min(r.right - 10 - (b.offsetWidth || 110), innerWidth - (b.offsetWidth || 110) - 4), 4) + 'px';
    });
  }
  function schedule() { if (!rafPending) { rafPending = true; requestAnimationFrame(position); } }
  function rescanSoon() { clearTimeout(scanTimer); scanTimer = setTimeout(scan, 350); }

  function pillFor(url, cls, text) {
    entries.forEach(function (e) { if (e.url === url && e.pill) { e.pill.className = 'b' + (cls ? ' ' + cls : ''); e.pill.textContent = text; } });
    schedule();
  }

  window.__snagly = {
    alive: true,
    rescan: rescanSoon,
    setBulk: function (b) { bulk = !!b; schedule(); },
    setAuto: function (a) { auto = !!a; schedule(); },
    sel: function (json) { try { selected = {}; JSON.parse(json).forEach(function (u) { selected[u] = 1; }); } catch (e) {} schedule(); },
    badge: function (url, text) { pillFor(url, 'ok', '\u2B07 ' + text); },
    fail: function (url) { pillFor(url, 'err', '\u2B07 ?'); },
    reset: function (url) { pillFor(url, '', '\u2B07'); },
    cards: function () { var o = []; entries.forEach(function (e) { o.push({ url: e.url, title: e.title }); }); return JSON.stringify(o); }
  };

  bulk = !!N.isBulk(); auto = !!N.isAuto();
  try { window.__snagly.sel(N.selected()); } catch (e) {}
  new MutationObserver(rescanSoon).observe(document.documentElement, { childList: true, subtree: true });
  window.addEventListener('scroll', schedule, true);
  window.addEventListener('resize', schedule);
  setInterval(function () { if (!document.hidden) scan(); }, 2500);
  scan();
})();
