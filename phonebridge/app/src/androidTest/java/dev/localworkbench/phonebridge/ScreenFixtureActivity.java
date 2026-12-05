package dev.localworkbench.phonebridge;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Rect;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.AtomicFile;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** The test APK runs separately so instrumentation never interrupts the real input service. */
public final class ScreenFixtureActivity extends Activity {
    private AudioTrack tone;
    private Button button;
    private EditText field;
    private boolean tapped;
    private AtomicFile state;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        state = new AtomicFile(new File(getCacheDir(), "remote-screen-fixture.json"));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(36, 36, 36, 36);
        root.setBackgroundColor(Color.rgb(22, 74, 110));
        button = new Button(this);
        button.setText("Tap the test target");
        button.setOnClickListener(v -> { tapped = true; report(); });
        field = new EditText(this);
        field.setHint("Synthetic keyboard input");
        field.setSingleLine(true);
        field.setShowSoftInputOnFocus(false);
        field.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) { report(); }
            public void afterTextChanged(Editable s) {}
        });
        root.addView(button);
        root.addView(field);
        setContentView(root);
        root.post(this::report);
    }

    private JSONArray position(View v, Rect size) throws JSONException {
        int[] xy = new int[2];
        v.getLocationOnScreen(xy);
        return new JSONArray().put((xy[0] + v.getWidth() / 2.0) / size.width())
                .put((xy[1] + v.getHeight() / 2.0) / size.height());
    }
    private void report() {
        Rect size = getWindowManager().getMaximumWindowMetrics().getBounds();
        FileOutputStream stream = null;
        try {
            JSONObject result = new JSONObject().put("button", position(button, size)).put("field", position(field, size))
                    .put("tap", tapped).put("typed", "PhoneBridge42".contentEquals(field.getText()));
            stream = state.startWrite();
            stream.write(result.toString().getBytes(StandardCharsets.UTF_8));
            state.finishWrite(stream);
        } catch (IOException | JSONException failure) {
            state.failWrite(stream);
            throw new IllegalStateException(failure);
        }
    }
    @Override public void onResume() {
        super.onResume();
        short[] pcm = new short[4800];
        for (int i=0; i<pcm.length; i++) pcm[i] = (short)(1200 * Math.sin(2 * Math.PI * 440 * i / 48000));
        tone = new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_ALL).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(48000).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()).setBufferSizeInBytes(pcm.length * 2)
                .setTransferMode(AudioTrack.MODE_STATIC).build();
        tone.write(pcm, 0, pcm.length);
        tone.setLoopPoints(0, pcm.length, -1);
        tone.play();
    }
    @Override public void onPause() { tone.release(); tone = null; super.onPause(); }
    @Override public void onDestroy() { state.delete(); super.onDestroy(); }
}
