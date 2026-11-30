package com.liferpg.control;

import android.Manifest;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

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

    /* ---------------- 体验照片：从相册找回 ---------------- */
    /* 换机后 IndexedDB 没了，原图只剩相册里那一份。用系统文件选择器（SAF）读取，
       不需要任何存储权限，也不挑照片来源（自己写的、微信存的、数据线拷的都认）。
       逐张回传，避免一次塞几 MB 字符串给 WebView。 */
    private static final int REQ_EXP_PICK = 9203;
    /** 一次最多挑这么多张，太多会让回传排队很久。 */
    private static final int PICK_LIMIT = 12;
    /** 单张上限：1600px 的 JPEG 通常 200–400KB，6MB 已经很宽松。 */
    private static final int PICK_MAX_BYTES = 6 * 1024 * 1024;

    void startExpPhotoPick() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("image/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        i.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        startActivityForResult(i, REQ_EXP_PICK);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_EXP_PICK) return;
        /* 用户自己取消就什么都不做，别回头弹一句「没选到照片」 */
        if (res != RESULT_OK || data == null) return;
        final ArrayList<Uri> uris = new ArrayList<>();
        try {
            if (data != null) {
                ClipData cd = data.getClipData();
                if (cd != null) {
                    for (int i = 0; i < cd.getItemCount() && uris.size() < PICK_LIMIT; i++) {
                        Uri u = cd.getItemAt(i).getUri();
                        if (u != null) uris.add(u);
                    }
                } else if (data.getData() != null) {
                    uris.add(data.getData());
                }
            }
        } catch (Exception ignored) {
        }
        if (uris.isEmpty()) {
            pushGalleryDone(0, "");
            return;
        }
        final Context ctx = getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                int n = 0;
                for (Uri u : uris) {
                    try {
                        String name = displayNameOf(ctx, u);
                        String url = readAsDataUrl(ctx, u, name);
                        if (url == null || url.length() < 32) continue;
                        pushGalleryItem(name, url);
                        n++;
                    } catch (Exception ignored) {
                    }
                }
                pushGalleryDone(n, n == 0 ? "这几张读不出来" : "");
            }
        }).start();
    }

    private static String displayNameOf(Context ctx, Uri u) {
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) {
                String s = c.getString(0);
                if (s != null) return s;
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return "";
    }

    private static String readAsDataUrl(Context ctx, Uri u, String name) {
        InputStream is = null;
        try {
            is = ctx.getContentResolver().openInputStream(u);
            if (is == null) return "";
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            int total = 0;
            while ((n = is.read(buf)) > 0) {
                total += n;
                if (total > PICK_MAX_BYTES) return "";
                bo.write(buf, 0, n);
            }
            String mime = "image/jpeg";
            String ln = name == null ? "" : name.toLowerCase(Locale.ROOT);
            if (ln.endsWith(".png")) mime = "image/png";
            else if (ln.endsWith(".webp")) mime = "image/webp";
            else if (ln.endsWith(".gif")) mime = "image/gif";
            return "data:" + mime + ";base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        } finally {
            try {
                if (is != null) is.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void pushGalleryItem(String name, String dataUrl) {
        final String js = "try{window.__onGalleryItem&&window.__onGalleryItem("
                + JSONObject.quote(name == null ? "" : name) + ","
                + JSONObject.quote(dataUrl == null ? "" : dataUrl) + ");}catch(e){}";
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (web != null) web.evaluateJavascript(js, null);
            }
        });
    }

    void pushGalleryDone(int count, String err) {
        final String js = "try{window.__onGalleryDone&&window.__onGalleryDone("
                + count + "," + JSONObject.quote(err == null ? "" : err) + ");}catch(e){}";
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (web != null) web.evaluateJavascript(js, null);
            }
        });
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
