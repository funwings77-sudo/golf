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
    static float[] render(Sdf f, float[] m, double noise) {
        float[] d = new float[W * H]; Random r = new Random(7);
        for (int v = 0; v < H; v++) for (int u = 0; u < W; u++) {
            double x = (u - CX) / F, y = (CY - v) / F, z = -1, wx = m[0] * x + m[4] * y + m[8] * z, wy = m[1] * x + m[5] * y + m[9] * z, wz = m[2] * x + m[6] * y + m[10] * z, t = 0.2;
            for (int i = 0; i < 400 && t < 8; i++) { double q = f.at(m[12] + wx * t, m[13] + wy * t, m[14] + wz * t); if (q < 1e-4) break; t += q * 0.6; }
            d[v * W + u] = t < 8 ? (float) (t * (1 + noise * r.nextGaussian())) : 0;
        }
        return d;
    }
    static SurfaceLines.Lines run(Sdf f, float[] m, double noise) { return new SurfaceLines().compute(render(f, m, noise), W, H, F, F, CX, CY, m); }
    static int count(SurfaceLines.Lines l, int col) { int n = 0; for (int c : l.c) if (c == col) n++; return n; }

    @Test public void linesLieOnGreenSurface() { // 둔덕(12cm)이 있는 그린: 모든 선의 점이 실제 표면 위
        Sdf g = (x, y, z) -> y - (0.12 * Math.exp(-(x * x + (z + 2) * (z + 2)) / 0.4) - 0.02 * z);
        SurfaceLines.Lines l = run(g, pose(1.5, 40), 0.002);
        int contour = 0; double worst = 0;
        for (int i = 0; i < l.w.length; i++) {
            if (l.c[i] != SurfaceLines.MESH && l.c[i] != SurfaceLines.RIDGE && l.c[i] != SurfaceLines.VALLEY) contour++;
            for (int k = 0; k < l.w[i].length; k += 3) worst = Math.max(worst, Math.abs(g.at(l.w[i][k], l.w[i][k + 1], l.w[i][k + 2])));
        }
        assertTrue("등고선 " + contour, contour >= 5);
        assertTrue("격자 " + count(l, SurfaceLines.MESH), count(l, SurfaceLines.MESH) >= 8);
        assertTrue("표면에서 최대 " + worst + "m", worst < 0.025);
    }
    @Test public void flatFloorHasNoRidge() {
        SurfaceLines.Lines l = run((x, y, z) -> y, pose(1.5, 40), 0.003);
        assertEquals(0, count(l, SurfaceLines.RIDGE) + count(l, SurfaceLines.VALLEY));
        assertTrue(count(l, SurfaceLines.MESH) >= 6);
    }
    @Test public void roofRidgeAndWallValley() { // 지붕 모양 물건의 등마루(x=0) = 능선 · 바닥과 벽이 만나는 곳(z=-2) = 골
        SurfaceLines.Lines r = run((x, y, z) -> (y - (0.3 - 0.5 * Math.abs(x))) * 0.8, pose(1.5, 45), 0.002);
        assertTrue(count(r, SurfaceLines.RIDGE) >= 1); assertEquals(0, count(r, SurfaceLines.VALLEY));
        for (int i = 0; i < r.w.length; i++) if (r.c[i] == SurfaceLines.RIDGE) for (int k = 0; k < r.w[i].length; k += 3) assertTrue("x=" + r.w[i][k], Math.abs(r.w[i][k]) < 0.05);
        SurfaceLines.Lines v = run((x, y, z) -> Math.min(y, z + 2), pose(1.3, 30), 0.002);
        assertTrue(count(v, SurfaceLines.VALLEY) >= 1); assertEquals(0, count(v, SurfaceLines.RIDGE));
        for (int i = 0; i < v.w.length; i++) if (v.c[i] == SurfaceLines.VALLEY) for (int k = 0; k < v.w[i].length; k += 3) assertTrue(Math.abs(v.w[i][k + 1]) < 0.08 && Math.abs(v.w[i][k + 2] + 2) < 0.08);
    }
    @Test public void noLineAcrossGapBetweenObjects() { // 책상(높이 0.7m) 끝과 바닥 사이 허공에는 선이 없음
        Sdf s = (x, y, z) -> Math.min(y, Math.max(y - 0.7, -1.2 - z));
        SurfaceLines.Lines l = run(s, pose(1.4, 35), 0.001);
        for (float[] p : l.w) for (int k = 0; k < p.length; k += 3) assertTrue(Math.abs(s.at(p[k], p[k + 1], p[k + 2])) < 0.03);
    }
    @Test public void emptyDepthAndSpeed() {
        assertEquals(0, new SurfaceLines().compute(new float[W * H], W, H, F, F, CX, CY, pose(1.5, 40)).w.length);
        float[] m = pose(1.5, 40), d = render((x, y, z) -> y, m, 0.003); SurfaceLines s = new SurfaceLines();
        long t = 0; for (int i = 0; i < 40; i++) { if (i == 20) t = System.nanoTime(); s.compute(d, W, H, F, F, CX, CY, m); }
        double ms = (System.nanoTime() - t) / 20e6; System.out.println("compute " + ms + " ms"); assertTrue(ms < 200);
    }
}
