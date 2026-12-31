package io.github.funwings77sudo.pinpoint.depth;

import static org.junit.Assert.*;
import java.util.Random;
import org.junit.Test;

public class BallFinderTest {
    static byte[] img(double bx, double by, double r, int ball, boolean line) {
        byte[] y = new byte[640 * 480]; Random q = new Random(3);
        for (int v = 0; v < 480; v++) for (int u = 0; u < 640; u++) { double d = Math.hypot(u - bx, v - by), a = Math.max(0, Math.min(1, r - d + .5)), g = 85 + 12 * Math.sin(u * .4) * Math.cos(v * .3); if (line && Math.abs(v - 260) < 5) g = 220; double s = ball - 45 * Math.max(0, (v - by) / r); y[v * 640 + u] = (byte) Math.max(0, Math.min(255, g * (1 - a) + s * a + q.nextGaussian() * 6)); }
        return y;
    }
    @Test public void findsBallCentre() {
        for (double r : new double[]{4.5, 7, 14}) { float[] b = BallFinder.find(img(331.4, 228.7, r, 230, false), 640, 480, 320, 240, 60, (float) r); assertNotNull("r=" + r, b); assertEquals(331.4, b[0], 1.0); assertEquals(228.7, b[1], 1.2); }
    }
    @Test public void ignoresGrassLineAndWrongSize() {
        assertNull("잔디만", BallFinder.find(img(-99, -99, 7, 0, false), 640, 480, 320, 240, 60, 7));
        assertNull("흰 줄", BallFinder.find(img(-99, -99, 7, 0, true), 640, 480, 320, 240, 60, 7));
        assertNull("공보다 3배 큰 흰 원", BallFinder.find(img(320, 240, 22, 230, false), 640, 480, 320, 240, 60, 7));
    }
    @Test public void parallaxOfBallHeight() { // 눈높이 1.5m, 1.5m 앞 공: 중심을 보면 땅에는 2cm 더 멀리 닿음 → 되돌림
        float s = 1.5f / (1.5f - BallFinder.BALL_R); float[] p = BallFinder.underBall(new float[]{0, 1.5f, 0}, new float[]{0, 0, -1.5f * s}); assertEquals(-1.5f, p[2], 1e-4);
    }
}
