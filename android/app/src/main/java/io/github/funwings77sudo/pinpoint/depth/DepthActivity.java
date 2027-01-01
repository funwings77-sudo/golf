package io.github.funwings77sudo.pinpoint.depth;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.Image;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import com.google.ar.core.Anchor;
import com.google.ar.core.ArCoreApk;
import com.google.ar.core.Camera;
import com.google.ar.core.CameraIntrinsics;
import com.google.ar.core.Config;
import com.google.ar.core.Coordinates2d;
import com.google.ar.core.DepthPoint;
import com.google.ar.core.Frame;
import com.google.ar.core.HitResult;
import com.google.ar.core.Plane;
import com.google.ar.core.Point;
import com.google.ar.core.Pose;
import com.google.ar.core.Session;
import com.google.ar.core.Trackable;
import com.google.ar.core.TrackingFailureReason;
import com.google.ar.core.TrackingState;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.lang.ref.WeakReference;
import org.json.JSONArray;
import org.json.JSONObject;
import android.graphics.DashPathEffect;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * 📏 깊이 카메라 화면 (ARCore)
 *  ① ＋를 공에 맞추고 [공 찍기] → ② ＋를 홀에 맞추고 [홀 찍기] → ③ (scan) 공~홀 그린을 천천히 비춤 → 결과
 *  깊이(Depth API)를 쓸 수 있으면 깊이 영상의 점을, 아니면 화면 여러 곳의 바닥 인식(hit test) 점을 모음.
 *  결과는 캐시 파일(RESULT_FILE)로 넘김 (Intent 크기 제한).
 */
public class DepthActivity extends Activity implements GLSurfaceView.Renderer {
    static final String RESULT_FILE = "pinpoint-depth.json";
    private static final int REQ_CAM = 41;
    private static final int MAX_POINTS = 100000;
    private int scanTarget = 45, stride = 3; // 깊이 영상 표본 수 (퍼트: 약 3초 · 측량: 최대 약 1분) · 점 간격(px)
    private boolean survey = false;           // 🛰️ 그린 전체 측량: A=그린 앞 끝, B=그린 뒤 끝

    private GLSurfaceView glView;
    private Overlay overlay;
    private TextView title, hint; private View topBox;
    private Button mainBtn, sideBtn;
    private Session session;
    private boolean installRequested = false, depthOn = false, scanWanted = true;
    private int viewW = 1, viewH = 1;
    private boolean geometryChanged = true;

    // GL 스레드와 UI 스레드가 같이 보는 상태
    private volatile int step = 0;            // 0 공 · 1 홀 · 2 비추기 · 3 끝 · 4 실시간 AR 선(live)
    // 🔴 실시간 AR 선: 앱(JS)이 보낸 선(공 기준 로컬 좌표)을 실제 세계 좌표로 바꿔 고정 · 깊이 영상으로 사물 뒤는 숨김
    static WeakReference<DepthActivity> current = new WeakReference<>(null);
    private boolean live = false; private String mode = "green";
    private volatile SurfaceLines.Lines ov; // 앱이 보낸 선 (세계 좌표)
    // 🗺️ 찍기 전·비추는 동안: 깊이 영상에서 바로 뽑은 실제 표면의 등고선·능선·격자 (대회 모드(scan=false)·측량에서는 안 그림)
    private final SurfaceLines surface = new SurfaceLines();
    private volatile SurfaceLines.Lines surfLines; private long surfAt = 0, depthTs = 0;
    private final ExecutorService surfPool = Executors.newSingleThreadExecutor(); private volatile boolean surfBusy = false; // 계산은 따로 → 카메라 화면이 안 끊김
    private volatile String ovInfo = "";
    private short[] dbuf; private int dW, dH;
    private volatile String surfMsg = ""; private long msgAt = 0;
    private final SensorEventListener tilt = new SensorEventListener() {
        @Override public void onSensorChanged(SensorEvent e) {
            float[] r = new float[9]; SensorManager.getRotationMatrixFromVector(r, e.values);
            float[] o = compassR; if (o != null && lastRot != 0 && e.timestamp > lastRot) { float tr = 0; for (int i = 0; i < 9; i++) tr += o[i] * r[i]; float w = (float) (Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, (tr - 1) / 2)))) / ((e.timestamp - lastRot) * 1e-9)); turn += (w - turn) * 0.15f; } lastRot = e.timestamp; // 돌리는 빠르기 °/초
            compassR = r; if (e.values.length > 4 && e.values[4] > 0) compassErr = (float) Math.toDegrees(e.values[4]);
        }
        @Override public void onAccuracyChanged(Sensor s, int a) { }
    };
    // 🧭 나침반(자북)과 AR 좌표의 방향 차이를 계속 평균 → 흔들리는 나침반 대신 AR 추적으로 부드럽고 정확한 방위
    private volatile float turn = 0; private long lastRot = 0;
    private volatile float[] compassR; private volatile float compassErr = 0;
    private double nSin = 0, nCos = 0; private int nN = 0; private double decl = 0, camTrue = Double.NaN;
    private double windSpeed = -1, windFrom, windGust; private String windNote = "";
    // ⚪ 조준점: 화면 가운데 또는 자동으로 찾은 공 → 땅 위 위치(세계 좌표) · 찍을 때는 여러 장의 가운데 값
    private float[] aim, aimPx; private boolean aimBall = false; private final List<float[]> samples = new ArrayList<>(); private int tapTries = 0, aimNo = 0, occNo = 0; private float aimErr = 0.01f, errBall = 0, errHole = 0;
    private byte[] luma;
    // 📸 깊이 영상은 몇 장 전 화면에서 나온 것일 수 있음 → 그 순간의 자세를 찾아 씀 (걸을 때 cm 단위로 어긋나는 것을 막음)
    private final long[] poseT = new long[60]; private final float[][] poseM = new float[60][16]; private long poseN = 0, scanTs = 0, linesAt = 0;
    private double scale = 1, scaleSd = 0.01; // 📐 줄자로 맞춘 거리 비율 · 그 불확실한 정도
    private float[] poseAt(long ts) { int b = -1; for (int i = 0; i < poseT.length; i++) if (poseT[i] != 0 && (b < 0 || Math.abs(poseT[i] - ts) < Math.abs(poseT[b] - ts))) b = i; return b < 0 || Math.abs(poseT[b] - ts) > 20_000_000L ? null : poseM[b].clone(); }
    private static final class Shot { float[] d, c, m; int w, h; long ts; float fx, fy, cx, cy; }
    // 깊이 한 장 + 믿을 만한 정도: 원본 깊이(점마다 신뢰도가 있음 · 지어낸 값이 없음)를 먼저, 너무 성기면 매끈한 깊이 영상 · 같은 장이면 null
    private Shot shot(Frame frame, Camera cam, long last) {
        Shot s = null; Image a = null, b = null;
        try {
            a = frame.acquireRawDepthImage16Bits(); b = frame.acquireRawDepthConfidenceImage();
            if (a.getTimestamp() == last) return null;
            float[] m = poseAt(a.getTimestamp());
            if (m != null && a.getWidth() == b.getWidth() && a.getHeight() == b.getHeight()) {
                Shot q = read(a, cam, m); q.c = new float[q.w * q.h]; Image.Plane p = b.getPlanes()[0]; ByteBuffer buf = p.getBuffer(); int rs = p.getRowStride(), ps = p.getPixelStride(), good = 0;
                for (int v = 0; v < q.h; v++) for (int u = 0; u < q.w; u++) { float c = (buf.get(v * rs + u * ps) & 0xFF) / 255f; q.c[v * q.w + u] = c; if (c >= 0.3f && q.d[v * q.w + u] > 0) good++; }
                if (good > q.w * q.h * 0.6) s = q; // 성기면 빈칸 없는 매끈한 깊이를 씀
            }
        } catch (Exception ignored) { // 원본 깊이가 아직 없음
        } finally { if (a != null) a.close(); if (b != null) b.close(); }
        if (s != null) return s;
        Image i = null;
        try { i = frame.acquireDepthImage16Bits(); if (i.getTimestamp() == last) return null; return read(i, cam, poseOr(i.getTimestamp(), cam)); }
        catch (Exception e) { return null; } finally { if (i != null) i.close(); }
    }
    // 매끈한 깊이 한 장 (빈칸이 거의 없음) → 사물 옆면까지 감싸는 선용
    private Shot dense(Frame frame, Camera cam) { Image i = null; try { i = frame.acquireDepthImage16Bits(); return read(i, cam, poseOr(i.getTimestamp(), cam)); } catch (Exception e) { return null; } finally { if (i != null) i.close(); } }
    // 시각이 맞는 자세가 없으면 지금 자세로 (버리면 선이 아예 안 나옴)
    private float[] poseOr(long ts, Camera cam) { float[] m = poseAt(ts); if (m == null) { m = new float[16]; cam.getPose().toMatrix(m, 0); } return m; }
    // 거리 눈금이 맞는 한 장인가: 땅이 폰보다 3m 넘게 아래로 나오면 AR이 아직 거리를 못 맞춘 것 · 가운데 거리·쓸 수 있는 비율도 기록해 화면에 알려 줌
    private volatile int depthN = 0, goodPc = 0; private volatile float midD = 0; private volatile boolean badScale = false;
    private boolean sane(Shot q) {
        int n = 0, use = 0, low = 0; float[] mid = new float[25]; int c = 0;
        for (int v = 2; v < q.h; v += 4) for (int u = 2; u < q.w; u += 4) { float d = q.d[v * q.w + u]; n++; if (d <= 0.2f) continue; if (d <= 6f) use++; if (-(q.m[1] * (u - q.cx) / q.fx + q.m[5] * (q.cy - v) / q.fy - q.m[9]) * d > 3f) low++; }
        for (int j = -2; j <= 2; j++) for (int i = -2; i <= 2; i++) { float d = q.d[(q.h / 2 + j * 2) * q.w + q.w / 2 + i * 2]; if (d > 0) mid[c++] = d; } Arrays.sort(mid, 0, c);
        depthN++; goodPc = use * 100 / Math.max(1, n); midD = c == 0 ? 0 : mid[c / 2]; badScale = low * 5 > n; return !badScale;
    }
    private static Shot read(Image img, Camera cam, float[] m) {
        Shot s = new Shot(); int w = s.w = img.getWidth(), h = s.h = img.getHeight(); s.ts = img.getTimestamp(); s.m = m; s.d = new float[w * h]; Image.Plane pl = img.getPlanes()[0]; ByteBuffer buf = pl.getBuffer().order(ByteOrder.nativeOrder()); int rs = pl.getRowStride(), ps = pl.getPixelStride();
        for (int v = 0; v < h; v++) for (int u = 0; u < w; u++) s.d[v * w + u] = (buf.getShort(v * rs + u * ps) & 0xFFFF) / 1000f;
        CameraIntrinsics k = cam.getTextureIntrinsics(); float[] f = k.getFocalLength(), c = k.getPrincipalPoint(); int[] dim = k.getImageDimensions();
        s.fx = f[0] * w / dim[0]; s.fy = f[1] * h / dim[1]; s.cx = c[0] * w / dim[0]; s.cy = c[1] * h / dim[1]; return s;
    }
    private volatile int pendingTap = -1;     // 찍기 요청 (0 공 · 1 홀)
    private volatile boolean finishReq = false;
    private Anchor ballA, holeA;
    private final float[] pts = new float[MAX_POINTS * 3];
    private int nPts = 0, scanFrames = 0, frameNo = 0;
    private final float[] view = new float[16], proj = new float[16], vp = new float[16];

    // 카메라 배경 그리기
    private int camTex = -1, prog, aPos, aTex, uTex;
    private final FloatBuffer quad = floats(new float[]{-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f});
    private final FloatBuffer quadUV = floats(new float[8]);

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        scanWanted = getIntent().getBooleanExtra("scan", true);
        survey = getIntent().getBooleanExtra("survey", false);
        live = getIntent().getBooleanExtra("live", false);
        String m = getIntent().getStringExtra("mode"); if (m != null) mode = m;
        if ("lie".equals(mode)) scanTarget = 25;
        current = new WeakReference<>(this);
        windSpeed = getIntent().getDoubleExtra("windSpeed", -1); windFrom = getIntent().getDoubleExtra("windFrom", 0); windGust = getIntent().getDoubleExtra("windGust", 0); decl = getIntent().getDoubleExtra("decl", 0); scale = getIntent().getDoubleExtra("scale", 1); scaleSd = getIntent().getDoubleExtra("scaleSd", 0.01);
        if (getIntent().getStringExtra("windNote") != null) windNote = getIntent().getStringExtra("windNote");
        if (survey) { scanWanted = true; scanTarget = 900; stride = 4; }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        FrameLayout root = new FrameLayout(this);
        glView = new GLSurfaceView(this);
        glView.setPreserveEGLContextOnPause(true);
        glView.setEGLContextClientVersion(2);
        glView.setEGLConfigChooser(8, 8, 8, 8, 16, 0);
        glView.setRenderer(this);
        glView.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);
        root.addView(glView, new FrameLayout.LayoutParams(-1, -1));
        overlay = new Overlay(this);
        root.addView(overlay, new FrameLayout.LayoutParams(-1, -1));

        // 위: 큰 안내 · 아래: 큰 버튼 하나 + 보조 버튼
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(dp(18), dp(36), dp(18), dp(14));
        top.setBackgroundColor(0x99000000);
        title = text(22, true); hint = text(15, false);
        top.addView(title); top.addView(hint);
        topBox = top;
        root.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        LinearLayout bot = new LinearLayout(this);
        bot.setOrientation(LinearLayout.VERTICAL);
        bot.setPadding(dp(16), dp(12), dp(16), dp(28));
        mainBtn = button(true); sideBtn = button(false);
        bot.addView(mainBtn, new LinearLayout.LayoutParams(-1, dp(64)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(52)); lp.topMargin = dp(10);
        bot.addView(sideBtn, lp);
        root.addView(bot, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        setContentView(root);

        mainBtn.setOnClickListener(v -> onMain());
        sideBtn.setOnClickListener(v -> onSide());
        showStep();
    }

    // ---------- 단계 안내 ----------
    private void showStep() {
        runOnUiThread(() -> {
            switch (step) {
                case 0:
                    title.setText(survey ? "① 그린 앞 끝을 찍어요" : "① 공을 찍어요");
                    if ("lie".equals(mode)) { title.setText("① 공을 찍어요"); }
                    hint.setText(survey ? "페어웨이 쪽 그린 끝(관리자 지도의 '그린 앞')에 ＋를 맞춰요.\n바닥을 못 찾으면 휴대폰을 천천히 좌우로 움직여요." : "공 뒤에 서서 화면 가운데 ＋를 공에 맞춰요.\n바닥을 못 찾으면 휴대폰을 천천히 좌우로 움직여요." + (surfMsg.isEmpty() ? "" : "\n" + surfMsg));
                    mainBtn.setText(survey ? "📍  앞 끝 찍기" : "⚪  공 찍기"); sideBtn.setText(holeA != null ? "⛳  홀도 다시 찍기" : "그만하기"); break;
                case 1:
                    title.setText(survey ? "② 그린 뒤 끝을 찍어요" : "② 홀(컵)을 찍어요");
                    hint.setText(survey ? "그린 반대편 끝(관리자 지도의 '그린 뒤')에 ＋를 맞춰요. 멀면 걸어가서 찍어도 돼요." : "이제 ＋를 홀 한가운데에 맞춰요." + (surfMsg.isEmpty() ? "" : "\n" + surfMsg));
                    mainBtn.setText(survey ? "📍  뒤 끝 찍기" : "⛳  홀 찍기"); sideBtn.setText("↩  공 다시 찍기");
                    if ("lie".equals(mode)) { title.setText("② 칠 방향을 찍어요"); hint.setText("공 앞 1~2m, 깃발 쪽 땅에 ＋를 맞춰요."); mainBtn.setText("🎯  방향 찍기"); }
                    break;
                case 2:
                    title.setText(survey ? "③ 그린 전체를 비춰요" : "③ 그린을 천천히 비춰요");
                    hint.setText((survey ? "그린 둘레를 천천히 걸으며 1~3m 앞 바닥을 빈틈없이 비춰요. 다 비췄으면 [다 됐어요].\n" : "공에서 홀까지, 그 둘레 1m를 천천히 쓸 듯이 비춰요 (약 3초).\n") + (depthOn ? "깊이 카메라로 높낮이를 재는 중" : "바닥 인식으로 기울기를 재는 중"));
                    mainBtn.setText("✔  다 됐어요"); sideBtn.setText(survey ? "그만하기" : "기울기 없이 거리만");
                    if ("lie".equals(mode)) { title.setText("③ 공 둘레를 비춰요"); hint.setText("공 둘레 1m 땅을 천천히 비춰요 (약 2초)."); }
                    break;
                case 4:
                    title.setText("lie".equals(mode) ? "AR 라이" : "AR 그린 읽기");
                    hint.setText(ovInfo.isEmpty() ? "계산 중…" : ovInfo);
                    mainBtn.setText("lie".equals(mode) ? "↻  다시 재기" : "⚪  공만 다시 찍기 (홀은 그대로)"); sideBtn.setText("닫기"); break;
                default:
                    title.setText("다 됐어요!"); hint.setText(""); break;
            }
        });
    }

    private void onMain() {
        if (step == 4) { // 다시 재기: 같은 AR 세션에서 처음부터
            if (ballA != null) ballA.detach(); ballA = null;
            if ("lie".equals(mode) && holeA != null) { holeA.detach(); holeA = null; } // 그린에서는 홀을 그대로 둠 → 친 뒤 공만 찍으면 바로 다시 계산
            ov = null; ovInfo = ""; nPts = 0; scanFrames = 0; finishReq = false; step = 0; showStep(); return;
        }
        samples.clear(); tapTries = 0;
        if (step == 0) pendingTap = 0;
        else if (step == 1) pendingTap = 1;
        else if (step == 2) finishReq = true;
    }
    private void onSide() {
        if (step == 4) { Intent d = new Intent(); d.putExtra("closed", true); setResult(RESULT_OK, d); finish(); return; }
        if (step == 0 && holeA != null) { holeA.detach(); holeA = null; showStep(); return; }
        if (step == 0) { setResult(RESULT_CANCELED); finish(); }
        else if (step == 1) { step = 0; showStep(); }
        else if (step == 2 && survey) { setResult(RESULT_CANCELED); finish(); }
        else if (step == 2) { scanFrames = 0; nPts = 0; finishReq = true; }
    }

    // ---------- 생명주기: 권한 → ARCore 설치 → 세션 ----------
    @Override
    protected void onResume() {
        super.onResume();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.CAMERA}, REQ_CAM);
            return;
        }
        if (session == null) {
            try {
                if (ArCoreApk.getInstance().requestInstall(this, !installRequested) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                    installRequested = true; return; // 설치 화면 다녀온 뒤 onResume 다시
                }
                session = new Session(this);
                Config c = new Config(session);
                depthOn = session.isDepthModeSupported(Config.DepthMode.AUTOMATIC);
                c.setDepthMode(depthOn ? Config.DepthMode.AUTOMATIC : Config.DepthMode.DISABLED);
                c.setPlaneFindingMode(Config.PlaneFindingMode.HORIZONTAL);
                c.setFocusMode(Config.FocusMode.FIXED); // 위치 추적에는 고정 초점이 나음 · 가까운 것만 비춰 흐리면 help()가 자동 초점으로 바꿔 봄
                c.setUpdateMode(Config.UpdateMode.LATEST_CAMERA_IMAGE);
                session.configure(c);
            } catch (Exception e) {
                fail("이 휴대폰에서 AR을 시작하지 못했어요: " + e.getMessage()); return;
            }
        }
        try { session.resume(); } catch (Exception e) { fail("카메라를 열지 못했어요: " + e.getMessage()); return; }
        glView.onResume(); resumed = true;
        geometryChanged = true;
        SensorManager sm = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        Sensor cs = sm == null ? null : sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (cs != null) sm.registerListener(tilt, cs, SensorManager.SENSOR_DELAY_GAME);
    }

    @Override
    protected void onPause() {
        super.onPause(); resumed = false;
        SensorManager sm = (SensorManager) getSystemService(Context.SENSOR_SERVICE); if (sm != null) sm.unregisterListener(tilt);
        if (session != null) { glView.onPause(); session.pause(); }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        surfPool.shutdown();
        if (session != null) { session.close(); session = null; }
    }

    @Override
    public void onRequestPermissionsResult(int code, @NonNull String[] perms, @NonNull int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == REQ_CAM && (res.length == 0 || res[0] != PackageManager.PERMISSION_GRANTED)) fail("카메라를 허락해야 잴 수 있어요");
    }

    private void fail(String msg) {
        Intent d = new Intent(); d.putExtra("error", msg);
        setResult(RESULT_CANCELED, d);
        runOnUiThread(() -> { title.setText("재지 못했어요"); hint.setText(msg); });
        glView.postDelayed(this::finish, 2200);
    }

    // ---------- GL ----------
    @Override
    public void onSurfaceCreated(GL10 gl, EGLConfig config) {
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        camTex = t[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        String vs = "attribute vec4 aPos; attribute vec2 aTex; varying vec2 vTex; void main(){ gl_Position = aPos; vTex = aTex; }";
        String fs = "#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 vTex; uniform samplerExternalOES uTex; void main(){ gl_FragColor = texture2D(uTex, vTex); }";
        prog = GLES20.glCreateProgram();
        GLES20.glAttachShader(prog, shader(GLES20.GL_VERTEX_SHADER, vs));
        GLES20.glAttachShader(prog, shader(GLES20.GL_FRAGMENT_SHADER, fs));
        GLES20.glLinkProgram(prog);
        aPos = GLES20.glGetAttribLocation(prog, "aPos");
        aTex = GLES20.glGetAttribLocation(prog, "aTex");
        uTex = GLES20.glGetUniformLocation(prog, "uTex");
    }

    @Override
    public void onSurfaceChanged(GL10 gl, int w, int h) {
        GLES20.glViewport(0, 0, w, h);
        viewW = w; viewH = h; geometryChanged = true;
    }

    @Override
    public void onDrawFrame(GL10 gl) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
        Session s = session;
        if (s == null) return;
        try {
            if (geometryChanged) { s.setDisplayGeometry(getWindowManager().getDefaultDisplay().getRotation(), viewW, viewH); geometryChanged = false; }
            s.setCameraTextureName(camTex);
            Frame frame = s.update();
            if (frame.hasDisplayGeometryChanged()) {
                quad.position(0); quadUV.position(0);
                frame.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, quad, Coordinates2d.TEXTURE_NORMALIZED, quadUV);
            }
            drawBackground();
            Camera cam = frame.getCamera();
            boolean tracking = cam.getTrackingState() == TrackingState.TRACKING;
            { int i = (int) (poseN % poseT.length); poseT[i] = tracking ? frame.getTimestamp() : 0; cam.getPose().toMatrix(poseM[i], 0); poseN++; }
            cam.getProjectionMatrix(proj, 0, 0.05f, 50f);
            cam.getViewMatrix(view, 0);
            Matrix.multiplyMM(vp, 0, proj, 0, view, 0);

            north(cam, tracking);
            int tap = pendingTap;
            if (step < 2 && tracking && (tap >= 0 || aimNo++ % 4 == 0)) takeAim(frame, cam); else if (!tracking) { aim = aimPx = null; aimBall = false; }
            if (tap >= 0) {
                // 12장을 재서 가운데 값 (한 장보다 정확 · 튀는 값 무시) · 못 찾으면 0.7초쯤까지 기다림
                if (tracking && aim != null) samples.add(aim);
                if (tracking && samples.size() < 12 && ++tapTries < 40) tap = -1; else pendingTap = -1;
            }
            if (tap >= 0) {
                if (!tracking) toastUi("휴대폰을 천천히 움직여 바닥을 비춰 주세요");
                else {
                    Anchor a = null;
                    if (samples.size() >= 4) { float[] p = median(samples); float e = (float) Math.hypot(spread(samples, p), aimErr); if (tap == 0) errBall = e; else errHole = e; a = session.createAnchor(Pose.makeTranslation(p)); }
                    if (a == null) toastUi("여기서는 바닥을 못 찾았어요 · 조금 움직여서 다시 눌러요");
                    else if (tap == 0) { if (ballA != null) ballA.detach(); ballA = a; buzz(); if (holeA != null && scanWanted) { step = 2; nPts = 0; scanFrames = 0; } else step = 1; showStep(); }
                    else {
                        if (holeA != null) holeA.detach(); holeA = a; buzz();
                        if (scanWanted) { step = 2; nPts = 0; scanFrames = 0; showStep(); }
                        else finishReq = true;
                    }
                }
            }
            if (step == 2 && tracking && !finishReq && (frameNo++ % 2 == 0)) {
                collect(frame, cam);
                final int pc = Math.min(100, survey ? nPts * 100 / MAX_POINTS : scanFrames * 100 / scanTarget);
                runOnUiThread(() -> mainBtn.setText(String.format(Locale.KOREA, "✔  다 됐어요  (%d%%)", pc)));
                if (scanFrames >= scanTarget || nPts >= MAX_POINTS) finishReq = true;
            }
            if (finishReq && ballA != null && holeA != null && step != 3 && step != 4) { step = 3; showStep(); writeResult(); return; }
            if (step == 4) { if (depthOn && tracking) surfaceFrame(frame, cam); liveFrame(frame, cam, tracking && ov != null ? withSurface(ov, surfLines, cam.getPose().getTranslation()) : ov); } // 잰 뒤에도 사물·그린을 감싸는 선은 계속
            else if (step < 3 && scanWanted && !survey) {
                if (tracking) trackAt = System.nanoTime(); if (tracking && depthOn) surfaceFrame(frame, cam);
                SurfaceLines.Lines sl = surfLines; boolean real = sl != null && sl.w.length > 0 && System.nanoTime() - trackAt < 400_000_000L; // 위치를 잠깐 놓쳐도 깜빡이지 않음 · 다시 잡으면 재 둔 선이 바로 나옴
                liveFrame(frame, cam, real ? sl : tracking ? foundFloor(cam) : null);
                help(cam, tracking); overlay.help(bigHelp(cam, tracking, real)); surfStatus(cam, tracking, real);
            }
            overlay.aim(aimPx, aimBall, aimText(cam)); windDial();
            overlay.update(project(ballA), project(holeA), tracking, step);
        } catch (Throwable e) {
            // 카메라가 잠깐 끊기는 경우 등 → 다음 프레임에서 다시
        }
    }

    // ⚪ 조준점 재기: 공을 찍는 단계에서는 가운데 둘레에서 공을 자동으로 찾아 그 중심으로 · 공 높이 때문에 멀리 찍히는 것(1~3cm)을 바로잡음
    private void takeAim(Frame frame, Camera cam) {
        float x = viewW / 2f, y = viewH / 2f; aimBall = false; float[] cp = cam.getPose().getTranslation(), g = hitAt(frame, x, y);
        if (step == 0 && g != null) {
            float[] b = findBall(frame, cam, g, cp);
            if (b != null) { float[] g2 = hitAt(frame, b[0], b[1]); if (g2 != null) { g = g2; x = b[0]; y = b[1]; aimBall = true; } }
            float[] s = depthOn ? surface.land(cp, g, aimBall ? BallFinder.BALL_R : 0) : null; // 공이 자동으로 안 잡히면 ＋는 땅을 가리킨 것으로 봄
            aimErr = s == null ? 0.01f : s[3]; g = s != null ? new float[]{s[0], s[1], s[2]} : aimBall ? BallFinder.underBall(cp, g) : g;
        } else if (g != null) { float[] s = depthOn ? surface.land(cp, g, 0) : null; aimErr = s == null ? 0.01f : s[3]; if (s != null) g = new float[]{s[0], s[1], s[2]}; }
        aim = g; aimPx = g == null ? null : new float[]{x, y};
    }
    private float[] findBall(Frame frame, Camera cam, float[] g, float[] c) {
        Image img = null;
        try {
            float dist = (float) Math.sqrt((g[0] - c[0]) * (g[0] - c[0]) + (g[1] - c[1]) * (g[1] - c[1]) + (g[2] - c[2]) * (g[2] - c[2])); if (dist > 4f) return null;
            img = frame.acquireCameraImage(); int w = img.getWidth(), h = img.getHeight(), rs = img.getPlanes()[0].getRowStride(); ByteBuffer buf = img.getPlanes()[0].getBuffer();
            if (luma == null || luma.length != w * h) luma = new byte[w * h];
            for (int v = 0; v < h; v++) { buf.position(v * rs); buf.get(luma, v * w, w); }
            FloatBuffer in = floats(new float[]{viewW / 2f, viewH / 2f, viewW * 0.68f, viewH / 2f}), out = floats(new float[4]); frame.transformCoordinates2d(Coordinates2d.VIEW, in, Coordinates2d.IMAGE_PIXELS, out);
            float px = out.get(0), py = out.get(1), search = (float) Math.hypot(out.get(2) - px, out.get(3) - py), r = cam.getImageIntrinsics().getFocalLength()[0] * BallFinder.BALL_R / dist;
            float[] b = BallFinder.find(luma, w, h, px, py, search, r); if (b == null) return null;
            FloatBuffer i2 = floats(new float[]{b[0], b[1]}), o2 = floats(new float[2]); frame.transformCoordinates2d(Coordinates2d.IMAGE_PIXELS, i2, Coordinates2d.VIEW, o2);
            return new float[]{o2.get(0), o2.get(1)};
        } catch (Exception e) { return null; } finally { if (img != null) img.close(); }
    }
    private static float[] median(List<float[]> s) { float[] o = new float[3]; for (int a = 0; a < 3; a++) { float[] v = new float[s.size()]; for (int i = 0; i < v.length; i++) v[i] = s.get(i)[a]; Arrays.sort(v); o[a] = (v[(v.length - 1) / 2] + v[v.length / 2]) / 2; } return o; }
    private static float spread(List<float[]> s, float[] m) { float[] v = new float[s.size()]; for (int i = 0; i < v.length; i++) { float[] q = s.get(i); v[i] = (float) Math.sqrt((q[0] - m[0]) * (q[0] - m[0]) + (q[1] - m[1]) * (q[1] - m[1]) + (q[2] - m[2]) * (q[2] - m[2])); } Arrays.sort(v); return v[v.length / 2] * 1.5f; }
    // 거리 예상 오차: 찍을 때 실제로 잰 흔들림·표면 오차 + 폰 AR의 거리 비율 오차(줄자로 맞추면 그 결과, 아니면 약 1%) + 가운데를 맞춘 오차(0.5cm씩)
    private float distErr(float D, float e2) { return (float) Math.sqrt(errBall * errBall + e2 * e2 + (float) (scaleSd * scaleSd) * D * D + 0.00005f); }
    // 조준점 옆 글자: 지금 가리키는 곳까지 거리를 바로바로
    private String aimText(Camera cam) {
        float[] a = aim; if (a == null || step > 1) return null; float[] c = cam.getPose().getTranslation(); Anchor ref = step == 1 ? ballA : holeA;
        String s = step == 0 ? (aimBall ? "✔ 공 인식 · " : "") + String.format(Locale.KOREA, "나에게서 %.2fm", Math.hypot(a[0] - c[0], a[2] - c[2])) : "";
        if (ref != null) { Pose p = ref.getPose(); double D = scale * Math.hypot(a[0] - p.tx(), a[2] - p.tz()), up = (step == 1 ? a[1] - p.ty() : p.ty() - a[1]) * 100; if (D > 0.05) s += (s.isEmpty() ? "" : "\n") + String.format(Locale.KOREA, "%s %.2fm ±%.0fcm · %s%.1fcm", step == 1 ? "공에서" : "홀까지", D, distErr((float) D, step == 1 ? aimErr : errHole) * 100, up >= 0 ? "⬆" : "⬇", Math.abs(up)); }
        return s;
    }
    private void north(Camera cam, boolean tracking) {
        float[] R = compassR; if (R == null) return;
        double e = -R[2], n = -R[5], hz = Math.hypot(e, n), mag = Math.atan2(e, n);
        if (!tracking) { if (hz > 0.3) camTrue = Math.toDegrees(mag) + decl; return; }
        float[] m = new float[16]; cam.getPose().toMatrix(m, 0); double yaw = Math.atan2(-m[8], m[10]);
        if (hz > 0.3) { double k = 1.0 / Math.min(++nN, 150), d = mag - yaw; nSin += (Math.sin(d) - nSin) * k; nCos += (Math.cos(d) - nCos) * k; }
        if (nN > 0) camTrue = Math.toDegrees(yaw + Math.atan2(nSin, nCos)) + decl;
    }
    private void windDial() {
        if (windSpeed < 0 || Double.isNaN(camTrue)) { overlay.wind(null, 0, 0, 0); return; }
        String[] N16 = {"북", "북북동", "북동", "동북동", "동", "동남동", "남동", "남남동", "남", "남남서", "남서", "서남서", "서", "서북서", "북서", "북북서"};
        String t = String.format(Locale.KOREA, "%.1fm/s", windSpeed) + "\n" + N16[(int) Math.round(windFrom / 22.5) % 16] + "풍 " + Math.round(windFrom) + "°" + (windGust > windSpeed ? String.format(Locale.KOREA, "\n돌풍 %.1f", windGust) : "") + (compassErr > 20 ? "\n나침반 ±" + Math.round(compassErr) + "°" : "") + (windNote.isEmpty() ? "" : "\n" + windNote);
        overlay.wind(t, (float) (windFrom + 180 - camTrue), (float) -camTrue, topBox.getBottom());
    }

    // 화면의 한 점이 닿는 바닥 (평면 > 깊이 점 > 표면 방향이 있는 점)
    private float[] hitAt(Frame frame, float px, float py) {
        HitResult best = null; int rank = 9;
        for (HitResult hit : frame.hitTest(px, py)) {
            Trackable t = hit.getTrackable(); int r = 9;
            if (t instanceof Plane && ((Plane) t).isPoseInPolygon(hit.getHitPose())) r = 0;
            else if (t instanceof DepthPoint) r = 1;
            else if (t instanceof Point && ((Point) t).getOrientationMode() == Point.OrientationMode.ESTIMATED_SURFACE_NORMAL) r = 2;
            if (r < rank) { rank = r; best = hit; }
        }
        if (best == null) return null; float[] g = best.getHitPose().getTranslation(), c = frame.getCamera().getPose().getTranslation();
        return c[1] - g[1] > 3f || (rank > 0 && best.getDistance() > 8f) ? null : g; // 거리가 아직 안 맞춰진 엉뚱한 점(폰보다 3m 넘게 아래)은 안 씀
    }

    // 높이 점 모으기: 깊이 영상(가능하면) 또는 화면 격자 hit test
    private void collect(Frame frame, Camera cam) {
        if (depthOn) {
            Shot q = shot(frame, cam, scanTs); if (q == null) return; scanTs = q.ts; float[] m = q.m; // 같은 깊이 영상을 두 번 세지 않음
            for (int v = 1; v < q.h; v += stride) for (int u = 1; u < q.w; u += stride) {
                float d = q.d[v * q.w + u]; if (d < 0.25f || d > 5f || (q.c != null && q.c[v * q.w + u] < 0.3f)) continue;
                float x = d * (u - q.cx) / q.fx, y = d * (q.cy - v) / q.fy, z = -d;
                if (!add(m[0] * x + m[4] * y + m[8] * z + m[12], m[1] * x + m[5] * y + m[9] * z + m[13], m[2] * x + m[6] * y + m[10] * z + m[14])) break;
            }
            scanFrames++;
        } else {
            for (int j = 1; j <= 9; j++) for (int i = 1; i <= 6; i++) {
                for (HitResult hit : frame.hitTest(viewW * i / 7f, viewH * j / 10f)) {
                    Trackable t = hit.getTrackable();
                    if (t instanceof Plane || t instanceof DepthPoint || t instanceof Point) {
                        Pose hp = hit.getHitPose(); add(hp.tx(), hp.ty(), hp.tz()); break;
                    }
                }
            }
            scanFrames++;
        }
    }
    private boolean add(float x, float y, float z) {
        if (nPts >= MAX_POINTS) return false;
        pts[nPts * 3] = x; pts[nPts * 3 + 1] = y; pts[nPts * 3 + 2] = z; nPts++;
        return true;
    }

    // ---------- 🔴 실시간 AR 선 ----------
    // 앱(JS)에서: { info, lines:[{ p:[x,y,z,…] (공 기준: x 오른쪽 · y 홀 쪽 · z 위, m), c:[r,g,b,a], w, dash }], labels:[{ p:[x,y,z], t, c }] }
    void setOverlay(JSONObject d) {
        try {
            if (ballA == null || holeA == null) return;
            Pose b = ballA.getPose(), h = holeA.getPose();
            float fx = h.tx() - b.tx(), fz = h.tz() - b.tz(), D = (float) Math.hypot(fx, fz); if (D < 1e-3) return;
            fx /= D; fz /= D; float rx = -fz, rz = fx; // 오른쪽 = 앞 × 위
            JSONArray L = d.optJSONArray("lines"); int n = L == null ? 0 : L.length();
            float[][] W = new float[n][]; int[] C = new int[n]; float[] Wd = new float[n]; boolean[] Ds = new boolean[n], Tr = new boolean[n];
            for (int i = 0; i < n; i++) {
                JSONObject o = L.getJSONObject(i); JSONArray q = o.getJSONArray("p"); float[] w = new float[q.length()];
                for (int k = 0; k + 2 < q.length(); k += 3) { float x = (float) (q.getDouble(k) / scale), y = (float) (q.getDouble(k + 1) / scale), z = (float) (q.getDouble(k + 2) / scale); w[k] = b.tx() + x * rx + y * fx; w[k + 1] = b.ty() + z; w[k + 2] = b.tz() + x * rz + y * fz; }
                W[i] = w; C[i] = color(o.optJSONArray("c"), 0xCCFFFFFF); Wd[i] = (float) o.optDouble("w", 2); Ds[i] = o.optBoolean("dash", false); Tr[i] = o.optBoolean("t", false);
            }
            JSONArray B = d.optJSONArray("labels"); int m = B == null ? 0 : B.length();
            float[][] LW = new float[m][3]; String[] LT = new String[m]; int[] LC = new int[m];
            for (int i = 0; i < m; i++) {
                JSONObject o = B.getJSONObject(i); JSONArray q = o.getJSONArray("p"); float x = (float) (q.getDouble(0) / scale), y = (float) (q.getDouble(1) / scale), z = (float) (q.getDouble(2) / scale);
                LW[i] = new float[]{b.tx() + x * rx + y * fx, b.ty() + z, b.tz() + x * rz + y * fz}; LT[i] = o.optString("t"); LC[i] = color(o.optJSONArray("c"), 0xE6000000);
            }
            SurfaceLines.Lines nl = new SurfaceLines.Lines(W, C, Wd, Ds, LW, LT, LC); nl.terrain = Tr; ov = nl; ovInfo = d.optString("info", "");
            showStep();
        } catch (Exception ignored) { }
    }
    private static int color(JSONArray a, int def) {
        if (a == null || a.length() < 3) return def;
        int al = a.length() > 3 ? (int) Math.round(a.optDouble(3, 1) * 255) : 255;
        return Color.argb(al, a.optInt(0), a.optInt(1), a.optInt(2));
    }
    // 매 화면: 세계 좌표 → 화면 · 카메라 기준 깊이와 깊이 영상(실제 사물까지 거리)을 비교해 사물 뒤면 숨김
    private void liveFrame(Frame frame, Camera cam, SurfaceLines.Lines ln) {
        if (ln == null) { overlay.setLive(null, null, null, null); return; }
        float[][] W = ln.w, LW = ln.lw;
        if (depthOn && (occNo++ % 2 == 0)) {
            Image img = null;
            try {
                img = frame.acquireDepthImage16Bits();
                int w = img.getWidth(), h = img.getHeight(); Image.Plane pl = img.getPlanes()[0];
                ByteBuffer buf = pl.getBuffer().order(ByteOrder.nativeOrder()); int rs = pl.getRowStride(), ps = pl.getPixelStride();
                if (dbuf == null || dbuf.length != w * h) dbuf = new short[w * h];
                for (int v = 0; v < h; v++) for (int u = 0; u < w; u++) dbuf[v * w + u] = buf.getShort(v * rs + u * ps);
                dW = w; dH = h;
            } catch (Exception ignored) { } finally { if (img != null) img.close(); }
        }
        int nv = 0; for (float[] w : W) nv += w.length / 3; int nl = LW == null ? 0 : LW.length;
        float[] scr = new float[(nv + nl) * 2], cz = new float[nv + nl]; boolean[] front = new boolean[nv + nl];
        float[] P = vp, Q = view; int k = 0;
        for (int pass = 0; pass < 2; pass++) {
            float[][] src = pass == 0 ? W : LW; if (src == null) continue;
            for (float[] w : src) for (int i = 0; i + 2 < w.length; i += 3) {
                float x = w[i], y = w[i + 1], z = w[i + 2], o0 = P[0] * x + P[4] * y + P[8] * z + P[12], o1 = P[1] * x + P[5] * y + P[9] * z + P[13], o3 = P[3] * x + P[7] * y + P[11] * z + P[15];
                front[k] = o3 > 0.05f; cz[k] = -(Q[2] * x + Q[6] * y + Q[10] * z + Q[14]);
                scr[k * 2] = front[k] ? (o0 / o3 + 1f) / 2f * viewW : -1; scr[k * 2 + 1] = front[k] ? (1f - o1 / o3) / 2f * viewH : -1;
                k++;
            }
        }
        // 화면 점 → 깊이 영상 좌표 (한 번에 바꿈)
        boolean[] vis = new boolean[k];
        float[] tex = null;
        if (dbuf != null && k > 0) {
            FloatBuffer a = floats(scr), t = floats(new float[scr.length]);
            try { frame.transformCoordinates2d(Coordinates2d.VIEW, a, Coordinates2d.TEXTURE_NORMALIZED, t); tex = new float[scr.length]; t.position(0); t.get(tex); } catch (Exception ignored) { }
        }
        for (int i = 0; i < k; i++) {
            if (!front[i]) { vis[i] = false; continue; }
            vis[i] = true;
            if (tex != null) {
                int u = (int) (tex[i * 2] * dW), v = (int) (tex[i * 2 + 1] * dH);
                if (u >= 0 && v >= 0 && u < dW && v < dH) {
                    int mm = dbuf[v * dW + u] & 0xFFFF;
                    if (mm > 0) { float real = mm / 1000f; vis[i] = cz[i] <= real + Math.max(0.06f, 0.03f * cz[i]); } // 실제 사물이 더 가까우면 가려짐
                }
            }
        }
        overlay.setLive(scr, vis, cz, ln);
    }
    // 퍼팅 길(위) + 지금 보이는 실제 표면의 선(아래) · 앱이 보낸 성긴 등고선·격자(t)는 실제 표면 선이 없는 먼 곳(3.2m 밖)에만
    private SurfaceLines.Lines mixed, mixO, mixS;
    private SurfaceLines.Lines withSurface(SurfaceLines.Lines o, SurfaceLines.Lines s, float[] c) {
        if (s == null || s.w.length == 0) return o; if (mixed != null && mixO == o && mixS == s) return mixed;
        List<float[]> W = new ArrayList<>(), LW = new ArrayList<>(); List<Integer> C = new ArrayList<>(), LC = new ArrayList<>(); List<Float> D = new ArrayList<>(); List<Boolean> S = new ArrayList<>(), F = new ArrayList<>(); List<String> LT = new ArrayList<>();
        for (int i = 0; i < o.w.length; i++) {
            float[] p = o.w[i]; if (o.terrain == null || !o.terrain[i]) { W.add(p); C.add(o.c[i]); D.add(o.wd[i]); S.add(o.dash[i]); F.add(false); continue; }
            for (int a = 0; a < p.length; ) { if (Math.hypot(p[a] - c[0], p[a + 2] - c[2]) < 3.2) { a += 3; continue; } int b = a; while (b < p.length && Math.hypot(p[b] - c[0], p[b + 2] - c[2]) >= 3.2) b += 3; if (b - a >= 6) { W.add(Arrays.copyOfRange(p, a, b)); C.add(o.c[i]); D.add(o.wd[i]); S.add(o.dash[i]); F.add(false); } a = b; }
        }
        for (int i = 0; i < s.w.length; i++) { W.add(s.w[i]); C.add(s.c[i]); D.add(s.wd[i]); S.add(s.dash[i]); F.add(s.fill != null && s.fill[i]); }
        for (int i = 0; i < o.lt.length; i++) { LW.add(o.lw[i]); LT.add(o.lt[i]); LC.add(o.lc[i]); } for (int i = 0; i < s.lt.length; i++) { LW.add(s.lw[i]); LT.add(s.lt[i]); LC.add(s.lc[i]); }
        int n = W.size(), m = LT.size(); int[] cc = new int[n], lc = new int[m]; float[] dd = new float[n]; boolean[] ss = new boolean[n], ff = new boolean[n]; for (int i = 0; i < n; i++) { cc[i] = C.get(i); dd[i] = D.get(i); ss[i] = S.get(i); ff[i] = F.get(i); } for (int i = 0; i < m; i++) lc[i] = LC.get(i);
        SurfaceLines.Lines r = new SurfaceLines.Lines(W.toArray(new float[0][]), cc, dd, ss, LW.toArray(new float[0][]), LT.toArray(new String[0]), lc); r.fill = ff; mixO = o; mixS = s; return mixed = r;
    }
    // 굴곡을 재기 전: AR이 진짜로 찾은 바닥 안에만 격자 (짐작으로 사물 위를 지나가는 선은 그리지 않음)
    private SurfaceLines.Lines planeLines; private long planeAt = 0;
    private SurfaceLines.Lines foundFloor(Camera cam) {
        long now = System.nanoTime(); if (now - planeAt < 300_000_000L) return planeLines; planeAt = now; List<float[]> ps = new ArrayList<>(); float y = cam.getPose().ty();
        for (Plane p : session.getAllTrackables(Plane.class)) {
            if (p.getTrackingState() != TrackingState.TRACKING || p.getSubsumedBy() != null || p.getType() != Plane.Type.HORIZONTAL_UPWARD_FACING) continue; float dy = y - p.getCenterPose().ty(); if (dy < 0.2f || dy > 3f) continue;
            FloatBuffer b = p.getPolygon(); b.rewind(); int n = b.remaining() / 2; if (n < 3) continue; float[] q = new float[n * 3]; for (int i = 0; i < n; i++) { float[] w = p.getCenterPose().transformPoint(new float[]{b.get(), 0, b.get()}); System.arraycopy(w, 0, q, i * 3, 3); } ps.add(q);
        }
        SurfaceLines.Lines l = SurfaceLines.floorIn(ps); return planeLines = l.w.length == 0 ? null : l;
    }
    // 위치를 못 잡을 때: 5초마다 초점 방식을 바꿔 보고, AR 내부 오류면 다시 시작 (구글 권장) · 잡히면 그대로 둠
    private long lostAt = 0, focusAt = 0, restartAt = 0, badAt = 0; private boolean resumed = false;
    private void help(Camera cam, boolean tracking) {
        long now = System.nanoTime(); if (tracking) { lostAt = badAt = 0; return; }
        if (lostAt == 0) { lostAt = focusAt = now; return; }
        if (now - focusAt > 5_000_000_000L) { focusAt = now; try { Config c = session.getConfig(); c.setFocusMode(c.getFocusMode() == Config.FocusMode.FIXED ? Config.FocusMode.AUTO : Config.FocusMode.FIXED); session.configure(c); } catch (RuntimeException e) { android.util.Log.w("PinpointDepth", e); } }
        if (cam.getTrackingFailureReason() != TrackingFailureReason.BAD_STATE) { badAt = 0; return; }
        if (badAt == 0) badAt = now;
        if (now - badAt > 2_000_000_000L && now - restartAt > 8_000_000_000L && ballA == null && holeA == null) { // 찍어 둔 공·홀이 없을 때만
            restartAt = now; badAt = 0;
            runOnUiThread(() -> { if (session == null || isFinishing() || !resumed) return; try { glView.onPause(); session.pause(); session.resume(); glView.onResume(); geometryChanged = true; } catch (Exception e) { fail("카메라를 다시 열지 못했어요: " + e.getMessage()); } });
        }
    }
    // 화면 가운데 큰 안내 (선이 나오기 전까지만) · null = 안 보임
    private String bigHelp(Camera cam, boolean tracking, boolean real) {
        if (real || step > 1) return null;
        if (turn > 45) return "너무 빨리 움직여요\n천천히 움직여 주세요";
        if (!tracking) { TrackingFailureReason r = cam.getTrackingFailureReason();
            return r == TrackingFailureReason.INSUFFICIENT_LIGHT ? "어두워요\n밝은 곳에서 비춰 주세요" : r == TrackingFailureReason.EXCESSIVE_MOTION ? "너무 빨리 움직여요\n천천히 움직여 주세요" : r == TrackingFailureReason.INSUFFICIENT_FEATURES ? "무늬가 부족해요\n1m쯤 물러나 주변도 함께 비춰 주세요" : "1m쯤 떨어져서\n폰을 옆으로 천천히 움직여 주세요"; }
        if (!depthOn) return null;
        return depthN > 0 && !badScale && midD > 0 && midD < 0.35f ? "너무 가까워요\n50cm 넘게 떨어져 주세요" : "굴곡을 재는 중이에요\n폰을 옆으로 30cm쯤 천천히 왔다 갔다 해 주세요";
    }
    // 지금 선이 무엇인지 · 안 잡히면 왜 그런지 알려 줌 (글자가 깜빡이지 않게 0.8초에 한 번까지)
    private long trackAt = 0;
    private void surfStatus(Camera cam, boolean tracking, boolean real) {
        String s;
        if (real) { SurfaceLines.Lines l = surfLines; s = l == null ? surfMsg : l.early > 0 ? "대략의 등고선이에요 · 계속 비추면 정밀해져요" : l.step > 0 ? "✔ 등고선 한 줄 = " + (l.step < 0.0099f ? "0.5" : String.valueOf(Math.round(l.step * 100))) + "cm" : "✔ 평평해요"; }
        else if (!tracking) {
            TrackingFailureReason r = cam.getTrackingFailureReason();
            s = "아직 주변을 못 알아봤어요 (" + (lostAt == 0 ? 0 : (System.nanoTime() - lostAt) / 1_000_000_000L) + "초 · " + r + ")\n" + (r == TrackingFailureReason.INSUFFICIENT_LIGHT ? "▶ 어두워요. 더 밝은 곳에서 비춰 주세요"
                : r == TrackingFailureReason.EXCESSIVE_MOTION ? "▶ 너무 빨라요. 천천히 움직여 주세요"
                : r == TrackingFailureReason.INSUFFICIENT_FEATURES ? "▶ 무늬가 적어요. 조금 물러나 주변 물건도 함께 비춰 주세요"
                : r == TrackingFailureReason.CAMERA_UNAVAILABLE ? "▶ 다른 앱이 카메라를 쓰고 있어요" : "▶ 렌즈를 가리지 말고 옆으로 천천히 움직여 주세요");
        } else s = depthOn ? (depthN == 0 ? "▶ 굴곡을 재기 시작했어요 · 폰을 옆으로 30cm쯤 천천히 움직여 주세요" : badScale ? "▶ 거리를 맞추는 중 · 폰을 옆으로 30cm쯤 천천히 왔다 갔다 해 주세요" : "▶ 굴곡을 재는 중 · 옆으로 천천히 움직여 주세요") + String.format(Locale.KOREA, "\n(깊이 %d장 · 가운데 %.1fm · 쓸 수 있는 곳 %d%%)", depthN, midD, goodPc) : "이 휴대폰은 굴곡을 바로 못 재서 평평하게 그려요 · 공·홀을 찍으면 기울기를 재요";
        long now = System.nanoTime(); if (s.equals(surfMsg) || now - msgAt < 800_000_000L) return;
        surfMsg = s; msgAt = now; if (step < 2) showStep();
    }
    // 새 깊이 영상이 올 때마다(최대 초당 20번) 높이 지도에 쌓고, 선은 0.3초마다 다시 계산 · 그 사이에는 세계 좌표 그대로 투영해서 표면에 붙어 있음
    private void surfaceFrame(Frame frame, Camera cam) {
        long now = System.nanoTime(); if (surfBusy || now - surfAt < 50_000_000L) return;
        final Shot q = shot(frame, cam, depthTs); if (q == null) return; // 깊이가 아직 없거나 같은 장
        depthTs = q.ts; surfAt = now; if (!sane(q)) return; /* 나쁜 한 장은 건너뛰고 지금 선은 그대로 둠 */ final boolean draw = now - linesAt > (depthN < 30 ? 120_000_000L : 300_000_000L); /* 처음에는 더 자주 */ if (draw) linesAt = now; final Shot f = draw ? (q.c == null ? q : dense(frame, cam)) : null; surfBusy = true;
        surfPool.execute(() -> { try { surface.add(q.d, q.c, q.w, q.h, q.fx, q.fy, q.cx, q.cy, q.m); if (draw) surfLines = f == null ? surface.lines(q.m) : surface.lines(f.m, f.d, f.w, f.h, f.fx, f.fy, f.cx, f.cy); } catch (RuntimeException e) { android.util.Log.w("PinpointDepth", e); } finally { surfBusy = false; } });
    }

    private void writeResult() {
        try {
            Pose b = ballA.getPose(), h = holeA.getPose();
            StringBuilder sb = new StringBuilder(nPts * 24 + 256);
            sb.append("{\"ok\":true,\"kind\":\"").append(depthOn ? "depth" : "plane").append("\",\"frames\":").append(scanFrames)
              .append(",\"ball\":{\"x\":").append(b.tx()).append(",\"y\":").append(b.ty()).append(",\"z\":").append(b.tz())
              .append("},\"hole\":{\"x\":").append(h.tx()).append(",\"y\":").append(h.ty()).append(",\"z\":").append(h.tz())
              .append('}');
            float dx = h.tx() - b.tx(), dz = h.tz() - b.tz(); sb.append(",\"err\":").append(distErr((float) (scale * Math.hypot(dx, dz)), errHole));
            if (nN > 20) sb.append(",\"brg\":").append(((Math.toDegrees(Math.atan2(dx, -dz) + Math.atan2(nSin, nCos)) + decl) % 360 + 360) % 360); // 공→홀 진북 방위
            sb.append(",\"points\":[");
            for (int i = 0; i < nPts * 3; i++) {
                if (i > 0) sb.append(',');
                sb.append(Math.round(pts[i] * 10000f) / 10000f);
            }
            sb.append("]}");
            if (live) { // 앱이 높이 지도·퍼팅 길을 계산해 선을 보내 줌 (overlay) · 화면은 닫지 않음
                DepthPlugin.emitScan(sb.toString());
                finishReq = false; step = 4; showStep();
                return;
            }
            File f = new File(getCacheDir(), RESULT_FILE);
            try (FileOutputStream out = new FileOutputStream(f)) { out.write(sb.toString().getBytes("UTF-8")); }
            setResult(RESULT_OK);
        } catch (Exception e) {
            Intent d = new Intent(); d.putExtra("error", String.valueOf(e.getMessage())); setResult(RESULT_CANCELED, d);
        }
        runOnUiThread(this::finish);
    }

    private float[] project(Anchor a) {
        if (a == null || a.getTrackingState() != TrackingState.TRACKING) return null;
        Pose p = a.getPose();
        float[] w = {p.tx(), p.ty(), p.tz(), 1f}, c = new float[4];
        Matrix.multiplyMV(c, 0, vp, 0, w, 0);
        if (c[3] <= 0) return null;
        return new float[]{(c[0] / c[3] + 1f) / 2f * viewW, (1f - c[1] / c[3]) / 2f * viewH};
    }

    private void drawBackground() {
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDepthMask(false);
        GLES20.glUseProgram(prog);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex);
        GLES20.glUniform1i(uTex, 0);
        quad.position(0); quadUV.position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, quadUV);
        GLES20.glEnableVertexAttribArray(aPos); GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos); GLES20.glDisableVertexAttribArray(aTex);
        GLES20.glDepthMask(true);
    }

    private static int shader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        return s;
    }
    private static FloatBuffer floats(float[] a) {
        FloatBuffer b = ByteBuffer.allocateDirect(a.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(a); b.position(0); return b;
    }

    // ---------- 작은 도우미 ----------
    private int dp(int v) { return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics())); }
    private TextView text(int sp, boolean bold) {
        TextView t = new TextView(this);
        t.setTextColor(Color.WHITE); t.setTextSize(sp);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(2), 0, dp(2));
        return t;
    }
    private Button button(boolean primary) {
        Button b = new Button(this);
        b.setAllCaps(false); b.setTextSize(primary ? 19 : 15); b.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable bg = new GradientDrawable(); bg.setCornerRadius(dp(32));
        bg.setColor(primary ? Color.parseColor("#C8F169") : 0xCC0E1410);
        if (!primary) bg.setStroke(dp(1), 0x66FFFFFF);
        b.setBackground(bg); b.setTextColor(primary ? Color.parseColor("#0E1410") : Color.WHITE);
        return b;
    }
    private void toastUi(String msg) { runOnUiThread(() -> android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()); }
    private void buzz() {
        try {
            Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null) return;
            if (android.os.Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE));
            else v.vibrate(60);
        } catch (Exception ignored) { }
    }

    // 화면 위 표시: 가운데 ＋, 찍은 공(흰 점)·홀(라임 점)과 잇는 선
    static class Overlay extends View {
        private final Paint cross = new Paint(Paint.ANTI_ALIAS_FLAG), ball = new Paint(Paint.ANTI_ALIAS_FLAG), hole = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private volatile float[] b, h; private volatile boolean tracking; private volatile int step;
        Overlay(Context c) {
            super(c);
            cross.setColor(Color.WHITE); cross.setStrokeWidth(6f); cross.setStyle(Paint.Style.STROKE);
            ball.setColor(Color.WHITE); hole.setColor(Color.parseColor("#C8F169"));
            line.setColor(Color.parseColor("#FFD23F")); line.setStrokeWidth(8f);
        }
        void update(float[] b, float[] h, boolean tracking, int step) { this.b = b; this.h = h; this.tracking = tracking; this.step = step; postInvalidate(); }
        private volatile float[] ap; private volatile boolean ab; private volatile String at, wt; private volatile float wa, na, wy;
        void aim(float[] p, boolean ball, String t) { ap = p; ab = ball; at = t; }
        private volatile String hp; void help(String t) { hp = t; }
        void wind(String t, float a, float n, float y) { wt = t; wa = a; na = n; wy = y; }
        private void box(Canvas c, String t, float x, float y, float size, int col) { // 여러 줄 글자 (x = 가운데 · y = 위)
            float d = getResources().getDisplayMetrics().density; tp.setColor(Color.WHITE); tp.setTextSize(size * d); tp.setFakeBoldText(true); String[] L = t.split("\n"); float w = 0; for (String s : L) w = Math.max(w, tp.measureText(s)); float lh = size * 1.35f * d;
            bg.setColor(col); c.drawRoundRect(x - w / 2 - 8 * d, y, x + w / 2 + 8 * d, y + lh * L.length + 6 * d, 10 * d, 10 * d, bg); for (int i = 0; i < L.length; i++) c.drawText(L[i], x - tp.measureText(L[i]) / 2, y + lh * (i + 0.85f) + 2 * d, tp);
        }
        // 🌬️ 바람 나침반: 화살표 = 지금 보는 방향 기준으로 바람이 밀어 가는 쪽 · N = 진북
        private void drawWind(Canvas c) {
            String t = wt; if (t == null) return; float d = getResources().getDisplayMetrics().density, r = 30 * d, x = getWidth() - 58 * d, y = wy + 44 * d;
            bg.setColor(0x99101814); c.drawCircle(x, y, r + 6 * d, bg); lp.setPathEffect(null); lp.setStyle(Paint.Style.STROKE); lp.setStrokeWidth(1.4f * d); lp.setColor(0xAAFFFFFF); c.drawCircle(x, y, r, lp);
            c.save(); c.rotate(na, x, y); for (int i = 0; i < 16; i++) { c.drawLine(x, y - r, x, y - r + (i % 4 == 0 ? 6 : 3) * d, lp); c.rotate(22.5f, x, y); } tp.setTextSize(10 * d); tp.setFakeBoldText(true); tp.setColor(0xFFFF8A7A); c.drawText("N", x - tp.measureText("N") / 2, y - r + 15 * d, tp); c.restore();
            c.save(); c.rotate(wa, x, y); Path p = new Path(); p.moveTo(x, y - r + 3 * d); p.lineTo(x + 9 * d, y + 2 * d); p.lineTo(x + 2.5f * d, y - 1 * d); p.lineTo(x + 2.5f * d, y + r - 5 * d); p.lineTo(x - 2.5f * d, y + r - 5 * d); p.lineTo(x - 2.5f * d, y - 1 * d); p.lineTo(x - 9 * d, y + 2 * d); p.close(); bg.setColor(0xFF7FE0FF); c.drawPath(p, bg); c.restore();
            box(c, t, x, y + r + 9 * d, 11.5f, 0x99101814);
        }
        private static final class Live { final float[] s, z; final boolean[] v; final SurfaceLines.Lines l; Live(float[] s, boolean[] v, float[] z, SurfaceLines.Lines l) { this.s = s; this.v = v; this.z = z; this.l = l; } }
        private volatile Live live; // 점·보임·선을 한 묶음으로 (다른 스레드가 바꿔도 짝이 맞게)
        private final Paint lp = new Paint(Paint.ANTI_ALIAS_FLAG), tp = new Paint(Paint.ANTI_ALIAS_FLAG), bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        void setLive(float[] scr, boolean[] vis, float[] z, SurfaceLines.Lines l) { live = l == null ? null : new Live(scr, vis, z, l); postInvalidate(); }
        private static final float[] FADE = {1f, 0.75f, 0.45f}, THIN = {1.15f, 0.95f, 0.7f};
        private static int band(float z) { return z < 1.6f ? 0 : z < 3.2f ? 1 : 2; }
        // 점들을 꺾이지 않는 곡선으로 (가운데 점끼리 잇는 2차 곡선)
        private static void curve(Path p, float[] S, int a, int b) {
            p.moveTo(S[a * 2], S[a * 2 + 1]);
            for (int i = a + 1; i < b; i++) p.quadTo(S[i * 2], S[i * 2 + 1], (S[i * 2] + S[i * 2 + 2]) / 2, (S[i * 2 + 1] + S[i * 2 + 3]) / 2);
            p.lineTo(S[b * 2], S[b * 2 + 1]);
        }
        private void drawLive(Canvas c) {
            Live o = live; if (o == null) return;
            float[] S = o.s; boolean[] V = o.v; float[][] W = o.l.w; int[] C = o.l.c; float[] Wd = o.l.wd; boolean[] Ds = o.l.dash;
            lp.setStyle(Paint.Style.STROKE); lp.setStrokeCap(Paint.Cap.ROUND); lp.setStrokeJoin(Paint.Join.ROUND);
            // 같은 모양의 선을 한 길(Path)로 모아 한 번에 칠함 → 반투명 선의 마디가 겹쳐 진해지지 않음 · 멀수록 가늘고 옅게
            float den = getResources().getDisplayMetrics().density; float[] Z = o.z; int k = 0;
            Path[] halo = {new Path(), new Path(), new Path()}; Map<String, Path[]> by = new LinkedHashMap<>(); Map<String, Integer> first = new LinkedHashMap<>();
            for (int li = W.length - 1; li >= 0; li--) k += W[li].length / 3;
            for (int li = W.length - 1; li >= 0; li--) { // 뒤(격자)부터 → 능선·퍼팅 길이 위로
                int n = W[li].length / 3; k -= n;
                String key = C[li] + "/" + Wd[li] + "/" + Ds[li]; Path[] ps = by.get(key);
                if (ps == null) { by.put(key, ps = new Path[]{new Path(), new Path(), new Path()}); first.put(key, li); }
                for (int i = 0; i < n; ) {
                    if (!V[k + i]) { i++; continue; }
                    int e = i, b = band(Z[k + i]); while (e + 1 < n && V[k + e + 1]) { e++; if (band(Z[k + e]) != b) break; }
                    if (e == i) { i++; continue; }
                    curve(ps[b], S, k + i, k + e); if (Wd[li] < 4.5f && !Ds[li]) curve(halo[b], S, k + i, k + e);
                    i = e == n - 1 ? n : V[k + e] && band(Z[k + e]) != b ? e : e + 1;
                }
            }
            boolean[] F = o.l.fill; // 높은 곳일수록 진하게: 봉우리를 두른 고리를 옅게 겹쳐 칠함
            if (F != null) { Path fp = new Path(); int a = 0; lp.setStyle(Paint.Style.FILL); lp.setPathEffect(null); for (int li = 0; li < W.length; li++) { int n = W[li].length / 3; if (li < F.length && F[li]) { int seen = 0; boolean on = true; for (int i = 0; i < n; i++) { if (V[a + i]) seen++; if (S[(a + i) * 2] == -1 && S[(a + i) * 2 + 1] == -1) on = false; } if (on && seen * 2 > n) { fp.reset(); fp.moveTo(S[a * 2], S[a * 2 + 1]); for (int i = 1; i < n; i++) fp.lineTo(S[(a + i) * 2], S[(a + i) * 2 + 1]); fp.close(); lp.setColor(0x24FF8A3C); c.drawPath(fp, lp); } } a += n; } lp.setStyle(Paint.Style.STROKE); }
            for (int b = 2; b >= 0; b--) { lp.setPathEffect(null); lp.setColor(Color.argb(Math.round(70 * FADE[b]), 0, 0, 0)); lp.setStrokeWidth(3.4f * THIN[b] * den); c.drawPath(halo[b], lp); } // 밝은 바닥에서도 보이게 옅은 그림자
            for (Map.Entry<String, Path[]> en : by.entrySet()) {
                int li = first.get(en.getKey()); lp.setPathEffect(Ds[li] ? new DashPathEffect(new float[]{18f, 14f}, 0) : null);
                for (int b = 2; b >= 0; b--) { lp.setColor(C[li]); lp.setAlpha(Math.round(Color.alpha(C[li]) * FADE[b])); lp.setStrokeWidth(Wd[li] * THIN[b] * den); c.drawPath(en.getValue()[b], lp); }
            }
            lp.setPathEffect(null);
            String[] T = o.l.lt; int[] LC = o.l.lc;
            tp.setColor(Color.WHITE); tp.setTextSize(13 * getResources().getDisplayMetrics().density); tp.setFakeBoldText(true);
            List<float[]> put = new ArrayList<>(); k = 0; for (float[] w : W) k += w.length / 3;
            for (int i = 0; i < T.length && k + i < V.length; i++) {
                if (!V[k + i]) continue;
                float x = S[(k + i) * 2], y = S[(k + i) * 2 + 1], tw = tp.measureText(T[i]);
                boolean hit = false; if (step < 3) for (float[] r : put) hit |= Math.abs(r[0] - x) < (r[2] + tw) / 2 + 26 && Math.abs(r[1] - y) < 42; if (hit) continue; put.add(new float[]{x, y, tw}); // 겹치면 뒤의(덜 중요한) 숫자를 뺌
                bg.setColor(LC[i]); c.drawRoundRect(x - tw / 2 - 12, y - 46, x + tw / 2 + 12, y - 8, 18, 18, bg);
                c.drawText(T[i], x - tw / 2, y - 20, tp);
            }
        }
        @Override protected void onDraw(Canvas c) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f, r = 34f;
            if (step < 3) drawLive(c);
            if (step < 2) {
                cross.setColor(tracking ? Color.WHITE : 0x88FFFFFF);
                c.drawLine(cx - r, cy, cx + r, cy, cross); c.drawLine(cx, cy - r, cx, cy + r, cross);
                c.drawCircle(cx, cy, r * 0.55f, cross);
            }
            String t = at; float[] A = ap; float den = getResources().getDisplayMetrics().density;
            if (step < 2 && A != null && ab) { cross.setColor(0xFFC8F169); c.drawCircle(A[0], A[1], 20 * den, cross); }
            if (step < 2 && t != null && !t.isEmpty()) box(c, t, cx, cy + 34 * den, 16, 0xB3101814);
            String q = step < 2 ? hp : null;
            if (q != null) { // 폰을 좌우로 움직이는 그림 + 큰 글자
                float y = cy + 130 * den, x = cx + (float) Math.sin(System.nanoTime() * 1e-9 * 2.2) * 46 * den; box(c, q, cx, y + 40 * den, 18, 0xCC101814);
                lp.setPathEffect(null); lp.setStyle(Paint.Style.STROKE); lp.setStrokeWidth(3 * den); lp.setColor(0x99FFFFFF); c.drawLine(cx - 70 * den, y, cx + 70 * den, y, lp); c.drawLine(cx - 70 * den, y, cx - 60 * den, y - 8 * den, lp); c.drawLine(cx - 70 * den, y, cx - 60 * den, y + 8 * den, lp); c.drawLine(cx + 70 * den, y, cx + 60 * den, y - 8 * den, lp); c.drawLine(cx + 70 * den, y, cx + 60 * den, y + 8 * den, lp);
                bg.setColor(0xF0101814); c.drawRoundRect(x - 14 * den, y - 26 * den, x + 14 * den, y + 26 * den, 5 * den, 5 * den, bg); lp.setColor(0xFFC8F169); c.drawRoundRect(x - 14 * den, y - 26 * den, x + 14 * den, y + 26 * den, 5 * den, 5 * den, lp);
            }
            drawWind(c);
            if (step == 4) { drawLive(c); return; }
            float[] B = b, H = h;
            if (B != null && H != null) c.drawLine(B[0], B[1], H[0], H[1], line);
            if (B != null) c.drawCircle(B[0], B[1], 16f, ball);
            if (H != null) c.drawCircle(H[0], H[1], 18f, hole);
        }
    }
}
