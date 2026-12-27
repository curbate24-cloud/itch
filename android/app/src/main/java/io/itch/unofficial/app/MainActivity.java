package io.itch.unofficial.app;

import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.Window;
import androidx.activity.OnBackPressedCallback;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    private static final int APP_BACKGROUND_COLOR = Color.parseColor("#141414");
    private OnBackPressedCallback backPressedCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        registerPlugin(ItchNativeBridgePlugin.class);
        super.onCreate(savedInstanceState);

        Window window = getWindow();
        if (window != null) {
            View decorView = window.getDecorView();
            decorView.setBackgroundColor(APP_BACKGROUND_COLOR);

            // On API 35+, edge-to-edge ignores statusBarColor/navigationBarColor;
            // the dark #141414 decorView background shows behind transparent bars.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                window.setStatusBarColor(APP_BACKGROUND_COLOR);
                window.setNavigationBarColor(APP_BACKGROUND_COLOR);
            }

            WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(window, decorView);
            // false = light (white) icons on dark #141414 bars
            controller.setAppearanceLightStatusBars(false);
            controller.setAppearanceLightNavigationBars(false);
        }

        // Route hardware/gesture Back to the web renderer so modals, mobile drawer,
        // and tab history unwind before exiting the app.
        backPressedCallback = new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (getBridge() == null || getBridge().getWebView() == null) {
                    dispatchDefaultBack();
                    return;
                }
                getBridge().getWebView().evaluateJavascript(
                    "(function(){ return typeof window.__itchHandleAndroidBack === 'function' && !!window.__itchHandleAndroidBack(); })()",
                    value -> {
                        if (!"true".equals(value)) {
                            dispatchDefaultBack();
                        }
                    }
                );
            }
        };
        getOnBackPressedDispatcher().addCallback(this, backPressedCallback);
    }

    private void dispatchDefaultBack() {
        if (backPressedCallback != null) {
            backPressedCallback.setEnabled(false);
        }
        try {
            getOnBackPressedDispatcher().onBackPressed();
        } finally {
            if (backPressedCallback != null) {
                backPressedCallback.setEnabled(true);
            }
        }
    }
}
