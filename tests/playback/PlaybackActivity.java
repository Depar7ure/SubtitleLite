package com.harness.subtitlelite.fixture;

import android.app.Activity;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.TextView;

public final class PlaybackActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaPlayer player;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TextView label = new TextView(this);
        label.setText("SubtitleLite 公开语音测试 · 准备播放");
        label.setTextSize(24);
        label.setPadding(40, 100, 40, 40);
        setContentView(label);
        try (AssetFileDescriptor source = getAssets().openFd("fixture.wav")) {
            player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_ALL).build());
            player.setDataSource(source.getFileDescriptor(), source.getStartOffset(), source.getLength());
            player.setOnCompletionListener(value -> {
                label.setText("测试语音播放完成");
                Log.i("SubtitleFixture", "completed elapsed_ms=" + SystemClock.elapsedRealtime());
            });
            player.prepare();
            main.postDelayed(() -> {
                if (player == null) return;
                player.start();
                label.setText("正在播放公开中英语音样本");
                Log.i("SubtitleFixture", "started elapsed_ms=" + SystemClock.elapsedRealtime());
            }, 1500);
        } catch (Exception failure) {
            label.setText("播放失败");
            Log.e("SubtitleFixture", "fixture unavailable", failure);
        }
    }

    @Override public void onDestroy() {
        main.removeCallbacksAndMessages(null);
        if (player != null) { player.release(); player = null; }
        super.onDestroy();
    }
}
