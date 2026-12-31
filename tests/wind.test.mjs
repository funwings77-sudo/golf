// 🌬️ 바람 표시 · 🎯 치는 가이드 (속도 · 방향)
import test from 'node:test';
import assert from 'node:assert/strict';
import { windView, windParts, windTitle, declinationApprox } from '../js/core/wind.js';
import { optimizePutt, planeSurface, muFromStimp, windSlope } from '../js/physics/putt.js';
import { greenOverlay, processScan, depthScale } from '../js/core/depth.js';
import { windConsensus } from '../js/core/weather.js';
import { simulate, buildSurface } from '../js/physics/putt.js';

test('바람: 홀이 북쪽 · 북풍 = 맞바람, 서풍 = 오른쪽으로 · 북서풍은 둘 다', () => {
  const v = f => windView({ windSpeed: 4, windFrom: f, gust: 6.2, ts: 1 }, { holeTrue: 0, now: 120000 });
  assert.ok(Math.abs(v(0).head - 4) < 1e-9 && Math.abs(v(0).right) < 1e-9); assert.ok(Math.abs(v(270).right - 4) < 1e-9 && Math.abs(v(270).head) < 1e-9);
  assert.equal(windParts(v(315)), '맞바람 2.8 · 오른쪽으로 2.8'); assert.equal(windTitle(v(315)), '북서풍 315° · 4.0m/s (돌풍 6.2)'); assert.equal(v(0).ageMin, 2);
  assert.equal(windView(null), null); assert.equal(windView({ windSpeed: 3, windFrom: 90 }).head, null);
  // 표시와 퍼팅 계산이 같은 쪽으로 밂
  const w = windSlope(4, 270, 0); assert.ok(w.cross > 0);
});
test('편각: 우리나라는 서쪽(−) 7~10° · 먼 곳은 모름', () => {
  for (const [a, b] of [[37.57, 126.98], [35.18, 129.08], [33.5, 126.5]]) { const d = declinationApprox(a, b); assert.ok(d < -7 && d > -10, `${d}`); }
  assert.equal(declinationApprox(51.5, 0), null);
});
test('치는 가이드: 진짜 계산 결과의 길·속도가 AR 선으로 나감 (빈 값 없음)', () => {
  const s = planeSurface(0.02, 0.01), r = optimizePutt(s, muFromStimp(10), { x: 0, y: 0 }, { x: 0, y: 5 }), nx = 21, ny = 31, h = [];
  for (let j = 0; j < ny; j++) for (let i = 0; i < nx; i++) h.push(0.02 * (-2.5 + i * 0.25) + 0.01 * (-1 + j * 0.25));
  assert.equal(r.vs.length, r.path.length); assert.ok(Math.abs(r.vs[0] - r.v0) < 1e-9); assert.ok(r.time > 1 && r.time < 8 && r.vHole < r.v0);
  assert.ok(r.theta < 0, '오른쪽이 높으면 오른쪽을 보고');
  const o = greenOverlay({ D: 5, dh: 0.05, slope: { along: 0.01, cross: 0.02 }, grid: { x0: -2.5, y0: -1, dx: 0.25, nx, ny, h } }, r);
  for (const l of o.lines) assert.ok(l.p.every(Number.isFinite)); for (const l of o.labels) assert.ok(l.p.every(Number.isFinite));
  const path = o.lines.find(l => l.w === 4); assert.ok(path && path.p.length / 3 === r.path.length); assert.ok(o.labels.some(l => /출발 \d\.\d\dm\/s · 오른쪽 \d+\.\d°/.test(l.t))); assert.equal(o.labels.filter(l => /^\d\.\d\dm\/s$/.test(l.t)).length, 2);
});
test('여러 예보 합치기: 북쪽을 걸쳐도 방향 평균이 맞음 · 지금 시각으로 보간 · 하나뿐이면 null', () => {
  const m = { time: [0, 900] }; const put = (k, s, d) => { m[`wind_speed_10m_${k}`] = s; m[`wind_direction_10m_${k}`] = d; m[`wind_gusts_10m_${k}`] = [8, 10]; };
  put('best_match', [4, 6], [350, 350]); assert.equal(windConsensus({ minutely_15: m }, 450e3), null);
  put('icon_seamless', [4, 6], [10, 10]); put('gfs_seamless', [null, null], [null, null]);
  const c = windConsensus({ minutely_15: m }, 450e3); assert.equal(c.n, 2); assert.ok(Math.abs(c.speed - 5) < 1e-9 && Math.min(c.from, 360 - c.from) < 1e-6 && Math.abs(c.gust - 9) < 1e-9); assert.ok(c.dirSd > 13 && c.dirSd < 15);
});
test('바람 물리: 바람 0이면 그대로 · 맞바람은 덜, 뒤바람은 더 구름 · 옆바람은 미는 쪽으로', () => {
  const roll = w => simulate(buildSurface({ kind: 'plane', gx: 0, gy: 0, ...(w ? { wind: { ...w, rho: 1.2 } } : {}) }), muFromStimp(10), { x: 0, y: 0 }, 2.5, Math.PI / 2, { record: false }).stop;
  const n = roll(), z = roll({ x: 0, y: 0 }), h = roll({ x: 0, y: -1.75 }), t = roll({ x: 0, y: 1.75 }), r = roll({ x: 1.75, y: 0 });
  assert.ok(Math.abs(n.y - z.y) < 1e-9); assert.ok(h.y < n.y - 0.05 && t.y > n.y + 0.05); assert.ok(n.y - h.y > t.y - n.y, '맞바람이 뒤바람보다 크게 작용'); assert.ok(r.x > 0.02);
});
test('줄자 맞춤: 비율 적용 · 한 번 ±0.6% → 여러 번이면 실제 차이로', () => {
  assert.deepEqual(depthScale([]), { scale: 1, scaleSd: 0.01 }); assert.equal(depthScale([{ t: 5.05, m: 5 }]).scaleSd, 0.006);
  const c = depthScale([{ t: 5.05, m: 5 }, { t: 4.04, m: 4 }, { t: 9, m: 5 }]); assert.ok(Math.abs(c.scale - 1.01) < 1e-9 && c.scaleSd === 0.003);
  const s = processScan({ kind: 'depth', ball: { x: 0, y: 0, z: 0 }, hole: { x: 0, y: 0.1, z: -5 }, points: [] }, { scale: 1.01 }); assert.ok(Math.abs(s.D - 5.05) < 1e-9 && Math.abs(s.rawD - 5) < 1e-9 && Math.abs(s.dh - 0.101) < 1e-9);
});
test('그린 스캔 격자: 점이 칸 한쪽에 몰리고 튀는 점이 있어도 기울기·굴곡이 1.5mm 안', () => {
  const f = (x, y) => 0.03 * x + 0.02 * y + 0.04 * Math.exp(-((x - 0.3) ** 2 + (y - 2.5) ** 2) / 1.5) - 0.04 * Math.exp(-(0.09 + 6.25) / 1.5); let sd = 7; const R = () => (sd = (sd * 16807) % 2147483647) / 2147483647; const points = [];
  for (let k = 0; k < 40000; k++) { const x = -2.2 + 4.4 * R() ** 1.3, y = -1 + 7 * R() ** 1.4; points.push(x, f(x, y) + (R() + R() + R() - 1.5) * 0.02 + (R() < 0.03 ? 0.1 : 0), -y); }
  const s = processScan({ kind: 'depth', ball: { x: 0, y: 0, z: 0 }, hole: { x: 0, y: f(0, 5), z: -5 }, points }), g = s.grid; let w = 0, q = 0, n = 0;
  for (let j = 0; j < g.ny; j++) for (let i = 0; i < g.nx; i++) { const x = g.x0 + i * g.dx, y = g.y0 + j * g.dx; if (Math.abs(x) > 1.5 || y < 0 || y > 5) continue; const e = Math.abs(g.h[j * g.nx + i] - f(x, y)); w = Math.max(w, e); q += e * e; n++; }
  console.log('scan grid rms', (Math.sqrt(q / n) * 1000).toFixed(2), 'max', (w * 1000).toFixed(2), 'mm'); assert.ok(Math.sqrt(q / n) < 0.0015, `${Math.sqrt(q / n)}`); assert.ok(w < 0.005, `${w}`);
});
