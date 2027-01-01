// 공 찾기: 풀밭 그림에서 공을 찾고(거리·색·풀에 묻힘), 잎·꽃·종이는 공이라고 하지 않고, 거리·안내가 맞는지
import test from 'node:test';
import assert from 'node:assert/strict';
import { scene, W, H, cam } from './grass-scene.mjs';
import { BallFinder } from '../js/core/ballfind.js';
import { BallTracks, groundView } from '../js/core/camera.js';
import { rotationMatrix, focalPx } from '../js/core/arproj.js';
import { estimateLanding, markSeen, bestSpot } from '../js/physics/lostball.js';

const F = new BallFinder(), PITCH = { 2: 40, 3: 32, 5: 24, 7: 20, 10: 16 };
const look = o => { const s = scene({ pitch: PITCH[o.ball?.d || o.d], ...o }); return { s, hit: F.find(s.data, W, H, s.expR, { minQ: 0.5 }) }; };

test('2~10m의 공을 찾고 가운데는 1px 안 · 다른 것은 공이라고 안 함', () => {
  for (const d of [2, 3, 5, 7, 10]) {
    const { s, hit } = look({ seed: d * 31, ball: { x: 0.1, d } });
    assert.equal(hit.length, 1, `${d}m: ${hit.length}개`); assert.ok(Math.hypot(hit[0].x - s.truth.x, hit[0].y - s.truth.y) < 1, `${d}m`);
  }
});
test('노랑·주황·분홍 공 · 풀에 30% 묻힌 공', () => {
  for (const color of ['yellow', 'orange', 'pink']) { const { hit } = look({ seed: 9, ball: { x: 0, d: 3, color } }); assert.equal(hit.length, 1, color); assert.equal(hit[0].color, color); }
  const { s, hit } = look({ seed: 4, ball: { x: 0, d: 2, hide: 0.3 } }); assert.equal(hit.length, 1); assert.ok(Math.hypot(hit[0].x - s.truth.x, hit[0].y - s.truth.y) < 2);
});
test('공이 없으면 마른 잎·흰 꽃·종이를 공이라고 하지 않음', () => { for (const d of [2, 3, 5]) assert.equal(look({ seed: 50 + d, d, light: 0.8 }).hit.length, 0, `${d}m`); });

test('거리: 내려다본 각도 + 보이는 크기 → 5cm 안 · 비탈이라 각도가 틀리면 크기가 바로잡음', () => {
  const g = groundView({ R: rotationMatrix(0, 90 - 32, 0), f: focalPx(63, H), eye: 1.45 }, W, H), c = cam(32), [x, y, r] = c.px(0.3, 3); // y: 땅 → 공 가운데는 반지름만큼 위
  const a = g.locate({ x, y: y - r * 0.9, r }); assert.ok(Math.abs(a.dist - Math.hypot(0.3, 3)) < 0.1, String(a.dist)); assert.ok(Math.abs(a.bearing - 5.7) < 0.3, String(a.bearing));
  assert.ok(Math.abs(g.expR(x, y - r * 0.9) / r - 1) < 0.03);
  const near = g.locate({ x, y: y - r, r: r * 1.5 }); assert.ok(near.dist < a.dist * 0.97, '더 크게 보이면 더 가까움');
});
test('이어 보기: 3장 이상 같은 방향이면 확정 · 한 장만 번쩍한 것은 무시 · 아니라고 한 곳은 다시 안 나옴', () => {
  const t = new BallTracks(), v = a => ({ x: Math.sin(a), y: Math.cos(a), z: 0 }), b = (a, q) => ({ v: v(a), q, dist: 3, err: 0.2, x: 0, y: 0, r: 5 });
  assert.equal(t.add([b(0.1, 0.9)]).length, 0); t.add([b(0.105, 0.9), b(0.6, 0.9)]); const r = t.add([b(0.11, 0.9)]);
  assert.equal(r.length, 1); assert.equal(r[0].sure, true); t.reject(r[0]);
  for (let i = 0; i < 9; i++) assert.equal(t.add([b(0.11, 0.9)]).length, 0);
  let w; for (let i = 0; i < 7; i++) w = t.add([b(-0.5, 0.3)]); assert.equal(w[0].sure, false, '흐릿한 것은 오래 봐도 "공일 수도"');
});
test('안내: 비춰 본 곳은 피하고 안 본 쪽의 가장 있을 만한 곳으로 · 거의 같으면 안 바꿈', () => {
  const e = estimateLanding({ start: { x: 0, y: 0 }, bearing: 0, sigmaBearing: 8, club: { carry: 180, sdDist: 0.08, roll: 0.05 } }), a = bestSpot(e.parts);
  assert.deepEqual(bestSpot(e.parts, a), a);
  const seen = {}; for (let i = -6; i <= 6; i++) for (let j = -6; j <= 6; j++) seen[(Math.floor(a.x / 1.5) + i) + ',' + (Math.floor(a.y / 1.5) + j)] = 0.7;
  const n = bestSpot(markSeen(e, seen).parts, a); assert.ok(Math.hypot(n.x - a.x, n.y - a.y) > 6);
  const p = estimateLanding({ start: { x: 0, y: 0 }, bearing: 0, club: { carry: 180 }, prior: { x: 20, y: 150, sd: 3 } }), b = bestSpot(p.parts); assert.ok(Math.hypot(b.x - 20, b.y - 150) < 2.5, '카메라가 본 곳으로');
});
