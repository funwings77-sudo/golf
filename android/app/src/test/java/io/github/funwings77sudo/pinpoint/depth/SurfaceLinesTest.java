package io.github.funwings77sudo.pinpoint.depth;

import static org.junit.Assert.*;
import java.util.Random;
import org.junit.Test;

/** 가짜 깊이 영상(광선 추적)으로 선이 실제 표면에 붙는지 확인 */
public class SurfaceLinesTest {
    static final int W = 160, H = 120; static final float F = 130, CX = 80, CY = 60;
    interface Sdf { double at(double x, double y, double z); } // 표면까지 거리(대략) · 0 = 표면
    // 눈높이 eye에서 앞(−z)을 아래로 pitch° 내려다보는 카메라
    static float[] pose(double eye, double pitch) {
        double a = Math.toRadians(-pitch), c = Math.cos(a), s = Math.sin(a);
        return new float[]{1, 0, 0, 0, 0, (float) c, (float) s, 0, 0, (float) -s, (float) c, 0, 0, (float) eye, 0, 1};
    }
    static float[] render(Sdf f, float[] m, double noise, long seed) {
        float[] d = new float[W * H]; Random r = new Random(seed);
        for (int v = 0; v < H; v++) for (int u = 0; u < W; u++) {
            double x = (u - CX) / F, y = (CY - v) / F, z = -1, wx = m[0] * x + m[4] * y + m[8] * z, wy = m[1] * x + m[5] * y + m[9] * z, wz = m[2] * x + m[6] * y + m[10] * z, t = 0.2;
            for (int i = 0; i < 300 && t < 8; i++) { double q = f.at(m[12] + wx * t, m[13] + wy * t, m[14] + wz * t); if (q < 1e-4) break; t += q * 0.7; }
            d[v * W + u] = t < 8 ? (float) (t * (1 + noise * r.nextGaussian())) : 0;
        }
        return d;
    }
    static SurfaceLines.Lines run(Sdf f, float[] m, double noise, int frames) {
        SurfaceLines s = new SurfaceLines(); SurfaceLines.Lines l = null; float[] c = render(f, m, 0, 1); Random r = new Random(5);
        for (int i = 0; i < frames; i++) { float[] d = c.clone(); for (int k = 0; k < d.length; k++) d[k] *= (float) (1 + noise * r.nextGaussian()); l = s.compute(d, W, H, F, F, CX, CY, m); }
        return l;
    }
    static boolean mesh(SurfaceLines.Lines l, int i) { return (l.c[i] & 0xFFFFFF) == SurfaceLines.MESH; }
    static boolean crease(SurfaceLines.Lines l, int i) { return l.wd[i] == 1.8f; }
    static int count(SurfaceLines.Lines l, int col) { int n = 0; for (int i = 0; i < l.c.length; i++) if (crease(l, i) && l.c[i] == col) n++; return n; }
    static double worst(Sdf g, SurfaceLines.Lines l) { double w = 0; for (float[] p : l.w) for (int k = 0; k < p.length; k += 3) w = Math.max(w, Math.abs(g.at(p[k], p[k + 1], p[k + 2]))); return w; }
    static final Sdf HILL = (x, y, z) -> y - (0.12 * Math.exp(-(x * x + (z + 1.6) * (z + 1.6)) / 0.35) - 0.01 * z);

    @Test public void contourMapOfMound() { // 높이 12cm 둔덕: 겹겹이 닫힌 등고선 · 굵은 줄에 높이 숫자 · 모든 선이 실제 표면 위
        SurfaceLines.Lines l = run(HILL, pose(1.5, 45), 0.01, 20); int closed = 0, contour = 0;
        for (int i = 0; i < l.w.length; i++) { if (mesh(l, i) || crease(l, i) || l.wd[i] == SurfaceLines.BAND_W) continue; contour++; float[] p = l.w[i]; int e = p.length - 3; if (Math.hypot(p[0] - p[e], p[2] - p[e + 2]) < 1e-5) closed++; for (int k = 1; k < p.length; k += 3) assertEquals("한 줄은 같은 높이", p[1], p[k], 1e-4); }
        System.out.println("mound step " + l.step + " contours " + contour + " closed " + closed + " worst " + worst(HILL, l));
        assertTrue("등고선 " + contour, contour >= 6); assertTrue("닫힌 고리 " + closed, closed >= 4); assertTrue("표면에서 " + worst(HILL, l), worst(HILL, l) < 0.015);
        boolean lab = false; for (String t : l.lt) lab |= t.endsWith("cm"); assertTrue("높이 숫자", lab);
    }
    // 실제 폰에 가까운 오차: 걸으며 여러 각도 · 장마다 거리 비율 1% · 자세 3mm/0.12° · 넓게 뭉친 깊이 오차 약 1% · 점 잡음 1%
    static SurfaceLines real(Sdf g, int frames, long seed, SurfaceLines.Lines[] out) {
        SurfaceLines s = new SurfaceLines(); Random r = new Random(seed);
        for (int i = 0; i < frames; i++) {
            float[] m = pose(1.45 + .08 * Math.sin(i * .5), 43 + 6 * Math.sin(i * .31)); m[12] = (float) (-.35 + .7 * (i * .6180339 % 1)); m[14] = (float) (.12 * Math.sin(i * .23)); float[] d = render(g, m, 0, 1); double sc = 1 + .01 * r.nextGaussian(); double[] a = new double[24]; for (int k = 0; k < 24; k++) a[k] = r.nextGaussian();
            for (int v = 0; v < H; v++) for (int u = 0; u < W; u++) { double lo = 0; for (int k = 0; k < 6; k++) lo += a[k * 4] * Math.sin((1 + k % 3) * u / 26. + a[k * 4 + 1] * 3 + (1 + k / 2) * v / 22. * Math.signum(a[k * 4 + 2])); d[v * W + u] *= (float) (sc * (1 + .004 * lo + .01 * r.nextGaussian())); }
            float[] q = m.clone(); double p = Math.toRadians(.12) * r.nextGaussian(), c = Math.cos(p), n = Math.sin(p); for (int k = 0; k < 3; k++) { q[4 + k] = (float) (m[4 + k] * c + m[8 + k] * n); q[8 + k] = (float) (m[8 + k] * c - m[4 + k] * n); } for (int k = 12; k < 15; k++) q[k] += (float) (.003 * r.nextGaussian());
            out[0] = s.compute(d, W, H, F, F, CX, CY, q);
        }
        return s;
    }
    @Test public void realisticErrors() { // 완만한 그린(±5cm 굴곡): 등고선 모양 오차 (전체가 똑같이 뜬 높이는 뺌)
        Sdf green = (x, y, z) -> y - (.03 * Math.sin(x * 1.3 + .4) + .025 * Math.sin(z * 1.7) + .02 * x - .015 * z); SurfaceLines.Lines[] o = new SurfaceLines.Lines[1]; SurfaceLines s = real(green, 40, 1, o); SurfaceLines.Lines l = o[0];
        java.util.List<Double> all = new java.util.ArrayList<>(), c = new java.util.ArrayList<>(); for (int i = 0; i < l.w.length; i++) if (mesh(l, i) || (!crease(l, i) && l.wd[i] != SurfaceLines.BAND_W)) for (int k = 0; k < l.w[i].length; k += 3) (mesh(l, i) ? all : c).add(green.at(l.w[i][k], l.w[i][k + 1], l.w[i][k + 2]));
        java.util.Collections.sort(all); double off = all.get(all.size() / 2), w = 0, q = 0; for (double e : c) { w = Math.max(w, Math.abs(e - off)); q += (e - off) * (e - off); } q = Math.sqrt(q / c.size()); System.out.printf("real green step %.3f rms %.1f max %.1f offset %.1f mm%n", l.step, q * 1000, w * 1000, off * 1000);
        assertTrue(c.size() > 100); assertTrue("rms " + q, q < 0.003); assertTrue("max " + w, w < 0.009); assertTrue(Math.abs(off) < 0.006);
        // 공·홀 자리: 시선이 땅에서 1cm 어긋난 점을 줘도 합쳐진 표면으로 제자리
        float[] cam = {0, 1.45f, 0}; double gy = .03 * Math.sin(.2 * 1.3 + .4) + .025 * Math.sin(-1.3 * 1.7) + .004 + .0195; float R = BallFinder.BALL_R; double t = 1.012; float[] hit = {(float) (.2 * t), (float) (1.45 + (gy + R - 1.45) * t), (float) (-1.3 * t)}, b = s.land(cam, hit, R);
        assertNotNull(b); System.out.printf("ball %.1f mm (est %.1f)%n", Math.hypot(b[0] - .2, b[2] + 1.3) * 1000, b[3] * 1000); assertEquals(.2, b[0], .006); assertEquals(-1.3, b[2], .008);
    }
    @Test public void moreFramesMorePrecise() { // 많이 쌓을수록 실제 표면에 가까워짐
        double a = rms(HILL, run(HILL, pose(1.5, 45), 0.02, 1)), b = rms(HILL, run(HILL, pose(1.5, 45), 0.02, 25)); System.out.println("rms 1 frame " + a + " → 25 frames " + b); assertTrue(b < a * 0.7 && b < 0.004);
    }
    static double rms(Sdf g, SurfaceLines.Lines l) { double s = 0; int n = 0; for (int i = 0; i < l.w.length; i++) if (mesh(l, i)) for (int k = 0; k < l.w[i].length; k += 3) { if (Math.abs(l.w[i][k]) > 0.8 || l.w[i][k + 2] > -0.9 || l.w[i][k + 2] < -2.3) continue; double e = g.at(l.w[i][k], l.w[i][k + 1], l.w[i][k + 2]); s += e * e; n++; } return Math.sqrt(s / n); }
    @Test public void contoursFromFirstFrames() { // 2% 기운 그린: 2장만 봐도 줄이 여럿 나오고 기운 방향과 맞음 · 충분히 재면 임시 줄은 없어짐
        Sdf g = (x, y, z) -> y + .02 * z - .01 * x; SurfaceLines.Lines[] out = new SurfaceLines.Lines[1]; real(g, 2, 5, out); int n = 0; double bad = 0, all = 0;
        for (int i = 0; i < out[0].w.length; i++) { if (out[0].wd[i] != SurfaceLines.EARLY_W) continue; n++; float[] p = out[0].w[i]; int e = p.length - 3; double a = p[e] - p[0], b = p[e + 2] - p[2], L = Math.hypot(a, b); all += L; bad += Math.abs(a * .01 - b * .02) / Math.hypot(.01, .02); }
        System.out.println("처음 2장 임시 등고선 " + n + "줄 · 간격 " + out[0].early * 100 + "cm · 방향 어긋남 " + Math.round(Math.toDegrees(Math.asin(bad / all))) + "°");
        assertTrue("줄 수 " + n, n >= 3); assertTrue("방향 " + bad / all, bad / all < 0.35);
        real(g, 60, 5, out); assertEquals(0, out[0].early, 0);
    }
    @Test public void flatFloor() { // 평평한 바닥: 곧은 격자가 늘 깔리고 헛 등고선·능선은 없음 · 2% 기울면 나란한 등고선
        for (double slope : new double[]{0, 0.02}) {
            Sdf g = (x, y, z) -> y + slope * z; SurfaceLines.Lines l = run(g, pose(1.5, 45), 0.01, 12); int mesh = 0, other = 0; for (int i = 0; i < l.w.length; i++) if (mesh(l, i)) mesh++; else other++;
            System.out.println("flat " + slope + " mesh " + mesh + " other " + other + " worst " + worst(g, l));
            assertTrue("격자 " + mesh, mesh >= 15); assertTrue("표면에서 " + worst(g, l), worst(g, l) < 0.008); assertEquals(0, count(l, SurfaceLines.RIDGE) + count(l, SurfaceLines.VALLEY));
            if (slope == 0) assertEquals(0, other); else assertTrue("등고선 " + other, other >= 2);
        }
    }
    @Test public void ridgeAndValley() { // 완만한 지붕(좌우 15%)의 등마루 x=0 = 능선 · 뒤집으면 골
        for (int s : new int[]{1, -1}) {
            Sdf g = (x, y, z) -> y - s * (0.2 - 0.15 * Math.sqrt(x * x + 0.003)); SurfaceLines.Lines l = run(g, pose(1.6, 45), 0.008, 12);
            assertTrue(count(l, s > 0 ? SurfaceLines.RIDGE : SurfaceLines.VALLEY) >= 1); assertEquals(0, count(l, s > 0 ? SurfaceLines.VALLEY : SurfaceLines.RIDGE));
            for (int i = 0; i < l.w.length; i++) if (crease(l, i)) for (int k = 0; k < l.w[i].length; k += 3) assertTrue("x=" + l.w[i][k], Math.abs(l.w[i][k]) < 0.06);
        }
    }
    @Test public void linesWrapObjects() { // 바닥 위 둥근 통(지름 36cm · 높이 45cm)과 상자: 첫 장부터 옆면을 같은 높이로 감싸는 선 · 통에서는 둥글게 휨
        Sdf g = OBJ; float[] m = pose(1.4, 38), d = render(g, m, 0.004, 3); SurfaceLines s = new SurfaceLines(); for (int i = 0; i < 6; i++) s.add(render(g, m, 0.004, i), null, W, H, F, F, CX, CY, m); SurfaceLines.Lines l = s.lines(m, d, W, H, F, F, CX, CY);
        int side = 0; double bend = 0; for (int i = 0; i < l.w.length; i++) { float[] p = l.w[i]; if (mesh(l, i) || crease(l, i) || l.wd[i] == SurfaceLines.BAND_W || p[1] < 0.06 || p[1] > 0.4) continue; boolean cyl = true; for (int k = 0; k < p.length; k += 3) { assertTrue("표면에서 " + g.at(p[k], p[k + 1], p[k + 2]), Math.abs(g.at(p[k], p[k + 1], p[k + 2])) < 0.03); assertEquals(p[1], p[k + 1], 0.012); cyl &= Math.hypot(p[k] + .3, p[k + 2] + 1.5) < 0.22; } side++; if (cyl) { int e = p.length - 3, q = p.length / 6 * 3; double L = Math.hypot(p[e] - p[0], p[e + 2] - p[2]); bend = Math.max(bend, Math.abs((p[e] - p[0]) * (p[2] - p[q + 2]) - (p[0] - p[q]) * (p[e + 2] - p[2])) / L); } }
        System.out.println("object side lines " + side + " bend " + bend); assertTrue("옆면 선 " + side, side >= 8); assertTrue("통을 둥글게 " + bend, bend > 0.05);
        assertTrue("첫 장부터", new SurfaceLines().lines(m, d, W, H, F, F, CX, CY).w.length > 10);
    }
    static final Sdf OBJ = (x, y, z) -> Math.min(y, Math.min(Math.max(Math.hypot(x + .3, z + 1.5) - .18, y - .45), Math.max(y - .35, Math.max(Math.abs((x - .3) * .87 + (z + 1.35) * .5) - .16, Math.abs((z + 1.35) * .87 - (x - .3) * .5) - .13))));
    static final Sdf STEEP = (x, y, z) -> y - (.14 * Math.exp(-((x + .25) * (x + .25) / .12 + (z + 1.5) * (z + 1.5) / .1)) + .10 * Math.exp(-((x - .35) * (x - .35) / .25 + (z + 1.6 + .2 * x) * (z + 1.6 + .2 * x) / .05)) + .04 * Math.exp(-((x + .5) * (x + .5) / .1 + (z + 1.0) * (z + 1.0) / .08)) - .012 * z);
    @Test public void noHoleOnSteepHill() { // 가파른 언덕을 사물 옆면으로 잘못 봐서 가운데가 비면 안 됨: 봉우리를 두르는 닫힌 고리가 겹겹이
        for (long seed : new long[]{5, 9}) { SurfaceLines s = new SurfaceLines(); SurfaceLines.Lines l = null; float[] m = pose(1.5, 42); for (int i = 0; i < 20; i++) l = s.compute(render(STEEP, m, 0.01, seed * 100 + i), W, H, F, F, CX, CY, m);
            int closed = 0; for (int i = 0; i < l.w.length; i++) if (l.fill[i] && SurfaceLines.inside(l.w[i], -.2f, -1.5f)) closed++; System.out.println("steep hill rings " + closed); assertTrue("고리 " + closed, closed >= 5); }
    }
    @Test public void noLineAcrossGap() { // 책상(높이 0.7m) 끝과 바닥 사이 허공에는 선이 없음
        Sdf s = (x, y, z) -> Math.min(y, Math.max(y - 0.7, -1.2 - z)); SurfaceLines.Lines l = run(s, pose(1.4, 35), 0.004, 8); assertTrue(l.w.length > 10); assertTrue("" + worst(s, l), worst(s, l) < 0.03);
    }
    @Test public void movedObjectDisappears() { // 상자를 치우면 그 자리 선도 바닥으로 내려감
        float[] m = pose(1.5, 50); SurfaceLines s = new SurfaceLines(); Sdf box = (x, y, z) -> Math.min(y, Math.max(y - 0.15, Math.max(Math.abs(x) - 0.3, Math.abs(z + 1.2) - 0.3))), flat = (x, y, z) -> y;
        for (int i = 0; i < 6; i++) s.compute(render(box, m, 0.003, i), W, H, F, F, CX, CY, m); SurfaceLines.Lines l = null; for (int i = 0; i < 8; i++) l = s.compute(render(flat, m, 0.003, i + 9), W, H, F, F, CX, CY, m);
        assertTrue("" + worst(flat, l), worst(flat, l) < 0.02);
    }
    @Test public void floorOnlyInsideFoundPlane() { // AR이 찾은 바닥 안에만 격자
        float[] p = {-1, 0, -1, 1, 0, -1, 1, 0, -2, 0, 0, -2, 0, 0, -3, -1, 0, -3}; SurfaceLines.Lines f = SurfaceLines.floorIn(java.util.Collections.singletonList(p)); assertTrue(f.w.length > 15);
        for (float[] q : f.w) for (int k = 0; k < q.length; k += 3) { assertEquals(0, q[k + 1], 0); assertFalse("찾지 않은 곳", q[k] > 0.01 && q[k + 2] < -2.01); }
    }
    @Test public void emptyDepthAndSpeed() {
        assertEquals(0, new SurfaceLines().compute(new float[W * H], W, H, F, F, CX, CY, pose(1.5, 40)).w.length);
        float[] m = pose(1.5, 40), d = render(HILL, m, 0.003, 1); SurfaceLines s = new SurfaceLines();
        long t = 0; for (int i = 0; i < 40; i++) { if (i == 20) t = System.nanoTime(); s.compute(d, W, H, F, F, CX, CY, m); }
        double ms = (System.nanoTime() - t) / 20e6; System.out.println("compute " + ms + " ms"); assertTrue(ms < 200);
    }
}
