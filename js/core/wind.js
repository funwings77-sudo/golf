// 🌬️ 바람 표시·계산에 쓰는 값: 진북 보정 · 홀 방향 성분 · 말
//  예보 풍향은 '진북' 기준, 휴대폰 나침반은 '자북' 기준 → 편각(자북이 진북에서 벗어난 각, 서쪽 −)만큼 고쳐야 화살표가 맞음
import { dirName, norm360, wrap180 } from './heading.js';

// 편각 어림값: 우리나라 근처만 (서울 약 −9°, 제주 약 −7.5°) · 그 밖은 null (모름)
export function declinationApprox(lat, lon) {
  if (!(lat >= 32.5 && lat <= 39.5 && lon >= 123.5 && lon <= 132.5)) return null;
  return Math.round((-8.9 - 0.35 * (lat - 37.5)) * 10) / 10;
}
// 앱에서는 안드로이드에 들어 있는 지구 자기장 모델 값을 씀 (없으면 어림값) · 약 10km마다 한 번만 물어봄
let memo = { key: '', v: 0 };
export async function loadDeclination(lat, lon) {
  if (!Number.isFinite(lat) || !Number.isFinite(lon)) return memo.v;
  const key = `${lat.toFixed(1)},${lon.toFixed(1)}`; if (memo.key === key) return memo.v;
  memo = { key, v: declinationApprox(lat, lon) ?? 0 };
  try { const r = await globalThis.window?.Capacitor?.Plugins?.PinpointDepth?.declination?.({ lat, lon }); if (Number.isFinite(r?.deg) && Math.abs(r.deg) < 60) memo.v = r.deg; } catch {}
  return memo.v;
}
export const declination = () => memo.v;

// 날씨 → 표시할 바람. holeTrue: 공→홀 진북 방위(모르면 null)
//  head > 0 맞바람 · right > 0 왼쪽에서 불어 오른쪽으로 밂 (m/s)
export function windView(w, { holeTrue = null, now = Date.now() } = {}) {
  if (!w || !(w.windSpeed >= 0) || !Number.isFinite(w.windFrom)) return null;
  const from = norm360(w.windFrom), o = { speed: w.windSpeed, from, to: norm360(from + 180), dir: dirName(from), gust: Number.isFinite(w.gust) && w.gust > w.windSpeed ? w.gust : null, course: w.windSrc === 'course', sd: w.windSd ?? null, dirSd: w.windDirSd ?? null, n: w.windN || 1, ageMin: w.ts ? Math.max(0, Math.round((now - w.ts) / 60000)) : null, head: null, right: null };
  if (holeTrue != null) { const a = wrap180(o.to - holeTrue) * Math.PI / 180; o.head = -Math.cos(a) * o.speed; o.right = Math.sin(a) * o.speed; }
  return o;
}
export function windParts(v) {
  if (!v || v.head == null) return '';
  const p = []; if (Math.abs(v.head) >= 0.05) p.push(`${v.head > 0 ? '맞바람' : '뒤바람'} ${Math.abs(v.head).toFixed(1)}`); if (Math.abs(v.right) >= 0.05) p.push(`${v.right > 0 ? '오른쪽' : '왼쪽'}으로 ${Math.abs(v.right).toFixed(1)}`);
  return p.join(' · ') || '바람 없음';
}
export const windTitle = v => (v ? `${v.dir}풍 ${Math.round(v.from)}° · ${v.speed.toFixed(1)}m/s${v.gust ? ` (돌풍 ${v.gust.toFixed(1)})` : ''}` : '');
export const windNote = v => (v ? `${v.course ? '골프장 풍속계' : v.n > 1 ? `예보 ${v.n}개 평균 ±${v.sd.toFixed(1)}m/s ±${Math.round(v.dirSd)}°` : '예보값'}${v.ageMin != null ? ` · ${v.ageMin < 1 ? '방금' : `${v.ageMin}분 전`}` : ''}` : '');
