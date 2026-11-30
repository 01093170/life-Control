package com.liferpg.control;

import android.accessibilityservice.AccessibilityService;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;

import java.lang.ref.WeakReference;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 只做一件事：确认"现在前台是谁"，并在剩余时间用光时盖住受管应用。
 *
 * 修 B站/QQ 拦截页闪一下就消失：
 * 旧逻辑把「最后一个 TYPE_WINDOW_STATE_CHANGED 事件的包名」当成当前前台。
 * 这类 App 页面刷新时会拉起分享 / 登录 / 权限 / 广告 / 小程序等瞬时窗口，
 * 事件包名一变就立刻 hide() 拦截页；而这些窗口消失时系统**不会**为原来的
 * Activity 补发窗口事件，于是前台记录永久停留在那个包，守护服务每秒都判定
 * "不在受管应用里"，拦截页再也不会回来 —— 表现就是闪一下、然后能继续滑动。
 *
 * 现在：
 * 1) getWindows() 主动查询真实前台（不再靠事件流猜），守护服务每秒一次；
 * 2) 非全屏窗口事件一律不参与"换应用"判定；
 * 3) 锁住之后是粘性的：真实前台短时间变成别的包只进宽限期，不收拦截页；
 * 4) 只有明确离开（HOME / 桌面 / 回到本 App）或宽限期超时才真正放行。
 *
 * 不读取屏幕上的文字和输入内容，只取窗口所属包名，也不需要 root。
 */
public class AppWatcher extends AccessibilityService {

    private static final String TAG = "YiGuard";

    /** 真实前台连续多久不是受管应用，才认定真的离开了。用于吞掉瞬时弹窗。 */
    private static final long LEAVE_GRACE_MS = 2500L;
    /** 攒够这么久再落一次盘：写文件是这里最贵的动作，10 秒一次没必要。 */
    private static final long CHARGE_CHUNK_MS = 20000L;

    /* 轮询节奏：基准间隔由用户在「守护频率」里选（1 / 3 / 5 / 8 秒，存在 Wallet.tickMs()）。
       余额见底、正在拦截时无条件回到 1 秒 —— 那时候慢一拍就会放人过去。
       窗口事件本身仍会即时触发裁决，不必靠轮询发现「换应用了」。 */
    private static final long TICK_URGENT_MS = 1000L;
    /**
     * 受管应用在前台时的上限间隔。这是唯一「晚一拍就多放人过去」的时刻，
     * 档位再省也不能省这一档：极省电只在没人用受管应用的时候才真的慢下来。
     */
    private static final long TICK_ACTIVE_MS = 2000L;
    /** 一次最多补记这么久。进程被冻结后回来按真实时长补，但别让时钟跳变把余额抽干。 */
    private static final long MAX_CATCHUP_MS = 300000L;

    /** 每次窗口切换都打一行日志在真机上是有成本的，排查时再打开。 */
    private static final boolean DEBUG = false;

    /* 按秒扣费与拦截裁决都放在无障碍服务里：它由系统绑定，不需要前台服务，
       也就不需要那条「专注守护运行中」的常驻通知。 */
    private Handler handler;
    private long lastTickAt = 0L;
    private long accMs = 0L;
    /** 上一拍时屏幕是不是亮着：熄屏那段不能算成「在用」。 */
    private boolean lastScreenOn = true;
    /** 定时器现在是不是排着队。熄屏停表后为 false，靠屏幕广播或窗口事件叫起来。 */
    private boolean ticking = false;

    private final Set<String> imePackages = new HashSet<String>();
    private final Set<String> launcherPackages = new HashSet<String>();
    private String lastDecision = "";

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        GuardState.watcher = new WeakReference<AppWatcher>(this);
        GuardState.accessibilityConnected = true;
        loadImePackages();
        loadLauncherPackages();
        startTicker();
        registerScreenReceiver();      // 熄屏停表、亮屏恢复都靠它
        cleanupLegacyNotificationChannels();
        ShadeNotify.sync(this, Wallet.get(this));
        Log.d(TAG, "service connected");
        postSync();
    }

    /** 旧版前台服务留下的通知类别，覆盖升级不会自动消失，主动删掉。 */
    private void cleanupLegacyNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            nm.deleteNotificationChannel("guard_v2");
            nm.deleteNotificationChannel("reward_guard");
        } catch (Exception ignored) {
        }
    }

    private void startTicker() {
        if (handler == null) handler = new Handler(Looper.getMainLooper());
        handler.removeCallbacks(ticker);
        ticking = true;
        handler.postDelayed(ticker, 1000);
    }

    /**
     * 停表。熄屏时调用：从此不再有任何定时唤醒，直到屏幕广播把 ticker 叫起来。
     *
     * 这里必须把 lastScreenOn 摆成 false、lastTickAt 归零：
     * 恢复后的第一拍靠它们把 dt 压成 1 秒。否则「睡了一整夜」会被当成
     * 「在受管应用里连续用了 8 小时」，一次性补扣、一睁眼就弹拦截页。
     * 而且恢复路径不止一条（屏幕广播 / 窗口事件兜底），只能在停表这一处兜住。
     */
    private void stopTicker() {
        if (handler != null) handler.removeCallbacks(ticker);
        ticking = false;
        lastScreenOn = false;
        lastTickAt = 0L;
        flushAcc();
    }

    /* 屏幕开关广播：熄屏就彻底停表（0 唤醒），亮屏立刻恢复。
       不用定时器去「发现屏幕亮了」—— 那要靠别的程序唤醒 CPU 时顺带跑，既费电又不保证。
       SCREEN_ON / SCREEN_OFF 只能动态注册，所以不受后台隐式广播限制。 */
    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String a = intent == null ? null : intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(a)) {
                stopTicker();
                if (DEBUG) Log.d(TAG, "screen off -> ticker stopped");
            } else if (Intent.ACTION_SCREEN_ON.equals(a) || Intent.ACTION_USER_PRESENT.equals(a)) {
                startTicker();
                if (DEBUG) Log.d(TAG, "screen on -> ticker resumed");
            }
        }
    };

    private boolean receiverOn = false;

    private void registerScreenReceiver() {
        if (receiverOn) return;
        try {
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_SCREEN_OFF);
            f.addAction(Intent.ACTION_SCREEN_ON);
            /* 解锁也算「回来了」：个别 ROM 会吞掉 SCREEN_ON，多听一个总没错 */
            f.addAction(Intent.ACTION_USER_PRESENT);
            if (Build.VERSION.SDK_INT >= 34) {
                /* Android 14+ 动态注册要么声明导出、要么声明不导出。只收系统广播本可省略，
                   写 NOT_EXPORTED 也不影响系统广播投递，免得个别 ROM 的严格实现直接抛异常。 */
                registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(screenReceiver, f);
            }
            receiverOn = true;
        } catch (Exception ignored) {
            /* 注册失败不影响正确性：tick 自己会发现黑屏停表，恢复靠窗口事件兜底 */
        }
    }

    private void unregisterScreenReceiver() {
        if (!receiverOn) return;
        try {
            unregisterReceiver(screenReceiver);
        } catch (Exception ignored) {
        }
        receiverOn = false;
    }

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            long next = TICK_URGENT_MS;
            try {
                next = tick();
            } catch (Exception ignored) {
            }
            /* next < 0 = 这一拍发现黑屏了，就地停表，不排下一拍（真正 0 唤醒） */
            if (handler != null && next > 0L) handler.postDelayed(this, next);
            else ticking = false;
        }
    };

    /** 每一拍：按前台时长扣额度，并让拦截裁决跟着最新状态走；返回下一拍的间隔。 */
    private long tick() {
        Wallet w = Wallet.get(this);
        long now = SystemClock.elapsedRealtime();
        final boolean screenOn = isScreenOn();

        long dt;
        if (lastTickAt == 0L || !lastScreenOn) {
            /* 服务刚连上，或者上一拍时屏幕还黑着：这一段不能算成「在受管应用里」 */
            dt = TICK_URGENT_MS;
        } else {
            dt = now - lastTickAt;
            if (dt <= 0L) dt = TICK_URGENT_MS;
            /* 进程被系统冻结过（间隔长得离谱）：屏幕一直亮着就是真在用，按实际补；
               旧写法把超过 10 秒的间隔一律当成 1 秒，极省电档位下会严重少扣，
               余额永远降不到 0，拦截就再也不来了 */
            if (dt > MAX_CATCHUP_MS) dt = MAX_CATCHUP_MS;
        }
        lastTickAt = now;
        lastScreenOn = screenOn;

        final long base = w.tickMs();          // 用户在「意 → 守护频率」里选的档位

        String pkg = GuardState.fgPackage;
        boolean counting = screenOn && w.isManaged(pkg) && w.guardOn() && w.enforce();
        if (counting) {
            accMs += dt;
            /* 用「有效余额」判定：慢档位下 accMs 最多攒 20 秒才落盘，只看钱包会一直看高，
               于是余额明明用光了还判成「还有」，拦截永远不来 */
            if (accMs >= CHARGE_CHUNK_MS || effBalance(w) <= 0L) flushAcc();
        } else {
            flushAcc();
        }

        /* 熄屏：没人会用受管应用。这一拍之后就不排下一拍了 —— 屏幕亮起由屏幕广播叫醒，
           熄屏期间零定时唤醒。走 stopTicker() 统一停表，标志位一并归位，
           恢复第一拍只算 1 秒（旧写法是「放慢到 5/8 秒继续轮询」，实际只是被别的
           程序唤醒 CPU 时顺带做一趟无用功）。 */
        if (!screenOn) {
            stopTicker();
            return -1L;
        }

        syncNow();
        ShadeNotify.sync(this, w, effBalance(w));

        final long left = effBalance(w);
        /* 正在拦截，或者余额已经见底：这时候慢一拍就会放人过去，回到最快 */
        if (GuardState.blockedPkg.length() > 0 || left <= 0L) return TICK_URGENT_MS;
        /* 受管应用在前台：这是唯一「晚一拍就多放人过去」的时刻，档位再省也压到 2 秒 */
        if (w.guardOn() && w.enforce() && w.isManaged(GuardState.fgPackage)) {
            return left <= 60000L ? TICK_URGENT_MS : TICK_ACTIVE_MS;
        }
        return base;                            // 其余时候由用户选的频率说了算
    }

    /**
     * 有效余额 = 钱包里已落盘的余额 − 还没落盘的那几秒（accMs）。
     * 扣费是攒够 20 秒才写一次文件的，只看 balance() 会最多高估 20 秒；
     * 在 8 秒档位下这足以让「已经用光」判成「还有」，拦截就这样漏掉了。
     */
    private long effBalance(Wallet w) {
        if (w == null) return 0L;
        long bal = w.balance();
        if (accMs <= 0L) return bal;
        return bal - accMs;
    }

    private void flushAcc() {
        if (accMs <= 0) return;
        Wallet.get(this).charge(accMs);
        accMs = 0L;
    }

    private boolean isScreenOn() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm == null || pm.isInteractive();
        } catch (Exception e) {
            return true;
        }
    }

    private void loadImePackages() {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm == null) return;
            for (InputMethodInfo info : imm.getInputMethodList()) {
                if (info != null) imePackages.add(info.getPackageName());
            }
        } catch (Exception ignored) {
        }
    }

    /** 记住所有桌面：回到桌面是明确的离开信号，不必等宽限期。 */
    private void loadLauncherPackages() {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            List<ResolveInfo> list = getPackageManager().queryIntentActivities(home, 0);
            if (list == null) return;
            for (ResolveInfo ri : list) {
                if (ri != null && ri.activityInfo != null && ri.activityInfo.packageName != null) {
                    launcherPackages.add(ri.activityInfo.packageName);
                }
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;

        CharSequence cs = event.getPackageName();
        if (cs == null) return;
        final String pkg = cs.toString();
        if (pkg.length() == 0) return;

        boolean full = event.isFullScreen();
        CharSequence cn = event.getClassName();
        final String cls = cn == null ? "" : cn.toString();
        if (DEBUG) Log.d(TAG, "event pkg=" + pkg + " class=" + cls + " full=" + full);

        /* 兜底，两件事各管一种毛病：
           ① 表是停着的（熄屏停表了，或者这个 ROM 把屏幕广播吞了）——
              窗口事件本身就能证明「屏幕亮着、有前台」，比广播更硬，直接叫起来。
              熄屏期间几乎不会有窗口事件，所以不会被误叫醒；真叫醒了也只多跑一拍就自动停。
           ② 表排着队但久到离谱（个别 ROM 会把 handler 队列冻掉，表现为「计时停了、也拦不住」）——
              重新起一拍，把队排回去。 */
        if (!ticking) startTicker();
        else if (SystemClock.elapsedRealtime() - lastTickAt > 30000L) startTicker();

        // 拦截页本身也是本包的窗口（TYPE_ACCESSIBILITY_OVERLAY），一加窗系统就会回送
        // TYPE_WINDOW_STATE_CHANGED。旧逻辑把它当成「用户回到本 App」，于是刚盖上就被
        // 自己关掉、守护服务每秒再盖一次 —— 这正是「闪一下然后又能继续滑」的真凶。
        // 只有真正全屏的 MainActivity 才算离开；其余本包窗口一律忽略并保持拦截页。
        if (pkg.equals(getPackageName())) {
            if (!full || cls.contains("BlockOverlay")) {
                String keep = GuardState.blockedPkg;
                if (keep.length() > 0) reassert(keep);
                return;
            }
            GuardState.reportForeground(pkg);
            GuardState.explicitLeave = true;
            release("back to self");
            return;
        }
        if (isLauncher(pkg)) {
            GuardState.reportForeground(pkg);
            GuardState.explicitLeave = true;
            release("home / launcher");
            return;
        }
        if (isNoise(pkg)) return;

        // 事件记忆只在拿不到权威前台时兜底用，不再是拦截判定的依据。
        GuardState.reportForeground(pkg);

        if (!full) {
            // Dialog / IME / Toast / 权限弹窗 / 应用内浮层：不代表换了应用。
            String b = GuardState.blockedPkg;
            if (b.length() > 0 && b.equals(pkg)) reassert(b);
            return;
        }
        syncNow();
    }

    /**
     * 主动问系统"最上面的应用窗口是谁"。
     * 需要 canRetrieveWindowContent + flagRetrieveInteractiveWindows（见 xml 配置）。
     * 只取包名，绝不读取节点文字。
     */
    private String trueForeground() {
        try {
            List<AccessibilityWindowInfo> ws = getWindows();
            AccessibilityWindowInfo best = null;
            if (ws != null) {
                for (AccessibilityWindowInfo wi : ws) {
                    if (wi == null) continue;
                    if (wi.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                    if (!wi.isActive()) continue;
                    if (best == null || wi.getLayer() > best.getLayer()) best = wi;
                }
            }
            if (best != null) {
                AccessibilityNodeInfo root = best.getRoot();
                if (root != null && root.getPackageName() != null) {
                    return root.getPackageName().toString();
                }
            }
            AccessibilityNodeInfo active = getRootInActiveWindow();
            if (active != null && active.getPackageName() != null) {
                return active.getPackageName().toString();
            }
        } catch (Exception e) {
            Log.d(TAG, "trueForeground unavailable: " + e);
        }
        return "";
    }

    /**
     * 守护服务每秒调用一次；NativeBridge.startGuard() 也会调。
     * 所有 show / hide 决策都收敛到这里，事件回调只负责快速触发。
     */
    public void syncNow() {
        try {
            Wallet w = Wallet.get(this);
            /* 判定一律用有效余额：还没落盘的那几秒也是真花了，不能当成还剩下 */
            boolean on = w.guardOn() && w.enforce() && effBalance(w) <= 0L;
            if (!on) {
                release("guard off / balance available");
                return;
            }

            long now = SystemClock.elapsedRealtime();
            String auth = trueForeground();
            String ev = GuardState.fgPackage;
            String b = GuardState.blockedPkg;
            String probe = auth.length() > 0 ? auth : ev;

            // 顺手把权威前台写回事件记忆：系统合并/丢事件时，按秒扣费也不会漏。
            if (auth.length() > 0 && !isNoise(auth)) GuardState.reportForeground(auth);

            if (probe.equals(getPackageName()) || isLauncher(probe)) {
                // 某些 ROM 的 getRootInActiveWindow() 会把我们自己的覆盖层当成活动窗口；
                // 只要还锁着、且没有明确的 HOME / 回本 App 事件，就按瞬时窗口处理，别自己放行。
                if (b.length() > 0 && !GuardState.explicitLeave) {
                    hold(probe, now);
                    return;
                }
                release("home / self");
                return;
            }

            if (auth.length() > 0) {
                if (isNoise(auth)) {
                    hold(auth, now);
                    return;
                }
                if (w.isManaged(auth)) {
                    block(auth, now, w);
                    return;
                }
                if (b.length() == 0) {
                    release("not managed: " + auth);
                    return;
                }
                if (GuardState.explicitLeave) {
                    release("explicit leave");
                    return;
                }
                hold(auth, now);
                return;
            }

            // 系统不给窗口内容：退回事件记忆 + 粘性锁。
            if (ev.length() > 0 && !ev.equals(b) && !isNoise(ev)) {
                if (GuardState.explicitLeave) {
                    release("explicit leave");
                    return;
                }
                hold(ev, now);
                return;
            }
            if (b.length() > 0) {
                reassert(b);
                logDecision("HOLD " + b + " (no window info)");
                return;
            }
            release("no foreground info");
        } catch (Exception e) {
            Log.d(TAG, "syncNow error: " + e);
        }
    }

    private void block(String pkg, long now, Wallet w) {
        /* 刚锁上：先把攒着没落盘的那几秒结清，余额和通知栏才对得上 */
        if (!pkg.equals(GuardState.blockedPkg)) flushAcc();
        GuardState.blockedPkg = pkg;
        GuardState.lastConfirmedAt = now;
        GuardState.leaveSince = 0L;
        GuardState.explicitLeave = false;
        GuardState.reportForeground(pkg);
        BlockOverlay.show(this, w.labelOf(pkg));
        logDecision("BLOCK " + pkg);
    }

    /** 宽限期内保持拦截页；持续不是受管应用超过宽限期才收掉。 */
    private void hold(String fg, long now) {
        if (GuardState.leaveSince == 0L) GuardState.leaveSince = now;
        long span = now - GuardState.leaveSince;
        if (span >= LEAVE_GRACE_MS) {
            release("left for good -> " + fg);
            return;
        }
        Wallet w = Wallet.get(this);
        String b = GuardState.blockedPkg;
        if (b.length() > 0 && w.isManaged(b)) {
            reassert(b);
            logDecision("HOLD " + b + " (fg=" + fg + ")");
        }
    }

    /** 幂等地重申拦截页；被系统摘掉时 show() 会重建。 */
    private void reassert(String pkg) {
        try {
            Wallet w = Wallet.get(this);
            if (w.guardOn() && w.enforce() && effBalance(w) <= 0L && w.isManaged(pkg)) {
                BlockOverlay.show(this, w.labelOf(pkg));
            }
        } catch (Exception ignored) {
        }
    }

    private void release(String why) {
        GuardState.clearBlock();
        BlockOverlay.hide();
        logDecision("RELEASE " + why);
    }

    /** 状态不变时不重复刷日志。 */
    private void logDecision(String s) {
        if (s.equals(lastDecision)) return;
        lastDecision = s;
        Log.d(TAG, s);
    }

    private void postSync() {
        try {
            new android.os.Handler(getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    syncNow();
                }
            }, 600);
        } catch (Exception ignored) {
        }
    }

    public void showBlock(String label) {
        BlockOverlay.show(this, label);
    }

    /** 前端刚打开/关掉「通知栏显示剩余时间」时催一次，不用等下一次 tick。 */
    public void refreshShadeNotify() {
        try {
            ShadeNotify.refresh(this, Wallet.get(this));
        } catch (Exception ignored) {
        }
    }

    public void hideBlock() {
        GuardState.clearBlock();
        BlockOverlay.hide();
    }

    /** 输入法、系统 UI、分享/权限选择器：这些窗口不该代表"前台 App 换了"。 */
    private boolean isNoise(String pkg) {
        if (pkg == null) return true;
        if ("com.android.systemui".equals(pkg)) return true;
        if ("android".equals(pkg)) return true;
        if (imePackages.contains(pkg)) return true;
        String p = pkg.toLowerCase();
        if (p.contains("inputmethod")) return true;
        if (p.startsWith("com.android.permissioncontroller")) return true;
        if (p.startsWith("com.google.android.permissioncontroller")) return true;
        if ("com.android.packageinstaller".equals(p)) return true;
        if ("com.android.intentresolver".equals(p)) return true;
        if ("com.miui.securitycenter".equals(p)) return true;
        return false;
    }

    private boolean isLauncher(String pkg) {
        if (pkg == null) return false;
        if (launcherPackages.contains(pkg)) return true;
        String p = pkg.toLowerCase();
        return p.contains("launcher") || p.equals("com.miui.home");
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(Intent intent) {
        unregisterScreenReceiver();
        stopTicker();
        GuardState.accessibilityConnected = false;
        GuardState.clearBlock();
        BlockOverlay.hide();
        ShadeNotify.cancel(this);
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        unregisterScreenReceiver();
        stopTicker();
        GuardState.accessibilityConnected = false;
        GuardState.watcher = null;
        GuardState.clearBlock();
        BlockOverlay.hide();
        ShadeNotify.cancel(this);
        super.onDestroy();
    }
}
