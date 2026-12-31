package io.github.funwings77sudo.pinpoint.depth;

/**
 * ⚪ 카메라 영상(밝기)에서 골프공 찾기 (안드로이드 클래스를 쓰지 않아 PC에서 테스트 가능)
 *  공까지 거리를 알면 화면 속 공 반지름을 알 수 있음(지름 42.67mm) → 그 크기의 '둘레보다 고르게 밝은 원'만 공으로 봄
 */
final class BallFinder {
    static final float BALL_R = 0.02134f;
    /** 돌려줌: {x, y, r} (px) 또는 null · (px,py) 둘레 search px 안에서 · r = 예상 반지름(px) */
    static float[] find(byte[] y, int w, int h, float px, float py, float search, float r) {
        if (r < 3 || r > 60) return null;
        int st = Math.max(1, Math.round(r / 3)); float bx = 0, by = 0, best = 0;
        for (float cy = py - search; cy <= py + search; cy += st) for (float cx = px - search; cx <= px + search; cx += st) {
            if ((cx - px) * (cx - px) + (cy - py) * (cy - py) > search * search) continue;
            float s = score(y, w, h, cx, cy, r) - 12f * (float) Math.hypot(cx - px, cy - py) / search; // 비슷하면 ＋에 가까운 것
            if (s > best) { best = s; bx = cx; by = cy; }
        }
        if (best < 18) return null;
        // 중심을 1px 아래까지: 둘레와 공 밝기의 가운데보다 밝은 점들의 무게중심 (두 번)
        for (int it = 0; it < 2; it++) {
            float in = disc(y, w, h, bx, by, r * 0.6f), out = ring(y, w, h, bx, by, r), th = (in + out) / 2, sx = 0, sy = 0, sw = 0; int c = 0, R = (int) Math.ceil(r * 1.5f);
            for (int j = -R; j <= R; j++) for (int i = -R; i <= R; i++) {
                int u = Math.round(bx) + i, v = Math.round(by) + j; if (i * i + j * j > r * r * 2.25f || u < 0 || v < 0 || u >= w || v >= h) continue;
                float q = (y[v * w + u] & 0xFF) - th; if (q <= 0) continue; q = Math.min(q, (in - out) / 2); sx += u * q; sy += v * q; sw += q; c++;
            }
            float area = c / (float) (Math.PI * r * r); if (sw <= 0 || area < 0.5f || area > 1.7f) return null; // 크기가 공과 다름
            bx = sx / sw; by = sy / sw;
        }
        return score(y, w, h, bx, by, r) < 18 ? null : new float[]{bx, by, r};
    }
    // 8방향 둘레 가운데 두 번째로 덜 어두운 쪽과의 차이 (한쪽에 그림자·잎이 있어도 됨) · 선·모서리는 낮게 나옴
    private static float score(byte[] y, int w, int h, float cx, float cy, float r) {
        float in = disc(y, w, h, cx, cy, r * 0.6f); if (in < 90) return 0; float a = 999, b = 999;
        for (int s = 0; s < 8; s++) {
            float sum = 0; int n = 0; for (int q = -1; q <= 1; q++) for (float k = 1.4f; k <= 1.9f; k += 0.25f) { double t = (s + q * 0.3) * Math.PI / 4; int u = Math.round(cx + (float) Math.cos(t) * r * k), v = Math.round(cy + (float) Math.sin(t) * r * k); if (u < 0 || v < 0 || u >= w || v >= h) return 0; sum += y[v * w + u] & 0xFF; n++; }
            float d = in - sum / n; if (d < a) { b = a; a = d; } else if (d < b) b = d;
        }
        return b;
    }
    private static float disc(byte[] y, int w, int h, float cx, float cy, float r) {
        float s = 0; int n = 0, R = (int) Math.ceil(r); for (int j = -R; j <= R; j++) for (int i = -R; i <= R; i++) { if (i * i + j * j > r * r) continue; int u = Math.round(cx) + i, v = Math.round(cy) + j; if (u < 0 || v < 0 || u >= w || v >= h) continue; s += y[v * w + u] & 0xFF; n++; } return n == 0 ? 0 : s / n;
    }
    private static float ring(byte[] y, int w, int h, float cx, float cy, float r) {
        float s = 0; int n = 0; for (int a = 0; a < 24; a++) { int u = Math.round(cx + (float) Math.cos(a * Math.PI / 12) * r * 1.6f), v = Math.round(cy + (float) Math.sin(a * Math.PI / 12) * r * 1.6f); if (u < 0 || v < 0 || u >= w || v >= h) continue; s += y[v * w + u] & 0xFF; n++; } return n == 0 ? 0 : s / n;
    }
    /** 공 중심을 본 광선이 닿은 땅 점 g → 공이 실제로 놓인 땅 위치 (광선이 공 중심 높이를 지나는 곳의 바로 아래) · c = 카메라 */
    static float[] underBall(float[] c, float[] g) {
        float dy = c[1] - g[1]; if (dy < 0.15f) return g; float s = (dy - BALL_R) / dy;
        return new float[]{c[0] + (g[0] - c[0]) * s, g[1], c[2] + (g[2] - c[2]) * s};
    }
}
