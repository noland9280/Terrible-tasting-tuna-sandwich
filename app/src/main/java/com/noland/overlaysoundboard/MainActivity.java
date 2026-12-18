package com.noland.overlaysoundboard;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;

public class MainActivity extends Activity {

    private static final int REQ_PICK = 1;
    private static final int REQ_NOTI = 2;

    private LinearLayout box;

    static String labelOf(File f) {
        String n = f.getName();
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) : n;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView sv = new ScrollView(this);
        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        box.setPadding(p, p + dp(24), p, p);
        sv.addView(box);
        setContentView(sv);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTI);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        render();
    }

    private TextView text(String s, int size) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setPadding(0, dp(6), 0, dp(6));
        return t;
    }

    private Button button(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private void render() {
        box.removeAllViews();
        box.addView(text("浮かぶサウンドボード", 24));

        boolean canDraw = Settings.canDrawOverlays(this);

        box.addView(text("① 他のアプリの上に表示する許可", 16));
        if (canDraw) {
            box.addView(text("許可済み ✔", 14));
        } else {
            box.addView(button("許可の画面を開く", v -> {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            }));
        }

        box.addView(text("② 鳴らしたい音を追加", 16));
        box.addView(button("音ファイルを選ぶ（複数OK）", v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("audio/*");
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(i, REQ_PICK);
        }));

        File dir = new File(getFilesDir(), "sounds");
        File[] files = dir.listFiles();
        if (files != null && files.length > 0) {
            Arrays.sort(files);
            for (File f : files) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                TextView name = text(labelOf(f), 14);
                row.addView(name, new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                row.addView(button("削除", v -> {
                    f.delete();
                    render();
                }));
                box.addView(row);
            }
        } else {
            box.addView(text("まだ音がないよ", 14));
        }

        box.addView(text("③ スタート", 16));
        if (OverlayService.running) {
            box.addView(button("サウンドボードを止める", v -> {
                stopService(new Intent(this, OverlayService.class));
                v.postDelayed(this::render, 300);
            }));
        } else {
            box.addView(button("サウンドボードを出す", v -> {
                if (!Settings.canDrawOverlays(this)) {
                    Toast.makeText(this, "先に①の許可をしてね", Toast.LENGTH_SHORT).show();
                    return;
                }
                startForegroundService(new Intent(this, OverlayService.class));
                v.postDelayed(this::render, 300);
            }));
        }

        box.addView(text("すぐ消えてしまうとき", 16));
        box.addView(text("電池の最適化の画面で、このアプリを「最適化しない」にしてね。"
                + "HyperOSの場合は、アプリ情報の省電力設定を「制限なし」にすると安定するよ。", 13));
        box.addView(button("電池の最適化の画面を開く", v -> {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }));
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) {
            return;
        }
        final Intent d = data;
        new Thread(() -> {
            ClipData clip = d.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    copyIn(clip.getItemAt(i).getUri());
                }
            } else if (d.getData() != null) {
                copyIn(d.getData());
            }
            runOnUiThread(this::render);
        }).start();
    }

    private void copyIn(Uri uri) {
        String name = "sound";
        Cursor c = getContentResolver().query(uri, null, null, null, null);
        if (c != null) {
            try {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0 && c.moveToFirst()) {
                    name = c.getString(idx);
                }
            } finally {
                c.close();
            }
        }
        name = name.replaceAll("[\\\\/:*?\"<>|]", "_");
        File dir = new File(getFilesDir(), "sounds");
        dir.mkdirs();
        File out = new File(dir, name);
        try (InputStream in = getContentResolver().openInputStream(uri);
             OutputStream os = new FileOutputStream(out)) {
            if (in == null) {
                return;
            }
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
            }
        } catch (Exception e) {
            out.delete();
        }
    }
}
