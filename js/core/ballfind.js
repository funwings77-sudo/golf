// ⚪ 땅 위의 골프공 찾기 (사진 한 장 → 후보) · 화면 코드 없음 → PC에서 테스트 가능
//  1) 훑기: 그 자리에서 공이 보여야 할 크기(거리로 계산)로 가운데와 둘레 8곳의 색·밝기 차이를 봄 (적분 영상 → 크기와 상관없이 빠름)
//     둘레의 대부분과 달라야 함 → 흰 선·막대는 탈락. 밝기만이 아니라 색도 보므로 흰·노랑·주황·분홍 공 모두
//  2) 다듬기: 가운데에서 32방향으로 공과 풀의 경계를 1px 아래까지 찾고 원을 맞춤 (풀에 가린 쪽·그림자 쪽은 저절로 뺌)
//     동그랗지 않거나(나뭇잎) 크기가 안 맞으면(꽃·종이) 버림
export const BALL_R = 0.02135;
const DIR = Array.from({ length: 32 }, (_, i) => [Math.cos(i * Math.PI / 16), Math.sin(i * Math.PI / 16)]);
const DIR12 = Array.from({ length: 12 }, (_, i) => [Math.cos(i * Math.PI / 6), Math.sin(i * Math.PI / 6)]);
const N8 = Array.from({ length: 8 }, (_, i) => [Math.cos(i * Math.PI / 4), Math.sin(i * Math.PI / 4)]);

export class BallFinder {
  // d: RGBA · expR(x, y): 그 자리에 공이 있으면 보일 반지름(px), 0 = 볼 필요 없음(하늘·너무 멂)
  find(d, W, H, expR, { max = 6, minQ = 0.5 } = {}) {
    const w1 = W + 1, n = w1 * (H + 1);
    if (this.n !== n) { this.n = n; this.I = [0, 1, 2].map(() => new Int32Array(n)); }
    const [A, B, C] = this.I;
    // 적분 영상 3장: 밝기 · 파랑−초록 · 빨강−초록
    for (let y = 0, k = 0; y < H; y++) {
      let a = 0, b = 0, c = 0, o = (y + 1) * w1 + 1;
      for (let x = 0; x < W; x++, k += 4, o++) { const r = d[k], g = d[k + 1], u = d[k + 2]; a += (r * 77 + g * 150 + u * 29) >> 8; b += u - g; c += r - g; A[o] = A[o - w1] + a; B[o] = B[o - w1] + b; C[o] = C[o - w1] + c; }
    }
    const cand = [];
    for (let y = 2; y < H - 2;) {
      const rm = Math.max(expR(W * 0.1, y), expR(W / 2, y), expR(W * 0.9, y)); if (!(rm >= 1.2)) { y += 4; continue; }
      const st = Math.max(1, Math.floor(rm * 0.6)), off = new Int32Array(8); // 같은 줄 16px 묶음은 공 크기가 같다고 봄
      for (let xb = 2; xb < W - 2; xb += 16) {
        const r = expR(Math.min(W - 1, xb + 8), y); if (!(r >= 1.2)) continue;
        const h = Math.max(1, Math.round(r * 1.1)), q = h >> 1, S = h * h, R = Math.max(r * 2, h + 1), dn = h * w1, mg = Math.ceil(R) + h;
        if (y < mg || y + mg > H) continue;
        for (let i = 0; i < 8; i++) off[i] = Math.round(N8[i][1] * R) * w1 + Math.round(N8[i][0] * R);
        const T = 484 * S * S; // (문턱 22 × 넓이)²
        for (let x = xb + (st - (xb - 2) % st) % st; x < xb + 16; x += st) {
          if (x < mg || x + mg > W) continue;
          const o = (y - q) * w1 + x - q, a = A[o + dn + h] - A[o + h] - A[o + dn] + A[o]; if (a < 70 * S) continue;
          const b = B[o + dn + h] - B[o + h] - B[o + dn] + B[o], c = C[o + dn + h] - C[o + h] - C[o + dn] + C[o];
          let bad = 0, m3 = 1e18, sum = 0;
          for (let i = 0; i < 8; i++) {
            const k = o + off[i]; let da = a - (A[k + dn + h] - A[k + h] - A[k + dn] + A[k]); const db = b - (B[k + dn + h] - B[k + h] - B[k + dn] + B[k]), dc = c - (C[k + dn + h] - C[k + h] - C[k + dn] + C[k]);
            let v = 0; if (da > -25 * S) { if (da < 0) da = 0; v = da * da * 0.6 + (db * db + dc * dc) * 0.3; }
            if (v < T) { if (++bad > 2) break; } else { if (v < m3) m3 = v; sum += Math.sqrt(v); }
          }
          if (bad <= 2) cand.push({ x, y, r, s: (Math.sqrt(m3) + sum / 8) / S }); // 두 방향까지는 잎·다른 공에 막혀도 됨
        }
      }
      y += st;
    }
    cand.sort((p, q) => q.s - p.s);
    const keep = [];
    for (const c of cand) { if (keep.length >= 40) break; if (keep.every(k => Math.hypot(k.x - c.x, k.y - c.y) > Math.max(2, c.r * 1.2))) keep.push(c); }
    const out = [];
    for (const c of keep) { const f = this.fit(d, W, H, c.x, c.y, c.r, expR); if (f && f.q >= minQ && out.every(k => Math.hypot(k.x - f.x, k.y - f.y) > f.r)) out.push(f); }
    return out.sort((p, q) => q.q - p.q).slice(0, max);
  }

  // 공 크기를 아니까: 둘레를 '공다움' 그림(1 = 공, 0 = 풀)으로 바꾼 뒤, 그 크기의 원이 가장 잘 맞는 자리를 찾고 → 경계로 다듬음
  fit(d, W, H, x, y, r0, expR) {
    const m = Math.ceil(r0 * 3.6) + 3, x0 = Math.round(x) - m, y0 = Math.round(y) - m, n = 2 * m + 1;
    if (x0 < 0 || y0 < 0 || x0 + n > W || y0 + n > H) return null;
    // 색 비율은 그늘져도 그대로 → 공 아래쪽 그늘·그림자를 공과 풀로 제대로 나눔
    const N = n * n; if (!this.F || this.F[0].length < N) { this.F = [0, 1, 2].map(() => new Float32Array(N)); this.M = new Float32Array(N); }
    const [L, A, B] = this.F, M = this.M;
    for (let v = 0, o = 0; v < n; v++) for (let u = 0, k = ((y0 + v) * W + x0) * 4; u < n; u++, k += 4, o++) { const r = d[k], g = d[k + 1], b = d[k + 2], t = r + g + b + 24; L[o] = t / 3; A[o] = 300 * (b - g) / t; B[o] = 300 * (r - g) / t; }
    const cx0 = x - x0, cy0 = y - y0, out = [], inn = [];
    for (let v = 0, o = 0; v < n; v++) for (let u = 0; u < n; u++, o++) { const q = Math.hypot(u - cx0, v - cy0) / r0; if (q > 2.1 && q < 3.4) out.push(o); else if (q < Math.max(0.6, 0.8 / r0)) inn.push(o); }
    if (out.length < 12 || !inn.length) return null;
    const stat = a => { const f = [L, A, B].map(F => { let s = 0, q = 0; for (const o of a) { s += F[o]; q += F[o] * F[o]; } s /= a.length; return [s, Math.max(0, q / a.length - s * s)]; }); return { m: f.map(z => z[0]), v: f.map(z => z[1]) }; };
    let O = stat(out); const far = o => (Math.max(0, L[o] - O.m[0]) ** 2) / (O.v[0] + 60) + (A[o] - O.m[1]) ** 2 / (O.v[1] + 30) + (B[o] - O.m[2]) ** 2 / (O.v[2] + 30);
    { const c = out.map(o => [far(o), o]).sort((a, b) => a[0] - b[0]).slice(0, Math.ceil(out.length * 0.8)).map(z => z[1]); O = stat(c); } // 둘레에 섞인 잎·다른 흰 것은 뺌
    const I = stat(inn.map(o => [far(o), o]).sort((a, b) => b[0] - a[0]).slice(0, Math.max(1, Math.ceil(inn.length * 0.6))).map(z => z[1]));
    const dm = [0, 1, 2].map(c => I.m[c] - O.m[c]), w = dm.map((v, c) => v / (I.v[c] + O.v[c] + (c ? 30 : 500))); const nrm = w[0] * dm[0] + w[1] * dm[1] + w[2] * dm[2]; if (!(nrm > 0.9)) return null;
    for (let o = 0; o < N; o++) { const v = (w[0] * (L[o] - O.m[0]) + w[1] * (A[o] - O.m[1]) + w[2] * (B[o] - O.m[2])) / nrm; M[o] = v < -0.3 ? -0.3 : v > 1.2 ? 1.2 : v; }
    const at = (X, Y) => { const i = Math.floor(X), j = Math.floor(Y); if (i < 0 || j < 0 || i >= n - 1 || j >= n - 1) return 0; const u = X - i, v = Y - j, k = j * n + i; return (M[k] * (1 - u) + M[k + 1] * u) * (1 - v) + (M[k + n] * (1 - u) + M[k + n + 1] * u) * v; };
    // 원 대입: 둘레 안쪽은 공, 바깥쪽은 풀인 방향이 많을수록 높음
    const sc = (X, Y, r, D = DIR) => { const q = Math.max(0.7, r * 0.2); let s = 0; for (const [a, b] of D) s += Math.max(-0.2, Math.min(1, at(X + a * (r - q), Y + b * (r - q)) - at(X + a * (r + q), Y + b * (r + q)))); return s / D.length + 0.25 * at(X, Y - r * 0.35) - 0.25 * Math.abs(Math.log(r / r0)); };
    let best = -9, bx = cx0, by = cy0, br = r0; const st = Math.max(0.5, r0 * 0.3);
    for (let j = -3; j <= 4; j++) for (let i = -3; i <= 3; i++) for (const k of [0.88, 1.12]) { const v = sc(cx0 + i * st, cy0 + j * st, r0 * k, DIR12); if (v > best) { best = v; bx = cx0 + i * st; by = cy0 + j * st; br = r0 * k; } }
    if (best < 0.35) return null; best = sc(bx, by, br); // 원 비슷한 것도 아니면 여기서 끝
    for (let h = st / 2; h > 0.2; h /= 2) for (let go = 1; go;) { go = 0; for (const [a, b, c] of [[h, 0, 0], [-h, 0, 0], [0, h, 0], [0, -h, 0], [0, 0, h], [0, 0, -h]]) { const v = sc(bx + a, by + b, br + c); if (v > best + 1e-4 && br + c > r0 * 0.5) { best = v; bx += a; by += b; br += c; go = 1; } } }
    // 경계: 맞춘 원 가까이에서 0.5를 지나는 곳
    let f = null;
    for (let pass = 0; pass < 2; pass++) {
      const e = []; for (const [a, b] of DIR) { let hit = NaN, bd = 9, lo = Math.max(0.3, br * 0.6), s0 = at(bx + a * lo, by + b * lo); const q = Math.max(0.3, br / 12); for (let s = lo + q; s <= br * 1.45 + 0.6; s += q) { const v = at(bx + a * s, by + b * s); if (s0 >= 0.5 && v < 0.5) { const t = s - q * (0.5 - v) / (s0 - v); if (Math.abs(t - br) < bd) { bd = Math.abs(t - br); hit = t; } } s0 = v; } if (hit === hit) e.push([bx + a * hit, by + b * hit]); }
      if (e.length < 10) return null; const c = circle(e, br); if (!c || Math.hypot(c.x - bx, c.y - by) > r0 * 0.7 || c.r < r0 * 0.45 || c.r > r0 * 1.9) return null; f = c; bx = c.x; by = c.y; br = c.r;
    }
    const X = bx + x0, Y = by + y0, want = expR(X, Y) || r0, ratio = br / want, size = Math.exp(-0.5 * (Math.log(ratio) / (0.16 + 0.35 / want)) ** 2);
    let fill = 0; for (const [a, b] of DIR) for (const k of [0.3, 0.65]) fill += Math.min(1, Math.max(0, at(bx + a * br * k, by + b * br * k))) / 64;
    let leak = 0; for (const [a, b] of DIR) if (at(bx + a * (br * 1.35 + 0.8), by + b * (br * 1.35 + 0.8)) > 0.45) leak += 1 / 32; // 원 밖까지 이어짐 = 잎·종이·줄
    const con = Math.hypot(...dm) / 1.2, q = (1 - Math.exp(-((f.ok / 0.55) ** 3))) * (0.15 + 0.85 * size) * Math.min(1, fill / 0.8) * Math.min(1, con / 45) * Math.exp(-((leak / 0.16) ** 2));
    const t = I.m[0] / 100, color = colorOf([2 * I.m[2] - I.m[1], -I.m[1] - I.m[2], 2 * I.m[1] - I.m[2]].map(v => t * (100 + v / 3)));
    const round = Math.exp(-((Math.max(0, f.rms - 0.12) / (br * 0.07 + 0.06)) ** 2)), hue = color === 'leaf' ? 0.25 : color === 'other' ? 0.45 : color !== 'white' && want < 4 ? 0.45 : 1; // 동그란 정도 · 마른 잎의 갈색 · 멀리 작게 보이는 색깔 공은 잎과 구별이 안 됨 → 다가가야 확정
    return { x: X, y: Y, r: br, q: q * round * hue, ratio, ok: f.ok, fill, leak, con, rms: f.rms, want, color };
  }
}

export function colorOf([r, g, b]) {
  const mx = Math.max(r, g, b), sat = (mx - Math.min(r, g, b)) / (mx || 1);
  if (sat < 0.24) return 'white';
  if (b < g && g > r * 0.9) return g > r * 1.18 ? 'other' : 'yellow';
  if (r > g && b < g && g > r * 0.62) return 'leaf';
  if (r > g && b <= g * 1.05) return 'orange';
  return r > g ? 'pink' : 'other';
}

// 튀는 점을 무시하는 원 맞추기 · ok = 원 위에 있는 방향의 비율
function circle(p, r0) {
  let x = 0, y = 0, r = r0; const med = a => { const s = [...a].sort((u, v) => u - v); return s[s.length >> 1]; };
  const xs = p.map(q => q[0]), ys = p.map(q => q[1]); x = (Math.min(...xs) + Math.max(...xs)) / 4 + med(xs) / 2; y = (Math.min(...ys) + Math.max(...ys)) / 4 + med(ys) / 2;
  r = med(p.map(q => Math.hypot(q[0] - x, q[1] - y)));
  for (let it = 0; it < 10; it++) {
    const e = p.map(q => Math.hypot(q[0] - x, q[1] - y) - r), k = Math.max(0.5, r * 0.1, (it < 4 ? 3.5 : 2.5) * 1.48 * med(e.map(Math.abs)));
    let a = 0, b = 0, c = 0, h = 0, i = 0, n = 0, g0 = 0, g1 = 0, g2 = 0;
    p.forEach((q, j) => { const u = e[j] / k; if (Math.abs(u) >= 1) return; const w = (1 - u * u) ** 2, D = Math.hypot(q[0] - x, q[1] - y) || 1, cx = (q[0] - x) / D, cy = (q[1] - y) / D; a += w * cx * cx; b += w * cx * cy; c += w * cy * cy; h += w * cx; i += w * cy; n += w; g0 += w * cx * e[j]; g1 += w * cy * e[j]; g2 += w * e[j]; });
    const det = a * (c * n - i * i) - b * (b * n - i * h) + h * (b * i - c * h); if (!(Math.abs(det) > 1e-6)) return null;
    const dx = (g0 * (c * n - i * i) - b * (g1 * n - i * g2) + h * (g1 * i - c * g2)) / det, dy = (a * (g1 * n - g2 * i) - g0 * (b * n - i * h) + h * (b * g2 - g1 * h)) / det, dr = (a * (c * g2 - i * g1) - b * (b * g2 - g1 * h) + g0 * (b * i - c * h)) / det;
    x += dx; y += dy; r += dr; if (!(r > 0.5)) return null; if (Math.abs(dx) + Math.abs(dy) + Math.abs(dr) < 0.005) break;
  }
  const t = Math.max(0.5, r * 0.13); let n = 0, s = 0; for (const q of p) { const e = Math.hypot(q[0] - x, q[1] - y) - r; if (Math.abs(e) < t) { n++; s += e * e; } }
  return { x, y, r, ok: n / 32, rms: Math.sqrt(s / Math.max(1, n)) };
}
