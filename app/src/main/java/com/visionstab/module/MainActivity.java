package com.visionstab.module;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.util.concurrent.TimeUnit;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

public class MainActivity extends Activity {

    private static final String PREFS_NAME = "visionstab";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_STRENGTH = "strength";

    private static boolean serviceListenerRegistered;
    private static volatile XposedService boundService;
    private static volatile String serviceInfo = "";
    private static volatile String serviceError = "";
    private static WeakReference<MainActivity> currentActivity = new WeakReference<>(null);

    private SharedPreferences prefs;
    private SharedPreferences legacyPrefs;
    private boolean usingRemote;
    private boolean updatingUi;
    private Switch toggle;
    private TextView status;
    private TextView strengthLabel;
    private SeekBar strengthBar;
    private Button scopeButton;
    private TextView scopeStatus;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        legacyPrefs = openLegacyPrefs();
        prefs = legacyPrefs;
        currentActivity = new WeakReference<>(this);

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(24), dp(24), dp(24));
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setTextSize(22f);
        title.setText("VisionStab");
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setTextSize(13f);
        subtitle.setPadding(0, dp(4), 0, dp(16));
        subtitle.setText("Estabilización de video solo por visión (sin giroscopio) "
                + "mediante un proxy de superficies Camera2/Camera1.");
        root.addView(subtitle);

        toggle = new Switch(this);
        toggle.setText("Estabilización activada");
        toggle.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (updatingUi) return;
                persistBoolean(KEY_ENABLED, isChecked);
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
        strengthBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (updatingUi) return;
                if (fromUser) {
                    persistInt(KEY_STRENGTH, progress);
                    updateStatus();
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
        updateStrengthLabel(100);

        status = new TextView(this);
        status.setTextSize(13f);
        status.setPadding(0, dp(10), 0, 0);
        root.addView(status);

        TextView scopeTitle = new TextView(this);
        scopeTitle.setTextSize(14f);
        scopeTitle.setPadding(0, dp(22), 0, dp(2));
        scopeTitle.setText("Alcance universal (Vector/LSPosed con CLI)");
        root.addView(scopeTitle);

        Button scopeButtonView = new Button(this);
        scopeButtonView.setText("Aplicar alcance universal (root)");
        scopeButtonView.setAllCaps(false);
        scopeButton = scopeButtonView;
        scopeButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyUniversalScope();
            }
        });
        root.addView(scopeButton);

        scopeStatus = new TextView(this);
        scopeStatus.setTextSize(12f);
        scopeStatus.setPadding(0, dp(6), 0, 0);
        scopeStatus.setText("Añade todas las apps con permiso CÁMARA al alcance "
                + "del módulo mediante /data/adb/lspd/cli y activa auto_include "
                + "(apps nuevas) si hay sqlite3. Pide root.");
        root.addView(scopeStatus);

        TextView help = new TextView(this);
        help.setTextSize(13f);
        help.setPadding(0, dp(20), 0, dp(8));
        help.setText("Cómo usarlo:\n"
                + "1. Instala LSPosed (o Vector-TS) y activa VisionStab.\n"
                + "2. Pulsa «Aplicar alcance universal (root)» o elige las apps "
                + "de cámara en el gestor de LSPosed.\n"
                + "3. Fuerza la detención y reabre la app objetivo.\n"
                + "4. El interruptor y la fuerza se leen al crear una superficie de "
                + "cámara nueva; si los cambios no llegan, reabre la cámara o "
                + "reinicia la app objetivo.\n"
                + "5. Fuerza 100% compensa todo el movimiento detectado; valores "
                + "menores suavizan menos y recortan menos el encuadre.\n\n"
                + "Registro: LSPosed/Vector → Registros\n"
                + "Etiquetas: VisionStab, VisionStab/GL");
        root.addView(help);

        setContentView(scroll);
        syncControlsFromPrefs();
        ensureServiceListener();
        if (boundService != null) onServiceBoundUi();
        updateStatus();
    }

    @Override
    protected void onDestroy() {
        MainActivity current = currentActivity.get();
        if (current == this) currentActivity = new WeakReference<>(null);
        super.onDestroy();
    }

    private SharedPreferences openLegacyPrefs() {
        try {
            return getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        } catch (Throwable t) {
            return null;
        }
    }

    private void ensureServiceListener() {
        if (serviceListenerRegistered) return;
        serviceListenerRegistered = true;
        XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
            @Override
            public void onServiceBind(final XposedService service) {
                boundService = service;
                serviceError = "";
                final MainActivity act = currentActivity.get();
                if (act != null) {
                    act.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            act.onServiceBoundUi();
                        }
                    });
                }
            }

            @Override
            public void onServiceDied(final XposedService service) {
                if (boundService == service) boundService = null;
                final MainActivity act = currentActivity.get();
                if (act != null) {
                    act.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            act.onServiceDiedUi();
                        }
                    });
                }
            }
        });
    }

    private void onServiceBoundUi() {
        XposedService service = boundService;
        if (service == null) return;
        try {
            SharedPreferences remote = service.getRemotePreferences(PREFS_NAME);
            serviceInfo = service.getFrameworkName() + " " + service.getFrameworkVersion()
                    + " (API " + service.getApiVersion() + ")";
            migrateLegacySettings(remote);
            prefs = remote;
            usingRemote = true;
            serviceError = "";
        } catch (Throwable t) {
            usingRemote = false;
            prefs = legacyPrefs;
            serviceInfo = "";
            String msg = t.getMessage();
            serviceError = msg != null ? msg : t.toString();
        }
        syncControlsFromPrefs();
        updateStatus();
    }

    private void onServiceDiedUi() {
        usingRemote = false;
        prefs = legacyPrefs;
        serviceInfo = "";
        serviceError = "servicio desconectado";
        syncControlsFromPrefs();
        updateStatus();
    }

    private void migrateLegacySettings(SharedPreferences remote) {
        if (legacyPrefs == null) return;
        try {
            boolean hasEnabled = remote.contains(KEY_ENABLED);
            boolean hasStrength = remote.contains(KEY_STRENGTH);
            if (hasEnabled && hasStrength) return;
            if (!legacyPrefs.contains(KEY_ENABLED) && !legacyPrefs.contains(KEY_STRENGTH)) return;
            SharedPreferences.Editor editor = remote.edit();
            if (!hasEnabled && legacyPrefs.contains(KEY_ENABLED)) {
                editor.putBoolean(KEY_ENABLED, legacyPrefs.getBoolean(KEY_ENABLED, true));
            }
            if (!hasStrength && legacyPrefs.contains(KEY_STRENGTH)) {
                editor.putInt(KEY_STRENGTH,
                        clampStrength(legacyPrefs.getInt(KEY_STRENGTH, 100)));
            }
            editor.commit();
        } catch (Throwable ignored) {
        }
    }

    private void persistBoolean(String key, boolean value) {
        SharedPreferences current = prefs;
        if (current != null) {
            try {
                current.edit().putBoolean(key, value).apply();
            } catch (Throwable ignored) {
            }
        }
        if (legacyPrefs != null && legacyPrefs != current) {
            try {
                legacyPrefs.edit().putBoolean(key, value).apply();
            } catch (Throwable ignored) {
            }
        }
    }

    private void persistInt(String key, int value) {
        SharedPreferences current = prefs;
        if (current != null) {
            try {
                current.edit().putInt(key, value).apply();
            } catch (Throwable ignored) {
            }
        }
        if (legacyPrefs != null && legacyPrefs != current) {
            try {
                legacyPrefs.edit().putInt(key, value).apply();
            } catch (Throwable ignored) {
            }
        }
    }

    private void syncControlsFromPrefs() {
        if (toggle == null || strengthBar == null) return;
        updatingUi = true;
        try {
            toggle.setEnabled(prefs != null);
            strengthBar.setEnabled(prefs != null);
            boolean enabled = prefs == null || prefs.getBoolean(KEY_ENABLED, true);
            toggle.setChecked(enabled);
            int strength = moduleStrength();
            strengthBar.setProgress(strength);
            updateStrengthLabel(strength);
        } catch (Throwable ignored) {
        } finally {
            updatingUi = false;
        }
    }

    private static int clampStrength(int s) {
        if (s < 0) return 0;
        if (s > 100) return 100;
        return s;
    }

    private int moduleStrength() {
        if (prefs == null) return 100;
        try {
            return clampStrength(prefs.getInt(KEY_STRENGTH, 100));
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
        String version = "0.4.8";
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
        }
        boolean enabled = prefs == null || prefs.getBoolean(KEY_ENABLED, true);
        StringBuilder sb = new StringBuilder();
        sb.append("Estado: ").append(enabled ? "activada" : "desactivada");
        sb.append("  ·  fuerza ").append(moduleStrength()).append("%");
        sb.append("  ·  módulo ").append(version);
        if (usingRemote) {
            sb.append("\nServicio Xposed conectado: ").append(serviceInfo);
        } else if (!serviceError.isEmpty()) {
            sb.append("\nServicio Xposed no disponible (").append(serviceError)
                    .append("); usando preferencias locales.");
        } else if (prefs == null) {
            sb.append("\nNo se pudo abrir la configuración compartida.");
        } else {
            sb.append("\nEsperando servicio Xposed/Vector… las preferencias locales "
                    + "se sincronizan al conectar.");
        }
        status.setText(sb.toString());
    }

    private void applyUniversalScope() {
        if (scopeButton == null || scopeStatus == null) return;
        scopeButton.setEnabled(false);
        scopeStatus.setText("Aplicando alcance universal con root…\n"
                + "Si aparece un diálogo de root, acéptalo.");
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String result = runScopeScript();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (scopeStatus != null) scopeStatus.setText(result);
                        if (scopeButton != null) scopeButton.setEnabled(true);
                    }
                });
            }
        }, "VisionStabScope").start();
    }

    private String runScopeScript() {
        final File script = new File(getCacheDir(), "scope_all.sh");
        try (InputStream in = getAssets().open("scope_all.sh");
             FileOutputStream out = new FileOutputStream(script)) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } catch (Throwable t) {
            return "Error copiando el script: " + t;
        }
        //noinspection ResultOfMethodCallIgnored
        script.setReadable(true, false);
        String quotedPath = "'" + script.getAbsolutePath().replace("'", "'\\''") + "'";
        String[] suCandidates = {"su", "/system/bin/su", "/sbin/su",
                "/debug_ramdisk/su", "/data/adb/ksu/bin/su", "/data/adb/ap/bin/su"};
        Process proc = null;
        Throwable lastErr = null;
        for (String su : suCandidates) {
            try {
                proc = new ProcessBuilder(su, "-c", "sh " + quotedPath)
                        .redirectErrorStream(true)
                        .start();
                break;
            } catch (Throwable t) {
                lastErr = t;
            }
        }
        if (proc == null) {
            return "No se pudo ejecutar root (su): " + lastErr;
        }
        try {
            try {
                proc.getOutputStream().close();
            } catch (Throwable ignored) {
            }
            boolean finished = proc.waitFor(180, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroy();
                return "Tiempo de espera agotado ejecutando el script con root.";
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(proc.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (sb.length() < 4000) sb.append(line).append('\n');
                }
            }
            int code = proc.exitValue();
            String out = sb.toString().trim();
            if (out.isEmpty()) out = "(sin salida)";
            if (code != 0) {
                return "Falló (código " + code + "):\n" + out
                        + "\n\nTambién puedes ejecutar scripts/scope_all.sh con root.";
            }
            return "Listo (código 0):\n" + out;
        } catch (Throwable t) {
            return "Error ejecutando root: " + t;
        } finally {
            try {
                proc.destroy();
            } catch (Throwable ignored) {
            }
        }
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }
}
