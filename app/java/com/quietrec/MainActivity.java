package com.quietrec;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Point;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {

    private static final int REQ_CAPTURE = 1001;
    private static final int REQ_AUDIO = 1002;
    private static final int REQ_NOTIF = 1003;

    private static final int BG = 0xFF0E1116;
    private static final int CARD = 0xFF161B22;
    private static final int ACCENT = 0xFF34D399;
    private static final int RED = 0xFFF87171;
    private static final int TEXT = 0xFFE6EDF3;
    private static final int MUTED = 0xFF8B949E;

    private MediaProjectionManager mpm;
    private SharedPreferences sp;
    private int quality = 1;

    private TextView statusView;
    private TextView recordBtn;
    private Switch audioSwitch;
    private final TextView[] chips = new TextView[3];

    private BroadcastReceiver receiver;
    private boolean receiverRegistered = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sp = getSharedPreferences("cfg", MODE_PRIVATE);
        quality = sp.getInt("q", 1);
        mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        buildUi();
        audioSwitch.setChecked(sp.getBoolean("audio", true));
        styleChips();
        refresh();
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF);
        }
    }

    // ---------- UI ----------

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private GradientDrawable round(int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private GradientDrawable roundStroke(int color, float radiusDp, int strokeColor) {
        GradientDrawable d = round(color, radiusDp);
        d.setStroke(dp(1.5f), strokeColor);
        return d;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(round(CARD, 18));
        c.setPadding(dp(16), dp(16), dp(16), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        c.setLayoutParams(lp);
        return c;
    }

    private TextView label(String s, int sizeSp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sizeSp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(30), dp(20), dp(24));
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = label("静录", 30, TEXT, true);
        root.addView(title);

        TextView sub = label("游戏录屏 · 全程无悬浮窗 · 不挡画面", 13, MUTED, false);
        sub.setPadding(0, dp(6), 0, dp(20));
        root.addView(sub);

        // 画质
        LinearLayout qCard = card();
        qCard.addView(label("画质", 14, MUTED, false));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(10), 0, 0);
        String[] names = {"流畅 540p", "均衡 720p", "高清 原生"};
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            TextView chip = new TextView(this);
            chip.setText(names[i]);
            chip.setTextSize(12);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(4), dp(11), dp(4), dp(11));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.rightMargin = i < 2 ? dp(8) : 0;
            chip.setLayoutParams(lp);
            chip.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    quality = idx;
                    styleChips();
                    sp.edit().putInt("q", quality).apply();
                }
            });
            chips[i] = chip;
            row.addView(chip);
        }
        qCard.addView(row);
        root.addView(qCard);

        // 声音
        LinearLayout aCard = card();
        LinearLayout aRow = new LinearLayout(this);
        aRow.setOrientation(LinearLayout.HORIZONTAL);
        aRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout aCol = new LinearLayout(this);
        aCol.setOrientation(LinearLayout.VERTICAL);
        aCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        aCol.addView(label("录制游戏内声音", 15, TEXT, false));
        TextView aHint = label("只录游戏/媒体声，不含麦克风", 12, MUTED, false);
        aHint.setPadding(0, dp(4), 0, 0);
        aCol.addView(aHint);
        aRow.addView(aCol);
        audioSwitch = new Switch(this);
        audioSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b, boolean c) {
                sp.edit().putBoolean("audio", c).apply();
            }
        });
        aRow.addView(audioSwitch);
        aCard.addView(aRow);
        root.addView(aCard);

        // 录制按钮
        recordBtn = label("开始录屏", 19, BG, true);
        recordBtn.setGravity(Gravity.CENTER);
        recordBtn.setBackground(round(ACCENT, 20));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(62));
        blp.topMargin = dp(6);
        recordBtn.setLayoutParams(blp);
        recordBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                onRecordClick();
            }
        });
        root.addView(recordBtn);

        statusView = label("就绪", 13, MUTED, false);
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(dp(4), dp(14), dp(4), dp(4));
        root.addView(statusView);

        TextView foot = label("开始后直接切回游戏。要停下时下拉通知栏点「停止」，\n或回到这里再点一次。文件存放到 相册 › Movies › 静录。",
                12, MUTED, false);
        foot.setPadding(0, dp(10), 0, 0);
        root.addView(foot);

        setContentView(scroll);
    }

    private void styleChips() {
        for (int i = 0; i < 3; i++) {
            if (chips[i] == null) continue;
            boolean on = i == quality;
            if (on) {
                chips[i].setBackground(roundStroke(0x3334D399, 12, ACCENT));
                chips[i].setTextColor(ACCENT);
                chips[i].setTypeface(Typeface.DEFAULT_BOLD);
            } else {
                chips[i].setBackground(round(0xFF1F242C, 12));
                chips[i].setTextColor(MUTED);
                chips[i].setTypeface(Typeface.DEFAULT);
            }
        }
    }

    // ---------- 状态 ----------

    private void refresh() {
        boolean rec = RecorderService.recording;
        if (recordBtn == null) return;
        if (rec) {
            recordBtn.setText("停止录屏");
            recordBtn.setBackground(round(RED, 20));
        } else {
            recordBtn.setText("开始录屏");
            recordBtn.setBackground(round(ACCENT, 20));
        }
        String msg = RecorderService.lastMessage;
        if (msg == null || msg.length() == 0) msg = rec ? "录制中…" : "就绪";
        statusView.setText(msg);
        statusView.setTextColor(rec ? ACCENT : MUTED);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!receiverRegistered) {
            receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent i) {
                    refresh();
                }
            };
            IntentFilter f = new IntentFilter(RecorderService.ACTION_STATE);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(receiver, f);
            }
            receiverRegistered = true;
        }
        refresh();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (receiverRegistered) {
            try {
                unregisterReceiver(receiver);
            } catch (Throwable ignore) {
            }
            receiverRegistered = false;
        }
    }

    // ---------- 流程 ----------

    private void onRecordClick() {
        if (RecorderService.recording) {
            Intent i = new Intent(this, RecorderService.class);
            i.setAction(RecorderService.ACTION_STOP);
            startService(i);
            return;
        }
        if (audioSwitch.isChecked()
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
            return;
        }
        startCaptureFlow();
    }

    private void startCaptureFlow() {
        try {
            Intent intent;
            if (Build.VERSION.SDK_INT >= 34) {
                // v1.3: Android 14+ 默认可能只让用户选“单个应用”，那样切到别的 App 画面就停了。
                // 显式要求“整个屏幕”，后台录制才不会被中断。
                intent = mpm.createScreenCaptureIntent(
                        MediaProjectionConfig.createConfigForDefaultDisplay());
            } else {
                intent = mpm.createScreenCaptureIntent();
            }
            startActivityForResult(intent, REQ_CAPTURE);
        } catch (Throwable t) {
            toast("无法请求录屏授权：" + t.getMessage());
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == REQ_AUDIO) {
            startCaptureFlow();
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_CAPTURE) return;
        if (res != RESULT_OK || data == null) {
            toast("已取消录屏授权");
            return;
        }
        sp.edit().putBoolean("audio", audioSwitch.isChecked()).putInt("q", quality).apply();
        Intent it = new Intent(this, RecorderService.class);
        it.setAction(RecorderService.ACTION_START);
        it.putExtra(RecorderService.EXTRA_CODE, res);
        it.putExtra(RecorderService.EXTRA_DATA, data);
        it.putExtra(RecorderService.EXTRA_QUALITY, quality);
        it.putExtra(RecorderService.EXTRA_AUDIO, audioSwitch.isChecked());
        startForegroundService(it);
        toast("开始录制，切回游戏吧");
    }

    /** 返回 {宽, 高, dpi, fps, 码率} */
    private int[] computeSize(int q) {
        DisplayManager dmgr = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        Display d = dmgr.getDisplay(Display.DEFAULT_DISPLAY);
        Point real = new Point();
        d.getRealSize(real);
        DisplayMetrics m = getResources().getDisplayMetrics();
        int rw = real.x > 0 ? real.x : m.widthPixels;
        int rh = real.y > 0 ? real.y : m.heightPixels;
        int rdpi = m.densityDpi;

        int targetW;
        int fps;
        int bitrate;
        if (q == 0) {
            targetW = 540;
            fps = 24;
            bitrate = 3_500_000;
        } else if (q == 2) {
            targetW = rw;
            fps = 30;
            bitrate = 16_000_000;
        } else {
            targetW = 720;
            fps = 30;
            bitrate = 7_000_000;
        }
        int targetH = (int) Math.round((double) targetW * rh / rw);
        targetW = even(targetW);
        targetH = even(targetH);
        int dpi = (int) Math.round((double) rdpi * targetW / rw);
        if (dpi < 120) dpi = 120;
        return new int[]{targetW, targetH, dpi, fps, bitrate};
    }

    private static int even(int v) {
        if (v < 2) return 2;
        return (v % 2 == 0) ? v : v - 1;
    }
}
