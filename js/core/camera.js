// 카메라 + 단안 지면 투영 (AR-lite) + 근접 공 탐지(컴퓨터 비전)
//  지면 투영: 카메라 높이 h, 광축의 하향각(피치) p, 세로 화각 → 화면 좌표 ↔ 지면 좌표
import { Sensors } from './sensors.js';
import { BallFinder, BALL_R } from './ballfind.js';
import { unproject, groundHit } from './arproj.js';
import { fuse } from './fusion.js';

export async function openCamera(video) {
  const stream = await navigator.mediaDevices.getUserMedia({ video: { facingMode: { ideal: 'environment' }, width: { ideal: 1280 }, height: { ideal: 720 } }, audio: false });
  video.srcObject = stream; video.setAttribute('playsinline', ''); video.muted = true;
  await video.play();
  return () => stream.getTracks().forEach(t => t.stop());
}

// video(object-fit: cover)의 표시 변환
export function coverTransform(video, el) {
  const vw = video.videoWidth || 1, vh = video.videoHeight || 1, cw = el.clientWidth, ch = el.clientHeight;
  const s = Math.max(cw / vw, ch / vh);
  return { s, ox: (cw - vw * s) / 2, oy: (ch - vh * s) / 2, vw, vh, cw, ch };
}

// 🔍 카메라 화면 확대 (1×~4×): 영상을 가운데 기준으로 키우고, 위에 그리는 선·눌러 재기도 같은 배율로 맞춤
//   zoomed(t, z): coverTransform 결과를 확대 배율만큼 바꿈 → 초점거리(f = focalPx·t.s)와 화면 위치가 함께 맞음
//   attachZoom(target, video, btn): 두 손가락 벌리기·오므리기 + 버튼(1× → 2× → 3× → 1×) · 배율은 기억
export function zoomed(t, z) {
  if (!z || z <= 1.001) return t;
  const cx = t.ox + t.vw * t.s / 2, cy = t.oy + t.vh * t.s / 2;
  return { ...t, s: t.s * z, ox: cx - (cx - t.ox) * z, oy: cy - (cy - t.oy) * z };
}
export function attachZoom(target, video, btn, key = 'pinpoint.camZoom') {
  let z = 1; try { z = Math.min(4, Math.max(1, +localStorage.getItem(key) || 1)); } catch {}
  const apply = (v, keep = true) => {
    z = Math.min(4, Math.max(1, Math.round(v * 10) / 10));
    video.style.transform = z > 1 ? `scale(${z})` : ''; video.style.transformOrigin = 'center center';
    if (btn) { btn.textContent = `${z % 1 ? z.toFixed(1) : z}×`; btn.classList.toggle('on', z > 1); btn.setAttribute('aria-label', `화면 확대 ${z}배 (누르면 바꿔요)`); }
    if (keep) try { localStorage.setItem(key, String(z)); } catch {}
  };
  apply(z, false);
  if (btn) btn.onclick = e => { e.stopPropagation(); apply(z < 1.95 ? 2 : z < 2.95 ? 3 : 1); };
  // 두 손가락: 벌리면 확대 · 오므리면 축소 (한 손가락 누르기는 그대로 '눌러 재기')
  const pts = new Map(); let d0 = 0, z0 = 1, pinched = false;
  const dist = () => { const [a, b] = [...pts.values()]; return Math.hypot(a.x - b.x, a.y - b.y); };
  target.addEventListener('pointerdown', e => { pts.set(e.pointerId, { x: e.clientX, y: e.clientY }); if (pts.size === 2) { d0 = dist(); z0 = z; pinched = true; } });
  target.addEventListener('pointermove', e => { if (!pts.has(e.pointerId)) return; pts.set(e.pointerId, { x: e.clientX, y: e.clientY }); if (pts.size === 2 && d0 > 20) apply(z0 * dist() / d0); });
  const up = e => { pts.delete(e.pointerId); if (!pts.size) setTimeout(() => { pinched = false; }, 50); };
  target.addEventListener('pointerup', up); target.addEventListener('pointercancel', up);
  // 벌리기 직후 손가락을 뗄 때 '눌러 재기'로 잘못 처리되지 않게
  target.addEventListener('click', e => { if (pinched) { e.stopImmediatePropagation(); e.preventDefault(); } }, true);
  return { get z() { return z; }, set: v => apply(v) };
}

// 휴대폰을 세로로 들었을 때 beta=90 이 수평. 아래로 기울이면 beta 감소 → 하향각 = 90 - beta
export function cameraPitchDeg() { return Sensors.beta == null ? null : 90 - Sensors.beta; }

export class GroundProjector {
  constructor({ height = 1.45, vfovDeg = 63, pitchDeg = 20, yawDeg = 0 } = {}) { Object.assign(this, { height, vfovDeg, pitchDeg, yawDeg }); }
  focal(vh) { return (vh / 2) / Math.tan(this.vfovDeg * Math.PI / 360); }
  // 지면점 (x: 오른쪽, y: 앞, z: 내 발 기준 높이) → 비디오 픽셀
  toImage(x, y, vw, vh, z = 0) {
    const f = this.focal(vh), p = this.pitchDeg * Math.PI / 180, yw = this.yawDeg * Math.PI / 180, H = this.height - z;
    const X = x * Math.cos(yw) - y * Math.sin(yw), Y = x * Math.sin(yw) + y * Math.cos(yw); // 요 보정
    const cz = Y * Math.cos(p) + H * Math.sin(p);      // 광축 방향 깊이
    const cy = -Y * Math.sin(p) + H * Math.cos(p);     // 아래쪽(+)
    if (cz <= 0.05) return null;
    return { u: vw / 2 + f * X / cz, v: vh / 2 + f * cy / cz, depth: cz };
  }
  // 비디오 픽셀 → 지면점
  toGround(u, v, vw, vh) {
    const f = this.focal(vh), p = this.pitchDeg * Math.PI / 180;
    const a = (v - vh / 2) / f, b = (u - vw / 2) / f; // 정규화 좌표
    const den = Math.sin(p) + a * Math.cos(p);
    if (den <= 1e-4) return null; // 수평선 위
    const t = this.height / den;
    const Y = t * (Math.cos(p) - a * Math.sin(p)), X = t * b;
    const yw = -this.yawDeg * Math.PI / 180;
    return { x: X * Math.cos(yw) - Y * Math.sin(yw), y: X * Math.sin(yw) + Y * Math.cos(yw), dist: Math.hypot(X, Y) };
  }
  // 알려진 거리 D의 점을 화면 (u,v)에서 탭 → 피치·요를 역산 (1탭 보정)
  calibrateFromTap(u, v, D, vw, vh) {
    const f = this.focal(vh);
    const a = Math.atan((v - vh / 2) / f);                 // 광축 대비 아래 각
    const dep = Math.atan2(this.height, D);                // 목표점 하향각
    this.pitchDeg = (dep - a) * 180 / Math.PI;
    this.yawDeg = -Math.atan((u - vw / 2) / f) * 180 / Math.PI; // 목표가 화면 오른쪽 → 카메라가 왼쪽을 향함
    return this;
  }
}

// ---------- 근접 공 탐지 ----------
// 한 장에서 찾기(core/ballfind.js) → 여러 장에서 같은 방향에 계속 보이는 것만 확정
//  view: { R 기기→지구 회전, f 초점거리(px · 세로 vh 기준), eye 폰 높이(m), screenAngle } → 손이 움직여도 '실제 방향'으로 이어서 봄
//  거리: 내려다본 각도로 잰 값 + 공이 보이는 크기로 잰 값을 정확도만큼 합침
export class BallDetector {
  constructor({ width = 1280 } = {}) { this.max = width; this.cv = document.createElement('canvas'); this.ctx = this.cv.getContext('2d', { willReadFrequently: true }); this.finder = new BallFinder(); this.track = new BallTracks(); }
  detect(video, view) {
    const vw = video.videoWidth, vh = video.videoHeight; if (!vw || !view?.R) return [];
    const k = Math.min(1, this.max / Math.max(vw, vh)), W = Math.round(vw * k), H = Math.round(vh * k);
    if (this.cv.width !== W || this.cv.height !== H) { this.cv.width = W; this.cv.height = H; }
    this.ctx.drawImage(video, 0, 0, W, H);
    const g = groundView({ ...view, f: view.f * k }, W, H);
    return this.track.add(this.finder.find(this.ctx.getImageData(0, 0, W, H).data, W, H, g.expR, { minQ: 0.2 }).map(b => ({ ...b, ...g.locate(b) }))).map(t => ({ ...t, x: t.x / k, y: t.y / k, r: t.r / k }));
  }
}
// 화면 점 ↔ 땅: 그 자리에 놓인 공의 예상 크기 · 방향 · 거리
export function groundView({ R, f, eye = 1.45, screenAngle = 0 }, W, H, maxDepth = 12) {
  const h = eye - BALL_R, a = screenAngle * Math.PI / 180, ca = Math.cos(a), sa = Math.sin(a);
  const down = (x, y) => { const u = (x - W / 2) / f, v = -(y - H / 2) / f; return -(R[2][0] * (u * ca - v * sa) + R[2][1] * (u * sa + v * ca) - R[2][2]); }; // 광축 1m마다 내려가는 높이
  const opt = { f, cx: W / 2, cy: H / 2, screenAngle };
  return {
    expR: (x, y) => { const d = down(x, y); return d * maxDepth > h ? f * BALL_R * d / h : 0; },
    locate: b => {
      const v = unproject(R, b.x, b.y, opt), ax = -(v.x * R[0][2] + v.y * R[1][2] + v.z * R[2][2]), flat = Math.hypot(v.x, v.y), g = groundHit(v, { eye: h, tiltErrDeg: 1 });
      const bySize = f * BALL_R / b.r / ax * flat, e = fuse([{ v: g.h, sd: g.err, src: 'tilt' }, { v: bySize, sd: bySize * Math.hypot(0.04, 0.35 / b.r), src: 'size' }]);
      return { v, dist: e ? e.v : g.h, err: e ? Math.max(e.sd, 0.1) : g.err, bearing: g.bearing };
    },
  };
}
export class BallTracks {
  constructor() { this.list = []; this.no = []; this.id = 1; }
  add(found) {
    const ang = (a, b) => Math.acos(Math.min(1, a.x * b.x + a.y * b.y + a.z * b.z)) * 180 / Math.PI;
    for (const t of this.list) t.seen = false;
    for (const b of found) {
      if (this.no.some(n => ang(n, b.v) < 2.5)) continue; // '공 아니에요'라고 한 곳
      let m = null, d = 3; for (const t of this.list) { const a = ang(t.v, b.v); if (!t.seen && a < d && Math.abs(Math.log(t.dist / b.dist)) < 0.6) { d = a; m = t; } }
      if (!m) { this.list.push({ id: this.id++, ...b, mq: b.q, hits: 1, miss: 0, seen: true }); continue; }
      const k = Math.max(0.15, 1 / (m.hits + 1)), dist = m.dist + (b.dist - m.dist) * k, mq = m.mq + (b.q - m.mq) * k;
      Object.assign(m, b, { dist, mq, err: Math.max(0.1, m.err + (b.err - m.err) * k), hits: m.hits + 1, miss: 0, seen: true });
    }
    for (const t of this.list) if (!t.seen) t.miss++;
    this.list = this.list.filter(t => t.miss < (t.hits > 4 ? 6 : 2));
    // sure = 공이 거의 확실 · 아니면 '공일 수도' (풀에 반쯤 묻힌 것 등, 더 오래 봐야 보여 줌)
    for (const t of this.list) t.sure = t.hits >= 3 && t.mq >= 0.5;
    return this.list.filter(t => t.miss < 3 && (t.sure || t.hits >= 7)).sort((a, b) => b.sure - a.sure || b.mq - a.mq).slice(0, 3);
  }
  reject(t) { this.no.push(t.v); this.list = this.list.filter(x => x.id !== t.id); }
}
