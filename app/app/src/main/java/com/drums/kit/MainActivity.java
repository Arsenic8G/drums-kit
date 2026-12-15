package com.drums.kit;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

/**
 * Простейший пульт: 10 кнопок-пэдов, мастер-громкость, статус USB-MIDI.
 * Графика рисуется кодом — без XML-разметки и внешних библиотек.
 */
public class MainActivity extends Activity implements MidiBridge.Listener {

    private static final int[] PAD_COLORS = {
            0xFF42D3E8, 0xFF42D3E8, 0xFFFFC94A, 0xFFFFC94A, 0xFFFFC94A,
            0xFFB98CF0, 0xFFEF6A9B, 0xFF5FD98A, 0xFF5FD98A, 0xFFB98CF0
    };
    private static final String[] PAD_NAMES = {
            "Хэт", "Педаль", "Том 1", "Том 2", "Том 3",
            "Райд", "Малый", "Пол-том 1", "Пол-том 2", "Перк"
    };
    private static final int[] PAD_KIND = {
            AudioEngine.HAT, AudioEngine.HAT_PEDAL, AudioEngine.TOM, AudioEngine.TOM, AudioEngine.TOM,
            AudioEngine.RIDE, AudioEngine.SNARE, AudioEngine.FLOOR, AudioEngine.FLOOR, AudioEngine.PERC
    };

    private AudioEngine audio;
    private MidiBridge midi;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Button[] padButtons = new Button[10];
    private TextView status;
    private TextView lastHit;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF070B10);
        int pad = dp(10);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Drums Kit");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        root.addView(title);

        status = new TextView(this);
        status.setText("USB-MIDI: поиск устройства…");
        status.setTextColor(0xFF6F8598);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        status.setPadding(0, dp(2), 0, dp(6));
        status.setOnClickListener(v -> { if (midi != null) midi.rescan(); });
        root.addView(status);

        // сетка 2 x 5
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        for (int row = 0; row < 2; row++) {
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            for (int col = 0; col < 5; col++) {
                final int i = row * 5 + col;
                Button b = new Button(this);
                b.setText(PAD_NAMES[i] + "\nCH" + i);
                b.setTextColor(0xFFE6F4FA);
                b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF10202B));
                b.setPadding(0, dp(8), 0, dp(8));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(68), 1f);
                lp.setMargins(dp(2), dp(2), dp(2), dp(2));
                line.addView(b, lp);
                b.setOnClickListener(v -> hit(i, 100));
                padButtons[i] = b;
            }
            grid.addView(line);
        }
        root.addView(grid);

        lastHit = new TextView(this);
        lastHit.setText("—");
        lastHit.setTextColor(0xFF42D3E8);
        lastHit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        lastHit.setPadding(0, dp(8), 0, dp(4));
        root.addView(lastHit);

        TextView volLabel = new TextView(this);
        volLabel.setText("Мастер-громкость");
        volLabel.setTextColor(0xFF6F8598);
        volLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        root.addView(volLabel);

        SeekBar vol = new SeekBar(this);
        vol.setMax(100);
        vol.setProgress(70);
        vol.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (audio != null) audio.setMaster(p / 100f);
            }
            public void onStartTrackingTouch(SeekBar s) { }
            public void onStopTrackingTouch(SeekBar s) { }
        });
        root.addView(vol);

        TextView help = new TextView(this);
        help.setText("Кнопки — проверка звука. Удар с пьезо приходит по USB-MIDI "
                + "(ноты 42/44/48/50/47/51/38/41/43/60).");
        help.setTextColor(0xFF42566A);
        help.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        help.setPadding(0, dp(10), 0, 0);
        root.addView(help);

        setContentView(root);

        audio = new AudioEngine();
        audio.setMaster(0.7f);
        audio.start();
        midi = new MidiBridge(this, this);
        midi.start();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void hit(int i, int vel) {
        if (audio != null) audio.trigger(PAD_KIND[i], vel);
        if (midi != null) {
            int c = PAD_COLORS[i];
            midi.sendPadColor(i, (c >> 16) & 0xFF, (c >> 8) & 0xFF, c & 0xFF);
        }
        lastHit.setText("Пэд " + i + " · " + PAD_NAMES[i] + " · vel " + vel);
        final Button b = padButtons[i];
        if (b != null) {
            b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(PAD_COLORS[i]));
            ui.postDelayed(() ->
                    b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF10202B)), 130);
        }
    }

    @Override
    public void onPad(int pad, int velocity, boolean on) {
        if (!on) return;
        ui.post(() -> hit(pad, velocity));
    }

    @Override
    public void onStatus(String s) {
        ui.post(() -> { if (status != null) status.setText(s); });
    }

    @Override
    protected void onDestroy() {
        if (midi != null) midi.stop();
        if (audio != null) audio.stop();
        super.onDestroy();
    }
}
