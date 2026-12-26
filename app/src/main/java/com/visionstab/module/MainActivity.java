package com.visionstab.module;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

public class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView tv = new TextView(this);
        tv.setText("VisionStab (phase 1)\n\n"
                + "1. Install LSPosed.\n"
                + "2. Enable VisionStab in LSPosed and select its scope "
                + "(camera apps).\n"
                + "3. Force-stop and reopen the target app.\n"
                + "4. If the module is active, the preview gets a slight\n"
                + "   center crop zoom from the GPU surface proxy.\n\n"
                + "Logs: logcat tag Xposed, filter \"VisionStab\".");
        tv.setPadding(48, 48, 48, 48);
        tv.setTextSize(16);
        setContentView(tv);
    }
}
