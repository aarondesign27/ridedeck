// Route maths with no DOM or map dependency, so it can be tested on its own.
(function (root) {
  const R = 6371000, RAD = Math.PI / 180;

  // Valhalla encodes shapes as polylines with 6 decimal places. Returns [[lon, lat], ...].
  function decodePolyline6(str) {
    const out = [];
    let i = 0, lat = 0, lon = 0;
    while (i < str.length) {
      for (const which of [0, 1]) {
        let shift = 0, result = 0, b;
        do { b = str.charCodeAt(i++) - 63; result |= (b & 0x1f) << shift; shift += 5; } while (b >= 0x20);
        const d = (result & 1) ? ~(result >> 1) : (result >> 1);
        if (which === 0) lat += d; else lon += d;
      }
      out.push([lon / 1e6, lat / 1e6]);
    }
    return out;
  }

  function dist(a, b) {
    const x = (b[0] - a[0]) * RAD * Math.cos((a[1] + b[1]) / 2 * RAD);
    const y = (b[1] - a[1]) * RAD;
    return Math.sqrt(x * x + y * y) * R;
  }

  function bearing(a, b) {
    const y = Math.sin((b[0] - a[0]) * RAD) * Math.cos(b[1] * RAD);
    const x = Math.cos(a[1] * RAD) * Math.sin(b[1] * RAD) - Math.sin(a[1] * RAD) * Math.cos(b[1] * RAD) * Math.cos((b[0] - a[0]) * RAD);
    return (Math.atan2(y, x) / RAD + 360) % 360;
  }

  // Builds a route object from one Valhalla trip. A ride with several stops has one leg per stop;
  // the legs are joined into a single line, and legEnds holds the distance at which each stop before the last is reached.
  function buildRoute(trip) {
    const shape = [], mans = [], legEnds = [];
    trip.legs.forEach((leg, li) => {
      const off = shape.length;
      for (const p of decodePolyline6(leg.shape)) shape.push(p);
      const lastLeg = li === trip.legs.length - 1;
      for (const m of leg.maneuvers) {
        mans.push({
          type: m.type,
          street: (m.street_names && m.street_names[0]) || (m.begin_street_names && m.begin_street_names[0]) || '',
          text: m.instruction || '',
          time: m.time || 0,
          begin: m.begin_shape_index + off,
          end: m.end_shape_index + off,
          exit: m.roundabout_exit_count || 0,
          stop: !lastLeg && m.type >= 4 && m.type <= 6,
        });
      }
      if (!lastLeg) legEnds.push(shape.length - 1);
    });
    const cum = [0];
    for (let i = 1; i < shape.length; i++) cum.push(cum[i - 1] + dist(shape[i - 1], shape[i]));
    // Name the route after the street it spends the most distance on.
    const byStreet = {};
    for (const m of mans) if (m.street) byStreet[m.street] = (byStreet[m.street] || 0) + cum[m.end] - cum[m.begin];
    const via = Object.keys(byStreet).sort((a, b) => byStreet[b] - byStreet[a])[0] || '';
    return { shape, cum, mans, via, legEnds: legEnds.map((i) => cum[i]), total: cum[cum.length - 1], time: trip.summary.time, seg: 0 };
  }

  // Nearest point on the route to p ([lon, lat]). Looks near the last known segment first.
  function snap(route, p) {
    const { shape } = route;
    const kx = Math.cos(p[1] * RAD) * RAD * R, ky = RAD * R;
    // Where a ride doubles back along the same road (out to a stop and back), two parts of the route are
    // equally close. Among near-ties, take the first one at or after the last known segment, so progress
    // never slips backwards onto the part already ridden.
    const scan = (from, to) => {
      const all = [];
      let least = Infinity;
      for (let i = from; i <= to; i++) {
        const ax = (shape[i][0] - p[0]) * kx, ay = (shape[i][1] - p[1]) * ky;
        const bx = (shape[i + 1][0] - p[0]) * kx, by = (shape[i + 1][1] - p[1]) * ky;
        const dx = bx - ax, dy = by - ay, len2 = dx * dx + dy * dy;
        const t = len2 ? Math.max(0, Math.min(1, -(ax * dx + ay * dy) / len2)) : 0;
        const d = Math.hypot(ax + t * dx, ay + t * dy);
        all.push({ d, seg: i, t });
        if (d < least) least = d;
      }
      const close = all.filter((c) => c.d <= least + 8);
      return close.find((c) => c.seg >= route.seg) || close[0];
    };
    const last = shape.length - 2;
    let best = scan(Math.max(0, route.seg - 3), Math.min(last, route.seg + 40));
    if (best.d > 60) best = scan(0, last);
    return best;
  }

  // Everything the screen needs for a position on the route.
  function progress(route, p) {
    const s = snap(route, p);
    const { cum, mans, shape } = route;
    if (s.d <= 60) route.seg = s.seg;
    const done = cum[s.seg] + s.t * (cum[s.seg + 1] - cum[s.seg]);
    let m = mans.length - 1;
    for (let i = 0; i < mans.length; i++) { if (s.seg < mans[i].end || mans[i].end === mans[i].begin && s.seg <= mans[i].begin) { m = i; break; } }
    const cur = mans[m], next = mans[m + 1] || null, then = mans[m + 2] || null;
    const curLen = cum[cur.end] - cum[cur.begin];
    const curFrac = curLen > 0 ? Math.max(0, Math.min(1, (done - cum[cur.begin]) / curLen)) : 1;
    let timeLeft = cur.time * (1 - curFrac);
    for (let i = m + 1; i < mans.length; i++) timeLeft += mans[i].time;
    return {
      off: s.d,
      done,
      distLeft: Math.max(0, route.total - done),
      timeLeft,
      toNext: next ? Math.max(0, cum[next.begin] - done) : Math.max(0, route.total - done),
      next, then,
      heading: bearing(shape[s.seg], shape[s.seg + 1]),
    };
  }

  // Point at a distance (metres) along the route, for the demo ride.
  function pointAt(route, d) {
    const { cum, shape } = route;
    d = Math.max(0, Math.min(route.total, d));
    let i = route.demoSeg || 0;
    if (cum[i] > d) i = 0;
    while (i < shape.length - 2 && cum[i + 1] < d) i++;
    route.demoSeg = i;
    const len = cum[i + 1] - cum[i], t = len ? (d - cum[i]) / len : 0;
    return {
      lon: shape[i][0] + t * (shape[i + 1][0] - shape[i][0]),
      lat: shape[i][1] + t * (shape[i + 1][1] - shape[i][1]),
      bearing: bearing(shape[i], shape[i + 1]),
    };
  }

  // Maneuver type -> icon id, and whether to mirror it for left turns.
  function turnIcon(type) {
    const T = {
      9: ['t-slight', 0], 10: ['t-right', 0], 11: ['t-right', 0], 12: ['t-uturn', 0], 13: ['t-uturn', 1],
      14: ['t-right', 1], 15: ['t-right', 1], 16: ['t-slight', 1], 18: ['t-slight', 0], 19: ['t-slight', 1],
      20: ['t-slight', 0], 21: ['t-slight', 1], 23: ['t-slight', 0], 24: ['t-slight', 1],
      26: ['t-round', 0], 27: ['t-round', 0], 37: ['t-slight', 0], 38: ['t-slight', 1],
      4: ['t-arrive', 0], 5: ['t-arrive', 0], 6: ['t-arrive', 0],
    };
    return T[type] || ['t-straight', 0];
  }

  function turnLabel(m) {
    if (!m) return '';
    if (m.type >= 4 && m.type <= 6) return m.stop ? 'Arrive at stop' : 'Arrive';
    if (m.type === 26 && m.exit) return 'Roundabout, exit ' + m.exit;
    return m.street || m.text.replace(/\.$/, '');
  }

  function fmtDist(m) {
    if (m >= 10000) return [String(Math.round(m / 1000)), 'km'];
    if (m >= 1000) return [(m / 1000).toFixed(1), 'km'];
    if (m >= 100) return [String(Math.round(m / 50) * 50), 'm'];
    if (m >= 25) return [String(Math.round(m / 10) * 10), 'm'];
    return ['Now', ''];
  }

  const api = { decodePolyline6, dist, bearing, buildRoute, snap, progress, pointAt, turnIcon, turnLabel, fmtDist };
  if (typeof module !== 'undefined') module.exports = api; else root.Nav = api;
})(this);
