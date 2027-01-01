package com.zeyn.chesshelper;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.nio.ByteBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Floating panel + arrow overlay + screen capture + analysis loop. */
public class OverlayService extends Service {

    static final String ACTION_STOP = "stop";
    static boolean running;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private WindowManager wm;
    private SharedPreferences prefs;
    private float density = 1f;

    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private int capW, capH, capDpi;

    private final Recognizer rec = new Recognizer();
    private Tracker tracker = new Tracker();
    private char[] pending;
    private int userColor = 0;
    private String lastFen = "";

    private float frameX, frameY, frameSide;

    private LinearLayout panel;
    private WindowManager.LayoutParams panelLp;
    private LinearLayout body;
    private TextView status;
    private Button autoBtn;
    private ArrowView arrow;
    private FrameView frameView;
    private volatile boolean auto;
    private volatile boolean busy;
    private volatile boolean editing;

    // ---------- lifecycle ----------

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (running || intent == null) return START_NOT_STICKY;
        startForegroundNotification();
        int code = intent.getIntExtra("code", 0);
        Intent data = intent.getParcelableExtra("data");
        if (data == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(code, data);
        if (projection == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                main.post(() -> stopSelf());
            }
        }, main);
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        prefs = getSharedPreferences("chess", 0);
        density = getResources().getDisplayMetrics().density;
        loadState();
        buildOverlays();
        running = true;
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        auto = false;
        try {
            if (arrow != null) wm.removeView(arrow);
        } catch (RuntimeException ignored) {
        }
        try {
            if (panel != null) wm.removeView(panel);
        } catch (RuntimeException ignored) {
        }
        stopEdit();
        if (display != null) display.release();
        if (reader != null) reader.close();
        if (projection != null) projection.stop();
        worker.shutdownNow();
        super.onDestroy();
    }

    private void startForegroundNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel("chess", "Помощник", NotificationManager.IMPORTANCE_LOW));
        Intent stop = new Intent(this, OverlayService.class).setAction(ACTION_STOP);
        PendingIntent pi = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "chess")
                .setContentTitle("Шахматный помощник работает")
                .setContentText("Нажми, чтобы выключить")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentIntent(pi)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, n);
        }
    }

    // ---------- saved state ----------

    private boolean calibrated;   // the user has set the frame and pressed "Учить" at least once

    private void loadState() {
        DisplayMetrics dm = realMetrics();
        frameSide = prefs.getFloat("fs", Math.min(dm.widthPixels, dm.heightPixels) * 0.9f);
        frameX = prefs.getFloat("fx", (dm.widthPixels - frameSide) / 2f);
        frameY = prefs.getFloat("fy", (dm.heightPixels - frameSide) / 2f);
        style = prefs.getInt("style", 0);
        loadTemplates();
        userColor = rec.whiteAtBottom ? 0 : 1;
    }

    private int style;   // 0 = chess.com, 1 = Roblox phonk chess

    private String tplKey() {
        return style == 1 ? "tplR" : "tpl2";
    }

    private String defaultTpl() {
        return style == 1 ? DefaultTpl.ROBLOX : DefaultTpl.DATA;
    }

    /** Saved piece shapes of the current game style, or the built-in ones. */
    private void loadTemplates() {
        String t = prefs.getString(tplKey(), null);
        if (t != null && rec.load(t)) {
            calibrated = true;
        } else {
            rec.load(defaultTpl());
            calibrated = false;
        }
    }

    private void setStyle(int st) {
        style = st;
        prefs.edit().putInt("style", st).apply();
        loadTemplates();
        userColor = rec.whiteAtBottom ? 0 : 1;
    }

    private void saveFrame() {
        prefs.edit().putFloat("fx", frameX).putFloat("fy", frameY).putFloat("fs", frameSide).apply();
    }

    private DisplayMetrics realMetrics() {
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        return dm;
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    // ---------- overlay windows ----------

    private WindowManager.LayoutParams fullLp(boolean touchable) {
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        if (!touchable) flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        return lp;
    }

    private void buildOverlays() {
        arrow = new ArrowView(this);
        wm.addView(arrow, fullLp(false));
        buildPanel();
    }

    private GradientDrawable rounded(int color, int radiusDp, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) g.setStroke(dp(1), strokeColor);
        return g;
    }

    private Button btn(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTextColor(0xFFF2F0EC);
        b.setBackground(rounded(0xFF3B3936, 8, 0));
        b.setStateListAnimator(null);
        b.setElevation(0f);
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setMinHeight(dp(36));
        b.setMinimumHeight(dp(36));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(2), dp(2), dp(2), dp(2));
        b.setLayoutParams(lp);
        return b;
    }

    private void buildPanel() {
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(rounded(0xEE1F1E1C, 14, 0xFF3B3936));
        panel.setPadding(dp(8), dp(6), dp(8), dp(8));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        TextView title = new TextView(this);
        title.setText("Шахматы  ·  тяни тут");
        title.setTextColor(0xFFB8B3AA);
        title.setTextSize(13);
        title.setPadding(dp(4), dp(4), dp(10), dp(4));
        head.addView(title);
        Button fold = btn("свернуть", v -> body.setVisibility(body.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
        Button close = btn("выкл", v -> stopSelf());
        close.setBackground(rounded(0xFF7A3434, 8, 0));
        head.addView(fold);
        head.addView(close);
        panel.addView(head);

        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        status = new TextView(this);
        status.setTextColor(0xFFF2F0EC);
        status.setTextSize(13);
        status.setPadding(dp(4), dp(4), dp(4), dp(6));
        status.setText("Нажми «Рамка» и совмести её с доской");
        status.setMaxWidth(dp(260));
        body.addView(status);
        LinearLayout row1 = new LinearLayout(this);
        row1.addView(btn("Рамка", v -> toggleEdit()));
        row1.addView(btn("Учить", v -> run(this::learnTask)));
        body.addView(row1);
        LinearLayout row2 = new LinearLayout(this);
        Button hint = btn("Подсказать", v -> run(() -> scan(true)));
        hint.setBackground(rounded(0xFF5D9948, 8, 0));
        row2.addView(hint);
        autoBtn = btn("Авто: выкл", v -> toggleAuto());
        row2.addView(autoBtn);
        body.addView(row2);
        panel.addView(body);

        panelLp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT);
        panelLp.gravity = Gravity.TOP | Gravity.START;
        panelLp.x = prefs.getInt("px", dp(8));
        panelLp.y = prefs.getInt("py", dp(80));
        title.setOnTouchListener(new View.OnTouchListener() {
            float sx, sy;
            int ox, oy;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        sx = e.getRawX();
                        sy = e.getRawY();
                        ox = panelLp.x;
                        oy = panelLp.y;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        panelLp.x = ox + Math.round(e.getRawX() - sx);
                        panelLp.y = oy + Math.round(e.getRawY() - sy);
                        wm.updateViewLayout(panel, panelLp);
                        return true;
                    case MotionEvent.ACTION_UP:
                        prefs.edit().putInt("px", panelLp.x).putInt("py", panelLp.y).apply();
                        return true;
                    default:
                        return false;
                }
            }
        });
        wm.addView(panel, panelLp);
    }

    private void say(String s) {
        main.post(() -> status.setText(s));
    }

    private interface Task {
        void run() throws Exception;
    }

    private void run(Task r) {
        if (busy) return;
        worker.execute(() -> {
            busy = true;
            try {
                r.run();
            } catch (Exception e) {
                say("Ошибка: " + e.getClass().getSimpleName());
            } finally {
                busy = false;
            }
        });
    }

    // ---------- frame editing ----------

    private void toggleEdit() {
        if (editing) {
            stopEdit();
            say("Рамка сохранена. Теперь «Учить» на начальной позиции");
        } else {
            editing = true;
            frameView = new FrameView(this);
            wm.addView(frameView, fullLp(true));
            // keep the panel above the frame
            wm.removeView(panel);
            wm.addView(panel, panelLp);
            say("Совмести рамку с доской 8x8: тяни внутри или за правый нижний угол. Потом снова «Рамка»");
        }
    }

    private void stopEdit() {
        editing = false;
        if (frameView != null) {
            try {
                wm.removeView(frameView);
            } catch (RuntimeException ignored) {
            }
            frameView = null;
            saveFrame();
        }
    }

    private final class FrameView extends View {
        private final Paint p = new Paint();
        private int mode;  // 0 none, 1 move, 2 resize
        private float lx, ly;

        FrameView(Context c) {
            super(c);
        }

        @Override
        protected void onDraw(Canvas c) {
            int[] loc = new int[2];
            getLocationOnScreen(loc);
            c.translate(-loc[0], -loc[1]);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0x33E8A100);
            c.drawRect(frameX, frameY, frameX + frameSide, frameY + frameSide, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(2));
            p.setColor(0xFFE8A100);
            c.drawRect(frameX, frameY, frameX + frameSide, frameY + frameSide, p);
            p.setStrokeWidth(1);
            for (int i = 1; i < 8; i++) {
                float t = frameSide * i / 8f;
                c.drawLine(frameX + t, frameY, frameX + t, frameY + frameSide, p);
                c.drawLine(frameX, frameY + t, frameX + frameSide, frameY + t, p);
            }
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFFE8A100);
            c.drawRect(frameX + frameSide - dp(22), frameY + frameSide - dp(22), frameX + frameSide + dp(10),
                    frameY + frameSide + dp(10), p);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            int[] loc = new int[2];
            getLocationOnScreen(loc);
            float x = e.getRawX(), y = e.getRawY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    float cx = frameX + frameSide, cy = frameY + frameSide;
                    if (Math.abs(x - cx) < dp(36) && Math.abs(y - cy) < dp(36)) mode = 2;
                    else if (x > frameX && x < cx && y > frameY && y < cy) mode = 1;
                    else mode = 0;
                    lx = x;
                    ly = y;
                    return mode != 0;
                case MotionEvent.ACTION_MOVE:
                    if (mode == 1) {
                        frameX += x - lx;
                        frameY += y - ly;
                    } else if (mode == 2) {
                        frameSide = Math.max(dp(120), Math.max(x - frameX, y - frameY));
                    }
                    lx = x;
                    ly = y;
                    invalidate();
                    return true;
                case MotionEvent.ACTION_UP:
                    mode = 0;
                    return true;
                default:
                    return true;
            }
        }
    }

    // ---------- arrow ----------

    private final class ArrowView extends View {
        float[] from, to;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        ArrowView(Context c) {
            super(c);
        }

        void set(float[] f, float[] t) {
            from = f;
            to = t;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            if (from == null || to == null) return;
            int[] loc = new int[2];
            getLocationOnScreen(loc);
            c.translate(-loc[0], -loc[1]);
            float sq = frameSide / 8f;
            float dx = to[0] - from[0], dy = to[1] - from[1];
            float len = (float) Math.sqrt(dx * dx + dy * dy);
            if (len < 1) return;
            float ux = dx / len, uy = dy / len;
            float head = sq * 0.5f, w = sq * 0.16f;
            float bx = to[0] - ux * head, by = to[1] - uy * head;
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xCCE8A100);
            c.drawCircle(from[0], from[1], sq * 0.3f, p);
            Path path = new Path();
            path.moveTo(from[0] + uy * w, from[1] - ux * w);
            path.lineTo(bx + uy * w, by - ux * w);
            path.lineTo(bx + uy * head * 0.6f, by - ux * head * 0.6f);
            path.lineTo(to[0], to[1]);
            path.lineTo(bx - uy * head * 0.6f, by + ux * head * 0.6f);
            path.lineTo(bx - uy * w, by + ux * w);
            path.lineTo(from[0] - uy * w, from[1] + ux * w);
            path.close();
            c.drawPath(path, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(2));
            p.setColor(0xFF5A3A00);
            c.drawPath(path, p);
        }
    }

    // ---------- capture ----------

    private void ensureCapture() {
        DisplayMetrics dm = realMetrics();
        if (display != null && dm.widthPixels == capW && dm.heightPixels == capH) return;
        capW = dm.widthPixels;
        capH = dm.heightPixels;
        capDpi = dm.densityDpi;
        if (reader != null) reader.close();
        reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2);
        if (display == null) {
            display = projection.createVirtualDisplay("chess", capW, capH, capDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, null);
        } else {
            display.resize(capW, capH, capDpi);
            display.setSurface(reader.getSurface());
        }
    }

    private Bitmap lastFull;       // newest full-screen frame (the display only delivers frames when something changes)
    private int cropX, cropY, cropW, cropH;

    /**
     * Takes a screenshot of the board area (with a small margin) while our own windows are hidden.
     * Returns ARGB pixels of cropW x cropH and sets the recogniser frame inside that crop.
     */
    private int[] grabBoard() throws Exception {
        ensureCapture();
        if (editing) {
            main.post(this::stopEdit);
        }
        main.post(() -> arrow.setAlpha(0f));
        Thread.sleep(editing ? 400 : 120);
        Image img = null;
        for (int i = 0; i < 6; i++) {
            Image n = reader.acquireLatestImage();
            if (n != null) {
                if (img != null) img.close();
                img = n;
                Thread.sleep(40);
            } else if (img != null) {
                break;
            } else {
                Thread.sleep(60);
            }
        }
        main.post(() -> arrow.setAlpha(1f));
        if (img != null) {
            Image.Plane plane = img.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int bw = plane.getRowStride() / plane.getPixelStride();
            Bitmap bmp = Bitmap.createBitmap(bw, capH, Bitmap.Config.ARGB_8888);
            bmp.copyPixelsFromBuffer(buf);
            img.close();
            if (lastFull != null) lastFull.recycle();
            lastFull = bmp;
        }
        if (lastFull == null) return null;
        int margin = Math.round(frameSide / 8f * 0.25f);
        cropX = Math.max(0, Math.round(frameX) - margin);
        cropY = Math.max(0, Math.round(frameY) - margin);
        int x1 = Math.min(Math.min(capW, lastFull.getWidth()), Math.round(frameX + frameSide) + margin);
        int y1 = Math.min(capH, Math.round(frameY + frameSide) + margin);
        cropW = x1 - cropX;
        cropH = y1 - cropY;
        if (cropW < 80 || cropH < 80) return null;
        int[] px = new int[cropW * cropH];
        lastFull.getPixels(px, 0, cropW, cropX, cropY, cropW, cropH);
        rec.setFrame(frameX - cropX, frameY - cropY, frameSide);
        return px;
    }

    // ---------- tasks ----------

    private void learnTask() throws Exception {
        say("Читаю доску...");
        int[] px = grabBoard();
        if (px == null) {
            say("Не получилось снять экран, попробуй ещё раз");
            return;
        }
        if (lastFull != null && !relocating) {
            // the board is found on the whole screen first: this also tells chess.com from Roblox
            int fw = lastFull.getWidth(), fh = lastFull.getHeight();
            int[] full = new int[fw * fh];
            lastFull.getPixels(full, 0, fw, 0, 0, fw, fh);
            float[] d = Recognizer.detectBoard(full, fw, fh);
            if (d != null) {
                boolean styleChanged = Recognizer.lastStyle != style;
                boolean off = Math.abs(d[0] - frameX) > frameSide / 16f || Math.abs(d[1] - frameY) > frameSide / 16f
                        || Math.abs(d[2] - frameSide) > frameSide / 12f;
                if (styleChanged) setStyle(Recognizer.lastStyle);
                if (styleChanged || off) {
                    frameX = d[0];
                    frameY = d[1];
                    frameSide = d[2];
                    saveFrame();
                    px = grabBoard();
                    if (px == null) {
                        say("Не получилось снять экран, попробуй ещё раз");
                        return;
                    }
                }
            }
        }
        String snap = rec.learned ? rec.save() : null;
        float ox = rec.fx, oy = rec.fy, os = rec.fs;
        String err = rec.learn(px, cropW, cropH);
        boolean midGame = false;
        if (err != null && snap != null) {
            // not a starting position: keep the learned shapes and just find the board and its orientation
            rec.load(snap);
            rec.setFrame(ox, oy, os);
            String err2 = rec.adopt(px, cropW, cropH);
            if (err2 == null) {
                err = null;
                midGame = true;
            } else {
                err = err2;
            }
        }
        if (err != null) {
            say(err);
            return;
        }
        // the recogniser nudged the frame onto the board: remember the better position
        frameX = rec.fx + cropX;
        frameY = rec.fy + cropY;
        frameSide = rec.fs;
        saveFrame();
        prefs.edit().putString(tplKey(), rec.save()).apply();
        calibrated = true;
        userColor = rec.whiteAtBottom ? 0 : 1;
        tracker = new Tracker();
        if (midGame) {
            tracker.observe(rec.read(px, cropW, cropH));
            pending = null;
            say("Нашёл доску посреди партии. Ты играешь " + (userColor == 0 ? "белыми" : "чёрными")
                    + ". Жми «Подсказать» или включи «Авто»");
            return;
        }
        tracker.observe(Tracker.startBoard());
        pending = null;
        say("Выучил фигуры. Ты играешь " + (userColor == 0 ? "белыми" : "чёрными")
                + ". Жми «Подсказать» или включи «Авто»");
    }

    private boolean relocating;
    private long lastRelearn;

    private static boolean hasBothKings(char[] b) {
        boolean w = false, k = false;
        for (char c : b) {
            if (c == 'K') w = true;
            if (c == 'k') k = true;
        }
        return w && k;
    }

    /** Looks for the board on the whole screen; moves the frame there if it is somewhere else. */
    private boolean relocateBoard() {
        if (lastFull == null) return false;
        int fw = lastFull.getWidth(), fh = lastFull.getHeight();
        int[] full = new int[fw * fh];
        lastFull.getPixels(full, 0, fw, 0, 0, fw, fh);
        float[] d = Recognizer.detectBoard(full, fw, fh);
        if (d == null) return false;
        if (Recognizer.lastStyle != style) {
            setStyle(Recognizer.lastStyle);
            frameX = d[0];
            frameY = d[1];
            frameSide = d[2];
            saveFrame();
            return true;
        }
        if (Math.abs(d[0] - frameX) < 12 && Math.abs(d[1] - frameY) < 12 && Math.abs(d[2] - frameSide) < 16) return false;
        frameX = d[0];
        frameY = d[1];
        frameSide = d[2];
        saveFrame();
        return true;
    }

    private void scan(boolean manual) throws Exception {
        if (!calibrated) {
            say("Нажми «Рамка», совмести рамку с доской, потом «Учить» (можно в любой позиции)");
            return;
        }
        int[] px = grabBoard();
        if (px == null) {
            if (manual) say("Не получилось снять экран, попробуй ещё раз");
            return;
        }
        char[] b = rec.read(px, cropW, cropH);
        if (b == null) return;
        if (!relocating && (rec.unknown > 2 || !hasBothKings(b))
                && System.currentTimeMillis() - lastRelearn > 4000) {
            lastRelearn = System.currentTimeMillis();
            if (!relocateBoard()) {
                // the frame is on the board but nothing sensible is read: go back to the built-in piece shapes
                rec.load(defaultTpl());
                prefs.edit().remove(tplKey()).apply();
            }
            // the board moved on screen (another screen layout): found it again, learn the position there
            relocating = true;
            try {
                learnTask();
            } finally {
                relocating = false;
            }
            return;
        }
        if (rec.unknown > 0) {
            if (manual) say("Не узнал " + rec.unknown + " фигур. Проверь рамку и нажми «Учить» на начальной позиции");
            return;
        }
        if (!manual) {
            // automatic mode needs two equal readings in a row, so pieces in motion are ignored
            if (pending == null || !java.util.Arrays.equals(pending, b)) {
                pending = b;
                return;
            }
        }
        boolean changed = tracker.observe(b);
        if (!manual && !changed) return;
        int side2move = tracker.sideToMove(userColor);
        if (!manual && side2move != userColor) {
            main.post(() -> arrow.set(null, null));
            say("Ход соперника...");
            return;
        }
        String[] err = new String[1];
        String fen = tracker.fen(b, manual ? userColor : side2move, err);
        if (fen == null) {
            pending = null;   // read the board again next time
            say(err[0] + "\n" + rec.diag(px, cropW, cropH) + "; обрезка " + cropX + "," + cropY);
            return;
        }
        say("Думаю...");
        Engine.Result res;
        try {
            res = Engine.best(fen);
        } catch (Exception e) {
            say("Нет связи с движком, проверь интернет");
            return;
        }
        if (res == null) {
            say("Движок не ответил на эту позицию");
            return;
        }
        int from = Tracker.squareFromName(res.uci.substring(0, 2));
        int to = Tracker.squareFromName(res.uci.substring(2, 4));
        if (!moveFits(b, from, to)) {
            // the engine's move is impossible for the piece we think stands there: the board was misread
            pending = null;
            say("Ошибся при чтении доски, перечитываю...");
            return;
        }
        lastFen = fen;
        float[] fc = rec.centre(from), tc = rec.centre(to);
        // rec.centre is relative to the board crop: shift to screen coordinates
        final float[] f = {fc[0] + cropX, fc[1] + cropY};
        final float[] t = {tc[0] + cropX, tc[1] + cropY};
        main.post(() -> arrow.set(f, t));
        say("Лучший ход: " + res.uci.substring(0, 2) + " - " + res.uci.substring(2)
                + (res.eval.isEmpty() ? "" : "   оценка " + res.eval));
    }

    /** Rough geometry check that the piece on `from` could travel to `to`. */
    private static boolean moveFits(char[] b, int from, int to) {
        char p = b[from];
        if (p == '.') return false;
        int df = Math.abs(to % 8 - from % 8), dr = to / 8 - from / 8, ar = Math.abs(dr);
        switch (Character.toLowerCase(p)) {
            case 'n':
                return df * ar == 2;
            case 'b':
                return df == ar && df > 0;
            case 'r':
                return (df == 0) != (ar == 0);
            case 'q':
                return (df == ar && df > 0) || ((df == 0) != (ar == 0));
            case 'k':
                return (df <= 1 && ar <= 1 && df + ar > 0) || (ar == 0 && df == 2);
            case 'p': {
                int dir = Character.isUpperCase(p) ? 1 : -1;
                if (dr * dir <= 0 || ar > 2) return false;
                if (df > 1) return false;
                if (df == 1) return ar == 1;
                return true;
            }
            default:
                return false;
        }
    }

    private void toggleAuto() {
        auto = !auto;
        autoBtn.setText(auto ? "Авто: вкл" : "Авто: выкл");
        autoBtn.setBackground(rounded(auto ? 0xFFB8892B : 0xFF3B3936, 8, 0));
        if (auto) {
            say("Авто включено, слежу за доской");
            loop();
        }
    }

    private void loop() {
        if (!auto || !running) return;
        if (!busy && !editing) {
            worker.execute(() -> {
                if (busy) return;
                busy = true;
                try {
                    scan(false);
                } catch (Exception e) {
                    say("Ошибка: " + e.getClass().getSimpleName());
                } finally {
                    busy = false;
                }
            });
        }
        main.postDelayed(this::loop, 700);
    }
}
