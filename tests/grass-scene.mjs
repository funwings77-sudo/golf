// (테스트용) 풀밭 사진 흉내: 잔디 결 + 낙엽·꽃·흰 선·반짝임 + 공(그늘·로고·그림자·풀에 가림) → 흐림·잡음
import { rng } from '../js/core/geo.js';
export const W = 720, H = 1280, EYE = 1.45, VF = 63;
const f = (H / 2) / Math.tan(VF * Math.PI / 360);
export const cam = pitch => { const p = pitch * Math.PI / 180, sp = Math.sin(p), cp = Math.cos(p); return { f,
  px: (x, y) => { const cz = y * cp + EYE * sp, cy = -y * sp + EYE * cp; return [W / 2 + f * x / cz, H / 2 + f * cy / cz, f * 0.02135 / cz]; },
  expR: (u, v) => { const a = (v - H / 2) / f, den = sp + a * cp; if (den < 0.08) return 0; const t = EYE / den; return f * 0.02135 / t; } }; };
const COL = { white: [238, 240, 236], yellow: [225, 232, 60], orange: [250, 120, 40], pink: [248, 90, 150] };
export function scene({ seed = 1, pitch = 35, ball = null, clutter = 1, light = 1 }) {
  const R = rng(seed), c = cam(pitch), d = new Float32Array(W * H * 3), g = new Float32Array(97 * 97); for (let i = 0; i < g.length; i++) g[i] = R();
  const vn = (x, y) => { const i = Math.floor(x), j = Math.floor(y), u = x - i, v = y - j, q = (a, b) => g[((b % 97 + 97) % 97) * 97 + (a % 97 + 97) % 97]; return (q(i, j) * (1 - u) + q(i + 1, j) * u) * (1 - v) + (q(i, j + 1) * (1 - u) + q(i + 1, j + 1) * u) * v; };
  const scale = y => Math.max(1, c.expR(W / 2, y) || 1);
  const pr = pitch * Math.PI / 180, sp = Math.sin(pr), cp = Math.cos(pr);
  for (let y = 0; y < H; y++) { const A = (y - H / 2) / f, den = sp + A * cp; for (let x = 0; x < W; x++) { const t = EYE / Math.max(.02, den), Y = t * (cp - A * sp), X = t * (x - W / 2) / f, far = Math.min(1, 3 / t), a = vn(X * 2.2, Y * 2.2), b = vn(X * 60 + 31, Y * 28 + 7), e = vn(X * 210 + 11, Y * 70 + 3), q = (.5 + .35 * a + .55 * (b - .5) * far + .55 * (e - .5) * far * far + .25 * (R() - .5)) * light, k = (y * W + x) * 3; d[k] = 105 * q; d[k + 1] = 150 * q; d[k + 2] = 62 * q; } }
  const blob = (cx, cy, rx, ry, t, col, al = 1) => { const m = Math.max(rx, ry) + 2, ct = Math.cos(t), st = Math.sin(t); for (let y = Math.max(0, cy - m | 0); y < Math.min(H, cy + m); y++) for (let x = Math.max(0, cx - m | 0); x < Math.min(W, cx + m); x++) { const X = (x - cx) * ct + (y - cy) * st, Y = -(x - cx) * st + (y - cy) * ct, r = Math.hypot(X / rx, Y / ry), a = Math.max(0, Math.min(1, (1 - r) * Math.min(rx, ry) + .5)) * al; if (a <= 0) continue; const k = (y * W + x) * 3; for (let i = 0; i < 3; i++) d[k + i] = d[k + i] * (1 - a) + col[i] * light * a; } };
  const spot = () => { for (;;) { const X = (R() - .5) * 5, Y = .8 + R() * 7, p = c.px(X, Y); if (p[0] > 5 && p[0] < W - 5 && p[1] > 5 && p[1] < H - 5) return p; } };
  for (let i = 0; i < 26 * clutter; i++) { const [x, y, r] = spot(), k = R(), t = R() * 3.1; if (k < .35) blob(x, y, r * (1 + R()), r * (.35 + .3 * R()), t, [190, 150, 80]); else if (k < .55) blob(x, y, r * (.15 + .25 * R()), r * (.15 + .25 * R()), 0, [245, 245, 240]); else if (k < .7) blob(x, y, r * (1.5 + 2 * R()), r * .2, t, [235, 225, 200]); else if (k < .85) blob(x, y, r * (.3 + R()), r * (.12 + .2 * R()), t, [225, 240, 190]); else blob(x, y, r * (2.5 + R() * 2), r * (1.5 + R()), t, [225, 215, 190]); }
  let truth = null;
  if (ball) { const [x, y, r] = c.px(ball.x, ball.d), col = COL[ball.color || 'white']; truth = { x, y: 0, r }; const cy = y - r * .8; truth.y = cy; blob(x + r * .7, cy + r * .75, r * 1.5, r * .6, .1, [30, 45, 20], .6);
    for (let v = Math.max(0, cy - r - 2 | 0); v < Math.min(H, cy + r + 2); v++) for (let u = Math.max(0, x - r - 2 | 0); u < Math.min(W, x + r + 2); u++) { const X = (u - x) / r, Y = (v - cy) / r, q = Math.hypot(X, Y), a = Math.max(0, Math.min(1, (1 - q) * r + .5)); if (a <= 0) continue; const z = Math.sqrt(Math.max(0, 1 - q * q)), sh = Math.max(.42, .5 + .55 * (-.35 * X - .65 * Y + .6 * z)), logo = Math.hypot(X - .2, Y - .1) < .22 ? .55 : 1, k = (v * W + u) * 3; for (let i = 0; i < 3; i++) d[k + i] = d[k + i] * (1 - a) + Math.min(255, col[i] * sh * light) * logo * a; }
    const hid = ball.hide || 0, nb = Math.round(hid * 26); for (let i = 0; i < nb; i++) { const bx = x + (R() * 2.2 - 1.1) * r, top = cy + r - r * 2 * hid * (.6 + .9 * R()), q = .5 + .6 * R(), lean = (R() - .5) * .5; for (let v = Math.max(0, top | 0); v < Math.min(H, cy + r * 1.3); v++) for (let u = -1; u <= 1; u++) { const X = Math.round(bx + (v - cy) * lean + u * Math.max(.5, r * .09)); if (X < 0 || X >= W) continue; const k = (v * W + X) * 3; d[k] = 105 * q * light; d[k + 1] = 150 * q * light; d[k + 2] = 62 * q * light; } } }
  // 흐림(3x3) + 잡음
  const o = new Uint8ClampedArray(W * H * 4); for (let y = 0; y < H; y++) for (let x = 0; x < W; x++) { const n = R.gauss() * 3.5; for (let i = 0; i < 3; i++) { let s = 0; for (let j = -1; j <= 1; j++) for (let k = -1; k <= 1; k++) s += d[(Math.min(H - 1, Math.max(0, y + j)) * W + Math.min(W - 1, Math.max(0, x + k))) * 3 + i] * (j ? 1 : 2) * (k ? 1 : 2); o[(y * W + x) * 4 + i] = s / 16 + n + R.gauss() * 2; } o[(y * W + x) * 4 + 3] = 255; }
  return { data: o, truth, expR: c.expR };
}
