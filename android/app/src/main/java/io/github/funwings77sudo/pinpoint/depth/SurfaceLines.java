package io.github.funwings77sudo.pinpoint.depth;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

/**
 * 🗺️ 깊이 영상 → 실제 표면(그린·사물)에 붙는 지형도 선 (안드로이드 클래스를 쓰지 않아 PC에서 테스트 가능)
 *  1) 깊이 점을 위에서 본 2.5cm 칸 높이 지도에 계속 쌓아 정확도만큼 무게를 준 평균을 냄 (많이 볼수록 정밀해짐)
 *  2) 작은 빈칸 메우기 → 같은 표면끼리만 부드럽게 → 넓은 평면에서는 남은 잡음 제거
 *  3) 지형도처럼 그림: 주곡선(가는 줄) · 계곡선(5줄마다 굵게 + 높이) · 간곡선(완만하면 점선) · 능선/골 · 옅은 바탕 격자
 *  결과는 세계 좌표라 카메라가 움직여도 표면에 붙어 있음. 책상 끝처럼 뚝 끊기는 곳은 잇지 않음.
 */
final class SurfaceLines {
    /** 화면에 그릴 선 묶음 (한 번 만들면 바꾸지 않음 → GL·UI 스레드가 같이 봐도 안전) */
    static final class Lines {
        final float[][] w; final int[] c; final float[] wd; final boolean[] dash;
        final float[][] lw; final String[] lt; final int[] lc;
        float step = 0; // 등고선 간격(m) · 0 = 없음
        float early = 0; // 임시 등고선 간격(m) · 0 = 없음 (충분히 재면 저절로 사라지고 정밀한 선만 남음)
        boolean[] terrain; // 앱이 보낸 선 가운데 지형(등고선·격자)인 것
        boolean[] fill; // 안쪽이 더 높은 닫힌 등고선 → 옅게 칠함 (겹칠수록 진해져 높은 곳이 진하게 보임) · null = 없음
        Lines(float[][] w, int[] c, float[] wd, boolean[] dash, float[][] lw, String[] lt, int[] lc) { this.w = w; this.c = c; this.wd = wd; this.dash = dash; this.lw = lw; this.lt = lt; this.lc = lc; }
    }
    static final int RIDGE = 0xFFFFE066, VALLEY = 0xFF2F6BFF, MESH = 0xEDFFDC; // MESH: 색만 (진하기는 따로)
    static final float CELL = 0.025f, MESH_W = 1.0f, MESH_BIG_W = 1.4f, BAND_W = 9f;
    private static final int N = 280, GRID = 8, HALF = N / 2 - 2, M = 2 * HALF + 1; // 지도 한 변 7m · 격자 20cm · M = 뽑아 쓰는 창
    private static final float MIN_D = 0.25f, MAX_D = 6f, CLIFF = 0.06f;            // 옆 칸과 6cm 넘게 차이 나면 다른 표면
    private static final double FLOOR = 0.1, SURE = 0.4; // FLOOR: 평균으로 안 줄어드는 치우침(한 장 오차의 비율) · SURE: 등고선을 그릴 칸의 오차 한도(줄 간격의 비율)
    private static final int MAX_VERTS = 18000;

    // 높이 지도 (돌려 쓰는 배열: 칸 번호를 N으로 나눈 나머지 자리에 저장하고 원래 번호를 같이 기억)
    private final float[] hgt = new float[N * N], wt = new float[N * N]; private final int[] tx = new int[N * N], tz = new int[N * N]; private final byte[] strike = new byte[N * N];
    private final float[] sumH = new float[N * N], sumD = new float[N * N], sumC = new float[N * N]; private final int[] cnt = new int[N * N];
    private final List<double[]> planes = new ArrayList<>(); // 바닥·책상 면 {a, b, c}: y = a + b·x + c·z
    private float lastStep = 0, lastLo = Float.NaN, lastHi;

    /** depth: 미터(0 = 모름) · fx…cy: 깊이 영상 px 단위 · m: 카메라→세계 4×4 (열 우선, OpenGL) */
    Lines compute(float[] depth, int w, int h, float fx, float fy, float cx, float cy, float[] m) { return compute(depth, null, w, h, fx, fy, cx, cy, m); }
    /** conf: 점마다 믿을 만한 정도 0~1 (없으면 null) */
    Lines compute(float[] depth, float[] conf, int w, int h, float fx, float fy, float cx, float cy, float[] m) {
        insert(depth, conf, w, h, fx, fy, cx, cy, m);
        return extract(m);
    }
    /** 쌓기만 (빠름: 깊이 영상마다) · 선은 lines()로 가끔 */
    void add(float[] depth, float[] conf, int w, int h, float fx, float fy, float cx, float cy, float[] m) { insert(depth, conf, w, h, fx, fy, cx, cy, m); }
    Lines lines(float[] m) { return extract(m); }
    /** 지금 보이는 사물 표면(옆면 포함)에도 선을 감쌈: 매끈한 깊이 한 장 */
    Lines lines(float[] m, float[] depth, int w, int h, float fx, float fy, float cx, float cy) { view = depth == null ? null : new View(depth, w, h, fx, fy, cx, cy, m); try { return extract(m); } finally { view = null; } }

    // ---------- 공·홀 자리: 합쳐진 표면으로 ----------
    private static final class Snap { final float[] h, sg; final int ox, oz; Snap(float[] h, float[] sg, int ox, int oz) { this.h = h; this.sg = sg; this.ox = ox; this.oz = oz; } }
    private volatile Snap snap;
    /** (x, z) 둘레 r0~r1 고리의 땅을 평면으로 → {높이, x기울기, z기울기, 오차} · 공이나 홀 구멍 자체는 빼고 봄 · 못 재면 null */
    float[] ground(float x, float z, float r0, float r1) {
        Snap s = snap; if (s == null) return null; int R = (int) Math.ceil(r1 / CELL), i0 = Math.round(x / CELL) - s.ox, j0 = Math.round(z / CELL) - s.oz; double[] A = new double[6], b = new double[3], p = new double[3]; int n = 0, all = 0; double g = 0, rs = 0;
        for (int it = 0; it < 2; it++) { A = new double[6]; b = new double[3]; n = all = 0; g = rs = 0;
            for (int j = -R; j <= R; j++) for (int i = -R; i <= R; i++) {
                int u = i0 + i, v = j0 + j; double a = (s.ox + u) * CELL - x, c = (s.oz + v) * CELL - z, d = Math.hypot(a, c); if (d < r0 || d > r1) continue; all++; if (u < 0 || v < 0 || u >= M || v >= M) continue; int k = v * M + u; float y = s.h[k]; if (y != y) continue;
                double e = y - (p[0] + p[1] * a + p[2] * c); if (it > 0 && Math.abs(e) > 0.02) continue; A[0]++; A[1] += a; A[2] += c; A[3] += a * a; A[4] += a * c; A[5] += c * c; b[0] += y; b[1] += y * a; b[2] += y * c; g += s.sg[k]; rs += e * e; n++;
            }
            if (n < all * 0.6 || n < 20) return null; p = solve3(A[0], A[1], A[2], A[3], A[4], A[5], b); if (p == null || Math.hypot(p[1], p[2]) > 0.6) return null; }
        return new float[]{(float) p[0], (float) p[1], (float) p[2], (float) Math.sqrt(g / n * g / n * 0.25 + rs / n / 9)};
    }
    /** 카메라 c에서 점 g를 지나는 시선이 '땅 + off' 면과 만나는 곳의 땅 위치 {x, y, z, 수평 오차} (공 = 공 반지름, 홀 = 0) */
    float[] land(float[] c, float[] g, float off) {
        float x = g[0], z = g[2]; float[] p = null; float dx = g[0] - c[0], dy = g[1] - c[1], dz = g[2] - c[2]; double t = 1, den = 1;
        for (int it = 0; it < 4; it++) { p = ground(x, z, 0.075f, 0.2f); if (p == null) return null; den = dy - p[1] * dx - p[2] * dz; if (den > -1e-3) return null; t = (p[0] + off - c[1] + p[1] * (c[0] - x) + p[2] * (c[2] - z)) / den; if (!(t > 0.3 && t < 3)) return null; x = (float) (c[0] + t * dx); z = (float) (c[2] + t * dz); }
        p = ground(x, z, 0.075f, 0.2f); return p == null ? null : new float[]{x, p[0], z, (float) (p[3] * Math.hypot(dx, dz) / -den)};
    }

    // ---------- 1) 쌓기 ----------
    private void insert(float[] depth, float[] conf, int w, int h, float fx, float fy, float cx, float cy, float[] m) {
        int st = Math.max(1, Math.round(Math.max(w, h) / 160f)), W = w / st, H = h / st, n = W * H;
        float[] d = new float[n], cf = new float[n];
        for (int v = 0; v < H; v++) for (int u = 0; u < W; u++) { float q = depth[v * st * w + u * st], g = conf == null ? 1 : conf[v * st * w + u * st]; d[v * W + u] = q >= MIN_D && q <= MAX_D && g >= 0.3f ? q : 0; cf[v * W + u] = g; }
        fx /= st; fy /= st; cx /= st; cy /= st;
        float[] X = new float[n], Y = new float[n], Z = new float[n];
        for (int v = 0; v < H; v++) for (int u = 0; u < W; u++) {
            int k = v * W + u; float q = d[k]; if (q <= 0) continue;
            float x = q * (u - cx) / fx, y = q * (cy - v) / fy, z = -q;
            X[k] = m[0] * x + m[4] * y + m[8] * z + m[12]; Y[k] = m[1] * x + m[5] * y + m[9] * z + m[13]; Z[k] = m[2] * x + m[6] * y + m[10] * z + m[14];
        }
        List<Integer> hit = new ArrayList<>(); shots++;
        for (int v = 3; v < H - 3; v++) for (int u = 3; u < W - 3; u++) {
            int k = v * W + u, a = k - 3, b = k + 3, c = k - 3 * W, e = k + 3 * W;
            if (!joined(d, a, k) || !joined(d, k, b) || !joined(d, c, k) || !joined(d, k, e)) continue; // 물체 가장자리(깊이가 섞여 부정확)는 뺌
            float ax = X[b] - X[a], ay = Y[b] - Y[a], az = Z[b] - Z[a], bx = X[e] - X[c], by = Y[e] - Y[c], bz = Z[e] - Z[c];
            float nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
            if (ny * ny < 0.2f * (nx * nx + ny * ny + nz * nz)) { int ix = Math.round(X[k] / CELL), iz = Math.round(Z[k] / CELL), q = Math.floorMod(iz, N) * N + Math.floorMod(ix, N); if (wx[q] != ix || wz[q] != iz) { wx[q] = ix; wz[q] = iz; wallN[q] = lieN[q] = 0; } wallN[q]++; wallT[q] = shots; continue; } // 벽처럼 선 면(63°↑)은 위에서 본 지도에 넣지 않음
            { int ix = Math.round(X[k] / CELL), iz = Math.round(Z[k] / CELL), q = Math.floorMod(iz, N) * N + Math.floorMod(ix, N); if (wx[q] == ix && wz[q] == iz) lieN[q]++; }
            // 멀수록 한 점이 덮는 땅이 넓음 → 그만큼 둘레 칸에도 (표면 기울기를 따라 높이를 맞춰서)
            float gx = -nx / ny, gz = -nz / ny, foot = d[k] * d[k] / Math.max(0.3f, m[13] - Y[k]) / fy; int r = Math.min(2, Math.round(foot * 0.55f / CELL)), ix0 = Math.round(X[k] / CELL), iz0 = Math.round(Z[k] / CELL);
            for (int jz = -r; jz <= r; jz++) for (int jx = -r; jx <= r; jx++) {
                int ix = ix0 + jx, iz = iz0 + jz, q = Math.floorMod(iz, N) * N + Math.floorMod(ix, N);
                if (cnt[q] > 0 && (tx[q] != ix || tz[q] != iz)) continue;
                if (cnt[q] == 0) { if (tx[q] != ix || tz[q] != iz) { tx[q] = ix; tz[q] = iz; wt[q] = 0; strike[q] = 0; } hit.add(q); }
                cnt[q]++; sumH[q] += Y[k] + gx * (ix * CELL - X[k]) + gz * (iz * CELL - Z[k]); sumD[q] += d[k]; sumC[q] += cf[k];
            }
        }
        align(hit, m[12], m[14]);
        for (int q : hit) {
            float hq = sumH[q] / cnt[q], s = (float) tol(sumD[q] / cnt[q]), wq = sumC[q] / cnt[q] / (s * s);
            sumH[q] = sumD[q] = sumC[q] = 0; cnt[q] = 0;
            if (wt[q] > 0 && Math.abs(hq - hgt[q]) > Math.max(0.05f, 3 * s)) { if (++strike[q] < 3) continue; wt[q] = 0; } // 물건이 치워지거나 놓임 → 3번 이어지면 새로
            strike[q] = 0; hgt[q] = wt[q] == 0 ? hq : hgt[q] + (hq - hgt[q]) * wq / (wt[q] + wq); wt[q] = Math.min(wt[q] + wq, 8e5f);
        }
    }
    // 프레임 맞추기: 한 장마다 통째로 뜨거나 기우는 오차(거리 비율 · 자세)를 쌓인 지도와 비교해 뺌 → 겹칠 때 뭉개지지 않음
    //  첫 장이 기준이 되지 않게, 지도도 1/n만큼 새 장 쪽으로 옮김 (= 치우침까지 모든 장의 평균)
    private int frames = 0, shots = 0; private final int[] wx = new int[N * N], wz = new int[N * N], wallN = new int[N * N], wallT = new int[N * N], lieN = new int[N * N]; // 사물 옆면이 서 있는 칸

    private void align(List<Integer> hit, float cx, float cz) {
        double[] p = new double[3]; double lim = 0.06; int used = 0;
        for (int it = 0; it < 4; it++) {
            double[] A = new double[6], b = new double[3]; used = 0;
            for (int q : hit) {
                if (wt[q] <= 0) continue; double x = tx[q] * CELL - cx, z = tz[q] * CELL - cz, e = hgt[q] - sumH[q] / cnt[q], res = e - (p[0] + p[1] * x + p[2] * z); if (Math.abs(res) > lim) continue;
                double t = tol(sumD[q] / cnt[q]), w = 1 / (t * t + 1 / wt[q]); A[0] += w; A[1] += w * x; A[2] += w * z; A[3] += w * x * x; A[4] += w * x * z; A[5] += w * z * z; b[0] += w * e; b[1] += w * e * x; b[2] += w * e * z; used++;
            }
            if (used < 250) { frames = Math.max(1, frames); return; }
            double k = A[0] * 1e-3; p = solve3(A[0], A[1], A[2], A[3] + k, A[4], A[5] + k, b); if (p == null) return; lim = Math.max(0.02, lim * 0.6);
        }
        if (Math.abs(p[0]) > 0.08 || Math.hypot(p[1], p[2]) > 0.06) return; // 너무 크면 다른 표면
        frames = Math.min(frames + 1, 200); double g = 1.0 / frames;
        for (int q : hit) sumH[q] += cnt[q] * (1 - g) * (p[0] + p[1] * (tx[q] * CELL - cx) + p[2] * (tz[q] * CELL - cz));
        for (int q = 0; q < hgt.length; q++) if (wt[q] > 0) { double x = tx[q] * CELL - cx, z = tz[q] * CELL - cz; if (x * x + z * z < 25) hgt[q] -= (float) (g * (p[0] + p[1] * x + p[2] * z)); }
    }
    private static double[] solve3(double a, double b, double c, double d, double e, double f, double[] v) { // 대칭 [a b c; b d e; c e f]
        double A = d * f - e * e, B = c * e - b * f, C = b * e - c * d, D = a * A + b * B + c * C; if (Math.abs(D) < 1e-12) return null;
        return new double[]{(A * v[0] + B * v[1] + C * v[2]) / D, (B * v[0] + (a * f - c * c) * v[1] + (b * c - a * e) * v[2]) / D, (C * v[0] + (b * c - a * e) * v[1] + (a * d - b * b) * v[2]) / D};
    }
    static double tol(double d) { return 0.006 + 0.004 * d * d; } // 깊이 한 장의 오차 (0.6m ≈ 0.7cm · 2m ≈ 2.2cm)
    private static boolean joined(float[] d, int a, int b) { return d[a] > 0 && d[b] > 0 && Math.abs(d[a] - d[b]) < Math.max(0.05f, 0.1f * Math.min(d[a], d[b])); }

    // ---------- 2) 다듬고 3) 그리기 ----------
    private Lines extract(float[] m) {
        int ox = Math.round(m[12] / CELL) - HALF, oz = Math.round(m[14] / CELL) - HALF, n = M * M;
        float[] h = new float[n], sg = new float[n]; Arrays.fill(h, Float.NaN);
        for (int j = 0; j < M; j++) for (int i = 0; i < M; i++) {
            int ix = ox + i, iz = oz + j, q = Math.floorMod(iz, N) * N + Math.floorMod(ix, N), k = j * M + i;
            if (wt[q] <= 0 || tx[q] != ix || tz[q] != iz) continue;
            double x = ix * CELL - m[12], y = hgt[q] - m[13], z = iz * CELL - m[14];
            h[k] = hgt[q]; sg[k] = (float) Math.max(1 / Math.sqrt(wt[q]), FLOOR * tol(Math.sqrt(x * x + y * y + z * z))); // 평균 낸 뒤 남은 오차 (치우침은 평균으로 안 줄어서 아래 한도를 둠)
        }
        // 사물 옆면이 선 칸과 그 둘레는 지도에서 뺌 → 바닥과 윗면이 섞여 가짜 비탈이 생기지 않음 (옆면 선은 drape가 그림)
        boolean[] wall = new boolean[n]; for (int j = 1; j < M - 1; j++) for (int i = 1; i < M - 1; i++) { int ix = ox + i, iz = oz + j, q = Math.floorMod(iz, N) * N + Math.floorMod(ix, N); if (wx[q] == ix && wz[q] == iz && wallN[q] >= 3 && wallN[q] > lieN[q] && shots - wallT[q] < 40) for (int b = -1; b <= 1; b++) for (int a = -1; a <= 1; a++) wall[(j + b) * M + i + a] = true; }
        for (int k = 0; k < n; k++) if (wall[k]) h[k] = Float.NaN;
        fill(h, sg, wall);
        h = smooth2(h, 7); curve(h, sg, 6, 0.6); curve(h, sg, 12, 0.4);
        boolean[] level = new boolean[n]; flatten(h, sg, level, ox, oz);
        h = smooth(h, 1);

        // 높이 범위(색) · 등고선 간격: 60cm 네모마다 높이 차를 보고 그 안에 6줄쯤 · 남은 오차보다 촘촘하게는 안 그림
        float[] ys = new float[n], ss = new float[n]; int c = 0; for (int k = 0; k < n; k++) if (h[k] == h[k]) { ys[c] = h[k]; ss[c++] = sg[k]; }
        Out o = new Out(); if (c < 60) { drape(o, null, ox, oz, Float.NaN, 0); return o.done(); } // 지도가 아직 없어도 보이는 표면에는 바로 선을 그림
        Arrays.sort(ys, 0, c); Arrays.sort(ss, 0, c); float lo = ys[(int) (c * 0.03f)], hi = ys[(int) (c * 0.97f)]; if (hi - lo < 0.02f) hi = lo + 0.02f;
        if (!Float.isNaN(lastLo) && Math.abs(lo - lastLo) < 0.2f && Math.abs(hi - lastHi) < 0.2f) { lo = lastLo + (lo - lastLo) * 0.2f; hi = lastHi + (hi - lastHi) * 0.2f; }
        lastLo = lo; lastHi = hi;
        float want = relief(h, level) / 6, min = ss[c * 3 / 10] / (float) SURE * 0.95f, step = pick(want, min);
        if (lastStep > 0 && (pick(want * 1.2f, min * 1.15f) == lastStep || pick(want / 1.2f, min / 1.15f) == lastStep)) step = lastStep; // 간격이 왔다 갔다 하지 않게
        lastStep = step;

        h = trim(h); // 재지 못한 곳 바로 옆(7cm)은 덜 정확해서 선을 안 그림
        float ds = drape(o, h, ox, oz, lo, hi); boolean things = ds > 0; if (things && step > ds) step = ds; // 사물이 있으면 윗면·둘레도 옆면과 같은 간격 → 옆에서 위까지 한 벌의 고리로 이어짐
        creases(o, h, ox, oz);
        float[] full = h; snap = new Snap(full, sg, ox, oz); h = h.clone(); for (int k = 0; k < n; k++) if (sg[k] > SURE * step) h[k] = Float.NaN; // 아직 덜 잰 칸(오차가 줄 간격에 비해 큼)에는 등고선을 안 그림 · 격자만
        TreeMap<Integer, List<float[]>> main = iso(h, level, ox, oz, step, 0, zero(lo, step)); int levels = 0; TreeMap<Integer, float[]> big = new TreeMap<>(), small = new TreeMap<>();
        int k0 = zero(lo, step); float base = k0 * step; // 높이 0 = 가장 낮은 땅 → 숫자가 바닥에서 잰 높이 · 굵은 줄은 거기서 5줄마다
        for (Map.Entry<Integer, List<float[]>> en : main.entrySet()) {
            boolean idx = Math.floorMod(en.getKey() - k0, 5) == 0; if (things && en.getKey() == k0) continue; float y = en.getKey() * step; // 바닥 높이 그대로인 줄은 잡음이라 뺌
            int col = heightColor((y - lo) / (hi - lo)); float[] best = null; boolean any = false;
            for (float[] p : en.getValue()) { float L = length(p); if (L < 0.16f || (things && L < 0.3f && Math.hypot(p[0] - p[p.length - 3], p[2] - p[p.length - 1]) > 1e-4)) continue; any = true; o.add(p, col, idx ? 2.6f : 1.4f, false); if (higherInside(p, h, ox, oz)) o.fillLast(); if (L > 0.4f && (best == null || L > length(best))) best = p; }
            if (any) levels++;
            if (best != null) (idx ? big : small).put(en.getKey(), best);
        }
        // 높이 숫자: 가장 높은 곳에서 내 쪽으로 내려오는 비탈을 따라 한 줄로 (지형도처럼) · 굵은 줄 먼저, 자리가 없으면 화면에서 가는 줄 숫자부터 빠짐
        int pk = -1; for (int k = 0; k < n; k++) if (h[k] == h[k] && !level[k] && (pk < 0 || h[k] > h[pk])) pk = k;
        for (TreeMap<Integer, float[]> t : java.util.Arrays.asList(big, small)) for (Map.Entry<Integer, float[]> en : t.entrySet()) o.labelAt(en.getValue(), pk < 0 ? 0 : onRay(en.getValue(), x(pk, ox), z(pk, oz), m[12], m[14]), cm(en.getKey() * step - base), t == big ? 0xB3141E18 : 0x73141E18);
        // 간곡선: 줄이 적은 완만한 표면이면 반 칸 높이를 점선으로
        if (levels > 0 && levels < 6 && step / 2 >= min * 0.5f) for (Map.Entry<Integer, List<float[]>> en : iso(h, level, ox, oz, step, 0.5f, k0).entrySet())
            for (float[] p : en.getValue()) if (length(p) > 0.3f) o.add(p, heightColor(((en.getKey() + 0.5f) * step - lo) / (hi - lo)), 1.1f, true);
        float early = levels < 6 && step > 0.021f ? early(o, full, sg, level, ox, oz, want, min, levels > 0 ? step : 1f, lo, hi) : 0;
        mesh(o, full, ox, oz, things ? 0.3f : levels < 3 && early == 0 ? 1f : 0.45f);
        Lines r = o.done(); r.step = levels > 0 ? step : 0; r.early = early; return r;
    }
    // 임시 등고선: 처음 몇 장은 오차가 커서 촘촘한 줄을 못 믿음 → 넓게(1m) 매끈하게 맞춘 면에서 옅고 가는 줄을 먼저 보여 줌 · 더 재면 정밀한 줄로 바뀜
    private float early(Out o, float[] full, float[] sg, boolean[] level, int ox, int oz, float want, float min, float step, float lo, float hi) {
        float s = pick(want, Math.max(0.02f, min * 0.4f)); if (s >= step * 0.9f) return 0; // 남은 오차보다 촘촘하게는 안 그림 · 정밀한 줄이 2cm가 되면 더는 안 씀
        float[] p = full.clone(); curve(p, sg, 20, 1.5); int n = 0;
        for (Map.Entry<Integer, List<float[]>> en : iso(p, level, ox, oz, s, 0, zero0(lo, s)).entrySet()) { float y = en.getKey() * s; if (Math.abs(y / step - Math.rint(y / step)) < 0.01) continue; boolean any = false; // 정밀한 줄과 겹치는 높이는 뺌
            for (float[] l : en.getValue()) if (length(l) > 0.4f) { o.add(l, heightColor((y - lo) / (hi - lo)) & 0xFFFFFF | 0x99000000, EARLY_W, false); any = true; } if (any) n++; }
        return n > 0 ? s : 0;
    }
    static final float EARLY_W = 1.2f;
    private static int zero0(float lo, float s) { return Math.round(lo / s); }
    // ---------- 사물 감싸기 ----------
    private static final class View { final float[] d, m; final int w, h; final float fx, fy, cx, cy; View(float[] d, int w, int h, float fx, float fy, float cx, float cy, float[] m) { this.d = d; this.w = w; this.h = h; this.fx = fx; this.fy = fy; this.cx = cx; this.cy = cy; this.m = m; } }
    private View view;
    /** 위에서 본 지도에 없는 표면(사물 옆면 · 아직 안 쌓인 곳)에 깊이 영상에서 바로 선을 뽑음: 같은 높이를 이은 선이 사물을 감쌈 + 20cm 바탕 격자 */
    private float drape(Out o, float[] map, int ox, int oz, float lo, float hi) { // 돌려줌: 쓴 간격(m) · 0 = 선 면이 없음
        View q = view; if (q == null) return 0; int st = Math.max(1, Math.round(Math.max(q.w, q.h) / 160f)), W = q.w / st, H = q.h / st, n = W * H; float fx = q.fx / st, fy = q.fy / st, cx = q.cx / st, cy = q.cy / st; float[] m = q.m, d = new float[n];
        for (int v = 0; v < H; v++) for (int u = 0; u < W; u++) { float z = q.d[v * st * q.w + u * st]; d[v * W + u] = z >= MIN_D && z <= MAX_D ? z : 0; }
        // 1/거리는 평평한 면에서 영상 좌표에 정비례 → 마주 보는 짝과 평균 내도 면이 휘지 않음 · 사물 가장자리는 넘지 않음
        int[] E = {1, W, W + 1, W - 1};
        for (int t = 0; t < 8; t++) { float[] a = d.clone(); for (int v = 1; v < H - 1; v++) for (int u = 1; u < W - 1; u++) { int k = v * W + u; if (a[k] <= 0) continue; float s = 4 / a[k], w = 4; for (int p = 0; p < 4; p++) { int e = E[p]; if (close(a, k - e, k) && close(a, k, k + e)) { float g = p < 2 ? 2 : 1; s += g / a[k - e] + g / a[k + e]; w += 2 * g; } } d[k] = w / s; } }
        float[] X = new float[n], Y = new float[n], Z = new float[n]; boolean[] ok = new boolean[n], fl = new boolean[n], fX = new boolean[n], fZ = new boolean[n]; float yl = 1e9f, yh = -1e9f; int steep = 0;
        for (int v = 0; v < H; v++) for (int u = 0; u < W; u++) { int k = v * W + u; float z = d[k]; if (z <= 0) continue; float a = z * (u - cx) / fx, b = z * (cy - v) / fy; X[k] = m[0] * a + m[4] * b - m[8] * z + m[12]; Y[k] = m[1] * a + m[5] * b - m[9] * z + m[13]; Z[k] = m[2] * a + m[6] * b - m[10] * z + m[14]; }
        for (int v = 1; v < H - 1; v++) for (int u = 1; u < W - 1; u++) {
            int k = v * W + u; if (!close(d, k - 1, k) || !close(d, k, k + 1) || !close(d, k - W, k) || !close(d, k, k + W)) continue;
            float ax = X[k + 1] - X[k - 1], ay = Y[k + 1] - Y[k - 1], az = Z[k + 1] - Z[k - 1], bx = X[k + W] - X[k - W], by = Y[k + W] - Y[k - W], bz = Z[k + W] - Z[k - W];
            float nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx, L = (float) Math.sqrt(nx * nx + ny * ny + nz * nz); if (L < 1e-9f) continue; nx /= L; ny /= L; nz /= L;
            if (map != null && ny * ny > 0.4f) { int i = Math.round(X[k] / CELL) - ox, j = Math.round(Z[k] / CELL) - oz; if (i >= 0 && j >= 0 && i < M && j < M) { float y = map[j * M + i]; if (y == y && Math.abs(y - Y[k]) < 0.03f) continue; } } // 지도에 있는 곳은 더 정밀한 지도 선을 씀
            ok[k] = true; fl[k] = ny * ny < 0.97f; if (ny * ny < 0.4f) steep++; fX[k] = ny * ny > 0.6f && nx * nx < 0.6f; fZ[k] = ny * ny > 0.6f && nz * nz < 0.6f; yl = Math.min(yl, Y[k]); yh = Math.max(yh, Y[k]); // 면과 나란한 방향의 값은 잡음만 그리므로 뺌
        }
        if (yh < yl) return 0; if (lo != lo) { lo = yl; hi = yh; } float top = Math.max(hi, yh), s = 0.02f, rng = Math.max(0.02f, top - lo); // 사물 높이에 맞춰 간격: 2 · 5cm
        if (yh - yl > 0.55f) s = 0.05f; int z0 = Math.round(lo / s);  
        for (Map.Entry<Integer, List<float[]>> en : march(Y, ok, fl, d, W, H, s, X, Y, Z).entrySet()) { boolean idx = Math.floorMod(en.getKey() - z0, 5) == 0; float[] b = null; for (float[] p : en.getValue()) { float L = length(p); if (L < 0.1f) continue; o.add(p, heightColor((en.getKey() * s - lo) / rng), idx ? 2.6f : 1.4f, false); if (L > 0.25f && (b == null || L > length(b))) b = p; } if (b != null && idx) o.label(b, cm((en.getKey() - z0) * s), 0xB3141E18); }
        float g = GRID * CELL; int col = 0x60 << 24 | MESH;
        for (int a = 0; a < 2; a++) for (List<float[]> ls : march(a == 0 ? X : Z, ok, a == 0 ? fX : fZ, d, W, H, g, X, Y, Z).values()) for (float[] p : ls) if (length(p) > 0.15f) o.add(p, col, MESH_W, false);
        return steep > 40 ? s : 0;
    }
    // 영상 격자 위에서 값 f가 step의 배수인 곳을 3차원 선으로
    private static TreeMap<Integer, List<float[]>> march(float[] f, boolean[] ok, boolean[] use, float[] d, int W, int H, float step, float[] X, float[] Y, float[] Z) {
        Map<Integer, Map<Integer, int[]>> links = new HashMap<>(); int[] cut = new int[4];
        for (int v = 0; v < H - 1; v++) for (int u = 0; u < W - 1; u++) {
            int a = v * W + u, b = a + 1, c = a + W + 1, e = a + W; if (!ok[a] || !ok[b] || !ok[c] || !ok[e] || !(use[a] || use[c]) || !(use[b] || use[e]) || !close(d, a, b) || !close(d, b, c) || !close(d, c, e) || !close(d, e, a)) continue;
            float f0 = f[a], f1 = f[b], f2 = f[c], f3 = f[e]; int l0 = (int) Math.ceil(Math.min(Math.min(f0, f1), Math.min(f2, f3)) / step), l1 = (int) Math.floor(Math.max(Math.max(f0, f1), Math.max(f2, f3)) / step); if (l1 - l0 > 3) continue;
            for (int l = l0; l <= l1; l++) { float lv = l * step; int n = 0; if ((f0 < lv) != (f1 < lv)) cut[n++] = 2 * a; if ((f1 < lv) != (f2 < lv)) cut[n++] = 2 * b + 1; if ((f3 < lv) != (f2 < lv)) cut[n++] = 2 * e; if ((f0 < lv) != (f3 < lv)) cut[n++] = 2 * a + 1; if (n < 2) continue;
                Map<Integer, int[]> g = links.get(l); if (g == null) links.put(l, g = new HashMap<>()); link(g, cut[0], cut[1]); if (n == 4) link(g, cut[2], cut[3]); }
        }
        TreeMap<Integer, List<float[]>> out = new TreeMap<>();
        for (Map.Entry<Integer, Map<Integer, int[]>> en : links.entrySet()) { Map<Integer, int[]> g = en.getValue(); float lv = en.getKey() * step; List<float[]> res = new ArrayList<>(); Set<Integer> used = new HashSet<>();
            for (int pass = 0; pass < 2; pass++) for (Map.Entry<Integer, int[]> s : g.entrySet()) { if (used.contains(s.getKey()) || (pass == 0 && s.getValue()[1] >= 0)) continue; List<Integer> ch = new ArrayList<>(); int cur = s.getKey();
                while (cur >= 0 && used.add(cur)) { ch.add(cur); int[] nb = g.get(cur); cur = nb[0] >= 0 && !used.contains(nb[0]) ? nb[0] : nb[1] >= 0 && !used.contains(nb[1]) ? nb[1] : -1; } if (ch.size() < 5) continue;
                float[] p = new float[ch.size() * 3]; int i = 0; for (int id : ch) { int k = id >> 1, k2 = (id & 1) == 0 ? k + 1 : k + W; float t = (lv - f[k]) / (f[k2] - f[k]); p[i++] = X[k] + (X[k2] - X[k]) * t; p[i++] = Y[k] + (Y[k2] - Y[k]) * t; p[i++] = Z[k] + (Z[k2] - Z[k]) * t; } res.add(thin(relax(p, 4, pass == 1), pass == 1)); }
            out.put(en.getKey(), res); }
        return out;
    }
    private static boolean close(float[] d, int a, int b) { return d[a] > 0 && d[b] > 0 && Math.abs(d[a] - d[b]) < Math.max(0.03f, 0.025f * Math.min(d[a], d[b])); } // 사물 윤곽에서 뒤 배경으로 선이 새지 않게 좁게
    // 닫힌 고리 안쪽이 바깥보다 높은가 (봉우리)
    private static boolean higherInside(float[] p, float[] h, int ox, int oz) {
        int e = p.length - 3; if (e < 12 || Math.hypot(p[0] - p[e], p[2] - p[e + 2]) > 1e-4) return false; int vote = 0;
        for (int i = 3; i < e; i += Math.max(3, e / 24 * 3)) { float tx = p[i + 3] - p[i - 3], tz = p[i + 5] - p[i - 1], L = (float) Math.hypot(tx, tz); if (L < 1e-5f) continue; float nx = -tz / L * 2.5f * CELL, nz = tx / L * 2.5f * CELL, a = at(h, p[i] + nx, p[i + 2] + nz, ox, oz), b = at(h, p[i] - nx, p[i + 2] - nz, ox, oz); if (a != a || b != b) continue; vote += (a > b) == inside(p, p[i] + nx, p[i + 2] + nz) ? 1 : -1; }
        return vote > 0;
    }
    private static float at(float[] h, float x, float z, int ox, int oz) { int i = Math.round(x / CELL) - ox, j = Math.round(z / CELL) - oz; return i < 0 || j < 0 || i >= M || j >= M ? Float.NaN : h[j * M + i]; }
    static boolean inside(float[] p, float x, float z) { boolean in = false; for (int i = 0, j = p.length - 3; i < p.length; j = i, i += 3) if ((p[i + 2] > z) != (p[j + 2] > z) && x < (p[j] - p[i]) * (z - p[i + 2]) / (p[j + 2] - p[i + 2]) + p[i]) in = !in; return in; }
    // 꼭대기(px, pz)에서 카메라 쪽으로 내려오는 방향에 가장 가까운 점
    private static int onRay(float[] p, float px, float pz, float cx, float cz) { double L = Math.hypot(cx - px, cz - pz), ux = (cx - px) / L, uz = (cz - pz) / L, b = 1e9; int r = 0; for (int i = 0; i < p.length; i += 3) { double a = (p[i] - px) * ux + (p[i + 2] - pz) * uz, c = Math.abs((p[i] - px) * uz - (p[i + 2] - pz) * ux) + (a < 0 ? 1 : 0); if (c < b) { b = c; r = i; } } return r; }
    /** ARCore가 찾은 바닥(평면)의 다각형 안에만 까는 격자 · poly: 세계 좌표 [x, y, z, …] */
    static Lines floorIn(List<float[]> polys) {
        Out o = new Out(); float g = GRID * CELL;
        for (float[] p : polys) { float x0 = 1e9f, x1 = -1e9f, z0 = 1e9f, z1 = -1e9f; for (int i = 0; i < p.length; i += 3) { x0 = Math.min(x0, p[i]); x1 = Math.max(x1, p[i]); z0 = Math.min(z0, p[i + 2]); z1 = Math.max(z1, p[i + 2]); }
            for (int a = 0; a < 2; a++) { float lo = a == 0 ? x0 : z0, hi = a == 0 ? x1 : z1, s0 = a == 0 ? z0 : x0, s1 = a == 0 ? z1 : x1; for (int i = (int) Math.ceil(lo / g); i * g <= hi && hi - lo < 20; i++) { List<Float> run = new ArrayList<>(); for (float t = s0; t <= s1 + 0.05f; t += 0.05f) { float x = a == 0 ? i * g : t, z = a == 0 ? t : i * g; if (t <= s1 && inside(p, x, z)) { run.add(x); run.add(p[1]); run.add(z); } else { if (run.size() >= 12) { float[] q = new float[run.size()]; for (int k = 0; k < q.length; k++) q[k] = run.get(k); o.add(q, (i % 5 == 0 ? 0xB0 : 0x70) << 24 | MESH, i % 5 == 0 ? MESH_BIG_W : MESH_W, false); } run.clear(); } } } } }
        return o.done();
    }
    private int zeroK = 0; private float zeroS = 0;
    private int zero(float lo, float step) { if (zeroS != step || Math.abs(lo / step - zeroK) > 0.8f) { zeroS = step; zeroK = Math.round(lo / step); } return zeroK; } // 경계에서 숫자가 왔다 갔다 하지 않게
    private static String cm(float v) { float q = Math.round(v * 1000) / 10f; return (q >= 0 ? "+" : "−") + (q == Math.rint(q) ? String.valueOf(Math.abs(Math.round(q))) : String.format(Locale.US, "%.1f", Math.abs(q))) + "cm"; }
    private static float pick(float want, float min) { for (float s : new float[]{0.005f, 0.01f, 0.02f, 0.05f}) if (s >= min && want <= s * 1.5f) return s; return 0.10f; }
    private static boolean same(float a, float b) { return Math.abs(a - b) < CLIFF; } // NaN이면 false

    // 작은 빈칸(16cm까지): 둘레가 같은 표면일 때만 이웃 평균으로
    private static void fill(float[] h, float[] sg, boolean[] wall) {
        for (int it = 0; it < 4; it++) {
            float[] o = h.clone();
            for (int j = 1; j < M - 1; j++) for (int i = 1; i < M - 1; i++) {
                int k = j * M + i; if (o[k] == o[k] || wall[k]) continue;
                float s = 0, g = 0, lo = 1e9f, hi = -1e9f; int c = 0;
                for (int b = -1; b <= 1; b++) for (int a = -1; a <= 1; a++) { int q = k + b * M + a; if (o[q] != o[q]) continue; s += o[q]; g = Math.max(g, sg[q]); lo = Math.min(lo, o[q]); hi = Math.max(hi, o[q]); c++; }
                if (c >= 4 && hi - lo < CLIFF) { h[k] = s / c; sg[k] = g * 1.2f; }
            }
        }
    }
    // 굴곡 맞춤: 둘레 (2R+1)칸을 이차 곡면으로 맞춰(기울기·휨을 그대로 따름), 남은 오차 안에서 맞는 곳만 그 값으로 → 진짜 굴곡은 안 눌리고 넓게 뭉친 잡음만 줄어듦
    private static final int[][] PW = {{0, 0}, {1, 0}, {0, 1}, {2, 0}, {1, 1}, {0, 2}};
    private static void curve(float[] h, float[] sg, int R, double T) {
        int S = M + 1, NM = 15; double[][] mo = new double[NM][S * S], rh = new double[6][S * S]; int[][] at = new int[5][5]; int c0 = 0; int[] pa = new int[NM], pb = new int[NM];
        for (int d = 0; d <= 4; d++) for (int b = 0; b <= d; b++) { at[d - b][b] = c0; pa[c0] = d - b; pb[c0++] = b; }
        double mean = 0; int cn = 0; for (float v : h) if (v == v) { mean += v; cn++; } if (cn == 0) return; mean /= cn;
        double[] px = new double[5], pz = new double[5];
        for (int j = 0; j < M; j++) for (int i = 0; i < M; i++) {
            int k = j * M + i, q = (j + 1) * S + i + 1; boolean ok = h[k] == h[k]; double x = (i - HALF) / 32.0, z = (j - HALF) / 32.0, y = ok ? h[k] - mean : 0; px[0] = pz[0] = 1; for (int e = 1; e < 5; e++) { px[e] = px[e - 1] * x; pz[e] = pz[e - 1] * z; }
            for (int e = 0; e < NM; e++) mo[e][q] = (ok ? px[pa[e]] * pz[pb[e]] : 0) + mo[e][q - 1] + mo[e][q - S] - mo[e][q - S - 1];
            for (int e = 0; e < 6; e++) rh[e][q] = (ok ? px[PW[e][0]] * pz[PW[e][1]] * y : 0) + rh[e][q - 1] + rh[e][q - S] - rh[e][q - S - 1];
        }
        float[] f = new float[h.length]; Arrays.fill(f, Float.NaN); double[] W = new double[NM], V = new double[6]; double[][] A = new double[6][7];
        for (int j = 0; j < M; j += 2) for (int i = 0; i < M; i += 2) { // 한 칸 걸러 계산하고 사이는 이어 줌
            int k = j * M + i; if (h[k] != h[k]) continue;
            int i0 = Math.max(0, i - R), i1 = Math.min(M, i + R + 1), j0 = Math.max(0, j - R), j1 = Math.min(M, j + R + 1), a = j1 * S + i1, b = j0 * S + i1, c = j1 * S + i0, e = j0 * S + i0;
            for (int q = 0; q < NM; q++) W[q] = mo[q][a] - mo[q][b] - mo[q][c] + mo[q][e]; for (int q = 0; q < 6; q++) V[q] = rh[q][a] - rh[q][b] - rh[q][c] + rh[q][e];
            if (W[0] < (2 * R + 1) * (2 * R + 1) * 0.45) continue;
            // 창 가운데로 옮긴 좌표로 정규방정식 (수치 안정)
            double x0 = (i - HALF) / 32.0, z0 = (j - HALF) / 32.0; shift(W, V, x0, z0, at, A); double v = solveAt0(A); if (v == v) f[k] = (float) (v + mean);
        }
        for (int j = 0; j < M; j += 2) for (int i = 1; i < M - 1; i += 2) { int k = j * M + i; if (h[k] == h[k]) f[k] = (f[k - 1] + f[k + 1]) / 2; }
        for (int j = 1; j < M - 1; j += 2) for (int i = 0; i < M; i++) { int k = j * M + i; if (h[k] == h[k]) f[k] = (f[k - M] + f[k + M]) / 2; }
        // 얼마나 달라졌나를 둘레 평균으로 보고, 오차 수준이면 받아들임
        double[] sum = new double[S * S]; int[] num = new int[S * S]; for (int k = 0; k < h.length; k++) { int a = (k / M + 1) * S + k % M + 1; double v = 0; int c = 0; if (f[k] == f[k]) { double d = (f[k] - h[k]) / sg[k]; v = Math.min(9, d * d); c = 1; } sum[a] = v + sum[a - 1] + sum[a - S] - sum[a - S - 1]; num[a] = c + num[a - 1] + num[a - S] - num[a - S - 1]; }
        int Q = Math.max(2, R / 3);
        for (int k = 0; k < h.length; k++) { if (f[k] != f[k]) continue;
            int i0 = Math.max(0, k % M - Q), i1 = Math.min(M, k % M + Q + 1), j0 = Math.max(0, k / M - Q), j1 = Math.min(M, k / M + Q + 1), a = j1 * S + i1, b = j0 * S + i1, c = j1 * S + i0, e = j0 * S + i0;
            double q = Math.sqrt((sum[a] - sum[b] - sum[c] + sum[e]) / Math.max(1, num[a] - num[b] - num[c] + num[e])), w = 1 - Math.max(0, Math.min(1, (q - T) / T)); h[k] += (float) ((f[k] - h[k]) * w); }
    }
    private static final int[][] C = {{1}, {1, 1}, {1, 2, 1}, {1, 3, 3, 1}, {1, 4, 6, 4, 1}};
    private static void shift(double[] W, double[] V, double x0, double z0, int[][] at, double[][] A) {
        double[] a = {1, -x0, x0 * x0, -x0 * x0 * x0, x0 * x0 * x0 * x0}, b = {1, -z0, z0 * z0, -z0 * z0 * z0, z0 * z0 * z0 * z0}; double[][] m = new double[5][5];
        for (int i = 0; i < 5; i++) for (int j = 0; i + j < 5; j++) { double s = 0; for (int p = 0; p <= i; p++) for (int q = 0; q <= j; q++) s += C[i][p] * a[i - p] * C[j][q] * b[j - q] * W[at[p][q]]; m[i][j] = s; }
        for (int r = 0; r < 6; r++) { for (int c = 0; c < 6; c++) A[r][c] = m[PW[r][0] + PW[c][0]][PW[r][1] + PW[c][1]]; }
        A[0][6] = V[0]; A[1][6] = V[1] - x0 * V[0]; A[2][6] = V[2] - z0 * V[0]; A[3][6] = V[3] - 2 * x0 * V[1] + x0 * x0 * V[0]; A[4][6] = V[4] - x0 * V[2] - z0 * V[1] + x0 * z0 * V[0]; A[5][6] = V[5] - 2 * z0 * V[2] + z0 * z0 * V[0];
    }
    // 가운데 값만 필요: 마지막 미지수(상수항)가 남도록 뒤에서부터 지움
    private static double solveAt0(double[][] A) {
        for (int p = 5; p > 0; p--) { double d = A[p][p]; if (d < 1e-9) return Double.NaN; for (int r = 0; r < p; r++) { double f = A[r][p] / d; for (int c = 0; c < p; c++) A[r][c] -= f * A[p][c]; A[r][6] -= f * A[p][6]; } }
        return A[0][0] > 1e-3 * 36 ? A[0][6] / A[0][0] : Double.NaN;
    }
    // 두 번 다듬기: 깎여 나간 만큼(원래 − 다듬은 것)도 다듬어 되돌림 → 잡음만 줄고 꼭대기·바닥이 낮아지지 않음
    private static float[] smooth2(float[] h, int times) {
        float[] a = smooth(h, times), d = new float[h.length]; for (int k = 0; k < d.length; k++) d[k] = h[k] - a[k]; d = smooth(d, times); for (int k = 0; k < d.length; k++) a[k] += d[k]; return a;
    }
    // 3×3 부드럽게: 가운데를 두고 마주 보는 짝이 둘 다 같은 표면일 때만 → 경사·가장자리가 치우치지 않음
    private static float[] smooth(float[] h, int times) {
        for (int t = 0; t < times; t++) {
            float[] o = h.clone();
            for (int j = 1; j < M - 1; j++) for (int i = 1; i < M - 1; i++) {
                int k = j * M + i; float q = h[k]; if (q != q) continue; float s = 4 * q, w = 4;
                for (int p = 0; p < 4; p++) { int e = p == 0 ? 1 : p == 1 ? M : p == 2 ? M + 1 : M - 1; float a = h[k - e], b = h[k + e], g = p < 2 ? 2 : 1; if (same(a, q) && same(b, q)) { s += g * (a + b); w += 2 * g; } }
                o[k] = s / w;
            }
            h = o;
        }
        return h;
    }
    // 넓은 평면(최대 2개)을 찾아, 남은 오차만큼만 벗어난 칸을 그 면에 맞춤 → 평지에서 선이 구불거리지 않음 (오차보다 크게 솟은 곳은 그대로)
    private void flatten(float[] h, float[] sg, boolean[] level, int ox, int oz) {
        int[] id = new int[M * M / 3 + 1]; int n = 0; for (int k = 0; k < h.length && n < id.length; k += 3) if (h[k] == h[k]) id[n++] = k;
        if (n < 60) { planes.clear(); return; }
        Random rnd = new Random(11); boolean[] taken = new boolean[n]; int left = n; List<double[]> found = new ArrayList<>();
        for (int pass = 0; pass < 2 && left > n / 4; pass++) {
            double[] best = null; int bestN = 0;
            for (int it = -planes.size(); it < 60; it++) {
                double[] p = it < 0 ? planes.get(-it - 1) : fit3(id[rnd.nextInt(n)], id[rnd.nextInt(n)], id[rnd.nextInt(n)], h, ox, oz);
                if (p == null || Math.hypot(p[1], p[2]) > 0.3) continue;
                int c = 0; for (int i = 0; i < n; i++) if (!taken[i] && Math.abs(res(p, id[i], h, ox, oz)) < 1.5 * sg[id[i]]) c++;
                if (c > bestN) { bestN = c; best = p; }
            }
            if (best == null || bestN < n / 4) break; // 넓은 면이 아니면(둔덕·천) 건드리지 않음
            for (int r = 0; r < 3; r++) { double[] q = fitAll(best, id, n, taken, sg, h, ox, oz); if (q != null) best = q; }
            double sx = 0, sz = 0; int c = 0;
            for (int i = 0; i < n; i++) if (!taken[i] && Math.abs(res(best, id[i], h, ox, oz)) < 2.5 * sg[id[i]]) { taken[i] = true; left--; sx += x(id[i], ox); sz += z(id[i], oz); c++; }
            if (c == 0) break; sx /= c; sz /= c;
            for (double[] q : planes) if (Math.abs(q[0] - best[0] + (q[1] - best[1]) * sx + (q[2] - best[2]) * sz) < 0.02 && Math.hypot(q[1] - best[1], q[2] - best[2]) < 0.03) { for (int i = 0; i < 3; i++) best[i] = q[i] + (best[i] - q[i]) * 0.25; break; }
            found.add(best);
        }
        planes.clear(); planes.addAll(found);
        if (found.isEmpty()) return;
        // 한 칸이 아니라 둘레 50cm가 다 평평할 때만 맞춤 → 둔덕 자락이 눌려 가짜 골이 생기지 않음 (둘레 평균은 누적합으로)
        int S = M + 1, R = 10; double[] sum = new double[S * S]; int[] num = new int[S * S]; float[] rs = new float[h.length]; byte[] wh = new byte[h.length];
        for (int k = 0; k < h.length; k++) {
            int a = (k / M + 1) * S + k % M + 1; double v = 0; int c = 0;
            if (h[k] == h[k]) { double r = 1e9; for (int q = 0; q < found.size(); q++) { double e = res(found.get(q), k, h, ox, oz); if (Math.abs(e) < Math.abs(r)) { r = e; wh[k] = (byte) q; } } rs[k] = (float) r; v = Math.min(9, r * r / (sg[k] * sg[k])); c = 1; }
            sum[a] = v + sum[a - 1] + sum[a - S] - sum[a - S - 1]; num[a] = c + num[a - 1] + num[a - S] - num[a - S - 1];
        }
        float[] rq = new float[h.length]; int in = 0, all = 0;
        for (int k = 0; k < h.length; k++) {
            if (h[k] != h[k]) continue;
            int i0 = Math.max(0, k % M - R), i1 = Math.min(M, k % M + R + 1), j0 = Math.max(0, k / M - R), j1 = Math.min(M, k / M + R + 1), a = j1 * S + i1, b = j0 * S + i1, c = j1 * S + i0, e = j0 * S + i0;
            rq[k] = (float) Math.sqrt((sum[a] - sum[b] - sum[c] + sum[e]) / Math.max(1, num[a] - num[b] - num[c] + num[e])); all++; if (rq[k] < 0.8f) in++;
        }
        // 거의 전부가 면 위에 있으면(바닥·책상) 넉넉히, 아니면(굴곡 있는 그린) 아주 잘 맞는 곳만 면에 맞춤 → 완만한 굴곡이 눌리지 않음
        double cov = Math.max(0, Math.min(1, (in / (double) Math.max(1, all) - 0.65) / 0.17)), T = 0.2 + 0.65 * cov * cov * (3 - 2 * cov);
        for (int k = 0; k < h.length; k++) {
            if (h[k] != h[k]) continue; double w = 1 - Math.max(0, Math.min(1, (rq[k] - T) / T)); w = w * w * (3 - 2 * w); double[] p = found.get(wh[k]);
            h[k] -= (float) (rs[k] * w); level[k] = w > 0.9 && Math.hypot(p[1], p[2]) < 0.004;
        }
    }
    private static float x(int k, int ox) { return (ox + k % M) * CELL; }
    private static float z(int k, int oz) { return (oz + k / M) * CELL; }
    private static double res(double[] p, int k, float[] h, int ox, int oz) { return h[k] - (p[0] + p[1] * x(k, ox) + p[2] * z(k, oz)); }
    private static double[] fit3(int i, int j, int k, float[] h, int ox, int oz) {
        double ax = x(j, ox) - x(i, ox), az = z(j, oz) - z(i, oz), ay = h[j] - h[i], bx = x(k, ox) - x(i, ox), bz = z(k, oz) - z(i, oz), by = h[k] - h[i], D = ax * bz - az * bx; if (Math.abs(D) < 0.02) return null;
        double b = (ay * bz - az * by) / D, c = (ax * by - ay * bx) / D; return new double[]{h[i] - b * x(i, ox) - c * z(i, oz), b, c};
    }
    private static double[] fitAll(double[] p, int[] id, int n, boolean[] taken, float[] sg, float[] h, int ox, int oz) {
        double s = 0, sx = 0, sy = 0, sz = 0, xx = 0, zz = 0, xz = 0, xy = 0, zy = 0;
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < n; i++) {
                int k = id[i]; if (taken[i] || Math.abs(res(p, k, h, ox, oz)) >= 2 * sg[k]) continue; double w = 1e-4 / (sg[k] * sg[k]);
                if (pass == 0) { s += w; sx += w * x(k, ox); sy += w * h[k]; sz += w * z(k, oz); } else { double a = x(k, ox) - sx, b = h[k] - sy, e = z(k, oz) - sz; xx += w * a * a; zz += w * e * e; xz += w * a * e; xy += w * a * b; zy += w * e * b; }
            }
            if (pass == 0) { if (s <= 0) return null; sx /= s; sy /= s; sz /= s; }
        }
        double D = xx * zz - xz * xz; if (D < 1e-9) return null; double b = (xy * zz - zy * xz) / D, c = (zy * xx - xy * xz) / D; return new double[]{sy - b * sx - c * sz, b, c};
    }
    private static float[] trim(float[] h) {
        for (int t = 0; t < 3; t++) { float[] o = h.clone(); for (int k = 0; k < h.length; k++) { int i = k % M, j = k / M; if (i == 0 || j == 0 || i == M - 1 || j == M - 1 || h[k - 1] != h[k - 1] || h[k + 1] != h[k + 1] || h[k - M] != h[k - M] || h[k + M] != h[k + M]) o[k] = Float.NaN; } h = o; }
        return h;
    }
    private static float relief(float[] h, boolean[] level) {
        List<Float> r = new ArrayList<>(); int B = 24;
        for (int j = 0; j + B <= M; j += B) for (int i = 0; i + B <= M; i += B) {
            float lo = 1e9f, hi = -1e9f; int c = 0;
            for (int b = 0; b < B; b++) for (int a = 0; a < B; a++) { int k = (j + b) * M + i + a; if (h[k] != h[k] || level[k]) continue; lo = Math.min(lo, h[k]); hi = Math.max(hi, h[k]); c++; }
            if (c > B * B / 3) r.add(hi - lo);
        }
        if (r.isEmpty()) return 0.04f; Collections.sort(r); return r.get(r.size() * 6 / 10);
    }

    // 높이가 (l + off)·step인 곳을 이은 선 (마칭 스퀘어 → 이어 붙인 매끈한 곡선)
    private static TreeMap<Integer, List<float[]>> iso(float[] h, boolean[] level, int ox, int oz, float step, float off, int k0) {
        Map<Integer, Map<Integer, int[]>> links = new HashMap<>(); int[] cut = new int[4];
        for (int v = 0; v < M - 1; v++) for (int u = 0; u < M - 1; u++) {
            int a = v * M + u, b = a + 1, c = a + M + 1, e = a + M; float f0 = h[a], f1 = h[b], f2 = h[c], f3 = h[e];
            if (!same(f0, f1) || !same(f1, f2) || !same(f2, f3) || !same(f3, f0) || (level[a] && level[b] && level[c] && level[e])) continue;
            float mn = Math.min(Math.min(f0, f1), Math.min(f2, f3)), mx = Math.max(Math.max(f0, f1), Math.max(f2, f3));
            int l0 = (int) Math.ceil(mn / step - off), l1 = (int) Math.floor(mx / step - off); boolean steep = mx - mn > 3 * step; // 가파른 옆면은 계곡선만
            for (int l = l0; l <= l1; l++) {
                if (steep && (Math.floorMod(l - k0, 5) != 0 || off > 0)) continue;
                float lv = (l + off) * step; int n = 0;
                if ((f0 < lv) != (f1 < lv)) cut[n++] = 2 * a; if ((f1 < lv) != (f2 < lv)) cut[n++] = 2 * b + 1; // 변 번호: 가로 2k · 세로 2k+1 (옆 칸과 공유)
                if ((f3 < lv) != (f2 < lv)) cut[n++] = 2 * e; if ((f0 < lv) != (f3 < lv)) cut[n++] = 2 * a + 1;
                if (n < 2) continue;
                Map<Integer, int[]> g = links.get(l); if (g == null) links.put(l, g = new HashMap<>());
                link(g, cut[0], cut[1]); if (n == 4) link(g, cut[2], cut[3]);
            }
        }
        TreeMap<Integer, List<float[]>> out = new TreeMap<>();
        for (Map.Entry<Integer, Map<Integer, int[]>> en : links.entrySet()) {
            Map<Integer, int[]> g = en.getValue(); float lv = (en.getKey() + off) * step; List<float[]> res = new ArrayList<>(); Set<Integer> used = new HashSet<>();
            for (int pass = 0; pass < 2; pass++) for (Map.Entry<Integer, int[]> s : g.entrySet()) { // 열린 줄의 끝점부터 → 남은 것은 닫힌 고리
                if (used.contains(s.getKey()) || (pass == 0 && s.getValue()[1] >= 0)) continue;
                List<Integer> chain = new ArrayList<>(); int cur = s.getKey();
                while (cur >= 0 && used.add(cur)) { chain.add(cur); int[] nb = g.get(cur); cur = nb[0] >= 0 && !used.contains(nb[0]) ? nb[0] : nb[1] >= 0 && !used.contains(nb[1]) ? nb[1] : -1; }
                if (chain.size() < 4) continue;
                float[] p = new float[chain.size() * 3]; int i = 0;
                for (int id : chain) { int k = id >> 1, k2 = (id & 1) == 0 ? k + 1 : k + M; float t = (lv - h[k]) / (h[k2] - h[k]); p[i++] = x(k, ox) + (x(k2, ox) - x(k, ox)) * t; p[i++] = lv; p[i++] = z(k, oz) + (z(k2, oz) - z(k, oz)) * t; }
                res.add(thin(relax(p, 3, pass == 1), pass == 1));
            }
            out.put(en.getKey(), res);
        }
        return out;
    }
    private static void link(Map<Integer, int[]> g, int a, int b) { put(g, a, b); put(g, b, a); }
    private static void put(Map<Integer, int[]> g, int a, int b) { int[] n = g.get(a); if (n == null) g.put(a, new int[]{b, -1}); else if (n[1] < 0) n[1] = b; }
    // 톱니 펴기: 한 번은 당기고 한 번은 되밀어(Taubin) 고리가 쪼그라들지 않게
    private static float[] relax(float[] p, int times, boolean closed) {
        int n = p.length / 3; if (n < 4) return p;
        for (int t = 0; t < times * 2; t++) {
            float f = t % 2 == 0 ? 0.5f : -0.52f; float[] o = p.clone();
            for (int i = closed ? 0 : 1; i < (closed ? n : n - 1); i++) { int a = (i + n - 1) % n * 3, b = i * 3, c = (i + 1) % n * 3; for (int q = 0; q < 3; q++) p[b + q] = o[b + q] + f * ((o[a + q] + o[c + q]) / 2 - o[b + q]); }
        }
        return p;
    }
    // 점 줄이기(두 점에 하나) · 고리는 처음 점으로 닫음
    private static float[] thin(float[] p, boolean closed) {
        int n = p.length / 3; List<Integer> id = new ArrayList<>(); for (int i = 0; i < n; i += 2) id.add(i); if (closed) id.add(0); else if ((n - 1) % 2 != 0) id.add(n - 1);
        float[] o = new float[id.size() * 3]; int j = 0; for (int i : id) { o[j++] = p[i * 3]; o[j++] = p[i * 3 + 1]; o[j++] = p[i * 3 + 2]; } return o;
    }

    // 능선·골: 25cm 앞뒤와 비교해 볼록/오목하게 꺾이는 줄 (네 방향 중 가장 크게 꺾이는 쪽에서 최대인 칸을 이음)
    private static void creases(Out o, float[] h0, int ox, int oz) {
        float[] h = smooth(h0, 8), bend = new float[M * M]; byte[] dir = new byte[M * M]; int r = 10; int[] E = {1, M, M + 1, M - 1}; float th = 0.08f;
        for (int j = r; j < M - r; j++) for (int i = r; i < M - r; i++) {
            int k = j * M + i; if (h[k] != h[k]) continue;
            float[] all = new float[4];
            for (int q = 0; q < 4; q++) {
                int s = q < 2 ? r : 7, e = E[q] * s; float b = 2 * h[k] - h[k - e] - h[k + e]; if (b != b) continue;
                boolean peak = (h[k] - h[k - e]) * (h[k] - h[k + e]) > 0; // 양쪽이 다 낮아야 능선, 다 높아야 골 (경사가 시작되는 자락은 아님)
                b /= s * CELL * (q < 2 ? 1 : 1.4142f); all[q] = b; if (!peak || Math.abs(b) < th || Math.abs(b) <= Math.abs(bend[k])) continue; // 앞뒤 기울기 차이 (0.08 = 8%)
                boolean ok = true; for (int a = -s; a < s && ok; a++) ok = same(h[k + E[q] * a], h[k + E[q] * (a + 1)]);
                if (ok) { bend[k] = b; dir[k] = (byte) q; }
            }
            if (bend[k] != 0 && all[dir[k] ^ 1] / bend[k] > 0.6f) bend[k] = 0; // 사방이 똑같이 볼록한 둥근 꼭대기는 줄이 아님
        }
        boolean[] on = new boolean[M * M];
        for (int j = 5; j < M - 5; j++) for (int i = 5; i < M - 5; i++) {
            int k = j * M + i; float b = bend[k]; if (b == 0) continue; int e = E[dir[k]]; boolean top = true;
            for (int s = 1; s <= 4 && top; s++) top = !(bend[k + e * s] * b > 0 && Math.abs(bend[k + e * s]) > Math.abs(b)) && !(bend[k - e * s] * b > 0 && Math.abs(bend[k - e * s]) >= Math.abs(b));
            on[k] = top;
        }
        List<float[]> ps = new ArrayList<>(); final Map<float[], Boolean> kind = new java.util.IdentityHashMap<>();
        for (int k0 = 0; k0 < on.length; k0++) {
            if (!on[k0]) continue; ArrayDeque<Integer> line = new ArrayDeque<>(); line.add(k0); on[k0] = false;
            for (int side = 0; side < 2; side++) { int cur = k0; while ((cur = next(on, bend, cur)) >= 0) { on[cur] = false; if (side == 0) line.addLast(cur); else line.addFirst(cur); } }
            if (line.size() < 12) continue;
            float[] p = new float[line.size() * 3]; int c = 0; for (int q : line) { p[c++] = x(q, ox); p[c++] = h0[q]; p[c++] = z(q, oz); }
            for (int t = 0; t < 14; t++) { float[] a = p.clone(); for (int i = 3; i < p.length - 3; i++) p[i] = (a[i - 3] + 2 * a[i] + a[i + 3]) / 4; }
            p = thin(p, false); if (length(p) < 0.35f) continue; ps.add(p); kind.put(p, bend[k0] > 0);
        }
        Collections.sort(ps, (a, b) -> Float.compare(length(b), length(a))); boolean lr = false, lv = false;
        for (float[] p : ps.subList(0, Math.min(6, ps.size()))) {
            boolean ridge = kind.get(p); int col = ridge ? RIDGE : VALLEY; o.add(p, (col & 0xFFFFFF) | 0x38000000, BAND_W, false); o.add(p, col, 1.8f, false);
            if (ridge && !lr) { lr = true; o.label(p, "능선", 0xE68A6A00); } if (!ridge && !lv) { lv = true; o.label(p, "골", 0xE61F5F9F); }
        }
    }
    private static int next(boolean[] on, float[] bend, int k) {
        int u = k % M, v = k / M, best = -1, bd = 99;
        for (int j = -2; j <= 2; j++) for (int i = -2; i <= 2; i++) { int a = u + i, b = v + j; if (a < 0 || b < 0 || a >= M || b >= M) continue; int q = b * M + a; if (on[q] && bend[q] * bend[k] > 0 && i * i + j * j < bd) { bd = i * i + j * j; best = q; } }
        return best;
    }

    // 바탕 격자: 20cm마다 표면을 덮음 (평평해서 등고선이 없는 곳에도 늘 깔림) · 1m는 진하게 · 카메라 가까운 줄부터
    private static void mesh(Out o, float[] h, int ox, int oz, float strong) {
        for (int s = 0; s <= 2 * HALF; s++) for (int a = 0; a < 2; a++) {
            int i = HALF + (s % 2 == 0 ? s / 2 : -(s + 1) / 2), id = (a == 0 ? ox : oz) + i; if (i < 0 || i >= M || Math.floorMod(id, GRID) != 0) continue;
            boolean big = Math.floorMod(id, GRID * 5) == 0; int col = Math.round((big ? 0xD8 : 0x88) * strong) << 24 | MESH; int from = -1;
            for (int j = 0; j <= M; j++) {
                int k = a == 0 ? j * M + i : i * M + j, prev = a == 0 ? k - M : k - 1; boolean ok = j < M && h[k] == h[k], cont = ok && from >= 0 && same(h[k], h[prev]);
                if (from >= 0 && !cont) { if (j - from >= 6) o.add(run(h, a, i, from, j - 1, ox, oz), col, big ? MESH_BIG_W : MESH_W, false); from = -1; }
                if (ok && from < 0) from = j;
            }
        }
    }
    private static float[] run(float[] h, int a, int i, int j0, int j1, int ox, int oz) {
        int n = (j1 - j0 + 2) / 3 + 1; float[] p = new float[n * 3];
        for (int q = 0; q < n; q++) { int j = Math.min(j1, j0 + 3 * q), k = a == 0 ? j * M + i : i * M + j; p[q * 3] = x(k, ox); p[q * 3 + 1] = h[k]; p[q * 3 + 2] = z(k, oz); }
        return p;
    }

    static float length(float[] p) { float L = 0; for (int i = 3; i + 2 < p.length; i += 3) { float x = p[i] - p[i - 3], y = p[i + 1] - p[i - 2], z = p[i + 2] - p[i - 1]; L += (float) Math.sqrt(x * x + y * y + z * z); } return L; }
    // 낮음 파랑 → 가운데 흰색 → 높음 주황 (앱의 등고선 색과 같음)
    static int heightColor(float t) {
        t = Math.max(0, Math.min(1, t)); float q = t < 0.5f ? t * 2 : t * 2 - 1; int[] a = t < 0.5f ? new int[]{88, 180, 255} : new int[]{255, 255, 255}, b = t < 0.5f ? new int[]{255, 255, 255} : new int[]{255, 159, 67};
        return 0xFF000000 | Math.round(a[0] + (b[0] - a[0]) * q) << 16 | Math.round(a[1] + (b[1] - a[1]) * q) << 8 | Math.round(a[2] + (b[2] - a[2]) * q);
    }

    private static final class Out {
        final List<float[]> w = new ArrayList<>(), lw = new ArrayList<>(); final List<Integer> c = new ArrayList<>(), lc = new ArrayList<>(); final List<Float> wd = new ArrayList<>(); final List<Boolean> ds = new ArrayList<>(); final List<String> lt = new ArrayList<>(); int verts = 0;
        void add(float[] p, int col, float width, boolean dash) { if (verts + p.length / 3 > MAX_VERTS) return; verts += p.length / 3; w.add(p); c.add(col); wd.add(width); ds.add(dash); }
        final Set<Integer> fl = new HashSet<>(); void fillLast() { fl.add(w.size() - 1); }
        void label(float[] p, String t, int col) { labelAt(p, p.length / 6 * 3, t, col); }
        void labelAt(float[] p, int i, String t, int col) { lw.add(new float[]{p[i], p[i + 1] + 0.005f, p[i + 2]}); lt.add(t); lc.add(col); }
        Lines done() {
            int n = w.size(), k = lw.size(); int[] C = new int[n], LC = new int[k]; float[] D = new float[n]; boolean[] S = new boolean[n];
            for (int i = 0; i < n; i++) { C[i] = c.get(i); D[i] = wd.get(i); S[i] = ds.get(i); } for (int i = 0; i < k; i++) LC[i] = lc.get(i);
            Lines r = new Lines(w.toArray(new float[0][]), C, D, S, lw.toArray(new float[0][]), lt.toArray(new String[0]), LC); r.fill = new boolean[n]; for (int i : fl) if (i >= 0 && i < n) r.fill[i] = true; return r;
        }
    }
}
