// ⑦ 분실구 위치 안내: 샷 위치 → 날아간 방향 가리키기 → 낙하 확률 구역 → 레이더 길안내(핫/콜드·3분) → 근접 카메라 탐지
import { S, save, activeHole } from '../core/state.js';
import { toLocal, fromLocal, distance, bearing, toRad } from '../core/geo.js';
import { Sensors, onPos, onOrientation, sampleFix, vibrate, speak } from '../core/sensors.js';
import { estimateLanding, addMark, markSearched, markSeen, bestSpot, guidance, hapticInterval, relativeArrow } from '../physics/lostball.js';
import { conditionsEffect, clubType } from '../physics/flight.js';
import { openCamera, BallDetector, groundView, coverTransform } from '../core/camera.js';
import { rotationMatrix, focalPx, project, cameraAxis } from '../core/arproj.js';
import { declination, loadDeclination } from '../core/wind.js';
import { RULES } from '../core/rules.js';
import { createMap, destroyMap, drawHole, ll, toLL, mapSheetPage, sheetHTML, sheetCover, bindSheet } from '../map.js';
import { $, $$, esc, toast, sheet, DU, clubOptions, confBadge, mmss } from '../ui.js';
import { learnClub } from '../core/score.js';
import { spin, circMean, circStd, dirName, wrap180 } from '../core/heading.js';

// 지금 가리키는 방위: 자세 보정 + 떨림 필터 값 우선 (없으면 나침반 방위)
//  나침반은 자북을 가리킴 → 지도의 북쪽(진북)으로 바꿔 씀 (우리나라 약 8~9° 차이 = 200m 공이면 30m)
const pointDeg = () => { const d = Sensors.point ?? Sensors.heading; return d == null ? null : (d + declination() + 360) % 360; };
// 북쪽이 위인 나침반 판 (10° 눈금 · 30° 긴 눈금 · 북동남서)
function dialSvg() {
  let t = '';
  for (let a = 0; a < 360; a += 10) {
    const long = a % 30 === 0, r1 = long ? 45 : 49, r = a * Math.PI / 180;
    t += `<line x1="${(60 + Math.sin(r) * r1).toFixed(1)}" y1="${(60 - Math.cos(r) * r1).toFixed(1)}" x2="${(60 + Math.sin(r) * 54).toFixed(1)}" y2="${(60 - Math.cos(r) * 54).toFixed(1)}" class="${long ? 'tl' : 'ts'}"/>`;
  }
  return `<svg viewBox="0 0 120 120" class="cmp-dial"><circle cx="60" cy="60" r="56" class="cr"/>${t}
    <text x="60" y="30" class="cn">북</text><text x="92" y="64" class="cd">동</text><text x="60" y="97" class="cd">남</text><text x="28" y="64" class="cd">서</text></svg>`;
}

const SEARCH_MS = 3 * 60 * 1000;
let el_, App_, unPos, unOri, map, layer, est = null, prevDist = null, buzzT = null, tickT = null, markMode = false;
let cam = null; // { stop, raf }
let lostLog = (() => { try { return JSON.parse(localStorage.getItem('pinpoint.lostLog') || '[]'); } catch { return []; } })();

export default {
  mount(el, App) {
    el_ = el; App_ = App;
    const ps = App.pendingShot; // 골프 치기에서 새로 넘어온 샷이면 예전 찾기 기록 대신 새로
    if (S.lost && ps?.fromPlay && (S.lost.createdAt || 0) < ps.ts) { S.lost = null; save('lost'); }
    if (S.lost && (S.lost.roundId || null) !== (S.round?.id || null)) { S.lost = null; save('lost'); } // 다른(끝난) 라운드의 찾기는 버림
    if (Sensors.pos) loadDeclination(Sensors.pos.lat, Sensors.pos.lon);
    // 골프 치기에서 왔으면 친 자리·클럽·방향을 이미 앎 → 묻지 않고 바로 안내
    if (!S.lost && ps?.fromPlay && ps.bearing != null && Date.now() - ps.ts < 10 * 60 * 1000) {
      S.lost = { start: { lat: ps.lat, lon: ps.lon }, startAcc: ps.startAcc || 5, club: ps.club, carry: ps.carry, prior: ps.prior, bearing: ps.bearing, feel: 'normal', curve: 'straight', fromPlay: true, sigma: ps.pointed ? 5 : 8, marks: [], searched: [], createdAt: Date.now(), searchStartAt: null, hole: activeHole()?.n || null, roundId: S.round?.id || null };
      save('lost'); App.pendingShot = null;
    }
    S.lost ? searchUI() : setupUI();
  },
  unmount() { cleanup(); },
};
function cleanup() {
  document.querySelector('.lost-cam')?.remove();
  unPos && unPos(); unOri && unOri(); unPos = unOri = null;
  clearTimeout(buzzT); clearInterval(tickT); stopCam(); destroyMap(map); map = null;
  mapSheetPage(false);
}

// 학습된 방위 오차 배율 (발견 기록이 쌓일수록 실제 오차에 맞춰짐)
function sigmaScale() {
  const L = lostLog.filter(x => x.v === 2).slice(-20); if (L.length < 3) return 1; // v2: 나침반 북쪽을 바로잡은 뒤의 기록만
  const m = L.reduce((a, x) => a + x.z2, 0) / L.length; // 정규화 오차² 평균 (2D 기대값 2)
  return Math.max(0.7, Math.min(2, Math.sqrt(m / 2)));
}

// ---------- 1단계: 샷 정보 ----------
function setupUI(prev = null) { // prev: '방향 다시 정하기'면 친 자리·클럽은 그대로
  cleanup();
  const ps = App_.pendingShot && Date.now() - App_.pendingShot.ts < 10 * 60 * 1000 ? App_.pendingShot : null;
  const hole = activeHole();
  const draft = { start: ps ? { lat: ps.lat, lon: ps.lon } : null, startSrc: ps ? (ps.fromPlay ? '방금 친 자리 ✓' : ps.auto ? '스윙 감지 위치' : '샷 기록 위치') : null, club: ps?.club || (hole && hole.tee && Sensors.pos && distance(hole.tee, Sensors.pos) < 30 ? 'D' : '7i'), bearing: null, bSrc: null, feel: 'normal', curve: 'straight', fromPlay: !!ps?.fromPlay };
  if (prev) Object.assign(draft, { start: prev.start, startAcc: prev.startAcc, startSrc: '아까 친 자리', club: prev.club, carry: prev.carry, fromPlay: prev.fromPlay });
  const clubName = () => S.bag.find(c => c.id === draft.club)?.name || draft.club;
  // 📱 지도는 늘 전체 화면 · 친 곳·방향·느낌 입력은 지도 위 아래 판 (티샷·코스 편집과 같은 부품)
  mapSheetPage(true);
  el_.innerHTML = `<div class="mapwrap m-map"><div class="map" id="map"></div></div>` + sheetHTML(`<h2>🔍 공이 어느 쪽으로 갔나요?</h2>
    <div class="cmp-wrap"><div class="cmp" aria-hidden="true">${dialSvg()}<div class="cmp-flag" id="cmpFlag" hidden><i>⛳</i></div>
        <div class="cmp-needle" id="liveArrow"><svg viewBox="0 0 120 120"><path d="M60 10 L74 62 L60 54 L46 62 Z" class="nd"/><path d="M60 110 L70 64 L60 70 L50 64 Z" class="nt"/><circle cx="60" cy="60" r="6" class="nc"/></svg></div></div>
      <div class="grow"><b>폰 윗부분을 공이 간 쪽으로 향해요</b><div class="sub" id="liveWord"></div><div class="cmp-warn" id="liveWarn"></div></div></div>
    <button class="btn primary block lost-go" id="capDir">🧭 이쪽으로 갔어요</button>
    <button class="btn primary block lost-go" id="go" hidden>🔍 지도에서 고른 쪽으로 찾기</button>
    <details class="lost-more"><summary><span id="startLbl"></span> · 바꾸기</summary>
      <div class="card"><b>1. 공을 친 곳</b>
        <div class="grid2" style="margin-top:8px"><button class="btn" id="stHere">📍 지금 있는 곳</button>${hole?.tee ? '<button class="btn" id="stTee">⛳ 티</button>' : '<span></span>'}</div>
        <label class="f"><span>클럽</span><select id="club">${clubOptions(draft.club)}</select></label>
        <label class="f"><span>얼마나 잘 맞았나요?</span><div class="seg" id="feelSeg"><button data-v="short">덜 맞음</button><button data-v="normal" class="on">보통</button><button data-v="long">잘 맞음</button></div></label>
        <label class="f"><span>공이 끝에 휘었나요?</span><div class="seg" id="curveSeg"><button data-v="left">왼쪽으로</button><button data-v="straight" class="on">안 휨</button><button data-v="right">오른쪽으로</button></div></label>
        <label class="f"><span>날아간 쪽을 잘 봤나요?</span><div class="seg" id="sureSeg"><button data-v="5">잘 봤어요</button><button data-v="8">대충</button><button data-v="14">못 봤어요</button></div></label></div></details>`, '입력 판 크게·작게');
  const upd = () => {
    $('#startLbl').textContent = `${draft.startSrc || '지금 있는 곳에서 친 공'} · ${clubName()}`;
    $('#go').hidden = draft.bSrc !== '지도';
    drawSetupMap();
  };
  map = createMap($('#map'), { center: ll(draft.start || Sensors.pos || hole?.tee || { lat: 37.5, lon: 127 }), zoom: 17, full: false });
  bindSheet(map);
  if (map) setTimeout(() => { if (!map) return; map.invalidateSize(); map.panBy([0, sheetCover() / 2], { animate: false }); }, 150); // 시작 점이 판 위 보이는 칸 가운데
  if (map) { drawHole(map, hole); layer = L.layerGroup().addTo(map); map.on('click', e => { if (!useHere()) return toast('위치를 찾는 중이에요 · 잠깐만 기다려 주세요'); draft.bearing = bearing(draft.start, { lat: e.latlng.lat, lon: e.latlng.lng }); draft.bSrc = '지도'; upd(); }); }
  // 친 자리를 안 정했으면 지금 서 있는 곳
  const useHere = () => { if (!draft.start && Sensors.pos) { draft.start = { lat: Sensors.pos.lat, lon: Sensors.pos.lon }; draft.startAcc = Sensors.pos.acc; draft.startSrc = '지금 있는 곳'; } return !!draft.start; };
  // 나침반 판의 깃발 표시 (샷 위치 → 오늘 핀/그린)
  const flagBrg = () => { const o = draft.start || Sensors.pos, f = hole?.pin || hole?.green; return o && f && distance(o, f) > 5 ? bearing(o, f) : null; };
  function placeFlag() { const fb = flagBrg(), el = $('#cmpFlag'); if (!el) return; el.hidden = fb == null; if (fb != null) el.style.transform = `rotate(${fb}deg)`; }
  let liveLine = null, liveT = 0;
  function liveMap(deg) { // 지금 가리키는 방향을 지도에 (0.1초마다)
    const o = draft.start || Sensors.pos; if (!map || !o || deg == null || Date.now() - liveT < 100) return; liveT = Date.now();
    const len = (S.bag.find(c => c.id === draft.club)?.carry || 150) * 1.2;
    const end = fromLocal(o, { x: Math.sin(toRad(deg)) * len, y: Math.cos(toRad(deg)) * len });
    if (!liveLine) liveLine = L.polyline([ll(o), ll(end)], { color: '#c8f169', weight: 4, opacity: 0.95, interactive: false }).addTo(map);
    else liveLine.setLatLngs([ll(o), ll(end)]);
  }
  function drawSetupMap() {
    placeFlag();
    if (!map || !layer) return; layer.clearLayers();
    if (draft.start) { L.circleMarker(ll(draft.start), { radius: 6, color: '#fff', fillColor: '#ffe27a', fillOpacity: 1 }).addTo(layer); }
    if (draft.start && draft.bearing != null) {
      const ct = S.bag.find(c => c.id === draft.club);
      const end = fromLocal(draft.start, { x: Math.sin(toRad(draft.bearing)) * (ct?.carry || 150) * 1.2, y: Math.cos(toRad(draft.bearing)) * (ct?.carry || 150) * 1.2 });
      L.polyline([ll(draft.start), ll(end)], { color: '#ffe27a', weight: 3, dashArray: '6 6' }).addTo(layer);
      map.fitBounds(L.latLngBounds([ll(draft.start), ll(end)]), { paddingTopLeft: [30, 40], paddingBottomRight: [30, 30 + sheetCover()] });
    }
  }
  $('#stHere').onclick = async () => { toast('위치 측정 중…'); const f = await sampleFix(2000); if (!f) return toast('위치를 얻지 못했습니다'); draft.start = { lat: f.lat, lon: f.lon }; draft.startAcc = f.acc; draft.carry = null; draft.startSrc = '지금 있는 곳'; upd(); };
  $('#stTee') && ($('#stTee').onclick = () => { draft.start = { ...hole.tee }; draft.startAcc = 2; draft.carry = null; draft.startSrc = `${hole.n}번 홀 티`; upd(); });
  $('#club').onchange = e => { draft.club = e.target.value; draft.carry = null; upd(); };
  $('#capDir').onclick = async () => {
    if (pointDeg() == null) return toast('나침반을 사용할 수 없습니다 — 지도에서 방향을 탭하세요');
    if (!useHere()) return toast('위치를 찾는 중이에요 · 잠깐만 기다려 주세요');
    await loadDeclination(draft.start.lat, draft.start.lon);
    toast('🧭 1초만 그대로 들고 있어요…', 1200);
    const hs = []; const un = onOrientation(() => { const d = pointDeg(); if (d != null) hs.push(d); });
    await new Promise(r => setTimeout(r, 1000)); un();
    if (!hs.length) hs.push(pointDeg());
    const sd = circStd(hs);
    if (sd > 6) return toast(`흔들려서 다시 재야 해요 (±${sd.toFixed(0)}°) · 멈춘 채로 다시 눌러 주세요`, 3500);
    if (!$('#capDir')) return; // 그사이 다른 화면으로 감
    draft.bearing = circMean(hs); draft.bSrc = '나침반'; draft.sigma = Math.hypot(6, sd, Sensors.compassAcc > 0 ? Sensors.compassAcc / 2 : 0); vibrate(50); go();
  };
  const seg = (id, fn) => $$(`#${id} button`).forEach(b => b.onclick = () => { $$(`#${id} button`).forEach(x => x.classList.toggle('on', x === b)); fn(b.dataset.v); });
  seg('feelSeg', v => draft.feel = v); seg('curveSeg', v => draft.curve = v); seg('sureSeg', v => draft.seen = +v);
  let lastTxt = 0;
  unOri = onOrientation(s => {
    const deg = pointDeg(), a = $('#liveArrow'); if (!a) return;
    if (deg == null) { $('#liveWarn').textContent = '나침반을 쓸 수 없어요 · 아래 지도에서 방향을 눌러 주세요'; return; }
    spin(a, deg); liveMap(deg);
    if (Date.now() - lastTxt < 80) return; lastTxt = Date.now(); // 글자는 초당 12번이면 충분
    const fb = flagBrg(), off = fb == null ? null : wrap180(deg - fb);
    $('#liveWord').textContent = off == null ? `지금 ${dirName(deg)}쪽` : Math.abs(off) < 3 ? '지금 깃발 쪽' : `지금 깃발보다 ${off > 0 ? '오른쪽' : '왼쪽'} ${Math.round(Math.abs(off))}°`;
    $('#liveWarn').textContent = s.compassAcc > 20 ? '🧲 나침반이 부정확해요 · 휴대폰을 8자로 몇 번 흔들어 주세요' : s.pointJitter > 4 && s.pointSpeed < 60 ? '✋ 손이 흔들려요 · 잠깐 멈춰 주세요' : ''; // 일부러 돌리는 중이면 경고 안 함
  });
  const go = () => {
    S.lost = { ...draft, sigma: Math.max(draft.sigma || 6, draft.seen || 0), marks: [], searched: [], createdAt: Date.now(), searchStartAt: prev?.searchStartAt || null, hole: hole?.n || null, roundId: S.round?.id || null };
    save('lost'); App_.pendingShot = null;
    searchUI();
  };
  $('#go').onclick = go;
  upd();
}

// guess = true: 찾는 동안 알게 된 것(카메라·친구·찾아본 곳)을 뺀 처음 예측 → 예측이 얼마나 맞았는지 배울 때
function computeEst(guess = false) {
  const L0 = S.lost, o = L0.start;
  const ct = S.bag.find(c => c.id === L0.club) || { carry: 150, sdDist: 0.08 };
  const type = clubType(L0.club) || { roll: 0.04 };
  const hole = activeHole();
  let drift = 0, carry = L0.carry || ct.carry;
  const w = App_.weather;
  if (w && w.windSpeed) { try { const c = conditionsEffect(L0.club, ct.carry, { windSpeed: w.windSpeed, windFromDeg: w.windFrom, shotBearing: L0.bearing, rho: w.rho }), k = carry / ct.carry; if (c.carry > 0) { drift = c.lateral * k; carry *= c.ratio; } } catch {} } // 바람: 옆으로 밀림 + 앞뒤로 늘고 줄어듦
  const hazards = (hole?.hazards || []).map(z => ({ ...toLocal(o, z), r: z.r, type: z.type }));
  let e = estimateLanding({
    start: { x: 0, y: 0 }, startSd: (L0.startAcc || 4) / 1.5, bearing: L0.bearing, sigmaBearing: L0.sigma * sigmaScale(), prior: L0.prior && !guess ? { ...toLocal(o, L0.prior), sd: L0.prior.sd } : null,
    club: { carry, sdDist: ct.sdDist ?? 0.08, roll: type.roll }, distFeel: L0.feel, curve: L0.curve, drift, hazards,
  });
  if (guess) return e;
  for (const m of L0.marks) e = addMark(e, { ...toLocal(o, m), sigma: m.sigma });
  for (const s of L0.searched) e = markSearched(e, toLocal(o, s), s.r);
  if (L0.seen) e = markSeen(e, L0.seen);
  e.target = bestSpot(e.parts, est?.key === L0.createdAt ? est.target : null); e.key = L0.createdAt;
  return e;
}

// ---------- 2단계: 길안내 (화살표 하나 · 큰 버튼 하나) ----------
function searchUI() {
  cleanup();
  est = computeEst(); prevDist = null; update._prompted = false;
  const L0 = S.lost;
  mapSheetPage(true);
  el_.innerHTML = `<div class="mapwrap m-map" id="mapBox"><div class="map" id="map"></div></div>` + sheetHTML(`<div id="guide"></div>
    <button class="btn primary block lost-go" id="bCam">📷 카메라로 찾기</button>
    <button class="btn block" id="bFound">✅ 찾았어요</button>
    <p class="sub center" id="tLeft"></p>
    <details class="lost-more" id="lMore"><summary>더 보기</summary>
      <div class="grid2"><button class="btn" id="bLost">😢 못 찾았어요</button><button class="btn" id="bRedo">🧭 방향 다시 정하기</button>
        <button class="btn" id="bSearched">🙅 여기는 없어요</button><button class="btn" id="bMark">👥 친구가 본 곳</button><button class="btn" id="bRadar">📡 레이더로 보기</button><button class="btn" id="tStart">⏱ 3분 시계 시작</button></div>
      <div class="radar" id="radarBox" style="margin-top:10px" hidden><canvas id="radar" width="600" height="600"></canvas></div>
      <p class="sub center"><span id="lInfo"></span> <b id="gTrend"></b></p></details>`, '찾기 판 크게·작게');
  map = createMap($('#map'), { center: ll(L0.start), zoom: 18, full: false });
  bindSheet(map);
  if (map) {
    drawHole(map, activeHole()); layer = L.layerGroup().addTo(map);
    map.on('click', e => {
      if (!markMode) return;
      S.lost.marks.push({ lat: e.latlng.lat, lon: e.latlng.lng, sigma: 8 }); save('lost'); markMode = false;
      $('#bMark').classList.remove('on'); toast('친구가 본 곳을 넣었어요 · 찾을 곳을 좁혔어요'); est = computeEst(); update(true);
    });
  }
  $('#bCam').onclick = cameraUI;
  $('#bSearched').onclick = () => {
    if (!Sensors.pos) return toast('위치를 확인 중입니다');
    S.lost.searched.push({ lat: Sensors.pos.lat, lon: Sensors.pos.lon, r: 6 }); save('lost');
    est = computeEst(); toast('여기는 없다고 표시했어요 · 다음으로 있을 만한 곳으로 안내해요'); update(true);
  };
  $('#bMark').onclick = e => {
    sheet({
      title: '👥 친구가 본 곳', body: '<p class="sub">친구가 공이 떨어지는 걸 봤다면 그곳을 알려 주세요. 찾을 곳이 좁아져요.</p>',
      actions: [
        { label: '지도에서 누르기', onClick: () => { markMode = true; if ($('#mSheet')?.classList.contains('tall')) $('#mGrip')?.click(); $('#bMark').classList.add('on'); toast('친구가 본 곳을 지도에서 눌러 주세요'); } },
        { label: '지금 내가 선 곳 근처', kind: 'primary', onClick: () => { if (!Sensors.pos) return; S.lost.marks.push({ lat: Sensors.pos.lat, lon: Sensors.pos.lon, sigma: 10 }); save('lost'); est = computeEst(); update(true); toast('반영했습니다'); } },
      ],
    });
  };
  $('#bRedo').onclick = () => { const o = S.lost; S.lost = null; save('lost'); setupUI(o); };
  $('#bRadar').onclick = e => { const b = $('#radarBox'); b.hidden = !b.hidden; e.currentTarget.classList.toggle('on', !b.hidden); drawRadar(); };
  $('#tStart').onclick = () => startTimer(); $('#tStart').hidden = !!L0.searchStartAt;
  $('#bFound').onclick = found;
  $('#bLost').onclick = notFound;
  unPos = onPos(() => update());
  unOri = onOrientation(() => { drawRadar(); const gd = update._gd, a = $('#gArrow'); if (gd && a) spin(a, relativeArrow(gd.bearing, pointDeg())); }); // 휴대폰을 돌리면 화살표도 바로
  tickT = setInterval(tick, 500);
  tick(); update(true); buzzLoop();
}

function meLocal() { return Sensors.pos ? toLocal(S.lost.start, Sensors.pos) : null; }

function update(redrawMap = false) {
  const me = meLocal(), g = $('#guide'); if (!g) return;
  if (Sensors.pos) loadDeclination(Sensors.pos.lat, Sensors.pos.lon);
  if (!me) { g.innerHTML = '<b>📍 내 위치를 찾는 중…</b>'; return; }
  const gd = guidance(est, me, prevDist);
  if (prevDist == null || Math.abs(gd.dist - prevDist) > 0.7) prevDist = gd.dist;
  update._gd = gd;
  const hd = pointDeg();
  if (!$('#gArrow', g)) g.innerHTML = '<div class="row"><div class="arrow-big" id="gArrow">⬆</div><div class="grow"><div class="big" id="gDist"></div><div id="gSub"></div></div></div>';
  spin($('#gArrow', g), relativeArrow(gd.bearing, hd));
  const near = gd.dist < Math.max(4, (Sensors.pos.acc || 4)); // 위치 오차보다 가까우면 숫자는 뜻이 없음
  $('#gDist', g).innerHTML = near ? '이 근처예요' : DU(gd.dist).replace(/(m|yd)$/, '<small>$1</small>');
  $('#gSub', g).textContent = gd.nearDetect ? '📷 카메라로 비춰 보세요' : hd == null ? `${dirName(gd.bearing)}쪽으로 가요` : '화살표 쪽으로 가요';
  if (gd.inZone && !S.lost.searchStartAt) startTimer(true);
  if (gd.nearDetect && !update._prompted) { update._prompted = true; vibrate([100, 60, 100]); speak('가까워요. 카메라로 비춰 보세요'); }
  const tr = $('#gTrend'); if (tr && gd.trend !== 'same') tr.textContent = { closer: '🔥 가까워지고 있어요', farther: '🧊 멀어지고 있어요' }[gd.trend] || '';
  const inf = $('#lInfo'); if (inf) inf.innerHTML = `${confBadge(est.confidence)} 찾을 범위 반지름 약 ${DU(est.r80)}`;
  drawRadar(); drawSearchMap(redrawMap);
}

function startTimer(auto) {
  if (S.lost.searchStartAt) return;
  S.lost.searchStartAt = Date.now(); save('lost'); if ($('#tStart')) $('#tStart').hidden = true;
  tick();
}
function tick() {
  const t = S.lost?.searchStartAt, el = $('#tLeft'); if (!el) return;
  el.hidden = !t; if (!t) return;
  const left = SEARCH_MS - (Date.now() - t);
  el.textContent = left > 0 ? `규칙상 찾는 시간 ${mmss(left)} 남음` : '3분이 지났어요 · [더 보기 → 못 찾았어요]';
  if (left <= 0 && tick._done !== t) { tick._done = t; vibrate([300, 150, 300]); speak('3분이 지났어요'); document.querySelector('.lost-more')?.setAttribute('open', ''); }
}
function buzzLoop() {
  clearTimeout(buzzT);
  const me = meLocal();
  if (me && est) { const d = Math.hypot(est.target.x - me.x, est.target.y - me.y); if (d < 60) vibrate(35); buzzT = setTimeout(buzzLoop, hapticInterval(d)); }
  else buzzT = setTimeout(buzzLoop, 1500);
}

function drawSearchMap(fit) {
  if (!map || !layer) return; layer.clearLayers();
  const o = S.lost.start;
  L.circleMarker(ll(o), { radius: 6, color: '#fff', fillColor: '#ffe27a', fillOpacity: 1 }).addTo(layer);
  for (let i = 0; i < est.parts.length; i += 6) { const p = est.parts[i]; L.circleMarker(ll(toLL(o, p)), { radius: 2, weight: 0, fillColor: '#ffc850', fillOpacity: 0.55, interactive: false }).addTo(layer); }
  L.polygon(est.ellipse.map(p => ll(toLL(o, p))), { color: '#ffc850', weight: 2, dashArray: '6 6', fillOpacity: 0.08 }).addTo(layer);
  L.circleMarker(ll(toLL(o, est.target)), { radius: 10, color: '#fff', weight: 3, fillOpacity: 0 }).addTo(layer);
  for (const s of S.lost.searched) L.circle(ll(s), { radius: s.r, color: '#fff', weight: 1, fillOpacity: 0.15 }).addTo(layer);
  for (const m of S.lost.marks) if (!m.cam) L.circleMarker(ll(m), { radius: 5, color: '#2b7bff', fillOpacity: 1 }).bindTooltip('동반자 마킹').addTo(layer);
  if (fit) map.fitBounds(L.latLngBounds([ll(o), ...est.ellipse.map(p => ll(toLL(o, p)))]), { paddingTopLeft: [30, 40], paddingBottomRight: [30, 30 + sheetCover()] }); // 찾을 곳이 판 위 보이는 칸에
}

// 📡 레이더 (더 보기 → 레이더로 보기)
function drawRadar() {
  const cv = $('#radar'); if (!cv || !est || $('#radarBox').hidden) return;
  const ctx = cv.getContext('2d'), W = cv.width, C = W / 2;
  const me = meLocal() || { x: 0, y: 0 };
  const dc = Math.hypot(est.target.x - me.x, est.target.y - me.y);
  const range = Math.max(30, dc + est.r80 * 1.6); const sc = (C - 20) / range;
  const hd = pointDeg(), rot = hd != null ? -toRad(hd) : 0; // 헤드업 (자세 보정 + 떨림 필터 방위)
  const P = (x, y) => { const dx = (x - me.x) * sc, dy = (y - me.y) * sc; return [C + dx * Math.cos(rot) - dy * Math.sin(rot), C - (dx * Math.sin(rot) + dy * Math.cos(rot))]; };
  ctx.clearRect(0, 0, W, W);
  ctx.fillStyle = '#13261b'; ctx.beginPath(); ctx.arc(C, C, C, 0, 7); ctx.fill();
  ctx.strokeStyle = 'rgba(120,220,160,.25)'; ctx.lineWidth = 2; ctx.fillStyle = 'rgba(160,230,190,.7)'; ctx.font = '22px sans-serif';
  for (const k of [0.33, 0.66, 1]) { ctx.beginPath(); ctx.arc(C, C, (C - 20) * k, 0, 7); ctx.stroke(); ctx.fillText(Math.round(range * k) + 'm', C + 6, C - (C - 20) * k + 22); }
  // 확률 입자
  ctx.fillStyle = 'rgba(255,200,80,.35)';
  const maxW = est.parts.reduce((a, p) => Math.max(a, p.w), 0) || 1;
  for (let i = 0; i < est.parts.length; i += 3) { const p = est.parts[i]; const [x, y] = P(p.x, p.y); ctx.globalAlpha = Math.min(1, 0.25 + p.w / maxW); ctx.fillRect(x - 2, y - 2, 4, 4); }
  ctx.globalAlpha = 1;
  ctx.strokeStyle = '#ffc850'; ctx.setLineDash([8, 8]); ctx.lineWidth = 3; ctx.beginPath();
  est.ellipse.forEach((p, i) => { const [x, y] = P(p.x, p.y); i ? ctx.lineTo(x, y) : ctx.moveTo(x, y); }); ctx.stroke(); ctx.setLineDash([]);
  for (const s of S.lost.searched) { const q = toLocal(S.lost.start, s); const [x, y] = P(q.x, q.y); ctx.strokeStyle = 'rgba(255,255,255,.5)'; ctx.beginPath(); ctx.arc(x, y, s.r * sc, 0, 7); ctx.stroke(); }
  const [tx, ty] = P(est.target.x, est.target.y);
  ctx.strokeStyle = '#fff'; ctx.lineWidth = 4; ctx.beginPath(); ctx.moveTo(tx - 12, ty - 12); ctx.lineTo(tx + 12, ty + 12); ctx.moveTo(tx + 12, ty - 12); ctx.lineTo(tx - 12, ty + 12); ctx.stroke();
  const [sx, sy] = P(0, 0); ctx.fillStyle = '#fff'; ctx.beginPath(); ctx.arc(sx, sy, 7, 0, 7); ctx.fill();
  // 나
  ctx.fillStyle = '#4ad08a'; ctx.beginPath(); ctx.moveTo(C, C - 18); ctx.lineTo(C - 12, C + 12); ctx.lineTo(C + 12, C + 12); ctx.closePath(); ctx.fill();
  // 북쪽 표시
  ctx.fillStyle = '#e84c3d'; ctx.font = 'bold 26px sans-serif'; ctx.textAlign = 'center'; ctx.fillText('N', C - (C - 34) * Math.sin(rot), C - (C - 34) * Math.cos(rot) + 9); ctx.textAlign = 'left';
}

// ---------- 3단계: 카메라로 찾기 ----------
//  비추기만 하면 됨: 공이 보이면 동그라미 + 거리 · 안 보이면 어느 쪽으로 갈지 · 비춘 곳은 저절로 '찾아본 곳'으로 기록 → 안내가 안 본 쪽으로 바뀜
async function cameraUI() {
  const box = document.createElement('div');
  box.className = 'lost-cam'; box.style.cssText = 'position:fixed;inset:0;z-index:55;background:#000';
  box.innerHTML = `<div class="cam gar-full" style="height:100%;border-radius:0"><video autoplay playsinline muted></video><canvas></canvas>
    <div class="hud top lost-say" id="camStat">카메라를 여는 중…</div>
    <div class="hud bottom"><div class="grid2"><button class="btn" id="camClose">닫기</button><button class="btn primary" id="camFound">✅ 찾았어요</button></div></div></div>`;
  document.body.appendChild(box);
  const video = $('video', box), cv = $('canvas', box), ctx = cv.getContext('2d'), say = t => { const e = $('#camStat', box); if (e && e.textContent !== t) e.textContent = t; };
  const L0 = S.lost; L0.seen ||= {};
  const close = () => { stopCam(); box.remove(); if (S.lost === L0) { save('lost'); est = computeEst(); update(true); } };
  $('#camClose', box).onclick = close;
  $('#camFound', box).onclick = () => { close(); found(); };
  let hits = [], tap = [];
  cv.onclick = e => { const b = cv.getBoundingClientRect(), x = e.clientX - b.left, y = e.clientY - b.top, h = tap.find(t => Math.hypot(t.x - x, t.y - y) < t.r + 24); if (!h) return; cam?.det.track.reject(h.t); hits = []; L0.marks = L0.marks.filter(m => !m.cam); toast('알겠어요 · 그건 빼고 찾을게요', 1500); };
  try {
    const stop = await openCamera(video);
    if (!box.isConnected) return stop();
    const det = new BallDetector(), mine = cam = { stop, t: null, det, off: close };
    let told = 0, seenAt = 0, estAt = Date.now();
    const loop = () => {
      if (cam !== mine) return;
      const t0 = performance.now(), so = (screen.orientation && screen.orientation.angle) || 0, k = devicePixelRatio || 1, T = coverTransform(video, cv);
      const R = Sensors.alphaAbs != null && Sensors.beta != null ? rotationMatrix(Sensors.alphaAbs - declination(), Sensors.beta, Sensors.gamma) : Sensors.beta != null ? rotationMatrix(0, Sensors.beta, Sensors.gamma) : rotationMatrix(0, 55, 0); // 방향 센서가 없으면 살짝 숙여 든 것으로
      const view = { R, f: focalPx(S.settings.cameraVFov || 63, T.vh), eye: S.settings.phoneHeight || 1.45, screenAngle: so }, me = meLocal(), acc = Sensors.pos?.acc || 8;
      hits = det.detect(video, view);
      const W = Math.round(cv.clientWidth * k), H = Math.round(cv.clientHeight * k); if (cv.width !== W || cv.height !== H) { cv.width = W; cv.height = H; }
      ctx.setTransform(k, 0, 0, k, 0, 0); ctx.clearRect(0, 0, cv.width, cv.height);
      const top = hits[0]; tap = [];
      for (const h of hits.slice(0, 1)) { // 가장 확실한 것 하나만
        const x = T.ox + h.x * T.s, y = T.oy + h.y * T.s, r = Math.max(22, h.r * T.s + 12); tap.push({ x, y, r, t: h });
        ctx.strokeStyle = h.sure ? '#c8f169' : '#ffe27a'; ctx.lineWidth = h.sure ? 5 : 3; ctx.setLineDash(h.sure ? [] : [7, 7]); ctx.beginPath(); ctx.arc(x, y, r, 0, 7); ctx.stroke(); ctx.setLineDash([]);
      }
      const now = Date.now();
      if (top) {
        say(top.sure ? `⚪ 공이에요! 앞으로 ${top.dist.toFixed(1)}m` : `❓ 공일 수도 있어요 · ${top.dist.toFixed(1)}m 앞을 확인해 보세요`);
        if (top.sure) {
          seenAt = now; if (now - told > 6000) { told = now; vibrate([80, 50, 80]); speak(`공이 보여요. ${Math.max(1, Math.round(top.dist))}미터 앞이에요`); }
          if (me && Sensors.alphaAbs != null) { const a = toRad(top.bearing); L0.marks = [...L0.marks.filter(m => !m.cam), { ...fromLocal(L0.start, { x: me.x + Math.sin(a) * top.dist, y: me.y + Math.cos(a) * top.dist }), sigma: Math.max(1.5, Math.hypot(acc * 0.7, top.err)), cam: true }]; } // 카메라를 닫아도 화살표가 그 자리로
        }
      } else if (me && Sensors.alphaAbs != null) {
        // 안 보임: 비춘 땅을 '찾아본 곳'으로 (멀수록·위치가 부정확할수록 덜 믿음) → 3초마다 다음 갈 곳을 다시 계산
        if (now - seenAt > 4000) sweep(L0.seen, me, view, T, acc);
        if (now - estAt > 3000) { estAt = now; est = computeEst(); }
        const gd = guidance(est, me), rel = relativeArrow(gd.bearing, cameraAxis(R).bearing);
        say(gd.dist > 12 ? `${Math.abs(rel) < 25 ? '⬆ 앞으로' : rel > 0 ? '➡ 오른쪽으로' : '⬅ 왼쪽으로'} ${Math.round(gd.dist)}m 더 가요` : Math.abs(rel) > 40 && gd.dist > 4 ? `${rel > 0 ? '➡ 오른쪽' : '⬅ 왼쪽'}을 비춰 보세요` : '땅을 천천히 비춰 주세요');
      } else say('땅을 천천히 비춰 주세요');
      mine.t = setTimeout(loop, Math.max(40, Math.min(250, (performance.now() - t0) * 0.6))); // 느린 폰은 쉬는 시간을 늘림
    };
    loop();
  } catch (e) {
    say('카메라를 열 수 없어요 · 휴대폰 설정에서 이 앱의 카메라를 허용해 주세요');
  }
}
// 지금 화면에 들어온 땅(1.5m 칸)마다 '공이 있었다면 봤을 확률'을 조금씩 올림 · 풀에 숨은 공이 있으니 끝까지 70%를 넘기지 않음
function sweep(seen, me, view, T, acc) {
  const C = 1.5, g = groundView(view, T.vw, T.vh), opt = { f: view.f, cx: T.vw / 2, cy: T.vh / 2, screenAngle: view.screenAngle }, trust = Math.max(0.3, Math.min(1, 4 / acc));
  const ci = Math.floor(me.x / C), cj = Math.floor(me.y / C), x0 = -T.ox / T.s, y0 = -T.oy / T.s;
  for (let i = ci - 6; i <= ci + 6; i++) for (let j = cj - 6; j <= cj + 6; j++) {
    const p = project(view.R, { x: (i + 0.5) * C - me.x, y: (j + 0.5) * C - me.y, z: -view.eye }, opt);
    if (!p.visible || p.x < x0 || p.y < y0 || p.x > T.vw - x0 || p.y > T.vh - y0) continue;
    const r = g.expR(p.x, p.y) * Math.min(1, 1280 / Math.max(T.vw, T.vh)), cap = r >= 6 ? 0.7 : r >= 3.5 ? 0.5 : r >= 2.5 ? 0.25 : 0; if (!cap) continue;
    const k = i + ',' + j, v = seen[k] || 0, to = cap * trust; if (v < to) seen[k] = +(v + (to - v) * 0.2).toFixed(3);
  }
}
function stopCam() { if (cam) { clearTimeout(cam.t); cam.stop && cam.stop(); cam = null; } }

// ---------- 결과 처리 ----------
async function found() {
  const L0 = S.lost; if (!L0 || found._busy) return; // 두 번 눌러도 한 번만
  found._busy = true; setTimeout(() => { found._busy = false; }, 3000);
  const fb = $('#bFound'); if (fb) { fb.disabled = true; fb.textContent = '📡 재는 중…'; }
  // 골프 치기에서 온 공: 거리 재기·결과 카드는 골프 치기 쪽 [찾았어요]가 맡음 (기록 한 번만)
  if (L0.fromPlay && S.round?.liveShot) {
    if (Sensors.pos && est?.stats) { const q = toLocal(L0.start, Sensors.pos), st = computeEst(true).stats, dx = q.x - st.mean.x, dy = q.y - st.mean.y, c = Math.cos(st.angle), s = Math.sin(st.angle); lostLog.push({ v: 2, ts: Date.now(), z2: ((dx * c + dy * s) / Math.max(2, st.sd1)) ** 2 + ((-dx * s + dy * c) / Math.max(2, st.sd2)) ** 2, err: Math.hypot(dx, dy), club: L0.club }); try { localStorage.setItem('pinpoint.lostLog', JSON.stringify(lostLog.slice(-50))); } catch {} }
    vibrate([80, 60, 80]); S.lost = null; save('lost'); App_.go('play?found'); return;
  }
  const f = Sensors.pos ? await sampleFix(1500) : null;
  if (f) {
    const q = toLocal(L0.start, f);
    // 추정 정확도 학습: 실제 위치의 정규화 오차
    const st = computeEst(true).stats, dx = q.x - st.mean.x, dy = q.y - st.mean.y;
    const c = Math.cos(st.angle), s = Math.sin(st.angle);
    const u = dx * c + dy * s, v = -dx * s + dy * c;
    const z2 = (u / Math.max(2, st.sd1)) ** 2 + (v / Math.max(2, st.sd2)) ** 2;
    lostLog.push({ v: 2, ts: Date.now(), z2, err: Math.hypot(dx, dy), club: L0.club });
    try { localStorage.setItem('pinpoint.lostLog', JSON.stringify(lostLog.slice(-50))); } catch {}
    // 비거리 학습 (풀샷이었다고 가정)
    const total = distance(L0.start, f), rollF = clubType(L0.club)?.roll || 0.03;
    S.shots.push({ id: Date.now(), club: L0.club, total, carry: total / (1 + rollF), latDeg: null, start: L0.start, end: { lat: f.lat, lon: f.lon }, ts: Date.now(), fromLost: true });
    const i = S.bag.findIndex(x => x.id === L0.club); if (i >= 0) S.bag[i] = learnClub(S.bag[i], S.shots);
    recordLostEvent(L0, { lat: f.lat, lon: f.lon }, true, 0);
    toast(`찾았습니다! 예측 중심에서 ${Math.hypot(dx, dy).toFixed(0)}m · ${L0.searchStartAt ? mmss(Date.now() - L0.searchStartAt) + ' 만에' : ''}`);
    save('shots', 'bag');
  } else toast('찾았습니다!');
  vibrate([80, 60, 80]);
  S.lost = null; save('lost'); setupUI();
}

function notFound() {
  const rule = RULES.find(r => r.id === 'lost');
  sheet({
    title: '😢 공을 못 찾았어요', body: `<p>둘 중 하나로 이어서 쳐요. 점수에 벌타가 저절로 더해져요.</p>
      <div class="lost-opt"><b>① 친 곳에서 다시 치기</b><span>1타를 더해요 (벌타 1). 어디서나 되는 기본 방법이에요.</span></div>
      <div class="lost-opt"><b>② 잃어버린 곳 근처에 공 놓고 치기</b><span>2타를 더해요 (벌타 2). 골프장이 허락할 때만 돼요 (친선 경기에서 많이 써요).</span></div>
      <details class="sub"><summary>규칙 자세히 (${esc(rule.rule)})</summary><ul class="tips">${rule.steps.map(x => `<li>${esc(x)}</li>`).join('')}</ul></details>`,
    actions: [
      { label: '취소' },
      { label: '② 근처에서 (+2)', onClick: () => finishLost(2) },
      { label: '① 다시 치기 (+1)', kind: 'primary', onClick: () => finishLost(1) },
    ],
  });
}
// 골프장 제출용 리포트용 분실구 기록 (내 라운드에만, 좌표는 리포트에서 반올림)
function recordLostEvent(L0, at, found, penalty) {
  if (!S.round || !at) return;
  S.round.lostEvents = S.round.lostEvents || [];
  S.round.lostEvents.push({ hole: L0.hole || S.ui.hole, lat: at.lat, lon: at.lon, found, penalty, searchSec: L0.searchStartAt ? Math.round((Date.now() - L0.searchStartAt) / 1000) : null, ts: Date.now() });
  save('round');
}
function finishLost(pen) {
  if (!S.lost) return;
  if (S.lost && est?.stats) recordLostEvent(S.lost, fromLocal(S.lost.start, est.stats.mean), false, pen);
  if (S.round) {
    const h = S.round.holes.find(x => x.n === (S.lost.hole || S.ui.hole));
    if (h) { const sc = h.scores[0]; sc.penalties += pen; sc.lost += 1; sc.strokes += pen; save('round'); }
  }
  toast(`벌타 ${pen}타를 더했어요` + (pen === 1 ? ' · 친 곳에서 다시 쳐요' : ' · 잃어버린 곳 근처 페어웨이 쪽에 공을 놓고 쳐요'), 4000);
  const back = S.lost?.fromPlay && S.round?.liveShot;
  if (back) { delete S.round.liveShot; save('round'); } // 골프 치기의 '찾으러 가는 중' 끝내기
  S.lost = null; save('lost');
  if (back) App_.go('play'); else setupUI();
}
