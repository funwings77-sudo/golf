// 📏 깊이 카메라 (아이폰 LiDAR · 안드로이드 ARCore 깊이)
//  네이티브 플러그인 'PinpointDepth' (android/.../DepthPlugin.java · ios/App/App/DepthPlugin.swift)
//   available() → { ok, kind: 'lidar' | 'depth' | 'plane' | 'none', reason }
//   measure({ scan }) → { ok, kind, ball:{x,y,z}, hole:{x,y,z}, points:[x,y,z, …], frames }  (월드 좌표, y = 위쪽, 미터)
//  여기서는 점들을 퍼팅 엔진이 쓰는 높이 지도 { x0, y0, dx, nx, ny, h } 로 바꿈
//   로컬 좌표: 공 = (0,0), +y = 홀 쪽(수평), +x = 오른쪽, 높이 = 공 기준 (m)

import { lineFrame, contours, ridgeLines, joinSegs } from './greenar.js';
import { gridSurface } from '../physics/putt.js';

const plugin = () => globalThis.window?.Capacitor?.Plugins?.PinpointDepth || null;
const native = () => !!globalThis.window?.Capacitor?.isNativePlatform?.();

let cached = null;
export async function depthInfo(force = false) {
  if (cached && !force) return cached;
  const p = plugin();
  if (!native() || !p) return (cached = { ok: false, kind: 'none', reason: 'web' });
  try { cached = await p.available(); } catch (e) { cached = { ok: false, kind: 'none', reason: e?.message || 'error' }; }
  return cached;
}
export const KIND_WORD = { lidar: 'LiDAR', depth: '깊이 카메라', plane: '카메라 (바닥 인식)' };

// 재기 화면 열기 → 결과 처리
export async function measureWithDepth({ scan = true, mode = 'green', cal: tape = null } = {}) {
  const p = plugin(); if (!p) throw new Error('이 휴대폰에서는 깊이 카메라를 쓸 수 없어요');
  const cal = depthScale(tape), raw = await p.measure({ scan, mode, ...cal });
  if (!raw || raw.cancelled || !raw.ok) return { cancelled: true };
  return processScan(raw, { scale: cal.scale });
}

// 📐 줄자로 맞추기: 같은 두 점을 줄자로 잰 값(t)과 폰이 잰 값(m, 고치기 전) → 거리 비율과 그 불확실한 정도
//  안 맞췄으면 비율 1 · ±1% / 한 번 ±0.6% / 여러 번이면 서로 얼마나 다른지로 (폰 AR은 켤 때마다 조금씩 달라서 0.3% 아래로는 안 봄)
export function depthScale(cal) {
  const r = (cal || []).filter(c => c.m > 0.5 && c.t > 0.5).map(c => c.t / c.m).filter(q => q > 0.93 && q < 1.07).slice(-5), n = r.length;
  if (!n) return { scale: 1, scaleSd: 0.01 };
  const s = r.reduce((a, b) => a + b, 0) / n, sd = n > 1 ? Math.sqrt(r.reduce((a, b) => a + (b - s) ** 2, 0) / (n - 1)) : 0;
  return { scale: s, scaleSd: n === 1 ? 0.006 : Math.max(0.003, sd * Math.sqrt(1 + 1 / n)) };
}
const med = a => { if (!a.length) return NaN; const s = Float64Array.from(a).sort(), m = s.length >> 1; return s.length % 2 ? s[m] : (s[m - 1] + s[m]) / 2; };

// 월드 → 로컬 (공 원점, 홀 쪽 +y)
export function toLocalFrame(ball, hole) {
  const fx = hole.x - ball.x, fz = hole.z - ball.z, D = Math.hypot(fx, fz) || 1e-6;
  const f = [fx / D, fz / D], r = [-f[1], f[0]]; // 오른쪽 = 앞 × 위
  return { D, dh: hole.y - ball.y, map: (x, y, z) => ({ x: (x - ball.x) * r[0] + (z - ball.z) * r[1], y: (x - ball.x) * f[0] + (z - ball.z) * f[1], h: y - ball.y }) };
}

// 점들 → 높이 지도
//  1) 공~홀 둘레 띠 안의 점만 (발·퍼터·깃대처럼 튀는 점 제거: 평면에서 15cm 넘게 벗어난 점)
//  2) 25cm 칸마다 가운데 값(median) · 2) 빈칸은 이웃 평균으로 채움 · 3) 3×3 한 번 부드럽게
//  점이 너무 적으면 기울어진 평면 하나로 (kind: 'plane')
export function processScan(raw0, { dx = 0.25, scale = 1 } = {}) {
  const k3 = p => ({ x: p.x * scale, y: p.y * scale, z: p.z * scale }), raw = scale === 1 ? raw0 : { ...raw0, ball: k3(raw0.ball), hole: k3(raw0.hole), points: (raw0.points || []).map(v => v * scale) };
  const { ball, hole } = raw, kind = raw.kind || 'plane';
  const L = toLocalFrame(ball, hole), D = L.D;
  const W = Math.max(1.5, Math.min(4, 0.25 * D + 1)), Y0 = -1, Y1 = D + 1.5;
  const P = [];
  const pts = raw.points || [];
  for (let i = 0; i + 2 < pts.length; i += 3) {
    const q = L.map(pts[i], pts[i + 1], pts[i + 2]);
    if (q.x >= -W && q.x <= W && q.y >= Y0 && q.y <= Y1 && Math.abs(q.h) < 1.2) P.push(q);
  }
  // 공·홀 점은 확실한 바닥 → 무게를 줘서 넣음
  for (let k = 0; k < 6; k++) { P.push({ x: 0, y: 0, h: 0 }); P.push({ x: 0, y: D, h: L.dh }); }
  // 평면 맞추기 (h = a + b x + c y), 큰 잔차 버리고 한 번 더
  const fitPlane = A => {
    let n = 0, sx = 0, sy = 0, sh = 0, sxx = 0, syy = 0, sxy = 0, sxh = 0, syh = 0;
    for (const p of A) { n++; sx += p.x; sy += p.y; sh += p.h; sxx += p.x * p.x; syy += p.y * p.y; sxy += p.x * p.y; sxh += p.x * p.h; syh += p.y * p.h; }
    const M = [[n, sx, sy], [sx, sxx, sxy], [sy, sxy, syy]], v = [sh, sxh, syh];
    const det = m => m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1]) - m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0]) + m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0]);
    const d = det(M); if (Math.abs(d) < 1e-9) return { a: med(A.map(p => p.h)) || 0, b: 0, c: L.dh / D };
    const col = (k) => M.map((row, i) => row.map((x, j) => (j === k ? v[i] : x)));
    return { a: det(col(0)) / d, b: det(col(1)) / d, c: det(col(2)) / d };
  };
  let pl = fitPlane(P);
  const res = p => p.h - (pl.a + pl.b * p.x + pl.c * p.y);
  let keep = P.filter(p => Math.abs(res(p)) < 0.15);
  if (keep.length >= 20) pl = fitPlane(keep);
  keep = P.filter(p => Math.abs(res(p)) < 0.12);
  const noise = 1.4826 * med(keep.map(p => Math.abs(res(p)))) || 0;

  const nx = Math.round(2 * W / dx) + 1, ny = Math.round((Y1 - Y0) / dx) + 1, x0 = -W, y0 = Y0;
  const bins = Array.from({ length: nx * ny }, () => []);
  for (const p of keep) {
    const i = Math.round((p.x - x0) / dx), j = Math.round((p.y - y0) / dx);
    if (i >= 0 && i < nx && j >= 0 && j < ny) bins[j * nx + i].push(res(p)); // 평면에서 벗어난 만큼만 모음 → 칸 안에서 점이 한쪽에 몰려도 기울기 때문에 높이가 틀어지지 않음
  }
  const plane = k => pl.a + pl.b * (x0 + (k % nx) * dx) + pl.c * (y0 + Math.floor(k / nx) * dx);
  let h = bins.map((b, k) => (b.length >= 2 ? plane(k) + med(b) : NaN));
  // 띠 가운데(|x| ≤ 1m)에서 채워진 칸 비율 = 공이 지나갈 길을 얼마나 봤나
  let core = 0, coreN = 0, filled = 0;
  for (let j = 0; j < ny; j++) for (let i = 0; i < nx; i++) {
    const x = x0 + i * dx, y = y0 + j * dx, ok = Number.isFinite(h[j * nx + i]);
    if (ok) filled++;
    if (Math.abs(x) <= 1 && y >= 0 && y <= D) { coreN++; if (ok) core++; }
  }
  const coverage = coreN ? core / coreN : 0;
  const planeOnly = kind === 'plane' || coverage < 0.2 || filled < 12;
  if (planeOnly) h = h.map((_, k) => pl.a + pl.b * (x0 + (k % nx) * dx) + pl.c * (y0 + Math.floor(k / nx) * dx));
  else {
    // 빈칸 채우기: 이웃 평균을 여러 번 (평면 값에서 시작)
    const empty = h.map(v => !Number.isFinite(v));
    for (let k = 0; k < h.length; k++) if (empty[k]) h[k] = pl.a + pl.b * (x0 + (k % nx) * dx) + pl.c * (y0 + Math.floor(k / nx) * dx);
    for (let it = 0; it < 30; it++) for (let j = 0; j < ny; j++) for (let i = 0; i < nx; i++) {
      const k = j * nx + i; if (!empty[k]) continue;
      let s = 0, c = 0;
      for (const [di, dj] of [[1, 0], [-1, 0], [0, 1], [0, -1]]) { const a = i + di, b = j + dj; if (a >= 0 && a < nx && b >= 0 && b < ny) { s += h[b * nx + a]; c++; } }
      h[k] = s / c;
    }
    // 3×3 부드럽게 한 번 (잔디·센서 잡음)
    const sm = h.slice();
    for (let j = 0; j < ny; j++) for (let i = 0; i < nx; i++) {
      let s = 0, c = 0; // 평면을 뺀 값끼리 평균 (가장자리에서도 기울기가 안 눌림)
      for (let dj = -1; dj <= 1; dj++) for (let di = -1; di <= 1; di++) { const a = i + di, b = j + dj, q = (di ? 1 : 2) * (dj ? 1 : 2); if (a >= 0 && a < nx && b >= 0 && b < ny) { s += q * (h[b * nx + a] - plane(b * nx + a)); c += q; } }
      sm[j * nx + i] = plane(j * nx + i) + s / c;
    }
    h = sm;
  }
  // 믿을 만한 정도: 센서 종류 · 길 덮은 비율 · 잡음
  const base = { lidar: 0.9, depth: 0.75, plane: 0.55 }[kind] ?? 0.5;
  const conf = Math.max(0.3, Math.min(0.92, base * (planeOnly ? 0.85 : 0.6 + 0.4 * coverage) - Math.max(0, noise - 0.01) * 4));
  const r4 = v => Math.round(v * 10000) / 10000;
  return {
    brg: Number.isFinite(raw.brg) ? raw.brg : null, err: raw.err > 0 ? raw.err : null, // 공→홀 진북 방위(°) · 거리 예상 오차(m)
    rawD: Math.round(D / scale * 1000) / 1000, // 줄자로 맞추기 전 값
    kind, D: Math.round(D * 1000) / 1000, dh: Math.round(L.dh * 1000) / 1000, conf: Math.round(conf * 100) / 100,
    coverage: Math.round(coverage * 100) / 100, noise: Math.round(noise * 1000) / 1000, nPts: keep.length - 12, planeOnly,
    slope: { along: pl.c, cross: pl.b }, // 평균 기울기 (홀 쪽 +: 오르막, 오른쪽 +: 오른쪽이 높음)
    grid: { x0, y0, dx, nx, ny, h: h.map(r4) },
  };
}

// ---------- 🛰️ 그린 전체 측량 (골프장 직원용) ----------
//  재기 화면에서 그린 앞 끝(A) · 뒤 끝(B)을 찍고 그린 전체를 걸으며 비춤 → 점들
//  A·B를 이 홀의 그린 앞·뒤 좌표(관리자 지정)에 맞춰 놓아 위도·경도 기준으로 바꾸고,
//  관리자 그린맵과 같은 격자 { origin = 그린 중앙, grid: x 동쪽 · y 북쪽 (m) } 로 만듦
export async function surveyWithDepth() {
  const p = plugin(); if (!p) throw new Error('이 휴대폰에서는 깊이 카메라를 쓸 수 없어요');
  const raw = await p.measure({ scan: true, survey: true });
  if (!raw || raw.cancelled || !raw.ok) return { cancelled: true, error: raw?.error };
  return raw;
}
const EARTH_R = 6371008.8, rad = d => d * Math.PI / 180;
const enu = (o, p) => ({ x: rad(p.lon - o.lon) * Math.cos(rad(o.lat)) * EARTH_R, y: rad(p.lat - o.lat) * EARTH_R });

export function processSurvey(raw, hole, { dx = 0.25, date = new Date() } = {}) {
  if (!hole?.front || !hole?.back || !hole?.green) throw new Error('이 홀의 그린 앞·뒤·가운데 위치가 있어야 측량을 지도에 맞출 수 있어요');
  const L = toLocalFrame(raw.ball, raw.hole); // A = 앞 끝, +y = 뒤 끝 쪽
  const A = enu(hole.green, hole.front), B = enu(hole.green, hole.back);
  const gD = Math.hypot(B.x - A.x, B.y - A.y) || 1, f = [(B.x - A.x) / gD, (B.y - A.y) / gD], r = [f[1], -f[0]]; // 동·북 좌표의 앞/오른쪽
  // 점 → 동·북 (A 기준 위치 + 회전), 높이는 A 기준
  const P = [], pts = raw.points || [];
  for (let i = 0; i + 2 < pts.length; i += 3) {
    const q = L.map(pts[i], pts[i + 1], pts[i + 2]);
    if (Math.abs(q.h) > 2.5) continue; // 사람·깃대·나무
    P.push({ x: A.x + q.x * r[0] + q.y * f[0], y: A.y + q.x * r[1] + q.y * f[1], h: q.h });
  }
  if (P.length < 200) throw new Error('점이 너무 적어요. 그린을 더 천천히, 가까이(1~3m) 비춰 주세요');
  // 범위: 점의 1~99% (튀는 점 제외), 최대 50m
  const qs = (a, q) => { const s = a.slice().sort((x, y) => x - y); return s[Math.floor((s.length - 1) * q)]; };
  const xs = P.map(p => p.x), ys = P.map(p => p.y);
  let x0 = Math.floor(qs(xs, 0.01) / dx) * dx, x1 = Math.ceil(qs(xs, 0.99) / dx) * dx, y0 = Math.floor(qs(ys, 0.01) / dx) * dx, y1 = Math.ceil(qs(ys, 0.99) / dx) * dx;
  if (x1 - x0 > 50) { const c = (x0 + x1) / 2; x0 = c - 25; x1 = c + 25; }
  if (y1 - y0 > 50) { const c = (y0 + y1) / 2; y0 = c - 25; y1 = c + 25; }
  const nx = Math.round((x1 - x0) / dx) + 1, ny = Math.round((y1 - y0) / dx) + 1;
  const bins = Array.from({ length: nx * ny }, () => []);
  for (const p of P) { const i = Math.round((p.x - x0) / dx), j = Math.round((p.y - y0) / dx); if (i >= 0 && i < nx && j >= 0 && j < ny) bins[j * nx + i].push(p.h); }
  let h = bins.map(b => (b.length >= 3 ? med(b) : NaN));
  // 이웃 5×5 가운데 값에서 8cm 넘게 벗어난 칸 버림 (발·가방·공)
  const h0 = h.slice();
  for (let j = 0; j < ny; j++) for (let i = 0; i < nx; i++) {
    const k = j * nx + i; if (!Number.isFinite(h0[k])) continue;
    const nb = []; for (let dj = -2; dj <= 2; dj++) for (let di = -2; di <= 2; di++) { const a = i + di, b = j + dj; if (a >= 0 && a < nx && b >= 0 && b < ny && Number.isFinite(h0[b * nx + a])) nb.push(h0[b * nx + a]); }
    if (nb.length >= 6 && Math.abs(h0[k] - med(nb)) > 0.08) h[k] = NaN;
  }
  const known = h.map(Number.isFinite), coverage = known.filter(Boolean).length / h.length;
  // 빈칸: 가까운 값으로 채움 (반복 확산) → 3×3 부드럽게
  const base = med(h.filter(Number.isFinite));
  h = h.map(v => (Number.isFinite(v) ? v : base));
  for (let it = 0; it < 60; it++) for (let j = 0; j < ny; j++) for (let i = 0; i < nx; i++) {
    const k = j * nx + i; if (known[k]) continue;
    let s = 0, c = 0; for (const [di, dj] of [[1, 0], [-1, 0], [0, 1], [0, -1]]) { const a = i + di, b = j + dj; if (a >= 0 && a < nx && b >= 0 && b < ny) { s += h[b * nx + a]; c++; } }
    h[k] = s / c;
  }
  const sm = h.slice();
  for (let j = 0; j < ny; j++) for (let i = 0; i < nx; i++) { let s = 0, c = 0; for (let dj = -1; dj <= 1; dj++) for (let di = -1; di <= 1; di++) { const a = i + di, b = j + dj; if (a >= 0 && a < nx && b >= 0 && b < ny) { s += h[b * nx + a]; c++; } } sm[j * nx + i] = s / c; }
  // 높이 기준 = 그린 가운데 0
  const ci = Math.round((0 - x0) / dx), cj = Math.round((0 - y0) / dx), z0 = ci >= 0 && ci < nx && cj >= 0 && cj < ny ? sm[cj * nx + ci] : base;
  const d = date, day = `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
  return {
    greenGrid: {
      origin: { lat: hole.green.lat, lon: hole.green.lon },
      grid: { x0: Math.round(x0 * 1000) / 1000, y0: Math.round(y0 * 1000) / 1000, dx, nx, ny, h: sm.map(v => Math.round((v - z0) * 10000) / 10000) },
      source: `${KIND_WORD[raw.kind] || '카메라'} 측량 ${day}`, by: 'user', surveyedAt: d.toISOString(), coverage: Math.round(coverage * 100) / 100,
    },
    coverage, nPts: P.length, arLen: Math.round(L.D * 10) / 10, mapLen: Math.round(gD * 10) / 10,
    warn: Math.abs(L.D - gD) > Math.max(3, gD * 0.2) ? `찍은 앞·뒤 거리(${L.D.toFixed(1)}m)가 지도(${gD.toFixed(1)}m)와 많이 달라요. 그린 앞·뒤 끝을 정확히 찍었는지 확인하세요` : null,
  };
}

// ---------- 🔴 실시간 AR 선 (깊이 카메라 화면이 열린 채로) ----------
//  measure({ live:true }) → 잰 결과는 'scan' 이벤트로 → onScan(처리 결과)이 돌려준 선을 overlay로 보냄
//  선은 실제 측정한 표면 높이 위에 놓이고, 화면에서는 깊이 영상과 비교해 사물(발·깃대·가방) 뒤면 숨김
let liveHandle = null;
export async function liveDepth({ mode = 'green', onScan, wind = null }) {
  const p = plugin(); if (!p) throw new Error('이 휴대폰에서는 깊이 카메라를 쓸 수 없어요');
  await liveHandle?.remove?.();
  liveHandle = await p.addListener('scan', async raw => {
    try { const r = processScan(raw, { scale: wind?.scale || 1 }); const ov = await onScan(r, raw); if (ov) await p.overlay(ov); } catch (e) { console.warn('live', e); }
  });
  try { return await p.measure({ scan: true, live: true, mode, ...(wind || {}) }); }
  finally { await liveHandle?.remove?.(); liveHandle = null; }
}
export async function sendOverlay(ov) { try { await plugin()?.overlay(ov); } catch {} }

// 그린 AR 선: 실제 표면의 등고선(2cm)·능선·골 · 높이 지도 격자(1m) · 경사 화살표(1m마다, 내리막 쪽) · 퍼팅 길 · 조준점 · 홀·공 · 홀 둘레 1m 거리 원
//  좌표 = 공 기준 (x 오른쪽 · y 홀 쪽 · z 위, m) — processScan 격자와 같은 좌표
export function greenOverlay(scan, result = null, { info = '' } = {}) {
  const g = scan.grid, H = (x, y) => { const i = Math.round((x - g.x0) / g.dx), j = Math.round((y - g.y0) / g.dx); return g.h[Math.max(0, Math.min(g.ny - 1, j)) * g.nx + Math.max(0, Math.min(g.nx - 1, i))] ?? 0; };
  const lines = [], labels = [], up = 0.006; // 땅 위로 6mm (선이 땅에 묻히지 않게)
  const W = Math.min(-g.x0, 2.5), y0 = Math.max(g.y0, -0.8), y1 = Math.min(g.y0 + (g.ny - 1) * g.dx, scan.D + 1.2);
  const seg = pts => pts.flatMap(([x, y]) => [x, y, H(x, y) + up]);
  // 🗺️ 잰 표면의 굴곡: 등고선(낮음 파랑 → 높음 주황, 10cm마다 굵게) · 능선(노랑)·골(진한 파랑)
  //  t: true = 지형 선 → 네이티브는 가까운 곳에서 이 선 대신 지금 보이는 실제 표면을 감싸는 선을 그림
  const surf = gridSurface(g), back = 1, fr = lineFrame({ x: 0, y: 0 }, { x: 0, y: scan.D }, back), box = p => p.x >= -W && p.x <= W && p.y >= y0 && p.y <= y1, flat = pts => pts.flatMap(q => [q.x, q.y - back, surf.height(q.x, q.y - back) + up]);
  const topo = contours(surf, fr, box, { rMax: y1 + back + W, halfW: W }), sp = Math.max(0.01, topo.hi - topo.lo);
  for (const L of topo.lines) { const t = (L.level - topo.lo) / sp, q = t < 0.5 ? t * 2 : t * 2 - 1, c = t < 0.5 ? [88 + 167 * q, 180 + 75 * q, 255] : [255, 255 - 96 * q, 255 - 188 * q]; for (const pts of joinSegs(L.segs)) if (pts.length > 2) lines.push({ p: flat(pts), c: [...c.map(Math.round), 0.95], w: L.major ? 2.8 : 1.7, t: true }); }
  for (const r of ridgeLines(surf, fr, box, { rMax: y1 + back, half: W, h0: 0 })) {
    const on = r.kind === 'ridge', m = r.pts[r.pts.length >> 1]; lines.push({ p: flat(r.pts), c: on ? [255, 224, 102, 0.25] : [47, 107, 255, 0.25], w: 10, t: true }, { p: flat(r.pts), c: on ? [255, 224, 102, 1] : [47, 107, 255, 1], w: 2.2, t: true }); // 부드러운 띠 + 가는 심
    labels.push({ p: [m.x, m.y - back, surf.height(m.x, m.y - back) + 0.04], t: on ? '능선' : '골', c: on ? [138, 106, 0, 0.9] : [31, 95, 159, 0.9] });
  }
  // 지형선: 0.5m마다 표면을 덮음 (평평한 그린에도 늘 깔림) · 1m는 진하게
  const mesh = v => (Math.abs(v - Math.round(v)) < 0.01 ? { c: [237, 255, 220, 0.8], w: 1.6 } : { c: [237, 255, 220, 0.5], w: 1.1 });
  for (let x = -Math.floor(W * 2) / 2; x <= W + 1e-6; x += 0.5) { const pts = []; for (let y = y0; y <= y1 + 1e-6; y += 0.1) pts.push([x, y]); lines.push({ p: seg(pts), ...mesh(x), t: true }); }
  for (let y = Math.ceil(y0 * 2) / 2; y <= y1 + 1e-6; y += 0.5) { const pts = []; for (let x = -W; x <= W + 1e-6; x += 0.1) pts.push([x, y]); lines.push({ p: seg(pts), ...mesh(y), t: true }); }
  // 경사 화살표: 1m마다 내리막 쪽으로, 길이 ∝ 경사 (2% = 25cm)
  for (let x = -Math.floor(W); x <= Math.floor(W); x += 1) for (let y = Math.ceil(y0); y <= y1; y += 1) {
    const gx = (H(x + 0.25, y) - H(x - 0.25, y)) / 0.5, gy = (H(x, y + 0.25) - H(x, y - 0.25)) / 0.5, m = Math.hypot(gx, gy);
    if (m < 0.004) continue;
    const L = Math.min(0.45, m * 12.5), ux = -gx / m, uy = -gy / m, ex = x + ux * L, ey = y + uy * L;
    lines.push({ p: seg([[x, y], [ex, ey]]), c: [143, 211, 255, 0.95], w: 2.4 });
    lines.push({ p: seg([[ex - ux * 0.07 + uy * 0.05, ey - uy * 0.07 - ux * 0.05], [ex, ey], [ex - ux * 0.07 - uy * 0.05, ey - uy * 0.07 + ux * 0.05]]), c: [143, 211, 255, 0.95], w: 2.4 });
  }
  // 홀 둘레 1·2m 원 (붙이기 목표) · 홀(컵 지름 10.8cm) · 공
  const circ = (cx, cy, r, n = 48) => Array.from({ length: n + 1 }, (_, i) => [cx + r * Math.cos(i / n * 2 * Math.PI), cy + r * Math.sin(i / n * 2 * Math.PI)]);
  for (const r of [1, 2]) lines.push({ p: seg(circ(0, scan.D, r)), c: [255, 226, 122, 0.6], w: 1.4, dash: true });
  lines.push({ p: seg(circ(0, scan.D, 0.054, 24)), c: [255, 255, 255, 1], w: 3 });
  lines.push({ p: seg(circ(0, 0, 0.03, 16)), c: [255, 255, 255, 1], w: 2.5 });
  // 🎯 치는 가이드: 출발 방향 화살표 · 공→조준점 점선 · 공이 구를 길 · 구간 속도
  const path = (result?.path || []).map(q => (Array.isArray(q) ? { x: q[0], y: q[1] } : q)), vs = result?.vs;
  if (path.length > 1) {
    lines.push({ p: path.flatMap(q => [q.x, q.y, H(q.x, q.y) + up * 2]), c: [77, 255, 115, 0.22], w: 11 }, { p: path.flatMap(q => [q.x, q.y, H(q.x, q.y) + up * 2]), c: [77, 255, 115, 1], w: 4 });
    const a = result.aimPoint;
    if (a) {
      const L = Math.hypot(a.x, a.y) || 1, ux = a.x / L, uy = a.y / L, n = Math.max(2, Math.round(L / 0.1)), e = Math.min(0.7, L * 0.4), at = (s, o = 0) => [ux * s - uy * o, uy * s + ux * o];
      lines.push({ p: seg(Array.from({ length: n + 1 }, (_, i) => at(L * i / n))), c: [255, 226, 122, 0.95], w: 1.8, dash: true });
      lines.push({ p: seg([at(0.05), at(e / 2), at(e)]), c: [255, 255, 255, 1], w: 3.2 }, { p: seg([at(e - 0.08, 0.05), at(e), at(e - 0.08, -0.05)]), c: [255, 255, 255, 1], w: 3.2 });
      lines.push({ p: seg(circ(a.x, a.y, 0.06, 20)), c: [255, 226, 122, 1], w: 2.5 }); labels.push({ p: [a.x, a.y, H(a.x, a.y) + 0.08], t: `🎯 여기로 (${Math.abs(result.aimOffset * 100 || 0).toFixed(0)}cm · ${Math.abs(result.aimCups ?? 0).toFixed(1)}컵)`, c: [160, 120, 0, 0.92] });
    }
    if (vs?.length === path.length) {
      const total = path.reduce((s, q, i) => (i ? s + Math.hypot(q.x - path[i - 1].x, q.y - path[i - 1].y) : 0), 0); let s = 0, nx = 0;
      for (let i = 1; i < path.length; i++) { // 1/3 · 2/3 지점의 공 속도
        s += Math.hypot(path[i].x - path[i - 1].x, path[i].y - path[i - 1].y); if (nx > 1 || s < total * (nx + 1) / 3) continue; nx++;
        const q = path[i]; lines.push({ p: seg(circ(q.x, q.y, 0.03, 12)), c: [255, 255, 255, 1], w: 2 }); labels.push({ p: [q.x, q.y, H(q.x, q.y) + 0.03], t: `${vs[i].toFixed(2)}m/s`, c: [20, 80, 45, 0.85] });
      }
      labels.push({ p: [0, 0, H(0, 0) + 0.05], t: `출발 ${result.v0.toFixed(2)}m/s · ${Math.abs(result.theta) < 0.0009 ? '정면' : `${result.theta > 0 ? '왼쪽' : '오른쪽'} ${Math.abs(result.theta * 180 / Math.PI).toFixed(1)}°`}`, c: [20, 80, 45, 0.95] });
    }
  }
  labels.push({ p: [0, scan.D, H(0, scan.D) + 0.12], t: `⛳ ${scan.D.toFixed(2)}m · ${scan.dh >= 0 ? '⬆' : '⬇'}${Math.abs(scan.dh * 100).toFixed(1)}cm`, c: [31, 95, 63, 0.95] });
  return { info, lines, labels };
}

// 라이 AR 선: 공 둘레 0.5m 격자(측정한 땅) + 칠 방향 줄 + 경사 숫자
export function lieOverlay(scan, { info = '' } = {}) {
  const g = scan.grid, H = (x, y) => { const i = Math.round((x - g.x0) / g.dx), j = Math.round((y - g.y0) / g.dx); return g.h[Math.max(0, Math.min(g.ny - 1, j)) * g.nx + Math.max(0, Math.min(g.nx - 1, i))] ?? 0; };
  const lines = [], seg = pts => pts.flatMap(([x, y]) => [x, y, H(x, y) + 0.005]);
  for (let x = -1; x <= 1.001; x += 0.5) { const pts = []; for (let y = -1; y <= 1.5; y += 0.1) pts.push([x, y]); lines.push({ p: seg(pts), c: [255, 255, 255, 0.5], w: 1.2 }); }
  for (let y = -1; y <= 1.501; y += 0.5) { const pts = []; for (let x = -1; x <= 1; x += 0.1) pts.push([x, y]); lines.push({ p: seg(pts), c: [255, 255, 255, 0.5], w: 1.2 }); }
  lines.push({ p: seg([[0, 0], [0, Math.min(scan.D, 3)]]), c: [255, 226, 122, 1], w: 3.5 });
  const along = Math.atan(scan.slope.along) * 180 / Math.PI, cross = Math.atan(scan.slope.cross) * 180 / Math.PI;
  return { info, lines, labels: [{ p: [0, 0, H(0, 0) + 0.15], t: `${along >= 0 ? '⬆ 오르막' : '⬇ 내리막'} ${Math.abs(along).toFixed(1)}° · 좌우 ${Math.abs(cross).toFixed(1)}°`, c: [0, 0, 0, 0.8] }] };
}
