package com.liferpg.control;

import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.webkit.JavascriptInterface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * WebView 与原生之间的唯一通道（window.RewardNative）。
 * 所有方法都返回 JSON 字符串，JS 侧自己 JSON.parse。
 */
public class NativeBridge {

    private final MainActivity act;

    public NativeBridge(MainActivity activity) {
        this.act = activity;
    }

    /* ---------------- 基础 ---------------- */

    @JavascriptInterface
    public String ping() {
        return "pong";
    }

    private Wallet w() {
        return Wallet.get(act);
    }

    private String fail(String msg) {
        try {
            return new JSONObject().put("ok", false).put("error", msg).toString();
        } catch (Exception e) {
            return "{\"ok\":false}";
        }
    }

    private String wrap(JSONObject o) {
        try {
            o.put("ok", true);
            o.put("status", statusJson());
            return o.toString();
        } catch (Exception e) {
            return fail("serialize");
        }
    }

    /* ---------------- 状态 ---------------- */

    @JavascriptInterface
    public String getState() {
        try {
            return wrap(w().snapshot());
        } catch (Exception e) {
            return fail("state");
        }
    }

    @JavascriptInterface
    public String status() {
        try {
            return wrap(new JSONObject());
        } catch (Exception e) {
            return fail("status");
        }
    }

    private JSONObject statusJson() {
        JSONObject s = new JSONObject();
        try {
            /* accessibility 只代表「系统设置里的开关是开着的」；
               accessibilityConnected 才是「系统真的把服务绑上了、守护在跑」。
               荣耀/华为这类会杀后台的 ROM 上，前者为 true、后者为 false 是最常见的
               故障形态，界面必须能区分，否则用户以为一切正常。 */
            s.put("accessibility", a11yEnabled());
            s.put("accessibilityConnected", GuardState.accessibilityConnected);
            s.put("vendor", Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.toLowerCase(Locale.US));
            s.put("sdk", Build.VERSION.SDK_INT);
            s.put("sms", smsGranted());
            s.put("screenOn", true);
            s.put("notify", ShadeNotify.granted(act));
        } catch (Exception ignored) {
        }
        return s;
    }

    /* ---------------- 短信自动记账 ---------------- */

    private boolean smsGranted() {
        try {
            return act.checkSelfPermission(android.Manifest.permission.RECEIVE_SMS)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Exception e) {
            return false;
        }
    }

    /** 取走短信解析出的交易队列（取完即清空），返回 JSON 数组。 */
    @JavascriptInterface
    public String drainPayments() {
        try {
            return PayQueue.drain(act).toString();
        } catch (Exception e) {
            return "[]";
        }
    }

    /** 请求短信读取权限（只用于识别银行消费短信，不读取验证码以外的内容）。 */
    @JavascriptInterface
    public void requestSms() {
        try {
            if (smsGranted()) return;
            act.requestPermissions(new String[]{android.Manifest.permission.RECEIVE_SMS}, 9101);
        } catch (Exception ignored) {
        }
    }

    private boolean a11yEnabled() {
        try {
            String flat = Settings.Secure.getString(act.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (flat == null) return false;
            String pkg = act.getPackageName();
            String[] targets = {
                    pkg + "/" + AppWatcher.class.getName(),
                    pkg + "/" + pkg + ".AppWatcher",
                    pkg + "/.AppWatcher"
            };
            for (String t : targets) {
                if (flat.contains(t)) return true;
            }
            return GuardState.accessibilityConnected;
        } catch (Exception e) {
            return false;
        }
    }

    /* ---------------- 额度 ---------------- */

    @JavascriptInterface
    public String checkIn() {
        try {
            long bal = w().addReward();
            JSONObject o = new JSONObject();
            o.put("balanceMs", bal);
            o.put("addedMinutes", w().rewardMinutes());
            return wrap(o);
        } catch (Exception e) {
            return fail("checkin");
        }
    }

    @JavascriptInterface
    public String addMinutes(int minutes) {
        try {
            long bal = w().addMinutes(minutes);
            JSONObject o = new JSONObject();
            o.put("balanceMs", bal);
            return wrap(o);
        } catch (Exception e) {
            return fail("addMinutes");
        }
    }

    @JavascriptInterface
    public String setRewardMinutes(int m) {
        w().setRewardMinutes(m);
        return getState();
    }

    @JavascriptInterface
    public String setEnforce(boolean b) {
        w().setEnforce(b);
        return getState();
    }

    @JavascriptInterface
    public String setGuardOn(boolean b) {
        w().setGuardOn(b);
        // 守护循环由系统绑定的无障碍服务承载，开/关只改钱包状态即可。
        return getState();
    }

    /** 通知栏那条剩余时间：开关立刻生效，不用等下一次 tick。 */
    @JavascriptInterface
    public String setNotify(boolean b) {
        w().setNotifyShade(b);
        /* Android 13 起发通知要用户点头；只在第一次打开时问，别每次启动都弹 */
        if (b && Build.VERSION.SDK_INT >= 33 && !ShadeNotify.granted(act) && !w().notifyAsked()) {
            w().markNotifyAsked();
            try {
                act.requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 9102);
            } catch (Exception ignored) {
            }
        }
        AppWatcher watcher = GuardState.watcher();
        if (watcher != null) watcher.refreshShadeNotify();
        else ShadeNotify.refresh(act, w());
        return getState();
    }

    /** 守护轮询频率：fast 1s / balanced 3s / saver 5s / ultra 8s。 */
    @JavascriptInterface
    public String setTickProfile(String p) {
        w().setTickProfile(p);
        return getState();
    }

    /** 通知被系统关掉时，直接跳到本应用的通知设置页。 */
    @JavascriptInterface
    public void openNotifySettings() {
        try {
            Intent i;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                i.putExtra(Settings.EXTRA_APP_PACKAGE, act.getPackageName());
            } else {
                i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + act.getPackageName()));
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
        } catch (Exception ignored) {
        }
    }

    @JavascriptInterface
    public String resetBalance() {
        w().reset();
        return getState();
    }

    /* ---------------- 受管应用 ---------------- */

    @JavascriptInterface
    public String addApp(String pkg, String label) {
        if (pkg == null || pkg.trim().length() == 0) return fail("empty");
        String p = pkg.trim();
        String real = w().labelOf(p);
        boolean exists = real.length() > 0 || isInstalled(p);
        if (!exists) return fail("not_installed");
        w().addApp(p, real.length() > 0 ? real : label);
        return getState();
    }

    private boolean isInstalled(String pkg) {
        try {
            act.getPackageManager().getApplicationInfo(pkg, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @JavascriptInterface
    public String removeApp(String pkg) {
        w().removeApp(pkg);
        return getState();
    }

    @JavascriptInterface
    public String labelOf(String pkg) {
        try {
            return new JSONObject().put("ok", true).put("label", w().labelOf(pkg)).toString();
        } catch (Exception e) {
            return fail("label");
        }
    }

    /** 桌面可启动的应用列表，供设置页直接挑选，省得手打包名。 */
    @JavascriptInterface
    public String listApps() {
        try {
            PackageManager pm = act.getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN, null);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> list = pm.queryIntentActivities(main, 0);

            Set<String> seen = new HashSet<String>();
            List<String[]> rows = new ArrayList<String[]>();
            for (ResolveInfo ri : list) {
                if (ri == null || ri.activityInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                if (pkg == null || pkg.equals(act.getPackageName())) continue;
                if (!seen.add(pkg)) continue;
                CharSequence lb = ri.loadLabel(pm);
                rows.add(new String[]{pkg, lb == null ? pkg : lb.toString()});
            }
            Collections.sort(rows, new Comparator<String[]>() {
                @Override
                public int compare(String[] a, String[] b) {
                    return a[1].compareToIgnoreCase(b[1]);
                }
            });

            JSONArray arr = new JSONArray();
            for (String[] r : rows) {
                JSONObject o = new JSONObject();
                o.put("pkg", r[0]);
                o.put("label", r[1]);
                arr.put(o);
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("apps", arr);
            return out.toString();
        } catch (Exception e) {
            return fail("list");
        }
    }

    /* ---------------- 提示音＋震动 ---------------- */

    /** 倒计时走完的提示音＋震动（原生优先；浏览器里 JS 用 Web Audio＋vibrate 兜底）。 */
    @JavascriptInterface
    public String doneCue() {
        try {
            Vibrator vb = (Vibrator) act.getSystemService(Context.VIBRATOR_SERVICE);
            if (vb != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vb.vibrate(VibrationEffect.createWaveform(new long[]{0, 180, 120, 260}, -1));
                } else {
                    vb.vibrate(new long[]{0, 180, 120, 260}, -1);
                }
            }
        } catch (Exception ignored) {
        }
        try {
            final ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85);
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 300);
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        tg.release();
                    } catch (Exception ignored) {
                    }
                }
            }, 800);
        } catch (Exception ignored) {
        }
        return getState();
    }

    /* ---------------- 体验照片：存进相册 / 从相册找回 ---------------- */
    /* 原图不进备份（免费额度扛不住每半小时全量上传），换机必然丢。
       所以上传时顺手往系统相册写一份 —— 相册是换机时一定会被带走的东西
       （手机克隆 / 云相册 / 发给自己都行）。文件名直接用 IndexedDB 的槽位名，
       换机后按名字放回去就能原样归位，不需要任何额外的对应表。 */

    /** 把一张图写进相册 Pictures/意/，文件名 = 槽位名。后台线程，失败不影响主流程。 */
    @JavascriptInterface
    public void saveExpPhoto(String slot, String dataUrl) {
        try {
            if (slot == null || dataUrl == null || dataUrl.length() < 32) return;
            final String name = slot.replaceAll("[^A-Za-z0-9._-]", "_");
            final Context app = act.getApplicationContext();
            new Thread(new Runnable() {
                @Override
                public void run() {
                    writeGallery(app, name, dataUrl);
                }
            }).start();
        } catch (Exception ignored) {
        }
    }

    /** API 29+ 才写：更低的版本要 WRITE_EXTERNAL_STORAGE，为一张照片要权限不值当。 */
    private static void writeGallery(Context ctx, String name, String dataUrl) {
        if (Build.VERSION.SDK_INT < 29) return;
        OutputStream os = null;
        try {
            int comma = dataUrl.indexOf(',');
            String body = comma >= 0 ? dataUrl.substring(comma + 1) : dataUrl;
            byte[] bytes = Base64.decode(body, Base64.DEFAULT);
            if (bytes == null || bytes.length == 0) return;
            /* 新增时是 JPEG，回填存量时是 ImgStore 里的 WebP，按前缀认，别写错扩展名 */
            String mime = "image/jpeg";
            String ext = ".jpg";
            if (dataUrl.startsWith("data:image/webp")) {
                mime = "image/webp";
                ext = ".webp";
            } else if (dataUrl.startsWith("data:image/png")) {
                mime = "image/png";
                ext = ".png";
            }
            ContentValues v = new ContentValues();
            v.put(MediaStore.Images.Media.DISPLAY_NAME, name + ext);
            v.put(MediaStore.Images.Media.MIME_TYPE, mime);
            v.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/意");
            v.put(MediaStore.Images.Media.IS_PENDING, 1);
            Uri uri = ctx.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) return;
            os = ctx.getContentResolver().openOutputStream(uri);
            if (os == null) return;
            os.write(bytes);
            os.flush();
            os.close();
            os = null;
            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            ctx.getContentResolver().update(uri, done, null, null);
        } catch (Exception ignored) {
        } finally {
            try {
                if (os != null) os.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** 打开系统文件选择器挑照片；挑完由 MainActivity 逐张回调 window.__onGalleryItem。 */
    @JavascriptInterface
    public void pickExpPhotos() {
        try {
            act.startExpPhotoPick();
        } catch (Exception e) {
            act.pushGalleryDone(0, "打不开选择器");
        }
    }

    /* ---------------- 权限 / 跳转 ---------------- */

    @JavascriptInterface
    public void openAccessibilitySettings() {
        try {
            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
        } catch (Exception ignored) {
        }
    }

    @JavascriptInterface
    public void openOverlaySettings() {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + act.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
        } catch (Exception ignored) {
        }
    }

    @JavascriptInterface
    public void openBatterySettings() {
        try {
            Intent i = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
        } catch (Exception ignored) {
        }
    }

    @JavascriptInterface
    public void openAutoStartSettings() {
        String[][] tries = {
                {"miui.intent.action.OP_AUTO_START", ""},
                {"miui.intent.action.APP_PERM_EDITOR", ""},
                {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"}
        };
        for (String[] t : tries) {
            try {
                Intent i;
                if (t[1].length() == 0) {
                    i = new Intent(t[0]);
                } else {
                    i = new Intent();
                    i.setComponent(new ComponentName(t[0], t[1]));
                }
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                act.startActivity(i);
                return;
            } catch (Exception ignored) {
            }
        }
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + act.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
        } catch (Exception ignored) {
        }
    }

    @JavascriptInterface
    public void startGuard() {
        // 无障碍服务一旦绑定就在跑计时循环；这里只催一次立即裁决。
        AppWatcher w = GuardState.watcher();
        if (w != null) w.syncNow();
    }

    @JavascriptInterface
    public String getPackageName_() {
        return act.getPackageName();
    }
}
