package com.liferpg.control;

import android.Manifest;
import android.content.ClipData;
import android.content.Context;
import android.content.ContentUris;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import androidx.activity.OnBackPressedCallback;
import androidx.core.content.ContextCompat;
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

    /* ---------------- 体验照片：自动找回（相册 → 本机图片库） ---------------- */
    /* 换机后相册里存着 Pictures/意/<槽位名>.jpg，映射关系本来就在备份里。
       但 App 没有枚举相册的资格：Android 10+ 那个「自己写的文件免权限」只对本机
       插入的条目有效，换机后这些文件在系统眼里是别人创建的。所以要一次读取授权，
       之后就自己扫、自己比对、自己回填，一张都不用点。 */
    private static final int REQ_GAL_PERM = 9204;
    private static final int REQ_GAL_DEL = 9205;

    static String galleryPermName() {
        return Build.VERSION.SDK_INT >= 33
                ? android.Manifest.permission.READ_MEDIA_IMAGES
                : android.Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    boolean hasGalleryPerm() {
        try {
            if (ContextCompat.checkSelfPermission(this, galleryPermName())
                    == PackageManager.PERMISSION_GRANTED) return true;
            /* Android 14 起多了一个「只允许访问选中的照片」。那种授权下 query 只能看到
               他勾的那几张 —— 少是少，总比当成没权限好，扫到多少算多少。
               常量字符串直接写，免得低版本编译不过。 */
            if (Build.VERSION.SDK_INT >= 34) {
                return ContextCompat.checkSelfPermission(this,
                        "android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
                        == PackageManager.PERMISSION_GRANTED;
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    void requestGalleryPerm() {
        try {
            requestPermissions(new String[]{galleryPermName()}, REQ_GAL_PERM);
        } catch (Throwable t) {
            pushGalleryPerm(false);
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req != REQ_GAL_PERM) return;
        pushGalleryPerm(hasGalleryPerm());
    }

    private void pushGalleryPerm(boolean ok) {
        final String js = "try{window.__onGalleryPerm&&window.__onGalleryPerm(" + ok + ");}catch(e){}";
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (web != null) web.evaluateJavascript(js, null);
            }
        });
    }

    /** 扫 Pictures/意/，只回传名单里缺的那些。名单是槽位名组成的 JSON 数组。 */
    void autoRestorePhotos(final String slotListJson) {
        final Context ctx = getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (Build.VERSION.SDK_INT < 29) {
                        pushGalleryDone(0, "系统版本太低，请用下面的按钮手动选");
                        return;
                    }
                    if (!hasGalleryPerm()) {
                        pushGalleryDone(0, "还没给相册权限");
                        return;
                    }
                    final Set<String> want = new HashSet<>();
                    try {
                        JSONArray arr = new JSONArray(slotListJson == null ? "[]" : slotListJson);
                        for (int i = 0; i < arr.length(); i++) {
                            String s = arr.optString(i, "");
                            if (s != null && !s.isEmpty()) want.add(s);
                        }
                    } catch (Throwable ignored) {
                    }
                    if (want.isEmpty()) {
                        pushGalleryDone(0, "");
                        return;
                    }
                    Map<String, Uri> ordered = pickGalleryUris(ctx, want, true);
                    if (ordered.isEmpty()) {
                        pushGalleryDone(0, "");
                        return;
                    }
                    int n = 0, fail = 0;
                    for (Map.Entry<String, Uri> en : ordered.entrySet()) {
                        try {
                            String url = readExpPhoto(ctx, en.getValue(), null);
                            if (url == null || url.length() < 32) {
                                fail++;
                                continue;
                            }
                            pushGalleryItem(en.getKey() + ".jpg", url);
                            n++;
                        } catch (Throwable t) {
                            fail++;
                        }
                    }
                    pushGalleryDone(n, fail > 0 ? ("有 " + fail + " 张读不出来") : "");
                } catch (Throwable t) {
                    pushGalleryDone(0, "扫描相册失败");
                }
            }
        }).start();
    }

    /** 在 Pictures/意/ 里按槽位名找文件。同一槽位可能有 .jpg 和 .webp 两份（旧版重复写过），
        preferJpeg 时优先取 jpg —— 相册里那份才是通用格式。 */
    private static Map<String, Uri> pickGalleryUris(Context ctx, Set<String> want, boolean preferJpeg) {
        Map<String, Uri> jpg = new HashMap<>();
        Map<String, Uri> other = new HashMap<>();
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME},
                    MediaStore.Images.Media.RELATIVE_PATH + " LIKE ?",
                    new String[]{"Pictures/意%"},
                    null);
            if (c != null) {
                int idCol = c.getColumnIndex(MediaStore.Images.Media._ID);
                int nameCol = c.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME);
                while (c.moveToNext()) {
                    String dn = c.getString(nameCol);
                    if (dn == null) continue;
                    String slot = slotOf(dn);
                    if (slot.isEmpty() || !want.contains(slot)) continue;
                    Uri u = ContentUris.withAppendedId(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(idCol));
                    Map<String, Uri> box = isJpegName(dn) ? jpg : other;
                    if (!box.containsKey(slot)) box.put(slot, u);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        Map<String, Uri> out = new LinkedHashMap<>();
        for (String s : want) {
            Uri u = preferJpeg && jpg.containsKey(s) ? jpg.get(s)
                    : (other.containsKey(s) ? other.get(s) : jpg.get(s));
            if (u != null) out.put(s, u);
        }
        return out;
    }

    /** 文件名 → 槽位名；顺手去掉系统为重名加的 " (1)"。 */
    private static String slotOf(String name) {
        if (name == null) return "";
        String s = name;
        int dot = s.lastIndexOf('.');
        if (dot > 0) s = s.substring(0, dot);
        return s.replaceAll("\\s*\\(\\d+\\)$", "");
    }

    private static boolean isJpegName(String name) {
        if (name == null) return false;
        String l = name.toLowerCase(Locale.ROOT);
        return l.endsWith(".jpg") || l.endsWith(".jpeg");
    }

    /** 清理相册里的多余副本：同一槽位只留 jpg，其余（旧版写的 .webp）走系统确认框删掉。 */
    @android.annotation.SuppressLint("NewApi")
    void cleanGalleryDupes(final String slotListJson) {
        if (Build.VERSION.SDK_INT < 30) {
            pushCleanDone(0, "系统版本太低，请在相册里手动删掉 .webp 那几张");
            return;
        }
        final Context ctx = getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!hasGalleryPerm()) {
                        pushCleanDone(0, "还没给相册权限");
                        return;
                    }
                    final Set<String> want = new HashSet<>();
                    try {
                        JSONArray arr = new JSONArray(slotListJson == null ? "[]" : slotListJson);
                        for (int i = 0; i < arr.length(); i++) {
                            String s = arr.optString(i, "");
                            if (s != null && !s.isEmpty()) want.add(s);
                        }
                    } catch (Throwable ignored) {
                    }
                    if (want.isEmpty()) {
                        pushCleanDone(0, "");
                        return;
                    }
                    /* 一次扫完：记下每个槽位有没有 jpg、非 jpg 的副本有哪些。
                       只删「已经有 jpg 打底」的槽位的副本，别把唯一的图删没了。 */
                    Map<String, ArrayList<Uri>> extra = new HashMap<>();
                    Set<String> hasJpg = new HashSet<>();
                    Cursor c = null;
                    try {
                        c = ctx.getContentResolver().query(
                                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                                new String[]{MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME},
                                MediaStore.Images.Media.RELATIVE_PATH + " LIKE ?",
                                new String[]{"Pictures/意%"},
                                null);
                        if (c != null) {
                            int idCol = c.getColumnIndex(MediaStore.Images.Media._ID);
                            int nameCol = c.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME);
                            while (c.moveToNext()) {
                                String dn = c.getString(nameCol);
                                if (dn == null) continue;
                                String slot = slotOf(dn);
                                if (slot.isEmpty() || !want.contains(slot)) continue;
                                if (isJpegName(dn)) {
                                    hasJpg.add(slot);
                                    continue;
                                }
                                ArrayList<Uri> list = extra.get(slot);
                                if (list == null) {
                                    list = new ArrayList<>();
                                    extra.put(slot, list);
                                }
                                list.add(ContentUris.withAppendedId(
                                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(idCol)));
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (c != null) c.close();
                    }
                    ArrayList<Uri> drop = new ArrayList<>();
                    for (Map.Entry<String, ArrayList<Uri>> en : extra.entrySet()) {
                        if (hasJpg.contains(en.getKey())) drop.addAll(en.getValue());
                    }
                    if (drop.isEmpty()) {
                        pushCleanDone(0, "相册里没有多余副本");
                        return;
                    }
                    /* 删别的 App（克隆工具）创建的文件必须走系统确认 —— 自己没有静默删的权限 */
                    android.app.PendingIntent pi = MediaStore.createDeleteRequest(ctx.getContentResolver(), drop);
                    startIntentSenderForResult(pi.getIntentSender(), REQ_GAL_DEL, null, 0, 0, 0);
                } catch (Throwable t) {
                    pushCleanDone(0, "打不开删除确认");
                }
            }
        }).start();
    }

    private void pushCleanDone(int count, String err) {
        final String js = "try{window.__onGalleryClean&&window.__onGalleryClean("
                + count + "," + JSONObject.quote(err == null ? "" : err) + ");}catch(e){}";
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (web != null) web.evaluateJavascript(js, null);
            }
        });
    }

    /* ---------------- 体验照片：从相册找回 ---------------- */
    /* 换机后 IndexedDB 没了，原图只剩相册里那一份。用系统文件选择器（SAF）读取，
       不需要任何存储权限，也不挑照片来源（自己写的、微信存的、数据线拷的都认）。
       逐张回传，避免一次塞几 MB 字符串给 WebView。 */
    private static final int REQ_EXP_PICK = 9203;
    /** 一次最多挑这么多张。系统选择器本身不限量，这里只防手滑全选几千张把界面卡死。 */
    private static final int PICK_LIMIT = 300;
    /** 快路径阈值：长边已 ≤1600 且字节数小于这个值就原样回传，不做无谓的重编码。 */
    private static final int PICK_MAX_BYTES = 900 * 1024;
    /** 回传统一压到这个长边。相册里可能是 4000×3000 的原图，而 evaluateJavascript
        走 Binder，单次事务上限约 1MB —— 不压就一定传不过去，所以是压缩不是跳过。 */
    private static final int EXP_MAX_EDGE = 1600;
    private static final int EXP_JPEG_QUALITY = 85;

    void startExpPhotoPick() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("image/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        i.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        startActivityForResult(i, REQ_EXP_PICK);
    }

    /* ---------------- 把生成的文件交给系统去发 ---------------- */
    /* 原图包和 JSON 备份都走这里：弹系统分享面板，微信文件传输助手 / 数据线 / 网盘 /
       「保存到文件」全在面板里，不用申请存储权限，也不用猜用户想把文件放哪。
       文件都写在 getCacheDir()/share/，由 FileProvider 临时授权给目标 App 读。 */
    void shareFile(java.io.File f, String mime) {
        try {
            if (f == null || !f.exists()) return;
            Uri u = androidx.core.content.FileProvider.getUriForFile(
                    this, getPackageName() + ".fileprovider", f);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType(mime == null ? "*/*" : mime);
            i.putExtra(Intent.EXTRA_STREAM, u);
            i.putExtra(Intent.EXTRA_SUBJECT, f.getName());
            /* 有些接收方（微信）只认 ClipData 里的授权，两个都给 */
            i.setClipData(ClipData.newUri(getContentResolver(), "share", u));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "发送 " + f.getName()));
        } catch (Throwable ignored) {
        }
    }

    /* ---------------- 体验原图包：导入 .zip ---------------- */
    private static final int REQ_EXP_ZIP = 9204;
    /** 单张解压上限：正常一张 1600px JPEG 也就几百 KB，超过 12MB 说明不是这个包。 */
    private static final int ZIP_ENTRY_MAX = 12 * 1024 * 1024;

    void startExpZipImport() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/zip", "application/x-zip-compressed", "application/octet-stream"});
        startActivityForResult(i, REQ_EXP_ZIP);
    }

    private void importExpZip(Uri zu) {
        int n = 0, fail = 0;
        ZipInputStream zi = null;
        try {
            InputStream is = getContentResolver().openInputStream(zu);
            if (is == null) {
                pushGalleryDone(0, "读不出这个文件");
                return;
            }
            zi = new ZipInputStream(new BufferedInputStream(is));
            ZipEntry e;
            byte[] buf = new byte[16384];
            while ((e = zi.getNextEntry()) != null) {
                String nm = e.getName();
                if (nm == null) continue;
                nm = nm.substring(nm.lastIndexOf('/') + 1);   /* 去掉目录部分，只留文件名 */
                if (nm.isEmpty()) continue;
                String ln = nm.toLowerCase(Locale.ROOT);
                if (!(ln.endsWith(".jpg") || ln.endsWith(".jpeg")
                        || ln.endsWith(".png") || ln.endsWith(".webp"))) continue;
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                int r, total = 0;
                boolean tooBig = false;
                while ((r = zi.read(buf)) > 0) {
                    total += r;
                    if (total > ZIP_ENTRY_MAX) {
                        tooBig = true;
                        break;
                    }
                    bo.write(buf, 0, r);
                }
                if (tooBig) {
                    fail++;
                    continue;
                }
                String url = jpegDataUrlFromBytes(nm, bo.toByteArray());
                if (url.isEmpty()) {
                    fail++;
                    continue;
                }
                pushGalleryItem(nm, url);
                n++;
            }
        } catch (Throwable t) {
            fail++;
        } finally {
            try {
                if (zi != null) zi.close();
            } catch (Throwable ignored) {
            }
        }
        pushGalleryDone(n, fail > 0 ? ("有 " + fail + " 张读不出来") : "");
    }

    /** zip 里那张本来就是 1600px JPEG；够小就原样回传，超了才解码重压。 */
    private static String jpegDataUrlFromBytes(String name, byte[] b) {
        if (b == null || b.length == 0) return "";
        String ln = name == null ? "" : name.toLowerCase(Locale.ROOT);
        String mime = ln.endsWith(".png") ? "image/png"
                : ln.endsWith(".webp") ? "image/webp" : "image/jpeg";
        if (b.length <= PICK_MAX_BYTES) {
            return "data:" + mime + ";base64," + Base64.encodeToString(b, Base64.NO_WRAP);
        }
        Bitmap bm = null;
        try {
            BitmapFactory.Options o1 = new BitmapFactory.Options();
            o1.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(b, 0, b.length, o1);
            if (o1.outWidth <= 0 || o1.outHeight <= 0) return "";
            int sample = 1;
            int edge = Math.max(o1.outWidth, o1.outHeight);
            while (edge / (sample * 2) >= EXP_MAX_EDGE) sample *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            o2.inPreferredConfig = Bitmap.Config.ARGB_8888;
            bm = BitmapFactory.decodeByteArray(b, 0, b.length, o2);
            if (bm == null) return "";
            int w = bm.getWidth(), h = bm.getHeight(), le = Math.max(w, h);
            if (le > EXP_MAX_EDGE) {
                float sc = (float) EXP_MAX_EDGE / le;
                Bitmap nb = Bitmap.createScaledBitmap(bm,
                        Math.max(1, Math.round(w * sc)), Math.max(1, Math.round(h * sc)), true);
                if (nb != bm) {
                    bm.recycle();
                    bm = nb;
                }
            }
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            bm.compress(Bitmap.CompressFormat.JPEG, EXP_JPEG_QUALITY, bo);
            byte[] out = bo.toByteArray();
            if (out.length == 0) return "";
            return "data:image/jpeg;base64," + Base64.encodeToString(out, Base64.NO_WRAP);
        } catch (Throwable t) {
            return "";
        } finally {
            if (bm != null) {
                try {
                    bm.recycle();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_GAL_DEL) {
            boolean ok = res == RESULT_OK;
            pushCleanDone(ok ? 1 : 0, ok ? "" : "已取消");
            return;
        }
        if (req == REQ_EXP_ZIP) {
            if (res != RESULT_OK || data == null || data.getData() == null) return;
            final Uri zu = data.getData();
            new Thread(new Runnable() {
                @Override
                public void run() {
                    importExpZip(zu);
                }
            }).start();
            return;
        }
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
                int n = 0, fail = 0;
                for (Uri u : uris) {
                    try {
                        String name = displayNameOf(ctx, u);
                        String url = readExpPhoto(ctx, u, name);
                        if (url == null || url.length() < 32) {
                            fail++;
                            continue;
                        }
                        pushGalleryItem(name, url);
                        n++;
                    } catch (Throwable t) {
                        fail++;
                    }
                }
                pushGalleryDone(n, fail > 0 ? ("有 " + fail + " 张读不出来") : "");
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

    /* 读一张相册照片，统一收成「长边 ≤1600 的 JPEG data URL」，两种情况分开走：
         1) App 自己写进相册的那份本来就是 1600px、200–400KB —— 原样回传，零重编码；
         2) 从别处拷进来的原图（4000×3000、5–20MB）—— 采样解码 + 缩放 + 按 EXIF 摆正后重压。
       以前写的是「超过 6MB 就跳过」，等于把大图拒之门外；现在多大都能收，回传量恒定。 */
    private static String readExpPhoto(Context ctx, Uri u, String name) {
        long edge = imageLongEdge(ctx, u);
        if (edge > 0 && edge <= EXP_MAX_EDGE) {
            String raw = readRawDataUrl(ctx, u, name);
            if (!raw.isEmpty()) return raw;   /* 快路径命中；只有超了 900KB 才继续往下压 */
        }
        return readScaledJpeg(ctx, u);
    }

    /** 只读文件头拿长边，不分配像素内存。读不出来返回 0。 */
    private static long imageLongEdge(Context ctx, Uri u) {
        InputStream is = null;
        try {
            is = ctx.getContentResolver().openInputStream(u);
            if (is == null) return 0;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(is, null, o);
            return Math.max(o.outWidth, o.outHeight);
        } catch (Throwable t) {
            return 0;
        } finally {
            closeQuietly(is);
        }
    }

    /** 原样读取；超过 PICK_MAX_BYTES 返回空串，让调用方转去压缩。 */
    private static String readRawDataUrl(Context ctx, Uri u, String name) {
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
        } catch (Throwable t) {
            return "";
        } finally {
            closeQuietly(is);
        }
    }

    /** 采样解码 → 精确缩放 → 按 EXIF 摆正 → JPEG。跑在后台线程，单张峰值内存约 10–85MB。 */
    private static String readScaledJpeg(Context ctx, Uri u) {
        InputStream is = null;
        Bitmap bm = null;
        try {
            /* inSampleSize 只能取 2 的幂：先粗降到「长边仍 ≥1600」的最小一档，避免 4000×3000 全量解码 */
            BitmapFactory.Options o1 = new BitmapFactory.Options();
            o1.inJustDecodeBounds = true;
            is = ctx.getContentResolver().openInputStream(u);
            if (is == null) return "";
            BitmapFactory.decodeStream(is, null, o1);
            closeQuietly(is);
            is = null;
            if (o1.outWidth <= 0 || o1.outHeight <= 0) return "";

            int sample = 1;
            int edge = Math.max(o1.outWidth, o1.outHeight);
            while (edge / (sample * 2) >= EXP_MAX_EDGE) sample *= 2;

            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            o2.inPreferredConfig = Bitmap.Config.ARGB_8888;
            is = ctx.getContentResolver().openInputStream(u);
            if (is == null) return "";
            bm = BitmapFactory.decodeStream(is, null, o2);
            closeQuietly(is);
            is = null;
            if (bm == null) return "";

            /* 采样后一般还略大于 1600，再精修一次 */
            int w = bm.getWidth(), h = bm.getHeight();
            int le = Math.max(w, h);
            if (le > EXP_MAX_EDGE) {
                float sc = (float) EXP_MAX_EDGE / le;
                Bitmap nb = Bitmap.createScaledBitmap(bm,
                        Math.max(1, Math.round(w * sc)), Math.max(1, Math.round(h * sc)), true);
                if (nb != bm) {
                    bm.recycle();
                    bm = nb;
                }
            }

            /* BitmapFactory 不认 EXIF：竖着拍的照片解出来是躺着的，得手动转回来 */
            int deg = exifDegrees(ctx, u);
            if (deg != 0) {
                Matrix m = new Matrix();
                m.postRotate(deg);
                Bitmap rb = Bitmap.createBitmap(bm, 0, 0, bm.getWidth(), bm.getHeight(), m, true);
                if (rb != bm) {
                    bm.recycle();
                    bm = rb;
                }
            }

            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            bm.compress(Bitmap.CompressFormat.JPEG, EXP_JPEG_QUALITY, bo);
            byte[] bytes = bo.toByteArray();
            if (bytes.length == 0) return "";
            return "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP);
        } catch (Throwable t) {
            return "";
        } finally {
            closeQuietly(is);
            if (bm != null) {
                try { bm.recycle(); } catch (Throwable ignored) { }
            }
        }
    }

    /** 只认 90/180/270；镜像翻转和读不到的按 0 处理 —— 角度错了总比丢图强。 */
    private static int exifDegrees(Context ctx, Uri u) {
        InputStream is = null;
        try {
            is = ctx.getContentResolver().openInputStream(u);
            if (is == null) return 0;
            ExifInterface ex = new ExifInterface(is);
            int o = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            if (o == ExifInterface.ORIENTATION_ROTATE_90) return 90;
            if (o == ExifInterface.ORIENTATION_ROTATE_180) return 180;
            if (o == ExifInterface.ORIENTATION_ROTATE_270) return 270;
            return 0;
        } catch (Throwable t) {
            return 0;
        } finally {
            closeQuietly(is);
        }
    }

    private static void closeQuietly(InputStream is) {
        try {
            if (is != null) is.close();
        } catch (Throwable ignored) {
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
