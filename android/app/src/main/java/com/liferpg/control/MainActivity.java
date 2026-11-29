package com.liferpg.control;

import android.Manifest;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.WebView;

import androidx.activity.OnBackPressedCallback;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    private WebView web;
    private int topDp = 0;
    private int bottomDp = 0;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // super 之后再注册，保证我们在 Capacitor 自带的返回处理之前拿到事件
        installBackHandler();
        try {
            web = getBridge().getWebView();
            web.setBackgroundColor(Color.parseColor("#EEF4FA"));
            web.addJavascriptInterface(new NativeBridge(this), "RewardNative");

            // Android 15+ 强制 edge-to-edge，把状态栏/导航栏高度回传给前端 CSS 变量
            ViewCompat.setOnApplyWindowInsetsListener(web, (v, insets) -> {
                Insets bars = insets.getInsets(
                        WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
                float density = getResources().getDisplayMetrics().density;
                applySafeArea(Math.round(bars.top / density), Math.round(bars.bottom / density));
                return insets;
            });
            ViewCompat.requestApplyInsets(web);
            web.postDelayed(new Runnable() {
                @Override
                public void run() {
                    applySafeArea(topDp, bottomDp);
                }
            }, 1500);

            // 守护由系统绑定的无障碍服务承载，不启动前台服务。
            // 通知栏那条剩余时间是普通通知，Android 13+ 需要一次授权，只在第一次问。
            maybeAskNotify();
        } catch (Exception ignored) {
        }
    }

    private void maybeAskNotify() {
        try {
            if (Build.VERSION.SDK_INT < 33) return;
            Wallet w = Wallet.get(this);
            if (!w.notifyShade() || w.notifyAsked() || ShadeNotify.granted(this)) return;
            w.markNotifyAsked();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 9102);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == 9102) {
            AppWatcher watcher = GuardState.watcher();
            if (watcher != null) watcher.refreshShadeNotify();
        }
    }

    private void applySafeArea(int top, int bottom) {
        topDp = top;
        bottomDp = bottom;
        if (web == null) return;
        String js = "try{var r=document.documentElement;"
                + "r.style.setProperty('--sat','" + top + "px');"
                + "r.style.setProperty('--sab','" + bottom + "px');}catch(e){}";
        web.evaluateJavascript(js, null);
    }

    /* ---------------- 返回手势 ---------------- */
    /* Android 16（API 36）起，targetSdk 36 的应用不再收到 onBackPressed()，也不再有
       KEYCODE_BACK 事件——返回统一走 OnBackPressedDispatcher。旧实现在新系统上完全
       不执行，于是侧滑就成了系统默认的「退出应用」。
       这里用 OnBackPressedCallback 接管每一次返回：回调里先问前端要不要消费，前端
       说不要才真正 finish。回调本身是消费的，所以系统不会抢在我们判断之前退出。 */
    private volatile boolean backPending = false;

    private final Runnable backTimeout = () -> {
        if (backPending) {
            backPending = false;
            finish();
        }
    };

    private void installBackHandler() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                askFrontThenExit();
            }
        });
    }

    /** 问前端「这一下返回你接不接」；接就什么都不做，不接才退出。 */
    private void askFrontThenExit() {
        if (web == null) {
            finish();
            return;
        }
        // 上一次判断还没回来：忽略这次，别连按两下就退出
        if (backPending) return;
        backPending = true;
        final Handler h = new Handler(Looper.getMainLooper());
        h.postDelayed(backTimeout, 900);
        web.evaluateJavascript(
                "(function(){try{return !!(window.__androidBack&&window.__androidBack());}catch(e){return false;}})()",
                value -> {
                    h.removeCallbacks(backTimeout);
                    if (!backPending) return;
                    backPending = false;
                    // WebView 还在加载时拿到的是 "null"，这时退出正是预期
                    if (!"true".equals(value)) finish();
                });
    }
}
