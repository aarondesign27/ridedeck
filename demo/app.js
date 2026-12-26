/* RideDeck display UI. Runs inside the Android WebView (window.RideDeckNative present)
   or in a plain browser for testing, where it talks to the network directly. */
(function () {
  const $ = (id) => document.getElementById(id);
  const native = window.RideDeckNative || null;
  const post = (msg) => { if (native) native.post(JSON.stringify(msg)); };
  const store = {
    get: (k, d) => { try { const v = localStorage.getItem(k); return v === null ? d : JSON.parse(v); } catch (e) { return d; } },
    set: (k, v) => { try { localStorage.setItem(k, JSON.stringify(v)); } catch (e) {} },
  };

  // A page can set window.RideDeckConfig to run self-contained: local map styles, preset places and saved routes.
  const CFG = window.RideDeckConfig || {};
  const STYLES = CFG.styles || { dock: 'https://tiles.openfreemap.org/styles/dark', day: 'https://tiles.openfreemap.org/styles/positron' };
  const ROUTER = 'https://valhalla1.openstreetmap.de/route';
  const GEOCODER = 'https://photon.komoot.io/api/';

  const S = {
    layout: store.get('layout', 'dock'),
    avoidHwy: store.get('avoidHwy', false),
    avoidToll: store.get('avoidToll', false),
    stops: [],          // places still to visit, in order; the last one is the destination
    options: null,      // route choices on offer before the ride starts
    pick: 0,
    demo: false,
    pos: null,          // {lat, lon, speed (m/s), bearing, acc}
    heading: 0,
    follow: true,
    route: null,
    dest: null,
    offCount: 0,
    lastReroute: 0,
    link: { state: native ? 'off' : 'browser', name: '' },
    battery: null,
    media: null,
    mediaAt: 0,
  };

  // ---------- map ----------
  const last = store.get('lastPos', null);
  const map = new maplibregl.Map({
    container: 'map',
    style: CFG.styles ? undefined : STYLES[S.layout],
    center: CFG.start ? [CFG.start.lon, CFG.start.lat] : last ? [last.lon, last.lat] : [10, 30],
    zoom: CFG.start || last ? 15 : 1.4,
    maxZoom: CFG.maxZoom || 18,
    minZoom: CFG.minZoom || 0,
    maxBounds: CFG.bounds || undefined,
    dragRotate: false,
    pitchWithRotate: false,
    attributionControl: false,
    fadeDuration: 0,
  });
  map.addControl(new maplibregl.AttributionControl({ compact: true }), 'bottom-right');
  map.touchZoomRotate.disableRotation();
  map.once('load', () => { const el = document.querySelector('.maplibregl-ctrl-attrib'); if (el) { el.classList.remove('maplibregl-compact-show'); el.removeAttribute('open'); } });

  const puckEl = document.createElement('div');
  puckEl.className = 'puck';
  puckEl.innerHTML = '<div><svg width="18" height="18" viewBox="0 0 24 24"><path d="M12 3l7 17-7-4-7 4z" fill="currentColor"/></svg></div>';
  const puck = new maplibregl.Marker({ element: puckEl, rotationAlignment: 'map', pitchAlignment: 'map' });
  let puckOn = false;

  // Self-contained mode keeps the style files beside the page; the map needs their paths made absolute.
  function applyStyle(name) {
    if (!CFG.styles) { map.setStyle(STYLES[name], { diff: false }); return; }
    const base = location.href.replace(/[?#].*$/, '').replace(/[^/]*$/, '');
    fetch(STYLES[name]).then((r) => r.json()).then((st) => {
      for (const k of Object.keys(st.sources)) st.sources[k].tiles = st.sources[k].tiles.map((t) => 'local://' + t);
      st.glyphs = 'local://' + st.glyphs; st.sprite = base + st.sprite;
      if (S.layout === name) map.setStyle(st, { diff: false });
    });
  }
  if (CFG.styles) {
    // Tiles are read on the page itself, not in the map's background worker, which a sandboxed viewer may not let fetch.
    const base = location.href.replace(/[?#].*$/, '').replace(/[^/]*$/, '');
    // mapdata.json holds every tile and glyph file, gzip-compressed and base64-encoded, keyed by path.
    const pack = fetch(base + (CFG.mapData || 'mapdata.json')).then((r) => r.json());
    maplibregl.addProtocol('local', async (params) => {
      const b64 = (await pack)[decodeURIComponent(params.url.slice('local://'.length))];
      if (!b64) throw new Error('not in the bundled map area');
      const bytes = Uint8Array.from(atob(b64), (c) => c.charCodeAt(0));
      const data = await new Response(new Blob([bytes]).stream().pipeThrough(new DecompressionStream('gzip'))).arrayBuffer();
      return { data };
    });
    applyStyle(S.layout);
  }

  function accent() { return getComputedStyle(document.body).getPropertyValue('--accent').trim(); }

  function drawRoute() {
    if (!map.style || !map.style._loaded) return; // style.load calls this again
    const shown = S.options ? S.options[S.pick] : S.route;
    const line = (coords) => ({ type: 'Feature', geometry: { type: 'LineString', coordinates: coords } });
    const data = line(shown ? shown.shape : []);
    const alts = { type: 'FeatureCollection', features: (S.options || []).filter((r, i) => i !== S.pick).map((r) => line(r.shape)) };
    if (map.getSource('route')) { map.getSource('route').setData(data); map.getSource('alts').setData(alts); return; }
    map.addSource('alts', { type: 'geojson', data: alts });
    map.addSource('route', { type: 'geojson', data });
    // Put the route above every road and area layer but below the labels that follow them.
    const layers = map.getStyle().layers;
    let top = -1;
    layers.forEach((l, i) => { if (l.type !== 'symbol') top = i; });
    const before = (layers.slice(top + 1).find((l) => l.type === 'symbol') || {}).id;
    const casing = S.layout === 'dock' ? '#0b0d10' : '#ffffff';
    const round = { 'line-cap': 'round', 'line-join': 'round' };
    map.addLayer({ id: 'alts-line', type: 'line', source: 'alts', layout: round, paint: { 'line-color': S.layout === 'dock' ? '#6b7480' : '#8a929b', 'line-width': 6 } }, before);
    map.addLayer({ id: 'route-case', type: 'line', source: 'route', layout: round, paint: { 'line-color': casing, 'line-width': 12 } }, before);
    map.addLayer({ id: 'route-line', type: 'line', source: 'route', layout: round, paint: { 'line-color': accent(), 'line-width': 7 } }, before);
  }
  map.on('style.load', drawRoute);
  map.on('dragstart', () => setFollow(false));

  function setFollow(on) {
    S.follow = on;
    $('bCenter').classList.toggle('on', on);
    if (on) moveCamera(true);
  }

  function moveCamera(jump) {
    if (!S.pos || !S.follow || S.options) return;
    const moving = S.pos.speed > 1.5 || S.route;
    map.easeTo({
      center: [S.pos.lon, S.pos.lat],
      bearing: moving ? S.heading : 0,
      zoom: jump || map.getZoom() < 13 ? (S.route ? 16.2 : 15.5) : map.getZoom(),
      offset: [0, map.getContainer().clientHeight * 0.16],
      duration: jump ? 600 : 1000,
      easing: (t) => t,
    });
  }

  // ---------- position ----------
  function onGps(p) {
    S.pos = p;
    if (p.speed > 1.5 && p.bearing != null) S.heading = p.bearing;
    $('speedVal').textContent = String(Math.round(Math.max(0, p.speed || 0) * 3.6));
    puck.setLngLat([p.lon, p.lat]).setRotation(S.heading);
    if (!puckOn) { puck.addTo(map); puckOn = true; moveCamera(true); }
    store.set('lastPos', { lat: p.lat, lon: p.lon });
    if (S.route) updateNav();
    moveCamera(false);
  }

  // ---------- navigation ----------
  function fmtClock(d) { return d.getHours() + ':' + String(d.getMinutes()).padStart(2, '0'); }

  function updateNav() {
    const pr = Nav.progress(S.route, [S.pos.lon, S.pos.lat]);
    if (pr.distLeft < 30) { endRoute(); toast('You have arrived'); return; }

    if (pr.off > 60 && (S.pos.acc || 0) < 40) S.offCount++; else S.offCount = 0;
    if (S.offCount >= 4 && Date.now() - S.lastReroute > 12000 && !S.demo) { S.offCount = 0; toast('Rerouting'); route(S.stops, { quiet: true }); }
    // A stop before the destination counts as visited once the ride passes it.
    while (S.route.legEnds.length && pr.done > S.route.legEnds[0] - 35) {
      S.route.legEnds.shift();
      const reached = S.stops.shift();
      if (reached) toast('Reached ' + reached.name);
    }
    if (S.pos.speed <= 1.5 && pr.off < 40) { S.heading = pr.heading; }

    const [d, u] = Nav.fmtDist(pr.toNext);
    $('turnDist').textContent = d;
    $('turnUnit').textContent = u;
    const target = pr.next || { type: 4 };
    const [icon, flip] = Nav.turnIcon(target.type);
    $('turnIcon').firstElementChild.setAttribute('href', '#' + icon);
    $('turnIcon').classList.toggle('flip', !!flip);
    $('turnStreet').textContent = Nav.turnLabel(target);
    if (pr.then) {
      const [i2, f2] = Nav.turnIcon(pr.then.type);
      $('thenIcon').firstElementChild.setAttribute('href', '#' + i2);
      $('thenIcon').classList.toggle('flip', !!f2);
      $('thenText').textContent = 'Then ' + Nav.turnLabel(pr.then);
    }
    $('turnThen').style.visibility = pr.then ? 'visible' : 'hidden';

    $('tripArr').textContent = fmtClock(new Date(Date.now() + pr.timeLeft * 1000));
    $('tripMin').textContent = String(Math.max(1, Math.round(pr.timeLeft / 60)));
    $('tripKm').textContent = pr.distLeft >= 10000 ? String(Math.round(pr.distLeft / 1000)) : (pr.distLeft / 1000).toFixed(1);
  }

  async function getJson(url) {
    const ctl = new AbortController();
    const timer = setTimeout(() => ctl.abort(), 30000);
    try {
      const res = await fetch(url, { signal: ctl.signal });
      if (!res.ok) throw new Error('HTTP ' + res.status);
      return await res.json();
    } finally { clearTimeout(timer); }
  }

  function origin() {
    if (S.pos) return S.pos;
    if (S.demo) { const c = map.getCenter(); return { lat: c.lat, lon: c.lng }; }
    return null;
  }

  const fmtMin = (sec) => Math.max(1, Math.round(sec / 60)) + ' min';
  const fmtKm = (m) => (m >= 10000 ? Math.round(m / 1000) : (m / 1000).toFixed(1)) + ' km';

  // stops: one place or a list of places to visit in order.
  async function route(stops, opts) {
    stops = Array.isArray(stops) ? stops : [stops];
    const quiet = opts && opts.quiet;
    const from = origin();
    if (!from) { toast('Waiting for GPS. Go outside, or turn on Demo ride in settings.'); return; }
    const saved = stops.length === 1 && stops[0].routeFile;
    if (CFG.places && !saved) { toast('This preview only has saved routes. Rides with several stops and dropped pins work in the Android app.'); return; }
    S.lastReroute = Date.now();
    if (!quiet) toast('Finding a route…', 30000);
    const req = {
      locations: [{ lat: from.lat, lon: from.lon }].concat(stops.map((p) => ({ lat: p.lat, lon: p.lon }))),
      costing: 'motorcycle',
      costing_options: { motorcycle: { use_highways: S.avoidHwy ? 0 : 1, use_tolls: S.avoidToll ? 0 : 1 } },
      units: 'kilometers',
    };
    // The router only offers other routes for a single destination.
    if (stops.length === 1 && !quiet) req.alternates = 2;
    try {
      const json = await getJson(saved || ROUTER + '?json=' + encodeURIComponent(JSON.stringify(req)));
      const routes = [Nav.buildRoute(json.trip)].concat(quiet ? [] : (json.alternates || []).map((a) => Nav.buildRoute(a.trip)));
      S.stops = stops.slice();
      S.dest = stops[stops.length - 1];
      toast('', 0);
      if (!S.pos) onGps({ lat: from.lat, lon: from.lon, speed: 0, bearing: null, acc: 5 });
      if (routes.length > 1) showPicker(routes); else startNav(routes[0]);
    } catch (e) {
      toast(S.link.state === 'connected' || !native ? 'No route found. Try another destination.' : 'Cannot reach your phone. Check the Bluetooth link.');
    }
  }

  function startNav(r) {
    S.options = null;
    $('picker').hidden = true; document.body.classList.remove('picking');
    S.route = r;
    S.demoDist = 0;
    $('whereTo').hidden = true; $('turnBody').hidden = false; $('trip').hidden = false;
    drawRoute();
    updateNav();
    setFollow(true);
  }

  // Before the ride starts: show each route the router offers and let the rider choose.
  function showPicker(routes) {
    S.route = null; S.options = routes; S.pick = 0;
    $('whereTo').hidden = false; $('turnBody').hidden = true; $('trip').hidden = true;
    const box = $('pickOpts');
    const render = () => {
      box.textContent = '';
      routes.forEach((r, i) => {
        const b = document.createElement('button');
        b.type = 'button';
        b.className = i === S.pick ? 'on' : '';
        const t = document.createElement('strong'); t.textContent = fmtMin(r.time);
        const v = document.createElement('span'); v.textContent = fmtKm(r.total) + (r.via ? ' · via ' + r.via : '');
        b.append(t, v);
        b.onclick = () => { S.pick = i; render(); drawRoute(); };
        box.appendChild(b);
      });
    };
    render();
    $('picker').hidden = false;
    document.body.classList.add('picking');
    drawRoute();
    let w = 180, s = 90, e = -180, n = -90;
    for (const r of routes) for (const p of r.shape) { w = Math.min(w, p[0]); e = Math.max(e, p[0]); s = Math.min(s, p[1]); n = Math.max(n, p[1]); }
    map.fitBounds([[w, s], [e, n]], { padding: { top: 70, bottom: 110, left: 60, right: 60 }, bearing: 0, duration: 600 });
  }

  function endRoute() {
    S.route = null; S.dest = null; S.stops = []; S.options = null;
    $('picker').hidden = true; document.body.classList.remove('picking');
    $('whereTo').hidden = false; $('turnBody').hidden = true; $('trip').hidden = true;
    drawRoute();
  }

  // Add a place to the end of the ride in progress, or start a ride to it.
  function addStop(place) {
    if (!S.stops.length) { route(place); return; }
    route(S.stops.concat([place]));
  }

  // ---------- demo ride ----------
  let demoTimer = null;
  function setDemo(on) {
    S.demo = on;
    $('oDemo').checked = on;
    clearInterval(demoTimer);
    if (!on) return;
    S.demoDist = 0;
    demoTimer = setInterval(() => {
      if (!S.route) return;
      if (S.demoDist >= S.route.total) return;
      const speed = 13; // m/s, about 47 km/h
      S.demoDist = (S.demoDist || 0) + speed;
      const p = Nav.pointAt(S.route, S.demoDist);
      onGps({ lat: p.lat, lon: p.lon, speed, bearing: p.bearing, acc: 5 });
    }, 1000);
  }

  // ---------- places: search, home, favourites, ride stops ----------
  let searchTimer = null, searchSeq = 0;
  const same = (a, b) => a && b && Math.abs(a.lat - b.lat) < 1e-5 && Math.abs(a.lon - b.lon) < 1e-5;
  const keep = (p) => ({ name: p.name, line: p.line, lat: p.lat, lon: p.lon, routeFile: p.routeFile });
  function placeLine(p) {
    return [p.street && (p.street + (p.housenumber ? ' ' + p.housenumber : '')), p.city || p.county, p.state, p.country].filter(Boolean).filter((v, i, a) => a.indexOf(v) === i).join(', ');
  }
  function el(tag, cls, text) { const e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = text; return e; }
  function actBtn(icon, label, on, fn) {
    const b = el('button', 'act' + (on ? ' on' : ''));
    b.type = 'button'; b.setAttribute('aria-label', label);
    b.innerHTML = '<svg width="24" height="24"><use href="#' + icon + '"/></svg>';
    b.onclick = fn;
    return b;
  }
  function go(it) {
    if (!it.noRecent) store.set('recent', [keep(it)].concat(store.get('recent', []).filter((r) => !same(r, it))).slice(0, 6));
    closePanels();
    route(it);
  }
  // One row per place: tap the name to ride there; the buttons set home, star it, or add it as a stop.
  function placeRow(it, redraw) {
    const row = el('div', 'item');
    const main = el('button', 'main');
    main.type = 'button';
    main.append(el('strong', '', it.label || it.name), el('span', '', it.line));
    main.onclick = () => go(it);
    const favs = store.get('favs', []);
    const isFav = favs.some((f) => same(f, it));
    const isHome = same(store.get('home', null), it);
    row.append(main,
      actBtn('i-home', isHome ? 'Home' : 'Set as home', isHome, () => { store.set('home', isHome ? null : keep(it)); toast(isHome ? 'Home cleared' : 'Home set'); redraw(); }),
      actBtn('i-star', isFav ? 'Remove favourite' : 'Add favourite', isFav, () => { store.set('favs', isFav ? favs.filter((f) => !same(f, it)) : favs.concat([keep(it)]).slice(-20)); redraw(); }),
      actBtn('i-plus', 'Add as a stop on this ride', false, () => { closePanels(); addStop(keep(it)); }));
    return row;
  }
  function showResults(items, emptyText, redraw) {
    const box = $('results');
    box.textContent = '';
    if (!items.length) { box.appendChild(el('div', 'empty', emptyText)); return; }
    const again = redraw || (() => showResults(items, emptyText));
    for (const it of items) box.appendChild(placeRow(it, again));
  }
  // The panel with nothing typed: the ride in progress, home, favourites, then recent places.
  function showSaved() {
    const box = $('results');
    box.textContent = '';
    if (S.stops.length > 1) {
      box.appendChild(el('h4', '', 'This ride, in order'));
      S.stops.forEach((p, i) => {
        const row = el('div', 'item');
        const main = el('button', 'main');
        main.type = 'button'; main.disabled = true;
        main.append(el('strong', '', (i + 1) + '. ' + p.name), el('span', '', i === S.stops.length - 1 ? 'Destination' : 'Stop'));
        const move = (list) => { closePanels(); route(list); };
        row.append(main,
          actBtn('i-up', 'Move earlier', false, () => { if (i > 0) { const l = S.stops.slice(); l.splice(i - 1, 0, l.splice(i, 1)[0]); move(l); } }),
          actBtn('i-x', 'Remove from ride', false, () => move(S.stops.filter((x, j) => j !== i))));
        box.appendChild(row);
      });
    }
    const home = store.get('home', null);
    box.appendChild(el('h4', '', 'Home'));
    if (home) box.appendChild(placeRow({ ...home, label: 'Home', line: home.name + (home.line ? ', ' + home.line : '') }, showSaved));
    else box.appendChild(el('div', 'empty', 'Not set. Search for your home, then tap the house icon beside it.'));
    const favs = store.get('favs', []);
    if (favs.length) { box.appendChild(el('h4', '', 'Favourites')); favs.forEach((f) => box.appendChild(placeRow(f, showSaved))); }
    const recent = CFG.places || store.get('recent', []);
    if (recent.length) { box.appendChild(el('h4', '', CFG.places ? 'Saved places in this preview' : 'Recent')); recent.forEach((f) => box.appendChild(placeRow(f, showSaved))); }
  }
  function openSearch() {
    $('searchPanel').hidden = false;
    $('q').value = '';
    showSaved();
    if (native) setTimeout(() => $('q').focus(), 50);
  }
  $('q').addEventListener('input', () => {
    clearTimeout(searchTimer);
    searchSeq++;
    const q = $('q').value.trim();
    if (q.length < 3 && !(CFG.places && q)) { showSaved(); return; }
    if (CFG.places) { showResults(CFG.places.filter((p) => (p.name + ' ' + p.line).toLowerCase().includes(q.toLowerCase())), 'This preview only knows a few saved places.'); return; }
    searchTimer = setTimeout(async () => {
      const seq = ++searchSeq;
      const near = S.pos || (map.getZoom() > 8 ? { lat: map.getCenter().lat, lon: map.getCenter().lng } : null);
      const url = GEOCODER + '?limit=6&q=' + encodeURIComponent(q) + (near ? '&lat=' + near.lat.toFixed(4) + '&lon=' + near.lon.toFixed(4) : '');
      try {
        const json = await getJson(url);
        if (seq !== searchSeq) return;
        showResults(json.features.map((f) => ({
          name: f.properties.name || placeLine(f.properties) || 'Unnamed place',
          line: placeLine(f.properties),
          lon: f.geometry.coordinates[0], lat: f.geometry.coordinates[1],
        })), 'No places found.');
      } catch (e) {
        if (seq === searchSeq) showResults([], S.link.state === 'connected' || !native ? 'Search failed. Try again.' : 'Search needs the Bluetooth link to your phone.');
      }
    }, 600);
  });

  // Long-press the map to drop a pin: ride there, or add it as a stop to shape the route.
  let pinPlace = null;
  map.on('contextmenu', (e) => {
    e.preventDefault();
    pinPlace = { name: 'Dropped pin', line: e.lngLat.lat.toFixed(4) + ', ' + e.lngLat.lng.toFixed(4), lat: e.lngLat.lat, lon: e.lngLat.lng, noRecent: true };
    $('pinAdd').hidden = !S.stops.length;
    $('pin').hidden = false;
  });
  $('pinGo').onclick = () => { $('pin').hidden = true; route(pinPlace); };
  $('pinAdd').onclick = () => { $('pin').hidden = true; if (S.stops.length) route(S.stops.slice(0, -1).concat([pinPlace, S.stops[S.stops.length - 1]])); };
  $('pinX').onclick = () => { $('pin').hidden = true; };
  $('pickGo').onclick = () => startNav(S.options[S.pick]);
  $('pickX').onclick = endRoute;

  // ---------- closest Shell stations ----------
  async function openFuel() {
    const from = origin() || S.pos;
    $('searchPanel').hidden = false;
    $('q').value = '';
    if (!from) { showResults([], 'Waiting for GPS, so the closest stations are not known yet.'); return; }
    showResults([], 'Looking for Shell stations near you…');
    const seq = ++searchSeq;
    try {
      let found;
      if (CFG.fuel) found = CFG.fuel;
      else {
        const json = await getJson(GEOCODER + '?q=Shell&osm_tag=amenity:fuel&limit=25&zoom=12&location_bias_scale=0.1&lat=' + from.lat.toFixed(4) + '&lon=' + from.lon.toFixed(4));
        found = json.features.filter((f) => /shell/i.test(f.properties.name || '') || /shell/i.test(f.properties.brand || '')).map((f) => ({
          where: [f.properties.street, f.properties.district || f.properties.city].filter(Boolean).join(', '),
          lon: f.geometry.coordinates[0], lat: f.geometry.coordinates[1],
        }));
      }
      if (seq !== searchSeq) return;
      const list = found.map((p) => ({ ...p, km: Nav.dist([from.lon, from.lat], [p.lon, p.lat]) / 1000 }))
        .filter((p) => p.km < 60).sort((a, b) => a.km - b.km).slice(0, 8)
        .map((p) => ({ ...p, name: 'Shell, ' + (p.where || 'fuel station'), label: 'Shell · ' + (p.km < 10 ? p.km.toFixed(1) : Math.round(p.km)) + ' km', line: p.where || 'Fuel station', noRecent: true }));
      showResults(list, 'No Shell station found within 60 km.');
    } catch (e) {
      if (seq === searchSeq) showResults([], S.link.state === 'connected' || !native ? 'Could not look up stations. Try again.' : 'This needs the Bluetooth link to your phone.');
    }
  }

  // ---------- music ----------
  function fmtTime(ms) { const s = Math.max(0, Math.round(ms / 1000)); return Math.floor(s / 60) + ':' + String(s % 60).padStart(2, '0'); }
  function artColors(text) {
    let h = 0; for (let i = 0; i < text.length; i++) h = (h * 31 + text.charCodeAt(i)) >>> 0;
    return ['hsl(' + (h % 360) + ' 45% 28%)', 'hsl(' + ((h >> 8) % 360) + ' 85% 60%)'];
  }
  function renderMedia() {
    const m = S.media, up = S.link.state === 'connected';
    $('mTitle').textContent = m && m.title ? m.title : 'Nothing playing';
    $('mArtist').textContent = m && m.title ? (m.artist || m.app || '') : (up ? 'Start music on your phone' : (native ? 'Phone not connected' : 'Preview: tap play'));
    $('playUse').setAttribute('href', m && m.playing ? '#i-pause' : '#i-play');
    const [c1, c2] = artColors((m && m.title) || 'RideDeck');
    $('art').style.background = c1; $('art').firstElementChild.style.background = c2;
    tickMedia();
  }
  function tickMedia() {
    const m = S.media;
    if (!m || !m.duration) { $('mBar').style.width = '0'; $('mPos').textContent = '0:00'; $('mDur').textContent = '0:00'; return; }
    const pos = Math.min(m.duration, m.position + (m.playing ? Date.now() - S.mediaAt : 0));
    $('mBar').style.width = (pos / m.duration * 100).toFixed(1) + '%';
    $('mPos').textContent = fmtTime(pos); $('mDur').textContent = fmtTime(m.duration);
  }
  document.querySelectorAll('.m-ctl button').forEach((b) => b.addEventListener('click', () => {
    const cmd = b.dataset.cmd;
    if (!native) { // browser preview: fake a player so the controls can be tried
      const m = S.media || (S.media = { title: 'Tailwind', artist: 'The Long Way Round', duration: 221000, position: 0, playing: false });
      if (cmd === 'toggle') { m.position = Math.min(m.duration, m.position + (m.playing ? Date.now() - S.mediaAt : 0)); m.playing = !m.playing; S.mediaAt = Date.now(); }
      renderMedia();
      return;
    }
    if (S.link.state !== 'connected') { toast('Phone not connected'); return; }
    if (cmd === 'toggle' && S.media) { S.media.playing = !S.media.playing; renderMedia(); } // instant feedback; phone confirms
    post({ t: 'media', cmd });
  }));

  // ---------- status, link, settings ----------
  function renderLink() {
    const up = S.link.state === 'connected';
    $('link').classList.toggle('up', up);
    $('linkText').textContent = up ? (S.battery != null ? S.battery + '%' : 'on') : (S.link.state === 'connecting' ? '…' : 'off');
    $('linkLong').textContent = !native ? 'Browser preview: no Bluetooth link.'
      : up ? 'Connected to ' + (S.link.name || 'your phone') + (S.battery != null ? ' · battery ' + S.battery + '%' : '') + '.'
      : S.link.state === 'connecting' ? 'Connecting to ' + (S.link.name || 'your phone') + '…'
      : 'Not connected. Choose your phone below.';
    renderMedia();
  }
  function renderDevices(list) {
    const box = $('devices');
    box.textContent = '';
    if (!list.length) { const d = document.createElement('div'); d.className = 'empty'; d.textContent = 'No paired devices found.'; box.appendChild(d); return; }
    for (const dev of list) {
      const b = document.createElement('button');
      b.type = 'button';
      const s = document.createElement('strong'); s.textContent = dev.name || dev.addr;
      const l = document.createElement('span'); l.textContent = dev.current ? 'Selected' : 'Tap to connect';
      b.append(s, l);
      b.onclick = () => { post({ t: 'connect', addr: dev.addr }); setTimeout(() => post({ t: 'devices' }), 300); };
      box.appendChild(b);
    }
  }
  function renderChip() { $('chipText').textContent = S.avoidHwy ? 'Motorcycle · no motorways' : 'Motorcycle route'; $('oHwy').checked = S.avoidHwy; }
  function setAvoid(on) { S.avoidHwy = on; store.set('avoidHwy', on); renderChip(); if (S.route && !CFG.places) route(S.stops, { quiet: true }); }
  function setLayout(name) {
    if (name === S.layout && document.body.classList.contains(name)) return;
    S.layout = name; store.set('layout', name);
    document.body.className = name + (S.options ? ' picking' : '');
    document.querySelectorAll('.seg button').forEach((b) => b.classList.toggle('on', b.dataset.layout === name));
    applyStyle(name);
    requestAnimationFrame(() => { map.resize(); moveCamera(true); });
  }
  function closePanels() { $('searchPanel').hidden = true; $('settingsPanel').hidden = true; $('q').blur(); }

  let toastTimer = null;
  function toast(text, ms) {
    clearTimeout(toastTimer);
    $('toast').textContent = text; $('toast').hidden = !text;
    if (text) toastTimer = setTimeout(() => { $('toast').hidden = true; }, ms || 5000);
  }

  $('bSearch').onclick = openSearch;
  $('bFuel').onclick = openFuel;
  $('whereTo').onclick = openSearch;
  $('bSearchClose').onclick = closePanels;
  $('bCenter').onclick = () => setFollow(true);
  $('bTheme').onclick = () => setLayout(S.layout === 'dock' ? 'day' : 'dock');
  $('bSettings').onclick = () => { $('settingsPanel').hidden = false; post({ t: 'devices' }); };
  $('bSettingsClose').onclick = closePanels;
  $('bEnd').onclick = endRoute;
  $('chip').onclick = () => setAvoid(!S.avoidHwy);
  $('oHwy').onchange = (e) => setAvoid(e.target.checked);
  $('oToll').checked = S.avoidToll;
  $('oToll').onchange = (e) => { S.avoidToll = e.target.checked; store.set('avoidToll', S.avoidToll); if (S.route && !CFG.places) route(S.stops, { quiet: true }); };
  $('oDemo').onchange = (e) => setDemo(e.target.checked);
  document.querySelectorAll('.seg button').forEach((b) => { b.onclick = () => setLayout(b.dataset.layout); });

  function tickClock() { $('clock').textContent = fmtClock(new Date()); }
  setInterval(() => { tickClock(); tickMedia(); }, 1000);

  // ---------- messages from the Android side ----------
  window.onNative = function (m) {
    if (m.t === 'gps') { if (!S.demo) onGps(m); }
    else if (m.t === 'link') { S.link = m; if (m.state !== 'connected') { S.media = null; S.battery = null; } renderLink(); }
    else if (m.t === 'media') { S.media = m.title || m.playing ? m : null; S.mediaAt = Date.now(); renderMedia(); }
    else if (m.t === 'status') { S.battery = m.battery; renderLink(); }
    else if (m.t === 'devices') renderDevices(m.list || []);
    else if (m.t === 'back') { if (!$('searchPanel').hidden || !$('settingsPanel').hidden) closePanels(); else post({ t: 'exit' }); }
  };

  // ---------- start ----------
  document.body.className = S.layout;
  document.querySelectorAll('.seg button').forEach((b) => b.classList.toggle('on', b.dataset.layout === S.layout));
  renderChip(); renderLink(); tickClock();
  if (CFG.start) { map.once('load', () => { onGps({ lat: CFG.start.lat, lon: CFG.start.lon, speed: 0, bearing: null, acc: 5 }); setDemo(true); }); }
  else if (native) post({ t: 'ready' });
  else if (navigator.geolocation && !/[?&]nogps/.test(location.search)) {
    navigator.geolocation.watchPosition((g) => { if (!S.demo) onGps({ lat: g.coords.latitude, lon: g.coords.longitude, speed: g.coords.speed || 0, bearing: g.coords.heading, acc: g.coords.accuracy }); }, () => {}, { enableHighAccuracy: true });
  }
  window.RideDeckDebug = { S, map, route, addStop, setDemo, setLayout, onGps };
})();
