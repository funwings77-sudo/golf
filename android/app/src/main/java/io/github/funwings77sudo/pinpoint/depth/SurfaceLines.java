package io.github.funwings77sudo.pinpoint.depth;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 🗺️ 깊이 영상 → 실제 표면(그린·사물)에 붙는 선 (안드로이드 클래스를 쓰지 않아 PC에서 테스트 가능)
 *  · 격자: 세계 좌표 x·z가 일정한 곳을 이은 선 → 표면을 천처럼 덮음
 *  · 등고선: 높이(y)가 같은 곳을 이은 선 (낮음 파랑 → 높음 주황)
 *  · 능선(노랑)·골(진한 파랑): 표면이 볼록/오목하게 꺾이는 줄
 *  앞뒤 물체 사이(깊이가 뚝 끊기는 곳)는 잇지 않음. 결과는 세계 좌표라 카메라가 움직여도 표면에 붙어 있음.
 */
final class SurfaceLines {
    /** 화면에 그릴 선 묶음 (한 번 만들면 바꾸지 않음 → GL·UI 스레드가 같이 봐도 안전) */
    static final class Lines {
        final float[][] w; final int[] c; final float[] wd; final boolean[] dash;
        final float[][] lw; final String[] lt; final int[] lc;
        Lines(float[][] w, int[] c, float[] wd, boolean[] dash, float[][] lw, String[] lt, int[] lc) { this.w = w; this.c = c; this.wd = wd; this.dash = dash; this.lw = lw; this.lt = lt; this.lc = lc; }
    }
    static final int RIDGE = 0xFFFFE066, VALLEY = 0xFF2F6BFF, MESH = 0x59FFFFFF;
    private static final float MIN_D = 0.25f, MAX_D = 6f;
    private static final double BEND = Math.toRadians(14), COS_BEND = Math.cos(BEND); // 이보다 크게 꺾여야 능선/골 (깊이 잡음보다 크게)
    private static final int MAX_VERTS = 9000;             // 매 화면 투영하는 점 수 제한

    private float[] ema; private float[] emaPose; private int emaW, emaH;

    /** depth: 미터(0 = 모름) · fx…cy: 깊이 영상 px 단위 · m: 카메라→세계 4×4 (열 우선, OpenGL) */
    Lines compute(float[] depth, int w, int h, float fx, float fy, float cx, float cy, float[] m) {
        // 큰 깊이 영상은 줄여서 계산 (긴 쪽 160px 안팎)
        int st = Math.max(1, Math.round(Math.max(w, h) / 160f)), W = w / st, H = h / st, n = W * H;
        float[] d = new float[n];
        for (int v = 0; v < H; v++) for (int u = 0; u < W; u++) { float q = depth[v * st * w + u * st]; d[v * W + u] = q >= MIN_D && q <= MAX_D ? q : 0; }
        fx /= st; fy /= st; cx /= st; cy /= st;
        d = smooth(smooth(d, W, H), W, H);
        steady(d, W, H, m);

        float[] X = new float[n], Y = new float[n], Z = new float[n];
        for (int v = 0; v < H; v++) for (int u = 0; u < W; u++) {
            int k = v * W + u; float q = d[k]; if (q <= 0) continue;
            float x = q * (u - cx) / fx, y = q * (cy - v) / fy, z = -q;
            X[k] = m[0] * x + m[4] * y + m[8] * z + m[12]; Y[k] = m[1] * x + m[5] * y + m[9] * z + m[13]; Z[k] = m[2] * x + m[6] * y + m[10] * z + m[14];
        }
        // 표면 기울기: 위를 보는 정도 up(1 = 바닥, 0 = 벽)
        float[] up = new float[n]; float[] slopes = new float[n], ds = new float[n], ys = new float[n]; int nu = 0;
        for (int v = 2; v < H - 2; v++) for (int u = 2; u < W - 2; u++) {
            int k = v * W + u, a = k - 2, b = k + 2, c = k - 2 * W, e = k + 2 * W;
            if (!joined(d, a, k) || !joined(d, k, b) || !joined(d, c, k) || !joined(d, k, e)) continue;
            float ax = X[b] - X[a], ay = Y[b] - Y[a], az = Z[b] - Z[a], bx = X[e] - X[c], by = Y[e] - Y[c], bz = Z[e] - Z[c];
            float nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx, L = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (L < 1e-9f) continue;
            up[k] = Math.abs(ny) / L;
            if (up[k] > 0.7f) { slopes[nu] = (float) Math.sqrt(1 - Math.min(1, up[k] * up[k])) / up[k]; ds[nu] = d[k]; ys[nu] = Y[k]; nu++; }
        }
        float medD = nu > 20 ? median(ds, nu) : 1.5f;
        // 등고선 간격: 보이는 바닥에 줄이 10개쯤 되게 2·5·10cm 중에서
        float want = nu > 20 ? median(slopes, nu) * medD * 1.2f / 10f : 0.05f, step = want <= 0.02f ? 0.02f : want <= 0.05f ? 0.05f : 0.10f;
        float mesh = medD < 1.2f ? 0.1f : medD < 2.5f ? 0.25f : 0.5f;
        float lo = 0, hi = 1;
        if (nu > 20) { float[] s = Arrays.copyOf(ys, nu); Arrays.sort(s); lo = s[(int) (nu * 0.05f)]; hi = s[(int) (nu * 0.95f)]; }
        if (hi - lo < 0.04f) { float c = (hi + lo) / 2; lo = c - 0.02f; hi = c + 0.02f; }

        Out o = new Out();
        // 중요한 것부터 (점 수 제한에 걸리면 격자가 먼저 빠짐)
        creases(o, d, X, Y, Z, W, H, fx, m);
        for (Map.Entry<Integer, List<float[]>> en : iso(Y, d, up, X, Y, Z, W, H, step, true).entrySet()) {
            boolean major = en.getKey() % 5 == 0; int col = heightColor((en.getKey() * step - lo) / (hi - lo));
            for (float[] p : en.getValue()) if (length(p) > 0.12f) o.add(p, col, major ? 2.6f : 1.6f, false);
        }
        for (float[] F : new float[][]{X, Z}) for (List<float[]> l : iso(F, d, up, X, Y, Z, W, H, mesh, false).values()) for (float[] p : l) if (length(p) > mesh * 0.6f) o.add(p, MESH, 1f, false);
        return o.done();
    }

    // 이웃한 두 점이 같은 표면인가 (깊이가 이어지는가)
    private static boolean joined(float[] d, int a, int b) { return d[a] > 0 && d[b] > 0 && Math.abs(d[a] - d[b]) < Math.max(0.04f, 0.08f * Math.min(d[a], d[b])); }

    // 5×5 평균 (같은 표면끼리만 → 물체 가장자리가 뭉개지지 않음)
    private static float[] smooth(float[] d, int W, int H) {
        float[] o = new float[d.length];
        for (int v = 0; v < H; v++) for (int u = 0; u < W; u++) {
            int k = v * W + u; if (d[k] <= 0) continue;
            float s = 0; int c = 0;
            // 가운데를 두고 마주 보는 두 점을 함께만 더함 → 비스듬한 바닥이 한쪽으로 치우치지 않음
            for (int j = -2; j <= 2; j++) for (int i = -2; i <= 2; i++) {
                int a = u + i, b = v + j, a2 = u - i, b2 = v - j;
                if (a < 0 || b < 0 || a >= W || b >= H || a2 < 0 || b2 < 0 || a2 >= W || b2 >= H) continue;
                int q = b * W + a, q2 = b2 * W + a2; if (!joined(d, k, q) || !joined(d, k, q2)) continue;
                s += d[q]; c++;
            }
            o[k] = c > 0 ? s / c : d[k];
        }
        return o;
    }

    // 휴대폰이 거의 멈춰 있으면 앞 영상과 섞어 떨림을 줄임 (움직이면 바로 새 값)
    private void steady(float[] d, int W, int H, float[] m) {
        boolean still = ema != null && emaW == W && emaH == H;
        if (still) {
            float dx = m[12] - emaPose[12], dy = m[13] - emaPose[13], dz = m[14] - emaPose[14];
            float cos = m[8] * emaPose[8] + m[9] * emaPose[9] + m[10] * emaPose[10], cosUp = m[4] * emaPose[4] + m[5] * emaPose[5] + m[6] * emaPose[6];
            still = dx * dx + dy * dy + dz * dz < 0.01f * 0.01f && cos > 0.99995f && cosUp > 0.99995f; // 1cm · 0.6°
        }
        if (still) for (int k = 0; k < d.length; k++) if (joined(d, k, k) && ema[k] > 0 && Math.abs(ema[k] - d[k]) < Math.max(0.04f, 0.08f * d[k])) d[k] = ema[k] + (d[k] - ema[k]) * 0.35f;
        if (!still) emaPose = m.clone(); // 기준 자세는 처음 것을 유지 → 아주 천천히 움직여도 어긋남이 쌓이지 않음
        ema = d.clone(); emaW = W; emaH = H;
    }

    // F가 step의 배수가 되는 곳을 이은 선 (마칭 스퀘어 → 이어 붙인 폴리라인)
    private static Map<Integer, List<float[]>> iso(float[] F, float[] d, float[] up, float[] X, float[] Y, float[] Z, int W, int H, float step, boolean contour) {
        Map<Integer, Map<Integer, int[]>> links = new HashMap<>(); // 높이 → (변 번호 → 이웃 변 2개)
        int[] cut = new int[4];
        for (int v = 0; v < H - 1; v++) for (int u = 0; u < W - 1; u++) {
            int a = v * W + u, b = a + 1, c = a + W + 1, e = a + W;
            if (!joined(d, a, b) || !joined(d, b, c) || !joined(d, c, e) || !joined(d, e, a)) continue;
            float f0 = F[a], f1 = F[b], f2 = F[c], f3 = F[e], mn = Math.min(Math.min(f0, f1), Math.min(f2, f3)), mx = Math.max(Math.max(f0, f1), Math.max(f2, f3));
            int l0 = (int) Math.ceil(mn / step), l1 = (int) Math.floor(mx / step);
            if (l1 - l0 > 6) continue; // 한 칸에 줄이 너무 많음 (너무 비스듬히 봄)
            boolean steep = contour && up[a] < 0.7f; // 벽·물건 옆면: 굵은 줄(5칸마다)만
            for (int l = l0; l <= l1; l++) {
                if (steep && l % 5 != 0) continue;
                float lv = l * step; int n = 0;
                // 변 번호: 가로 변 = 2k, 세로 변 = 2k+1 (옆 칸과 같은 번호를 공유)
                if ((f0 < lv) != (f1 < lv)) cut[n++] = 2 * a;
                if ((f1 < lv) != (f2 < lv)) cut[n++] = 2 * b + 1;
                if ((f3 < lv) != (f2 < lv)) cut[n++] = 2 * e;
                if ((f0 < lv) != (f3 < lv)) cut[n++] = 2 * a + 1;
                if (n < 2) continue;
                Map<Integer, int[]> g = links.get(l); if (g == null) links.put(l, g = new HashMap<>());
                link(g, cut[0], cut[1]); if (n == 4) link(g, cut[2], cut[3]);
            }
        }
        Map<Integer, List<float[]>> out = new HashMap<>();
        for (Map.Entry<Integer, Map<Integer, int[]>> en : links.entrySet()) {
            Map<Integer, int[]> g = en.getValue(); float lv = en.getKey() * step; List<float[]> res = new ArrayList<>();
            java.util.Set<Integer> used = new java.util.HashSet<>();
            for (int pass = 0; pass < 2; pass++) for (Map.Entry<Integer, int[]> s : g.entrySet()) { // 끝점부터 → 남은 것은 닫힌 고리
                if (used.contains(s.getKey()) || (pass == 0 && s.getValue()[1] >= 0)) continue;
                List<Integer> chain = new ArrayList<>(); int cur = s.getKey();
                while (cur >= 0 && used.add(cur)) { chain.add(cur); int[] nb = g.get(cur); cur = nb[0] >= 0 && !used.contains(nb[0]) ? nb[0] : nb[1] >= 0 && !used.contains(nb[1]) ? nb[1] : -1; }
                if (pass == 1 && chain.size() > 2) chain.add(chain.get(0));
                if (chain.size() < 3) continue;
                // 점 줄이기: 한 칸 걸러 (끝점은 유지)
                int keep = (chain.size() + 1) / 2 + (chain.size() % 2 == 0 ? 1 : 0), i = 0; float[] p = new float[keep * 3];
                for (int q = 0; q < chain.size(); q++) {
                    if (q % 2 != 0 && q != chain.size() - 1) continue;
                    int id = chain.get(q), k = id >> 1, k2 = (id & 1) == 0 ? k + 1 : k + W; float t = (lv - F[k]) / (F[k2] - F[k]);
                    p[i++] = X[k] + (X[k2] - X[k]) * t; p[i++] = Y[k] + (Y[k2] - Y[k]) * t; p[i++] = Z[k] + (Z[k2] - Z[k]) * t;
                }
                res.add(p);
            }
            out.put(en.getKey(), res);
        }
        return out;
    }
    private static void link(Map<Integer, int[]> g, int a, int b) { put(g, a, b); put(g, b, a); }
    private static void put(Map<Integer, int[]> g, int a, int b) { int[] n = g.get(a); if (n == null) g.put(a, new int[]{b, -1}); else if (n[1] < 0) n[1] = b; }

    // 능선·골: 네 방향 단면에서 가장 크게 꺾이는 점(그 방향으로 최대)을 이웃끼리 이음
    private static void creases(Out o, float[] d, float[] X, float[] Y, float[] Z, int W, int H, float fx, float[] m) {
        int n = W * H; float[] bend = new float[n]; byte[] dir = new byte[n];
        int[] du = {1, 0, 1, 1}, dv = {0, 1, 1, -1};
        for (int v = 0; v < H; v++) for (int u = 0; u < W; u++) {
            int k = v * W + u; if (d[k] <= 0) continue;
            int r = Math.max(4, Math.min(10, Math.round(0.12f * fx / d[k]))); // 약 12cm 앞뒤와 비교
            for (int q = 0; q < 4; q++) {
                int ua = u - du[q] * r, va = v - dv[q] * r, ub = u + du[q] * r, vb = v + dv[q] * r;
                if (ua < 0 || va < 0 || ub < 0 || vb < 0 || ua >= W || va >= H || ub >= W || vb >= H) continue;
                int a = va * W + ua, b = vb * W + ub; if (d[a] <= 0 || d[b] <= 0) continue;
                double ax = X[k] - X[a], ay = Y[k] - Y[a], az = Z[k] - Z[a], bx = X[b] - X[k], by = Y[b] - Y[k], bz = Z[b] - Z[k];
                double la = Math.sqrt(ax * ax + ay * ay + az * az), lb = Math.sqrt(bx * bx + by * by + bz * bz); if (la < 1e-4 || lb < 1e-4) continue;
                double cos = (ax * bx + ay * by + az * bz) / la / lb; if (cos > COS_BEND) continue; // 거의 곧음 (대부분 여기서 끝나 빠름)
                double ang = Math.acos(Math.max(-1, cos)); if (ang <= Math.abs(bend[k])) continue;
                boolean ok = true; // 사이가 모두 이어진 표면일 때만
                for (int i = -r; i < r && ok; i++) ok = joined(d, (v + dv[q] * i) * W + u + du[q] * i, (v + dv[q] * (i + 1)) * W + u + du[q] * (i + 1));
                if (!ok) continue;
                // 볼록: 가운데가 두 끝을 이은 줄보다 카메라 쪽
                double t = la / (la + lb), qx = X[a] + (X[b] - X[a]) * t - X[k], qy = Y[a] + (Y[b] - Y[a]) * t - Y[k], qz = Z[a] + (Z[b] - Z[a]) * t - Z[k];
                double s = qx * (X[k] - m[12]) + qy * (Y[k] - m[13]) + qz * (Z[k] - m[14]);
                bend[k] = (float) (s > 0 ? ang : -ang); dir[k] = (byte) q;
            }
        }
        boolean[] on = new boolean[n];
        for (int v = 3; v < H - 3; v++) for (int u = 3; u < W - 3; u++) {
            int k = v * W + u; float b = Math.abs(bend[k]); if (b < BEND) continue;
            int s = dv[dir[k]] * W + du[dir[k]]; boolean top = true;
            for (int i = 1; i <= 3 && top; i++) top = !(bend[k + s * i] * bend[k] > 0 && Math.abs(bend[k + s * i]) > b) && !(bend[k - s * i] * bend[k] > 0 && Math.abs(bend[k - s * i]) >= b);
            on[k] = top;
        }
        float[] bestR = null, bestV = null; float lr = 0.25f, lvv = 0.25f;
        List<float[]> ps = new ArrayList<>(); List<Boolean> kinds = new ArrayList<>();
        for (int k0 = 0; k0 < n; k0++) {
            if (!on[k0]) continue;
            java.util.ArrayDeque<Integer> line = new java.util.ArrayDeque<>(); line.add(k0); on[k0] = false;
            for (int side = 0; side < 2; side++) { int cur = k0; while ((cur = next(on, bend, d, cur, W, H)) >= 0) { on[cur] = false; if (side == 0) line.addLast(cur); else line.addFirst(cur); } }
            if (line.size() < 6) continue;
            int[] id = new int[line.size()]; int c = 0; for (int q : line) id[c++] = q;
            // 톱니 모양을 펴 줌: 앞뒤 2점 평균 · 두 칸마다 한 점
            int cnt = (id.length + 1) / 2 + (id.length % 2 == 0 ? 1 : 0), j = 0; float[] p = new float[cnt * 3];
            for (int i = 0; i < id.length; i++) {
                if (i % 2 != 0 && i != id.length - 1) continue;
                int w = Math.min(2, Math.min(i, id.length - 1 - i)); float sx = 0, sy = 0, sz = 0;
                for (int q = i - w; q <= i + w; q++) { sx += X[id[q]]; sy += Y[id[q]]; sz += Z[id[q]]; }
                p[j++] = sx / (2 * w + 1); p[j++] = sy / (2 * w + 1); p[j++] = sz / (2 * w + 1);
            }
            float L = length(p); if (L < 0.1f) continue;
            boolean ridge = bend[k0] > 0; ps.add(p); kinds.add(ridge);
            if (ridge && L > lr) { lr = L; bestR = p; } if (!ridge && L > lvv) { lvv = L; bestV = p; }
        }
        for (int i = 0; i < ps.size(); i++) o.add(ps.get(i), kinds.get(i) ? RIDGE : VALLEY, 3.4f, false);
        if (bestR != null) o.label(bestR, "능선", 0xE68A6A00); if (bestV != null) o.label(bestV, "골", 0xE61F5F9F);
    }
    private static int next(boolean[] on, float[] bend, float[] d, int k, int W, int H) {
        int u = k % W, v = k / W, best = -1; double bd = 99;
        for (int j = -2; j <= 2; j++) for (int i = -2; i <= 2; i++) {
            int a = u + i, b = v + j; if (a < 0 || b < 0 || a >= W || b >= H) continue;
            int q = b * W + a; if (!on[q] || bend[q] * bend[k] <= 0 || !joined(d, k, q)) continue;
            double r = i * i + j * j; if (r < bd) { bd = r; best = q; }
        }
        return best;
    }

    private static float median(float[] a, int n) { float[] s = Arrays.copyOf(a, n); Arrays.sort(s); return s[n / 2]; }
    static float length(float[] p) { float L = 0; for (int i = 3; i + 2 < p.length; i += 3) { float x = p[i] - p[i - 3], y = p[i + 1] - p[i - 2], z = p[i + 2] - p[i - 1]; L += (float) Math.sqrt(x * x + y * y + z * z); } return L; }
    // 낮음 파랑 → 가운데 흰색 → 높음 주황 (앱의 등고선 색과 같음)
    static int heightColor(float t) {
        t = Math.max(0, Math.min(1, t)); float[] a = t < 0.5f ? new float[]{88, 180, 255} : new float[]{255, 255, 255}, b = t < 0.5f ? new float[]{255, 255, 255} : new float[]{255, 159, 67}; float q = t < 0.5f ? t * 2 : t * 2 - 1;
        return 0xFF000000 | Math.round(a[0] + (b[0] - a[0]) * q) << 16 | Math.round(a[1] + (b[1] - a[1]) * q) << 8 | Math.round(a[2] + (b[2] - a[2]) * q);
    }

    private static final class Out {
        final List<float[]> w = new ArrayList<>(), lw = new ArrayList<>(); final List<Integer> c = new ArrayList<>(), lc = new ArrayList<>(); final List<Float> wd = new ArrayList<>(); final List<Boolean> ds = new ArrayList<>(); final List<String> lt = new ArrayList<>(); int verts = 0;
        void add(float[] p, int col, float width, boolean dash) { if (verts + p.length / 3 > MAX_VERTS) return; verts += p.length / 3; w.add(p); c.add(col); wd.add(width); ds.add(dash); }
        void label(float[] p, String t, int col) { int i = p.length / 6 * 3; lw.add(new float[]{p[i], p[i + 1] + 0.01f, p[i + 2]}); lt.add(t); lc.add(col); }
        Lines done() {
            int n = w.size(), k = lw.size(); int[] C = new int[n], LC = new int[k]; float[] D = new float[n]; boolean[] S = new boolean[n];
            for (int i = 0; i < n; i++) { C[i] = c.get(i); D[i] = wd.get(i); S[i] = ds.get(i); } for (int i = 0; i < k; i++) LC[i] = lc.get(i);
            return new Lines(w.toArray(new float[0][]), C, D, S, lw.toArray(new float[0][]), lt.toArray(new String[0]), LC);
        }
    }
}
