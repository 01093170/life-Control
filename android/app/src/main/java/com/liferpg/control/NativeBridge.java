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

    /** 还原备份里的剩余时间与奖励设置（同步用），并立刻刷新通知栏读数。 */
    @JavascriptInterface
    public String restoreWallet(String json) {
        try {
            JSONObject o = new JSONObject(json == null ? "{}" : json);
            w().restore(o);
            AppWatcher watcher = GuardState.watcher();
            if (watcher != null) watcher.refreshShadeNotify();
            else ShadeNotify.refresh(act, w());
            return getState();
        } catch (Exception e) {
            return fail("restore");
        }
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

    /** 把一张图写进相册 Pictures/意/，文件名 = 槽位名。返回是否真的写成功。
        以前返回 void，前端不看结果就记账，写失败也当写过了 —— 相册里一直空着、
        回填又永远跳过，这就是「Pictures/意 是个空文件夹」的根因。
        桥方法本来就跑在 WebView 的 JavaBridge 线程上，同步写不会卡界面。 */
    @JavascriptInterface
    public boolean saveExpPhoto(String slot, String dataUrl) {
        try {
            if (slot == null || dataUrl == null || dataUrl.length() < 32) return false;
            String name = slot.replaceAll("[^A-Za-z0-9._-]", "_");
            return writeGallery(act.getApplicationContext(), name, dataUrl);
        } catch (Throwable t) {
            return false;
        }
    }

    /** API 29+ 才写：更低的版本要 WRITE_EXTERNAL_STORAGE，为一张照片要权限不值当。 */
    private static boolean writeGallery(Context ctx, String name, String dataUrl) {
        if (Build.VERSION.SDK_INT < 29) return false;
        OutputStream os = null;
        Uri uri = null;
        try {
            int comma = dataUrl.indexOf(',');
            String body = comma >= 0 ? dataUrl.substring(comma + 1) : dataUrl;
            byte[] bytes = Base64.decode(body, Base64.DEFAULT);
            if (bytes == null || bytes.length == 0) return false;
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
            uri = ctx.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) return false;
            os = ctx.getContentResolver().openOutputStream(uri);
            if (os == null) return false;
            os.write(bytes);
            os.flush();
            os.close();
            os = null;
            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            /* 走到这里就算成功。别拿 update() 的返回值当判据 —— 有些机型清 pending 回 0，
               那会被当成失败，于是前端不记账、下次回填再插一条重复的 */
            ctx.getContentResolver().update(uri, done, null, null);
            return true;
        } catch (Throwable t) {
            /* 半路失败：把那条挂着 IS_PENDING=1、谁都看不见的记录删掉，
               别在相册里留一个「文件管理器显示空目录」的幽灵 */
            try {
                if (uri != null) ctx.getContentResolver().delete(uri, null, null);
            } catch (Throwable ignored) {
            }
            return false;
        } finally {
            try {
                if (os != null) os.close();
            } catch (Exception ignored) {
            }
        }
    }

    /* ---------------- 体验原图包（.zip）：整包导出 / 整包导入 ---------------- */
    /* 原图不进 JSON 备份（每张 200–400KB，日常同步会把免费额度吃光），换机时又确实需要。
       折中办法：单独打一个 zip，走系统分享面板发到新手机，新机先还原数据再导入 —— 
       两边靠「文件名 = IndexedDB 槽位名」配对，不需要任何额外的对应表。 */

    /** 正在打包的临时目录（getCacheDir/expzip）。 */
    private java.io.File expZipDir;

    /** 开始打包：清掉上一次的半成品。 */
    @JavascriptInterface
    public String expZipBegin() {
        try {
            java.io.File base = new java.io.File(act.getCacheDir(), "expzip");
            delTree(base);
            if (!base.isDirectory() && !base.mkdirs()) return fail("建不了临时目录");
            expZipDir = base;
            return "{\"ok\":true}";
        } catch (Throwable t) {
            return fail("建不了临时目录");
        }
    }

    /** 塞一张图进包。JS 逐张调，返回 false 表示这张没写进去（调用方跳过它）。 */
    @JavascriptInterface
    public boolean expZipAdd(String slot, String dataUrl) {
        java.io.FileOutputStream fo = null;
        try {
            if (expZipDir == null || slot == null || dataUrl == null || dataUrl.length() < 32) return false;
            int comma = dataUrl.indexOf(',');
            String body = comma >= 0 ? dataUrl.substring(comma + 1) : dataUrl;
            byte[] bytes = Base64.decode(body, Base64.DEFAULT);
            if (bytes == null || bytes.length == 0) return false;
            String ext = dataUrl.startsWith("data:image/webp") ? ".webp"
                    : dataUrl.startsWith("data:image/png") ? ".png" : ".jpg";
            String name = slot.replaceAll("[^A-Za-z0-9._-]", "_") + ext;
            fo = new java.io.FileOutputStream(new java.io.File(expZipDir, name));
            fo.write(bytes);
            fo.flush();
            fo.close();
            fo = null;
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try {
                if (fo != null) fo.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 收尾：写 manifest、打成 zip 放缓存，然后在主线程弹系统分享面板。 */
    @JavascriptInterface
    public String expZipFinish(String manifestJson) {
        java.io.FileOutputStream fo = null;
        java.util.zip.ZipOutputStream zo = null;
        try {
            if (expZipDir == null || !expZipDir.isDirectory()) return fail("没有正在打包的内容");
            fo = new java.io.FileOutputStream(new java.io.File(expZipDir, "manifest.json"));
            fo.write((manifestJson == null ? "{}" : manifestJson).getBytes("UTF-8"));
            fo.flush();
            fo.close();
            fo = null;

            java.io.File[] fs = expZipDir.listFiles();
            if (fs == null || fs.length <= 1) return fail("没有可打包的图片");

            java.io.File outDir = new java.io.File(act.getCacheDir(), "share");
            if (!outDir.isDirectory() && !outDir.mkdirs()) return fail("建不了输出目录");
            String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new java.util.Date());
            final java.io.File zip = new java.io.File(outDir, "意原图-" + stamp + ".zip");

            int n = 0;
            zo = new java.util.zip.ZipOutputStream(
                    new java.io.BufferedOutputStream(new java.io.FileOutputStream(zip)));
            for (java.io.File f : fs) {
                if (f == null || !f.isFile()) continue;
                if (!"manifest.json".equals(f.getName())) n++;
                zo.putNextEntry(new java.util.zip.ZipEntry(f.getName()));
                java.io.FileInputStream fi = null;
                try {
                    fi = new java.io.FileInputStream(f);
                    byte[] buf = new byte[16384];
                    int r;
                    while ((r = fi.read(buf)) > 0) zo.write(buf, 0, r);
                } finally {
                    try {
                        if (fi != null) fi.close();
                    } catch (Throwable ignored) {
                    }
                }
                zo.closeEntry();
            }
            zo.close();
            zo = null;

            final long bytes = zip.length();
            /* 中间那一堆散图没用了，打包完就删，别让 30MB 临时文件一直躺在缓存里 */
            delTree(expZipDir);
            expZipDir = null;
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    try {
                        act.shareFile(zip, "application/zip");
                    } catch (Throwable ignored) {
                    }
                }
            });
            return new JSONObject().put("ok", true)
                    .put("name", zip.getName())
                    .put("count", n)
                    .put("bytes", bytes).toString();
        } catch (Throwable t) {
            return fail("打包失败：" + t.getMessage());
        } finally {
            try {
                if (fo != null) fo.close();
            } catch (Throwable ignored) {
            }
            try {
                if (zo != null) zo.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 选一个原图包导回来。逐张按文件名（=槽位名）回传，复用「相册找回」那条回调。 */
    @JavascriptInterface
    public void expZipImport() {
        try {
            act.startExpZipImport();
        } catch (Throwable t) {
            act.pushGalleryDone(0, "打不开选择器");
        }
    }

    /** 把一段文本存成真文件并弹分享（JSON 备份用，替掉「复制到备忘录再存 .json」）。 */
    @JavascriptInterface
    public String saveTextFile(String name, String text) {
        java.io.FileOutputStream fo = null;
        try {
            String nm = (name == null || name.trim().isEmpty())
                    ? "backup.json" : name.replaceAll("[^A-Za-z0-9._-]", "_");
            java.io.File outDir = new java.io.File(act.getCacheDir(), "share");
            if (!outDir.isDirectory() && !outDir.mkdirs()) return fail("建不了输出目录");
            final java.io.File f = new java.io.File(outDir, nm);
            fo = new java.io.FileOutputStream(f);
            fo.write((text == null ? "" : text).getBytes("UTF-8"));
            fo.flush();
            fo.close();
            fo = null;
            final String mime = nm.toLowerCase(Locale.ROOT).endsWith(".json")
                    ? "application/json" : "text/plain";
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    try {
                        act.shareFile(f, mime);
                    } catch (Throwable ignored) {
                    }
                }
            });
            return new JSONObject().put("ok", true).put("name", f.getName()).put("bytes", f.length()).toString();
        } catch (Throwable t) {
            return fail("写文件失败");
        } finally {
            try {
                if (fo != null) fo.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void delTree(java.io.File f) {
        try {
            if (f == null || !f.exists()) return;
            java.io.File[] kids = f.listFiles();
            if (kids != null) {
                for (java.io.File k : kids) delTree(k);
            }
            f.delete();
        } catch (Throwable ignored) {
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

    /* ---- 相册自动找回：换机后不用手点，自己扫 Pictures/意/ 按槽位名归位 ---- */

    /** 读相册的权限给没给。给过一次之后就一直有效，换机回来不用再问。 */
    @JavascriptInterface
    public boolean hasGalleryPerm() {
        try {
            return act.hasGalleryPerm();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 申请读相册权限，结果回调 window.__onGalleryPerm(ok)。 */
    @JavascriptInterface
    public void requestGalleryPerm() {
        try {
            act.requestGalleryPerm();
        } catch (Throwable ignored) {
        }
    }

    /** 只补名单里缺的那些槽位，避免把几百张图全读一遍。结果仍走 __onGalleryItem/__onGalleryDone。 */
    @JavascriptInterface
    public void autoRestorePhotos(String slotListJson) {
        try {
            act.autoRestorePhotos(slotListJson);
        } catch (Throwable t) {
            act.pushGalleryDone(0, "扫描相册失败");
        }
    }

    /** 删掉相册里同一张图的旧 .webp 副本（保留 .jpg），弹系统确认框。 */
    @JavascriptInterface
    public void cleanGalleryDupes(String slotListJson) {
        try {
            act.cleanGalleryDupes(slotListJson);
        } catch (Throwable ignored) {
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
