package com.noland.overlaysoundboard;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.IBinder;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public class OverlayService extends Service {

    static final String CHANNEL_ID = "overlay";
    static boolean running = false;

    // 声の高さの候補（大きいほど高い声）
    private static final float[] PITCHES = {1.0f, 1.2f, 1.4f, 1.6f};

    private WindowManager wm;
    private WindowManager.LayoutParams lp;
    private LinearLayout root;
    private LinearLayout panel;
    private LinearLayout list;
    private ScrollView scroll;
    private EditText input;
    private Button voiceBtn;
    private Button pitchBtn;
    private Button langBtn;
    private int langIdx = 0; // 0=日本語, 1=英語
    private InputMethodManager imm;
    private SharedPreferences prefs;
    private final List<MediaPlayer> players = new ArrayList<>();

    private TextToSpeech tts;
    private boolean ttsReady = false;
    private boolean ttsInitializing = false;
    private String pendingText = null;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable shutdownTtsTask = this::shutdownTts;
    private final List<Voice> voices = new ArrayList<>();
    private int voiceIdx = 0;
    private int pitchIdx = 1;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startAsForeground();
        if (!Settings.canDrawOverlays(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (root == null) {
            prefs = getSharedPreferences("tts", MODE_PRIVATE);
            voiceIdx = prefs.getInt("voice", 0);
            pitchIdx = Math.min(prefs.getInt("pitch", 1), PITCHES.length - 1);
            langIdx = prefs.getInt("lang", 0) == 1 ? 1 : 0;
            imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            buildOverlay();
        }
        running = true;
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        stopAll();
        handler.removeCallbacks(shutdownTtsTask);
        shutdownTts();
        if (root != null && wm != null) {
            try {
                wm.removeView(root);
            } catch (Exception ignored) {
            }
            root = null;
        }
        super.onDestroy();
    }

    private void startAsForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "サウンドボード", NotificationManager.IMPORTANCE_LOW);
        nm.createNotificationChannel(ch);

        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification n = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("サウンドボード動作中")
                .setContentText("♪ボタンをタップして音を鳴らせるよ")
                .setContentIntent(pi)
                .setOngoing(true)
                .build();

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(1, n);
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    // ---------- 読み上げ（TTS） ----------

    // パネルを開いた時だけ読み上げエンジンを起動する（常時動かすと重いため）
    private void ensureTts() {
        handler.removeCallbacks(shutdownTtsTask);
        if (tts != null || ttsInitializing) {
            return;
        }
        ttsInitializing = true;
        tts = new TextToSpeech(this, status -> {
            ttsInitializing = false;
            if (tts == null) {
                return;
            }
            if (status != TextToSpeech.SUCCESS) {
                try {
                    tts.shutdown();
                } catch (Exception ignored) {
                }
                tts = null;
                ttsReady = false;
                pendingText = null;
                Toast.makeText(this, "読み上げを準備できなかったよ", Toast.LENGTH_SHORT).show();
                return;
            }
            tts.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            ttsReady = applyLanguage();
            updateTtsButtons();
            if (pendingText != null) {
                String t = pendingText;
                pendingText = null;
                speak(t);
            }
        });
    }

    private void shutdownTts() {
        if (tts != null) {
            try {
                tts.stop();
                tts.shutdown();
            } catch (Exception ignored) {
            }
        }
        tts = null;
        ttsReady = false;
        ttsInitializing = false;
        pendingText = null;
        voices.clear();
    }

    private String langCode() {
        return langIdx == 0 ? "ja" : "en";
    }

    private String sample() {
        return langIdx == 0 ? "こんにちは" : "Hello";
    }

    // いまの言語の声を読み込む。データがなければ false
    private boolean applyLanguage() {
        voices.clear();
        Locale loc = langIdx == 0 ? Locale.JAPAN : Locale.US;
        int r = tts.setLanguage(loc);
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            return false;
        }
        try {
            if (tts.getVoices() != null) {
                for (Voice v : tts.getVoices()) {
                    if (langCode().equals(v.getLocale().getLanguage())) {
                        voices.add(v);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        // 通信が要らない声を先に、あとは名前順
        Collections.sort(voices, (a, b) -> {
            int na = a.isNetworkConnectionRequired() ? 1 : 0;
            int nb = b.isNetworkConnectionRequired() ? 1 : 0;
            if (na != nb) {
                return na - nb;
            }
            return a.getName().compareTo(b.getName());
        });
        if (voiceIdx >= voices.size()) {
            voiceIdx = 0;
        }
        return true;
    }

    private void updateTtsButtons() {
        if (voiceBtn == null || pitchBtn == null || langBtn == null) {
            return;
        }
        langBtn.setText(langIdx == 0 ? "言語 日本語" : "言語 English");
        int total = Math.max(voices.size(), 1);
        voiceBtn.setText("声 " + (voiceIdx + 1) + "/" + total);
        pitchBtn.setText("高さ " + (pitchIdx + 1) + "/" + PITCHES.length);
    }

    private void speak(String text) {
        text = text.trim();
        if (text.isEmpty()) {
            return;
        }
        if (tts == null) {
            pendingText = text;
            ensureTts();
            return;
        }
        if (ttsInitializing) {
            pendingText = text;
            return;
        }
        if (!ttsReady) {
            Toast.makeText(this, "読み上げの準備ができてないよ（音声データを確認してね）",
                    Toast.LENGTH_LONG).show();
            return;
        }
        try {
            if (!voices.isEmpty()) {
                tts.setVoice(voices.get(voiceIdx));
            }
            tts.setPitch(PITCHES[pitchIdx]);
            tts.setSpeechRate(1.0f);
            tts.speak(text, TextToSpeech.QUEUE_ADD, null, "u" + System.nanoTime());
        } catch (Exception e) {
            Toast.makeText(this, "読み上げに失敗したよ", Toast.LENGTH_SHORT).show();
        }
    }

    private void cycleVoice() {
        if (voices.size() > 1) {
            voiceIdx = (voiceIdx + 1) % voices.size();
            prefs.edit().putInt("voice", voiceIdx).apply();
        }
        updateTtsButtons();
        speak(sample());
    }

    private void cyclePitch() {
        pitchIdx = (pitchIdx + 1) % PITCHES.length;
        prefs.edit().putInt("pitch", pitchIdx).apply();
        updateTtsButtons();
        speak(sample());
    }

    private void cycleLang() {
        if (tts == null || ttsInitializing) {
            return;
        }
        int oldLang = langIdx;
        int oldVoice = voiceIdx;
        langIdx = 1 - langIdx;
        voiceIdx = 0;
        if (!applyLanguage()) {
            // 音声データがない：元に戻す
            langIdx = oldLang;
            voiceIdx = oldVoice;
            ttsReady = applyLanguage();
            updateTtsButtons();
            Toast.makeText(this, "その言語の音声データが端末にないよ", Toast.LENGTH_LONG).show();
            return;
        }
        ttsReady = true;
        prefs.edit().putInt("lang", langIdx).putInt("voice", voiceIdx).apply();
        updateTtsButtons();
        speak(sample());
    }

    // ---------- キーボードの出し入れ ----------

    private void setFocusable(boolean focusable) {
        if (root == null) {
            return;
        }
        if (focusable) {
            lp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        } else {
            lp.flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        }
        try {
            wm.updateViewLayout(root, lp);
        } catch (Exception ignored) {
        }
    }

    private void closeKeyboard() {
        if (input != null) {
            imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
            input.clearFocus();
        }
        setFocusable(false);
    }

    private void sendInput() {
        String t = input.getText().toString();
        input.setText("");
        closeKeyboard();
        speak(t);
    }

    // ---------- 画面の組み立て ----------

    private void buildOverlay() {
        wm = getSystemService(WindowManager.class);

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        // 丸いボタン（ドラッグで移動、タップで開閉）
        TextView bubble = new TextView(this);
        bubble.setText("♪");
        bubble.setTextSize(24);
        bubble.setTextColor(Color.WHITE);
        bubble.setGravity(Gravity.CENTER);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(Color.parseColor("#E64A19"));
        bubble.setBackground(circle);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(dp(56), dp(56));
        root.addView(bubble, bp);

        // 開くパネル
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(8), dp(8), dp(8), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#EE222222"));
        bg.setCornerRadius(dp(12));
        panel.setBackground(bg);
        panel.setVisibility(View.GONE);

        // 1段目：止める / 終了
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        Button stopSound = makeButton("■ 止める", "#616161");
        stopSound.setOnClickListener(v -> stopAll());
        Button quit = makeButton("× 終了", "#B71C1C");
        quit.setOnClickListener(v -> stopSelf());
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(0, dp(40), 1f);
        hp.setMargins(dp(2), dp(2), dp(2), dp(2));
        header.addView(stopSound, hp);
        header.addView(quit, hp);
        panel.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 2段目：入力欄 + 話す
        LinearLayout talkRow = new LinearLayout(this);
        talkRow.setOrientation(LinearLayout.HORIZONTAL);
        talkRow.setGravity(Gravity.CENTER_VERTICAL);

        input = new EditText(this);
        input.setHint("ここに打って話す");
        input.setHintTextColor(Color.parseColor("#999999"));
        input.setTextColor(Color.WHITE);
        input.setTextSize(14);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendInput();
                return true;
            }
            return false;
        });
        input.setOnTouchListener((v, e) -> {
            if (e.getAction() == MotionEvent.ACTION_DOWN
                    && (lp.flags & WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0) {
                setFocusable(true);
                v.postDelayed(() -> {
                    input.requestFocus();
                    imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
                }, 150);
            }
            return false;
        });
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        talkRow.addView(input, ip);

        Button talk = makeButton("話す", "#00796B");
        talk.setOnClickListener(v -> sendInput());
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(dp(64), dp(40));
        tp.setMargins(dp(4), 0, 0, 0);
        talkRow.addView(talk, tp);

        panel.addView(talkRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 3段目：声 / 高さ
        LinearLayout voiceRow = new LinearLayout(this);
        voiceRow.setOrientation(LinearLayout.HORIZONTAL);
        langBtn = makeButton("言語", "#455A64");
        langBtn.setOnClickListener(v -> cycleLang());
        voiceBtn = makeButton("声", "#455A64");
        voiceBtn.setOnClickListener(v -> cycleVoice());
        pitchBtn = makeButton("高さ", "#455A64");
        pitchBtn.setOnClickListener(v -> cyclePitch());
        for (Button b : new Button[]{langBtn, voiceBtn, pitchBtn}) {
            b.setTextSize(11);
            b.setPadding(0, 0, 0, 0);
        }
        LinearLayout.LayoutParams vp = new LinearLayout.LayoutParams(0, dp(40), 1f);
        vp.setMargins(dp(2), dp(2), dp(2), dp(2));
        voiceRow.addView(langBtn, vp);
        voiceRow.addView(voiceBtn, vp);
        voiceRow.addView(pitchBtn, vp);
        panel.addView(voiceRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        updateTtsButtons();

        // 音のボタン一覧
        scroll = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list);
        panel.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(200)));

        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(dp(270),
                LinearLayout.LayoutParams.WRAP_CONTENT);
        pp.topMargin = dp(6);
        root.addView(panel, pp);

        lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;
        lp.x = dp(16);
        lp.y = dp(120);

        bubble.setOnTouchListener(new View.OnTouchListener() {
            private int startX;
            private int startY;
            private float touchX;
            private float touchY;
            private boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = lp.x;
                        startY = lp.y;
                        touchX = e.getRawX();
                        touchY = e.getRawY();
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = e.getRawX() - touchX;
                        float dy = e.getRawY() - touchY;
                        if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) {
                            moved = true;
                        }
                        if (moved) {
                            lp.x = startX + (int) dx;
                            lp.y = startY + (int) dy;
                            wm.updateViewLayout(root, lp);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!moved) {
                            togglePanel();
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });

        wm.addView(root, lp);
    }

    private void togglePanel() {
        if (panel.getVisibility() == View.VISIBLE) {
            closeKeyboard();
            panel.setVisibility(View.GONE);
            // 閉じて15秒たったら読み上げエンジンを止める
            handler.postDelayed(shutdownTtsTask, 15000);
        } else {
            reloadList();
            panel.setVisibility(View.VISIBLE);
            ensureTts();
        }
    }

    private void reloadList() {
        list.removeAllViews();
        File dir = new File(getFilesDir(), "sounds");
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) {
            TextView empty = new TextView(this);
            empty.setText("音がないよ。アプリで追加してね");
            empty.setTextColor(Color.WHITE);
            empty.setPadding(dp(8), dp(8), dp(8), dp(8));
            list.addView(empty);
            return;
        }
        Arrays.sort(files);
        for (File f : files) {
            Button b = makeButton(MainActivity.labelOf(f), "#E64A19");
            b.setOnClickListener(v -> play(f));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
            p.setMargins(dp(2), dp(2), dp(2), dp(2));
            list.addView(b, p);
        }
    }

    private Button makeButton(String text, String color) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setAllCaps(false);
        b.setSingleLine(true);
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.parseColor(color));
        d.setCornerRadius(dp(8));
        b.setBackground(d);
        return b;
    }

    private void play(File f) {
        try {
            final MediaPlayer mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
            mp.setDataSource(f.getAbsolutePath());
            mp.setOnPreparedListener(m -> m.start());
            mp.setOnCompletionListener(m -> {
                players.remove(m);
                m.release();
            });
            mp.setOnErrorListener((m, what, extra) -> {
                players.remove(m);
                m.release();
                return true;
            });
            players.add(mp);
            mp.prepareAsync();
        } catch (Exception ignored) {
        }
    }

    private void stopAll() {
        if (tts != null) {
            try {
                tts.stop();
            } catch (Exception ignored) {
            }
        }
        List<MediaPlayer> copy = new ArrayList<>(players);
        players.clear();
        for (MediaPlayer m : copy) {
            try {
                m.release();
            } catch (Exception ignored) {
            }
        }
    }
}
