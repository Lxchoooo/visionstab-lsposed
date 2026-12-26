package com.visionstab.module;

import android.Manifest;
import android.app.Activity;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Log;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/**
 * VisionStab home screen with two modes:
 *
 * 1. Live (LSPosed/Vector): the hook in MainHook stabilizes Camera2
 *    streams in realtime for the apps selected in the manager. That
 *    path needs root and stays untouched by this screen.
 * 2. Offline (no root): this screen finds the latest video in the
 *    gallery and stabilizes it with a two-pass MediaCodec/GL pipeline
 *    (see OfflineStabilizer), writing the result to Movies/VisionStab.
 *    Two-pass offline smoothing gets much closer to the ffmpeg vidstab
 *    result than the causal live path can.
 */
public class MainActivity extends Activity {

    private static final String TAG = "VisionStabApp";
    private static final int PERM_REQ = 42;
    private static final String OUT_PREFIX = "VID_estabilizado_";

    private TextView latestText;
    private TextView statusText;
    private Button stabilizeButton;
    private ProgressBar progressBar;

    private Uri latestVideoUri;
    private String latestVideoName;
    private volatile boolean running;
    private Uri pendingOutputUri;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = 64;
        root.setPadding(pad, pad, pad, pad);
        root.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView title = new TextView(this);
        title.setText("VisionStab");
        title.setTextSize(26);
        root.addView(title);

        TextView modeText = new TextView(this);
        modeText.setText("\nModo en vivo (LSPosed): se activa desde el "
                + "manager de Vector/LSPosed eligiendo esta app en el alcance.\n\n"
                + "Modo sin root: estabiliza el ultimo video de la galeria "
                + "con analisis de dos pasadas y lo guarda en "
                + "Movies/VisionStab.\n");
        modeText.setTextSize(15);
        root.addView(modeText);

        latestText = new TextView(this);
        latestText.setTextSize(15);
        root.addView(latestText);

        stabilizeButton = new Button(this);
        stabilizeButton.setText("Estabilizar ultimo video");
        stabilizeButton.setOnClickListener(v -> startStabilization());
        root.addView(stabilizeButton);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        root.addView(progressBar);

        statusText = new TextView(this);
        statusText.setTextSize(15);
        root.addView(statusText);

        setContentView(root);

        if (!hasVideoPermission()) {
            requestVideoPermission();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshLatest();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERM_REQ) {
            refreshLatest();
        }
    }

    private boolean hasVideoPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestVideoPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{Manifest.permission.READ_MEDIA_VIDEO}, PERM_REQ);
        } else {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, PERM_REQ);
        }
    }

    private void refreshLatest() {
        if (running) return;
        if (!hasVideoPermission()) {
            latestVideoUri = null;
            latestVideoName = null;
            latestText.setText("\nFalta el permiso de videos para buscar el ultimo clip.\n");
            stabilizeButton.setEnabled(false);
            return;
        }
        latestVideoUri = null;
        latestVideoName = null;
        Cursor cursor = null;
        try {
            // Skip our own stabilized outputs so pressing the button twice
            // does not re-stabilize an already stabilized file.
            cursor = getContentResolver().query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME},
                    MediaStore.Video.Media.DISPLAY_NAME + " NOT LIKE ?",
                    new String[]{OUT_PREFIX + "%"},
                    MediaStore.Video.Media.DATE_ADDED + " DESC");
            if (cursor != null && cursor.moveToFirst()) {
                long id = cursor.getLong(0);
                latestVideoName = cursor.getString(1);
                latestVideoUri = ContentUris.withAppendedId(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
            }
        } catch (Throwable t) {
            Log.w(TAG, "latest video query failed: " + t);
        } finally {
            if (cursor != null) cursor.close();
        }
        if (latestVideoUri != null) {
            latestText.setText("\nUltimo video: " + latestVideoName + "\n");
            stabilizeButton.setEnabled(true);
        } else {
            latestText.setText("\nNo encontre videos en la galeria.\n");
            stabilizeButton.setEnabled(false);
        }
    }

    private Uri createOutputEntry() {
        ContentValues values = new ContentValues();
        String outName = OUT_PREFIX + System.currentTimeMillis() + ".mp4";
        values.put(MediaStore.Video.Media.DISPLAY_NAME, outName);
        values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        if (Build.VERSION.SDK_INT >= 29) {
            values.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/VisionStab");
            values.put(MediaStore.Video.Media.IS_PENDING, 1);
        }
        return getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
    }

    private void startStabilization() {
        if (running || latestVideoUri == null) return;
        final Uri inputUri = latestVideoUri;
        final Uri outputUri = createOutputEntry();
        if (outputUri == null) {
            statusText.setText("No se pudo crear el archivo de salida.");
            return;
        }
        pendingOutputUri = outputUri;
        running = true;
        stabilizeButton.setEnabled(false);
        progressBar.setProgress(0);
        statusText.setText("Procesando " + latestVideoName + " ...");
        Log.i(TAG, "start offline stabilization: " + latestVideoName + " -> " + outputUri);

        new Thread(() -> {
            try {
                OfflineStabilizer.stabilize(MainActivity.this, inputUri, outputUri,
                        (stage, percent) -> runOnUiThread(() -> {
                            progressBar.setProgress(percent);
                            statusText.setText(stage + " (" + percent + "%)");
                        }));
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues done = new ContentValues();
                    done.put(MediaStore.Video.Media.IS_PENDING, 0);
                    getContentResolver().update(outputUri, done, null, null);
                }
                pendingOutputUri = null;
                runOnUiThread(() -> {
                    running = false;
                    progressBar.setProgress(100);
                    statusText.setText("Listo. El video estabilizado esta en Movies/VisionStab.");
                    stabilizeButton.setEnabled(true);
                    refreshLatest();
                });
            } catch (Throwable t) {
                Log.e(TAG, "offline stabilization failed", t);
                try {
                    getContentResolver().delete(outputUri, null, null);
                } catch (Throwable ignored) {}
                pendingOutputUri = null;
                runOnUiThread(() -> {
                    running = false;
                    statusText.setText("Fallo: " + t);
                    stabilizeButton.setEnabled(true);
                    refreshLatest();
                });
            }
        }, "VisionStabOffline").start();
    }
}
