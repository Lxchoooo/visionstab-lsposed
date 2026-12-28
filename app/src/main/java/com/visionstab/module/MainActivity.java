package com.visionstab.module;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

public class MainActivity extends Activity {

    private static final String PREFS_NAME = "visionstab";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_STRENGTH = "strength";

    private SharedPreferences prefs;
    private boolean worldReadable;
    private Switch toggle;
    private TextView status;
    private TextView strengthLabel;
    private SeekBar strengthBar;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = openPrefs();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(24), dp(24), dp(24));

        TextView title = new TextView(this);
        title.setTextSize(22f);
        title.setText("VisionStab");
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setTextSize(13f);
        subtitle.setPadding(0, dp(4), 0, dp(16));
        subtitle.setText("Estabilización de video solo por visión (sin giroscopio) "
                + "mediante un proxy de superficies Camera2.");
        root.addView(subtitle);

        toggle = new Switch(this);
        toggle.setText("Estabilización activada");
        toggle.setChecked(prefs == null || prefs.getBoolean(KEY_ENABLED, true));
        toggle.setEnabled(prefs != null);
        toggle.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (prefs != null) {
                    prefs.edit().putBoolean(KEY_ENABLED, isChecked).commit();
                }
                updateStatus();
            }
        });
        root.addView(toggle);

        strengthLabel = new TextView(this);
        strengthLabel.setTextSize(14f);
        strengthLabel.setPadding(0, dp(18), 0, dp(2));
        root.addView(strengthLabel);

        strengthBar = new SeekBar(this);
        strengthBar.setMax(100);
        strengthBar.setProgress(moduleStrength());
        strengthBar.setEnabled(prefs != null);
        strengthBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser && prefs != null) {
                    prefs.edit().putInt(KEY_STRENGTH, progress).commit();
                }
                updateStrengthLabel(progress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        root.addView(strengthBar);
        updateStrengthLabel(strengthBar.getProgress());

        status = new TextView(this);
        status.setTextSize(13f);
        status.setPadding(0, dp(10), 0, 0);
        root.addView(status);

        TextView help = new TextView(this);
        help.setTextSize(13f);
        help.setPadding(0, dp(20), 0, 0);
        help.setText("Cómo usarlo:\n"
                + "1. Instala LSPosed y activa VisionStab.\n"
                + "2. Elige el alcance (apps de cámara, WhatsApp, Instagram, TikTok...).\n"
                + "3. Fuerza la detención y reabre la app objetivo.\n"
                + "4. El interruptor y la fuerza se leen al crear una superficie de "
                + "cámara nueva; si los cambias a mitad de sesión, cierra y reabre "
                + "la cámara.\n"
                + "5. Fuerza 100% compensa todo el movimiento detectado; valores "
                + "menores suavizan menos y recortan menos el encuadre.\n\n"
                + "Registro: logcat -s Xposed | grep VisionStab\n"
                + "Etiquetas: VisionStab, VisionStab/GL");
        root.addView(help);

        setContentView(root);
        updateStatus();
    }

    private SharedPreferences openPrefs() {
        try {
            SharedPreferences p = getSharedPreferences(PREFS_NAME, Context.MODE_WORLD_READABLE);
            worldReadable = true;
            return p;
        } catch (SecurityException e) {
            try {
                return getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            } catch (Throwable t) {
                return null;
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private int moduleStrength() {
        if (prefs == null) return 100;
        try {
            int s = prefs.getInt(KEY_STRENGTH, 100);
            if (s < 0) return 0;
            if (s > 100) return 100;
            return s;
        } catch (Throwable t) {
            return 100;
        }
    }

    private void updateStrengthLabel(int progress) {
        if (strengthLabel == null) return;
        strengthLabel.setText("Fuerza de estabilización: " + progress + "%");
    }

    private void updateStatus() {
        if (status == null) return;
        String version = "0.3.0";
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
        }
        boolean enabled = prefs == null || prefs.getBoolean(KEY_ENABLED, true);
        StringBuilder sb = new StringBuilder();
        sb.append("Estado: ").append(enabled ? "activada" : "desactivada");
        sb.append("  ·  fuerza ").append(moduleStrength()).append("%");
        sb.append("  ·  módulo ").append(version);
        if (prefs == null) {
            sb.append("\nNo se pudo abrir la configuración compartida.");
        } else if (!worldReadable) {
            sb.append("\nAviso: LSPosed no está presente en este proceso; el interruptor "
                    + "puede no llegar a las apps enganchadas.");
        } else {
            sb.append("\nPreferencias compartidas listas para LSPosed.");
        }
        status.setText(sb.toString());
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }
}
