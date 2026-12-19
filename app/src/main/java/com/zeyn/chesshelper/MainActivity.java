package com.zeyn.chesshelper;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {

    private static final int REQ_CAPTURE = 1;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        float d = getResources().getDisplayMetrics().density;
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(0xFF1F1E1C);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * d);
        col.setPadding(pad, pad * 2, pad, pad);
        sv.addView(col);

        TextView title = new TextView(this);
        title.setText("Шахматный помощник");
        title.setTextColor(0xFFF2F0EC);
        title.setTextSize(28);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        col.addView(title);

        TextView info = new TextView(this);
        info.setTextColor(0xFFD6D2CA);
        info.setTextSize(16);
        info.setLineSpacing(0, 1.15f);
        info.setPadding(pad, pad, pad, pad);
        info.setBackground(round(0xFF2A2927, 16, d));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.setMargins(0, pad, 0, pad);
        info.setText("Плавающая панель поверх экрана. Читает доску на экране и стрелкой показывает лучший ход.\n\n"
                + "1. Нажми «Включить помощника», разреши показ поверх других окон и запись экрана.\n"
                + "2. Открой шахматы с ботом. На панели нажми «Рамка» и совмести рамку с доской 8 на 8 клеток "
                + "(тяни внутри или за правый нижний угол), потом нажми «Рамка» ещё раз.\n"
                + "3. Когда фигуры стоят в начальной позиции, нажми «Учить». Это нужно один раз для каждого набора фигур.\n"
                + "4. «Подсказать» показывает лучший ход, «Авто» делает это сам, когда походил соперник.\n\n"
                + "Ставь панель так, чтобы она не закрывала доску. Нужен интернет.\n\n"
                + "Только для партий с ботом и тренировки. В играх против людей подсказки запрещены правилами "
                + "сайтов и ведут к бану.");
        col.addView(info, ilp);

        Button start = new Button(this);
        start.setText("Включить помощника");
        start.setTextSize(18);
        start.setAllCaps(false);
        start.setTextColor(0xFFFFFFFF);
        start.setBackground(round(0xFF5D9948, 14, d));
        start.setStateListAnimator(null);
        start.setPadding(0, pad / 2, 0, pad / 2);
        start.setOnClickListener(v -> begin());
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.setMargins(0, 0, 0, pad / 2);
        col.addView(start, slp);

        Button stop = new Button(this);
        stop.setText("Выключить помощника");
        stop.setAllCaps(false);
        stop.setTextColor(0xFFF2F0EC);
        stop.setBackground(round(0xFF3B3936, 14, d));
        stop.setStateListAnimator(null);
        stop.setOnClickListener(v -> stopService(new Intent(this, OverlayService.class)));
        col.addView(stop, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(sv);
    }

    private static GradientDrawable round(int color, int radiusDp, float density) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusDp * density);
        return g;
    }

    private void begin() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Разреши показ поверх других окон и вернись назад", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
            return;
        }
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 2);
        }
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_CAPTURE && res == RESULT_OK && data != null) {
            Intent svc = new Intent(this, OverlayService.class);
            svc.putExtra("code", res);
            svc.putExtra("data", data);
            startForegroundService(svc);
            Toast.makeText(this, "Помощник включён. Открой шахматы", Toast.LENGTH_LONG).show();
            moveTaskToBack(true);
        }
    }
}
