package cn.paperfly.workbench;

import android.annotation.SuppressLint;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputEvent;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Helper-owned displays feed app-owned Surfaces directly. No screenshots or video encoding. */
@SuppressLint({"PrivateApi", "BlockedPrivateApi"})
final class LiveWindowEngine {
    /** Fork addition: notified when the focused app has exited its virtual display. */
    interface ExitCallback { void onWindowExited(int displayId); }

    private final Context context;
    private final int ownerUser;
    private volatile ExitCallback exitCallback;
    private final java.util.Set<Integer> exitedNotified = java.util.concurrent.ConcurrentHashMap.newKeySet();

    void setExitCallback(ExitCallback callback) { this.exitCallback = callback; }

    private void notifyWindowExited(int displayId) {
        if (!exitedNotified.add(displayId)) return; // notify once per display
        ExitCallback callback = exitCallback;
        if (callback != null) callback.onWindowExited(displayId);
    }

    private void clearWindowExited(int displayId) { exitedNotified.remove(displayId); }
    private final Map<Integer, Window> windows = new java.util.concurrent.ConcurrentHashMap<>();
    private Object inputManager;
    private Method inject, setDisplay;
    private int host = -1;
    private volatile int focusedDisplay = -1;
    private volatile boolean stagePresented = true;
    private final RecentTaskAccess recentTasks;
    private final LivePower power;
    private final LiveInputSync inputSync = new LiveInputSync();
    private final LiveTouchTracker touchTracker = new LiveTouchTracker();
    private final LiveTaskOrientationWatcher orientationWatcher = new LiveTaskOrientationWatcher();
    private volatile Object cachedWindowManager;
    private final java.util.concurrent.ScheduledExecutorService recoveryScheduler =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "WorkbenchEmptyRecovery");
                t.setDaemon(true);
                return t;
            });
    private final Object appLockWatchLock = new Object();
    private java.util.concurrent.ScheduledFuture<?> appLockWatchFuture;
    private String unlockedAppLockWindowId;
    private static final class Window implements LiveWindowActivity.Window {
        volatile VirtualDisplay display;
        LiveCanvasArea area;
        Surface surface;
        final String component;
        final int user;
        final java.util.Set<Object> inputTokens=java.util.concurrent.ConcurrentHashMap.newKeySet();
        final EmptyDisplayRecovery.State recovery = new EmptyDisplayRecovery.State();
        java.util.concurrent.ScheduledFuture<?>[] recoveryChecks;
        String windowId;
        int width,height,density;
        int taskId = -1;
        Object taskToken;
        volatile Object appliedInsetToken;
        volatile int appliedInsetWidth;
        volatile int appliedInsetTop;
        final AppOrientationPolicy.TaskTracker orientationTracker = new AppOrientationPolicy.TaskTracker();
        volatile boolean surfaceAttached = true;
        volatile boolean restorePending;
        boolean reusedTask, frameRecoveryRequested, ignoreSizeRestrictions;
        volatile boolean active=true;
        Window(VirtualDisplay d, Surface s, String c,int w,int h,int dpi,int user) { display=d; surface=s; component=c;width=w;height=h;density=dpi;this.user=user; }
        @Override public int displayId(){return display.getDisplay().getDisplayId();}
        @Override public int userId(){return user;}
        @Override public boolean isActive(){return active;}
        @Override public void setActive(boolean value){active=value;}
        @Override public java.util.Set<Object> inputTokens(){return inputTokens;}
        synchronized boolean matchesAppliedTopInset(Object token, int w, int top) {
            return appliedInsetToken != null
                    && appliedInsetToken.equals(token)
                    && appliedInsetWidth == w
                    && appliedInsetTop == top
                    && LiveTaskTransaction.hasTrackedTopInset(token);
        }
        synchronized void recordAppliedTopInset(Object token, int w, int top) {
            appliedInsetToken = token;
            appliedInsetWidth = w;
            appliedInsetTop = top;
        }
        synchronized Object consumeAppliedTopInsetToken() {
            Object token = appliedInsetToken;
            appliedInsetToken = null;
            appliedInsetWidth = 0;
            appliedInsetTop = 0;
            return token;
        }
    }
    LiveWindowEngine(Context context,RecentTaskAccess recentTasks,int ownerUser) {
        this.context=context;this.recentTasks=recentTasks;this.ownerUser=ownerUser;power=LivePower.create(context);
    }

    Bundle open(String value, Surface surface, int width, int height, int density, int hostTask) {
        return openInstance(new cn.paperfly.workbench.model.AppTarget(value).id,value,surface,width,height,density,hostTask);
    }
    Bundle openInstance(String windowId,String value,Surface surface,int width,int height,int density,int hostTask){
        return openInstance(windowId,value,surface,width,height,density,hostTask,LiveCanvasArea.BUFFER_EDGE);
    }
    Bundle openInstance(String windowId,String value,Surface surface,int width,int height,int density,int hostTask,int bufferEdge){
        return openInstance(windowId,value,surface,width,height,density,hostTask,bufferEdge,ownerUser);
    }
    Bundle openInstance(String windowId,String value,Surface surface,int width,int height,int density,int hostTask,int bufferEdge,int targetUser){
        ComponentName parsed = value == null ? null : ComponentName.unflattenFromString(value);
        boolean defaultIgnore = parsed != null && LiveCanvasPolicy.ignoreActivitySizeRestrictions(
                Build.MANUFACTURER, Build.DEVICE, Build.VERSION.SDK_INT, parsed.getPackageName());
        return openInstance(windowId,value,surface,width,height,density,hostTask,bufferEdge,targetUser,defaultIgnore);
    }
    Bundle openInstance(String windowId,String value,Surface surface,int width,int height,int density,int hostTask,int bufferEdge,int targetUser,boolean ignoreSizeRestrictions){
        Bundle result = new Bundle();
        VirtualDisplay display = null;
        LiveCanvasArea area = null;
        CloneApplications cloneApps = new CloneApplications(context,ownerUser);
        try {
            if (!stagePresented) throw new IllegalStateException("工作台已暂离");
            if (surface == null || !surface.isValid() || width < 320 || height < 320
                    || width > 3200 || height > 3200 || density < 100 || density > 640)
                throw new IllegalArgumentException("窗口画面参数无效");
            if(targetUser!=ownerUser&&!cloneApps.isCloneUser(targetUser))throw new SecurityException("目标用户不是本机分身");
            cn.paperfly.workbench.model.AppTarget target=new cn.paperfly.workbench.model.AppTarget(windowId,value,targetUser);
            boolean additional=target.additionalInstance();
            ComponentName component = ComponentName.unflattenFromString(value);
            if (component == null || component.getPackageName().equals("cn.paperfly.workbench"))
                throw new IllegalArgumentException("应用无效");
            ActivityInfo info = targetUser==ownerUser?AppLaunchEntries.find(context.getPackageManager(),component):cloneApps.find(component,targetUser);
            if (info == null) throw new SecurityException("此应用入口不可用");
            if(additional&&!InstancePolicy.supports(info.launchMode))throw new IllegalArgumentException("此应用不支持独立多窗口");
            for(Window window:windows.values())if(windowId.equals(window.windowId))throw new IllegalArgumentException("窗口已在工作台中");
            LiveTaskCompat tasks = LiveTaskCompat.connect();
            List<LiveTaskCompat.Root> beforeLaunch = tasks.roots();
            boolean hostFound = false;
            for (LiveTaskCompat.Root task : beforeLaunch) {
                if (isVisibleHost(task, hostTask)) hostFound = true;
            }
            if (!hostFound || (host >= 0 && host != hostTask)) throw new SecurityException("工作台任务已变化");
            host = hostTask;
            orientationWatcher.ensureRegistered();
            Map<Integer, LiveTaskCompat.Root> priorTasks = new java.util.HashMap<>();
            if (additional) for (LiveTaskCompat.Root task : beforeLaunch) {
                Window previous = windows.get(task.displayId);
                if (previous != null && previous.user == task.userId && task.token != null) priorTasks.put(task.id, task);
            }
            int flags = virtualDisplayFlagsForDevice();
            // No DESTROY_CONTENT_ON_REMOVAL: Android returns tasks to the physical display on release/death.
            DisplayManager dm = context.getSystemService(DisplayManager.class);
            boolean effectiveIgnore = Build.VERSION.SDK_INT >= 36 && ignoreSizeRestrictions;
            display = LiveDisplay.create(dm, component.getPackageName(), width, height, density, surface, flags, effectiveIgnore);
            if (display == null) throw new IllegalStateException("系统未创建应用显示器");
            int id = display.getDisplay().getDisplayId();
            Object wm = windowManagerCached();
            // WindowManager lazily creates DisplayContent; establish it before creating our area.
            boolean trusted = LiveDisplay.isTrusted(display);
            if (trusted) setDisplayImePolicy(wm, id, 0);
            if (bufferEdge != 0 && (bufferEdge < LiveCanvasArea.BUFFER_EDGE || bufferEdge > LiveCanvasArea.MAX_BUFFER_EDGE))
                throw new IllegalArgumentException("窗口缓冲参数无效");
            boolean stable = trusted && LiveCanvasPolicy.stableCanvasAllowed(Build.MANUFACTURER, Build.DEVICE,
                    Build.VERSION.SDK_INT, component.getPackageName());
            if (stable) {
                LiveCanvasArea.Creation creation = LiveCanvasArea.createResult(id, width, height, density, bufferEdge);
                area = creation.area;
                if (creation.highResolutionRejected)
                    throw new IllegalStateException("高分辨率稳定画布不可用");
            }
            if (area != null) display.resize(area.bufferEdge(), area.bufferEdge(), 160);
            // Stable display buffers exceed the clipped app viewport. Let Android place IME
            // on the physical display so every key remains reachable, while input still targets
            // this app. Ordinary displays keep their local or system fallback policy.
            if (area != null) setDisplayImePolicy(wm, id, 1);
            long[] revealAtNanos = { 0L };
            int resumedTask = additional ? -1 : recentTasks.resumeOnDisplay(component, targetUser, id, area, revealAtNanos);
            if (resumedTask < 0) {
                revealAtNanos[0] = System.nanoTime();
                WorkbenchService.CommandResult launch = launchOnDisplay(
                        AppLaunchEntries.component(info), targetUser, id, additional);
                if (!launch.ok()) throw new IllegalStateException(launch.describe());
            }
            final int maxSettleAttempts = resumedTask >= 0 ? 4 : LiveLaunchPolicy.SETTLE_MAX_ATTEMPTS;
            final List<LiveTaskCompat.Root>[] lastRoots = new List[] { java.util.Collections.emptyList() };
            Object settled = LiveLaunchPolicy.awaitRoot(new LiveLaunchPolicy.SettleBackend<Object>() {
                @Override public Object pollOnce() throws Exception {
                    List<LiveTaskCompat.Root> afterLaunch = tasks.roots();
                    lastRoots[0] = afterLaunch;
                    if (additional) {
                        // A launcher redirect must not steal a task from another owned window.
                        boolean stolen = false;
                        for (LiveTaskCompat.Root task : afterLaunch) {
                            LiveTaskCompat.Root previous = priorTasks.get(task.id);
                            if (previous == null || previous.displayId == task.displayId || previous.userId != task.userId
                                    || !previous.token.equals(task.token)) continue;
                            stolen = true;
                            if (task.displayId == id) tasks.moveRootToDisplay(task, previous.displayId);
                        }
                        if (stolen) {
                            result.putString("userMessage", "此应用无法保持两个独立窗口");
                            throw new IllegalStateException("Application redirected an existing owned task");
                        }
                    }
                    LiveTaskCompat.Root matched = null;
                    for (LiveTaskCompat.Root task : afterLaunch) {
                        if (task.displayId == id && task.userId == targetUser && task.baseActivity != null
                                && task.baseActivity.getPackageName().equals(component.getPackageName())) {
                            matched = task;
                        }
                    }
                    if (matched != null) {
                        if (matched.topActivity != null && AppLockPolicy.isAppLockActivity(
                                matched.topActivity.getPackageName(), matched.topActivity.getClassName())) {
                            return new AppLockPolicy.Intercept(matched.id, id, true,
                                    matched.topActivity.flattenToString());
                        }
                        return matched;
                    }
                    AppLockPolicy.Intercept intercept = AppLockPolicy.findIntercept(
                            id, component.getPackageName(), targetUser, hostTask, appLockSnapshots(afterLaunch));
                    if (intercept != null) return intercept;
                    return null;
                }

                @Override public void sleep(long millis) {
                    SystemClock.sleep(millis);
                }
            }, maxSettleAttempts, LiveLaunchPolicy.SETTLE_INTERVAL_MS);
            if (settled instanceof AppLockPolicy.Intercept) {
                AppLockPolicy.Intercept intercept = (AppLockPolicy.Intercept) settled;
                Log.i("WorkbenchLive", "APP_LOCK_INTERCEPT pkg=" + component.getPackageName()
                        + " user=" + targetUser + " display=" + id + " lockDisplay=" + intercept.displayId
                        + " lockTask=" + intercept.taskId + " cmp=" + intercept.component);
                if (intercept.onTargetDisplay) {
                    LiveTaskTermination.removeTask(intercept.taskId);
                }
                display.release();
                display = null;
                if (area != null) {
                    area.close();
                    area = null;
                }
                surface.release();
                surface = null;
                if (intercept.onTargetDisplay) {
                    launchOnPhysicalDisplay(AppLaunchEntries.component(info), targetUser);
                }
                startAppLockWatch(windowId, component.getPackageName(), targetUser, hostTask);
                result.putBoolean("success", false);
                result.putBoolean("appLockPending", true);
                result.putString("userMessage", "请在主屏解锁应用 · 解锁后将自动返回");
                result.putString("detail", "系统应用锁已转至主屏验证: " + intercept.component);
                return result;
            }
            LiveTaskCompat.Root found = (LiveTaskCompat.Root) settled;
            if (found == null) {
                String missing = describeMissingLaunch(component.getPackageName(), targetUser, id, lastRoots[0]);
                Log.w("WorkbenchLive", "LAUNCH_MISSING pkg=" + component.getPackageName()
                        + " user=" + targetUser + " display=" + id + " reason=" + missing);
                throw new IllegalStateException(missing);
            }
            if (area != null && resumedTask < 0) area.attach(found.token);
            if (resumedTask >= 0 && found.id != resumedTask) throw new IllegalStateException("后台任务已变化，已撤销窗口");
            // HyperOS can keep a resumed task temporarily non-focusable and block IME binding.
            if (resumedTask >= 0 && LiveFocusPolicy.restoreTaskFocusability(
                    Build.MANUFACTURER, Build.DEVICE, Build.VERSION.SDK_INT)) {
                recentTasks.restoreFocusability(found.token);
            }
            Window window = new Window(display, surface, value, width, height, density, targetUser);
            window.windowId = windowId;
            window.area = area;
            window.ignoreSizeRestrictions = effectiveIgnore && trusted && area == null;
            rememberTask(window, found);
            windows.put(id, window);
            syncWindowStatusBarInset(window, found);
            focusedDisplay = -1;
            result.putBoolean("success", true);
            result.putInt("bufferEdge",area==null?0:area.bufferEdge());
            window.reusedTask = resumedTask >= 0;
            result.putBoolean("reusedTask",window.reusedTask);
            if (revealAtNanos[0] > 0L) result.putLong("frameAfterNanos", revealAtNanos[0]);
            result.putInt("displayId", id); result.putInt("taskId", found.id);
            result.putString("detail", "实时窗口 " + id + " · 任务 " + found.id);
            System.out.println("OPEN display="+id+" task="+found.id+" "+value);
        } catch (Exception | LinkageError e) {
            if (display != null){
                // A failed launch may still have created a task. Hand it back behind the host
                // before releasing this newly-created display, using only its owned identity.
                try {
                    int id = display.getDisplay().getDisplayId();
                    LiveTaskHandoff.returnBehind(java.util.Collections.singletonMap(id, targetUser));
                } catch (Exception | LinkageError cleanup) {
                    Log.w("WorkbenchLive", "Unable to hand off failed launch", cleanup);
                }
                display.release();
            }
            if(area!=null)area.close();
            if (surface != null) surface.release();
            Throwable cause=e; while(cause.getCause()!=null) cause=cause.getCause();
            result.putString("detail", cause.toString());
            Log.e("WorkbenchLive", "Open failed", e);
            e.printStackTrace();
        }
        return result;
    }

    private static int virtualDisplayFlagsForDevice() {
        // Do not set VIRTUAL_DISPLAY_FLAG_PRESENTATION: these displays host embedded
        // app windows rather than external presentations, and advertising presentation
        // causes SystemUI KeyguardDisplayManager to spawn secondary lockscreen clocks.
        int baseFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
        int flags = LiveDisplay.virtualDisplayFlags(DisplayManager.class, baseFlags);
        // On this ZUXOS build a public display leaves system window decorations
        // associated with a released display after the launcher reuses the task.
        if (LiveCanvasPolicy.lenovoY700Gen4OnApi36(Build.MANUFACTURER, Build.DEVICE, Build.VERSION.SDK_INT))
            flags &= ~DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC;
        return flags;
    }

    private boolean isVisibleHost(LiveTaskCompat.Root root, int taskId) {
        return root.id == taskId && root.displayId == 0 && root.userId == ownerUser && root.visible
                && root.topActivity != null
                && "cn.paperfly.workbench.StageActivity".equals(root.topActivity.getClassName());
    }

    private static WorkbenchService.CommandResult launchOnDisplay(ComponentName launcher, int user,
            int display, boolean additional) {
        return WorkbenchService.runWithTimeout(LiveLaunchPolicy.LAUNCH_TIMEOUT_SECONDS,
                "/system/bin/am", "start", "-W", "--user", Integer.toString(user),
                "--display", Integer.toString(display), "--windowingMode", "1", "-a", "android.intent.action.MAIN",
                "-c", "android.intent.category.LAUNCHER", "-n", launcher.flattenToString(),
                "-f", additional ? "0x18000000" : "0x10000000");
    }

    private static WorkbenchService.CommandResult launchOnPhysicalDisplay(ComponentName launcher, int user) {
        return WorkbenchService.runWithTimeout(5,
                "/system/bin/am", "start", "--user", Integer.toString(user),
                "--display", "0", "--windowingMode", "1", "-a", "android.intent.action.MAIN",
                "-c", "android.intent.category.LAUNCHER", "-n", launcher.flattenToString(),
                "-f", "0x10000000");
    }

    private void bringHostToFront(int hostTask) {
        if (hostTask >= 0) {
            try {
                Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
                if (am != null) {
                    am.getClass().getMethod("moveTaskToFront", int.class, int.class, Bundle.class)
                            .invoke(am, hostTask, 0, null);
                    return;
                }
            } catch (Exception | LinkageError error) {
                Log.w("WorkbenchLive", "AM.moveTaskToFront failed hostTask=" + hostTask, error);
            }
        }
        WorkbenchService.runWithTimeout(5,
                "/system/bin/am", "start", "--user", Integer.toString(ownerUser),
                "--display", "0", "-n", "cn.paperfly.workbench/.MainActivity");
    }

    private String consumeUnlockedAppLockWindowId() {
        synchronized (appLockWatchLock) {
            String value = unlockedAppLockWindowId;
            unlockedAppLockWindowId = null;
            return value;
        }
    }

    private static List<AppLockPolicy.RootSnapshot> appLockSnapshots(List<LiveTaskCompat.Root> roots) {
        List<AppLockPolicy.RootSnapshot> snapshots = new ArrayList<>(roots.size());
        for (LiveTaskCompat.Root root : roots) {
            snapshots.add(new AppLockPolicy.RootSnapshot(
                    root.id,
                    root.displayId,
                    root.userId,
                    root.visible,
                    root.baseActivity == null ? null : root.baseActivity.getPackageName(),
                    root.baseActivity == null ? null : root.baseActivity.getClassName(),
                    root.topActivity == null ? null : root.topActivity.getPackageName(),
                    root.topActivity == null ? null : root.topActivity.getClassName()));
        }
        return snapshots;
    }

    private void cancelAppLockWatch() {
        synchronized (appLockWatchLock) {
            if (appLockWatchFuture != null) {
                appLockWatchFuture.cancel(false);
                appLockWatchFuture = null;
            }
            unlockedAppLockWindowId = null;
        }
    }

    private void startAppLockWatch(String windowId, String packageName, int targetUser, int hostTask) {
        cancelAppLockWatch();
        final long startMs = SystemClock.uptimeMillis();
        final boolean[] sawLock = { false };
        final int[] consecutiveHost = { 0 };
        final int[] consecutiveAway = { 0 };
        final java.util.concurrent.ScheduledFuture<?>[] holder = new java.util.concurrent.ScheduledFuture<?>[1];
        Runnable tick = () -> {
            long elapsed = SystemClock.uptimeMillis() - startMs;
            try {
                LiveTaskCompat tasks = LiveTaskCompat.connect();
                List<AppLockPolicy.RootSnapshot> snapshots = appLockSnapshots(tasks.rootsOnDisplay(0));
                boolean lockNow = AppLockPolicy.isAppLockVisibleOnPrimary(hostTask, snapshots);
                if (lockNow) {
                    sawLock[0] = true;
                    consecutiveHost[0] = 0;
                    consecutiveAway[0] = 0;
                } else {
                    boolean hostNow = false;
                    boolean targetNow = false;
                    for (AppLockPolicy.RootSnapshot s : snapshots) {
                        if (s.displayId != 0 || !s.visible) continue;
                        if (s.taskId == hostTask) hostNow = true;
                        if (s.userId == targetUser && packageName.equals(s.basePackage)) targetNow = true;
                    }
                    if (!targetNow) {
                        if (hostNow) {
                            consecutiveHost[0]++;
                            consecutiveAway[0] = 0;
                        } else {
                            consecutiveAway[0]++;
                            consecutiveHost[0] = 0;
                        }
                    }
                }
                AppLockPolicy.WaitState state = AppLockPolicy.evaluateUnlockWait(
                        packageName, targetUser, hostTask, snapshots,
                        sawLock[0], consecutiveHost[0], consecutiveAway[0], elapsed);
                if (state == AppLockPolicy.WaitState.STILL_WAITING) return;
                synchronized (appLockWatchLock) {
                    if (appLockWatchFuture == holder[0]) {
                        appLockWatchFuture.cancel(false);
                        appLockWatchFuture = null;
                    }
                }
                if (state == AppLockPolicy.WaitState.UNLOCKED) {
                    synchronized (appLockWatchLock) {
                        unlockedAppLockWindowId = windowId;
                    }
                    Log.i("WorkbenchLive", "APP_LOCK_UNLOCKED pkg=" + packageName
                            + " user=" + targetUser + " window=" + windowId + " elapsedMs=" + elapsed);
                    bringHostToFront(hostTask);
                } else {
                    Log.i("WorkbenchLive", "APP_LOCK_WAIT_END state=" + state + " pkg=" + packageName
                            + " user=" + targetUser + " elapsedMs=" + elapsed);
                }
            } catch (Exception | LinkageError error) {
                Log.w("WorkbenchLive", "App-lock unlock watch error", error);
                if (elapsed >= AppLockPolicy.UNLOCK_TIMEOUT_MS) {
                    synchronized (appLockWatchLock) {
                        if (appLockWatchFuture == holder[0]) {
                            appLockWatchFuture.cancel(false);
                            appLockWatchFuture = null;
                        }
                    }
                }
            }
        };
        synchronized (appLockWatchLock) {
            holder[0] = recoveryScheduler.scheduleWithFixedDelay(
                    tick, AppLockPolicy.UNLOCK_POLL_INTERVAL_MS,
                    AppLockPolicy.UNLOCK_POLL_INTERVAL_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            appLockWatchFuture = holder[0];
        }
    }

    private static String describeMissingLaunch(String packageName, int targetUser, int targetDisplay,
                                                List<LiveTaskCompat.Root> roots) {
        List<LiveLaunchPolicy.RootSnapshot> snapshots = new java.util.ArrayList<>(roots.size());
        for (LiveTaskCompat.Root root : roots) {
            snapshots.add(new LiveLaunchPolicy.RootSnapshot(
                    root.id,
                    root.displayId,
                    root.userId,
                    root.baseActivity == null ? null : root.baseActivity.getPackageName(),
                    root.topActivity == null ? null : root.topActivity.getPackageName(),
                    root.visible,
                    false));
        }
        return LiveLaunchPolicy.describeMissingTask(packageName, targetUser, targetDisplay, snapshots);
    }

    private Object windowManagerCached() {
        Object wm = cachedWindowManager;
        if (wm == null) {
            wm = windowManager();
            if (wm != null) cachedWindowManager = wm;
        }
        return wm;
    }

    private static Object windowManager() {
        try {
            android.os.IBinder windowBinder = (android.os.IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "window");
            if (windowBinder == null) return null;
            return Class.forName("android.view.IWindowManager$Stub")
                    .getMethod("asInterface", android.os.IBinder.class).invoke(null, windowBinder);
        } catch (ReflectiveOperationException | SecurityException | LinkageError unavailable) {
            Log.w("WorkbenchLive", "WindowManager service unavailable", unavailable);
            return null;
        }
    }

    private static void setDisplayImePolicy(Object wm, int displayId, int policy) {
        if (wm == null) return;
        try {
            if (Build.VERSION.SDK_INT == Build.VERSION_CODES.R) {
                wm.getClass().getMethod("setShouldShowIme", int.class, boolean.class)
                        .invoke(wm, displayId, policy == 0);
            } else {
                wm.getClass().getMethod("setDisplayImePolicy", int.class, int.class).invoke(wm, displayId, policy);
            }
        } catch (ReflectiveOperationException | SecurityException | LinkageError unavailable) {
            Log.w("WorkbenchLive", "Display IME policy unavailable display=" + displayId + " policy=" + policy, unavailable);
        }
    }

    Bundle activityLayout(int id) {
        final String component;
        final int user, width, height, density, imeDisplayId, windowCount;
        final Window snapshotWindow;
        synchronized (this) {
            Window window = windows.get(id);
            if (window == null || !stagePresented || !window.active || !window.surfaceAttached || window.restorePending)
                return new Bundle();
            snapshotWindow = window;
            component = window.component;
            user = window.user;
            width = window.width;
            height = window.height;
            density = window.density;
            imeDisplayId = window.area != null ? 0 : id;
            windowCount = windows.size();
        }
        ComponentName expected = ComponentName.unflattenFromString(component);
        if (expected == null) return new Bundle();
        String packageName = expected.getPackageName();
        try {
            LiveTaskCompat tasks = LiveTaskCompat.connect();
            List<LiveTaskCompat.Root> onDisplay = tasks.rootsOnDisplay(id);
            if (windowCount > 1 && hasForeignRoot(snapshotWindow, packageName, onDisplay)) {
                synchronized (this) {
                    Window current = windows.get(id);
                    if (current == snapshotWindow && stagePresented && current.active
                            && current.surfaceAttached && !current.restorePending
                            && windows.size() > 1 && hasForeignRoot(current, packageName, onDisplay)) {
                        Bundle handoff = handoffCrossAppLaunch(id, tasks);
                        if (handoff != null) return handoff;
                    }
                }
            }
            LiveTaskCompat.Root visible = null;
            for (LiveTaskCompat.Root task : onDisplay) {
                if (task.displayId != id || !task.visible) continue;
                // Another task can render in the margins, so only trust a single owned root.
                if (visible != null || task.userId != user) return new Bundle();
                visible = task;
            }
            if (visible == null || visible.baseActivity == null || visible.topActivity == null)
                return new Bundle();
            if (!packageName.equals(visible.baseActivity.getPackageName())) return new Bundle();
            boolean sameTopPackage = packageName.equals(visible.topActivity.getPackageName());
            Bundle result = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && sameTopPackage)
                    ? LiveActivityLayout.read(visible.taskInfo(), visible.topActivity,
                            width, height, density)
                    : new Bundle();
            reportRequestedOrientation(result, snapshotWindow, visible, sameTopPackage);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Object wm = cachedWindowManager;
                if (wm == null) {
                    wm = windowManager();
                    if (wm != null) cachedWindowManager = wm;
                }
                LiveActivityLayout.reportImeVisibility(result, wm, imeDisplayId);
            }
            return result;
        } catch (Exception | LinkageError unavailable) {
            return new Bundle();
        }
    }

    private void reportRequestedOrientation(Bundle result, Window snapshotWindow,
                                            LiveTaskCompat.Root visible, boolean sameTopPackage) {
        String topComponent = visible.topActivity.flattenToShortString();
        int manifestOrientation = result.containsKey("manifestOrientation")
                ? result.getInt("manifestOrientation", ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
                : LiveActivityLayout.readManifestOrientation(visible.taskInfo());
        LiveTaskOrientationWatcher.Record dynamic = orientationWatcher.latest(visible.id);
        int effectiveOrientation;
        synchronized (snapshotWindow.orientationTracker) {
            effectiveOrientation = snapshotWindow.orientationTracker.observe(
                    topComponent,
                    sameTopPackage,
                    manifestOrientation,
                    dynamic != null,
                    dynamic != null ? dynamic.orientation : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                    dynamic != null ? dynamic.sequence : 0L,
                    dynamic != null && dynamic.fromTaskLevel);
        }
        result.putInt("requestedOrientation", effectiveOrientation);
    }

    private static boolean hasForeignRoot(Window source, String sourcePackage,
                                          List<LiveTaskCompat.Root> onDisplay) {
        for (LiveTaskCompat.Root task : onDisplay) {
            if (task.displayId != source.displayId() || task.baseActivity == null) continue;
            if (task.id == source.taskId) continue;
            if (task.userId == source.user && sourcePackage.equals(task.baseActivity.getPackageName())) continue;
            return true;
        }
        return false;
    }

    private Bundle handoffCrossAppLaunch(int sourceDisplayId, LiveTaskCompat tasks) throws Exception {
        List<LiveTaskCompat.Root> allRoots = tasks.roots();
        CrossAppLaunchPolicy.HandoffPlan plan = CrossAppLaunchPolicy.findCrossAppHandoff(
                sourceDisplayId, snapshotWindows(), snapshotRoots(allRoots));
        if (plan == null) return null;
        Window target = windows.get(plan.targetDisplayId);
        if (target == null || !plan.targetWindowId.equals(target.windowId)
                || !target.surfaceAttached || target.restorePending) {
            return null;
        }
        ComponentName targetComponent = ComponentName.unflattenFromString(target.component);
        if (targetComponent == null) return null;
        boolean moved = recentTasks.moveTaskToOwnedDisplay(targetComponent, plan.taskId, plan.taskToken,
                plan.sourceDisplayId, plan.targetDisplayId, target.area, false, target.user);
        if (!moved) return null;
        LiveTaskCompat.Root arrivedRoot = null;
        for (LiveTaskCompat.Root root : tasks.rootsOnDisplay(plan.targetDisplayId)) {
            if (root.id == plan.taskId && plan.taskToken.equals(root.token)) {
                rememberTask(target, root);
                arrivedRoot = root;
                break;
            }
        }
        syncWindowStatusBarInset(target, arrivedRoot);
        if (plan.targetWasPaused || !target.inputTokens.isEmpty()) {
            try { recentTasks.restoreFocusability(plan.taskToken); }
            catch (Exception | LinkageError ignored) {}
            target.active = true;
        }
        if (power != null) power.focus(plan.targetDisplayId);
        Bundle result = new Bundle();
        result.putBoolean("handoff", true);
        result.putString("handoffWindowId", target.windowId);
        result.putInt("handoffDisplayId", plan.targetDisplayId);
        result.putBoolean("handoffResumed", plan.targetWasPaused);
        result.putLong("handoffFrameAfterNanos", System.nanoTime());
        Log.i("WorkbenchLive", "CROSS_APP_HANDOFF from=" + sourceDisplayId
                + " to=" + plan.targetDisplayId + " window=" + target.windowId
                + " task=" + plan.taskId + " resumed=" + plan.targetWasPaused);
        return result;
    }

    private void reclaimDisplacedTasksBeforeResume(int[] displayIds) {
        if (displayIds == null || displayIds.length == 0 || !stagePresented) return;
        try {
            LiveTaskCompat tasks = LiveTaskCompat.connect();
            List<CrossAppLaunchPolicy.WindowSnapshot> windowSnapshots = null;
            List<CrossAppLaunchPolicy.RootSnapshot> rootSnapshots = null;
            for (int displayId : displayIds) {
                Window window = windows.get(displayId);
                if (window == null || !window.surfaceAttached || window.restorePending) continue;
                if (!tasks.rootsOnDisplay(displayId).isEmpty()) continue;
                if (windowSnapshots == null) {
                    windowSnapshots = snapshotWindows();
                    rootSnapshots = snapshotRoots(tasks.roots());
                }
                CrossAppLaunchPolicy.WindowSnapshot targetSnapshot = snapshotWindow(window);
                if (targetSnapshot == null) continue;
                CrossAppLaunchPolicy.RootSnapshot displaced = CrossAppLaunchPolicy.findDisplacedTask(
                        targetSnapshot, windowSnapshots, rootSnapshots);
                if (displaced == null) continue;
                ComponentName component = ComponentName.unflattenFromString(window.component);
                if (component == null) continue;
                boolean moved = recentTasks.moveTaskToOwnedDisplay(component, displaced.taskId, displaced.token,
                        displaced.displayId, displayId, window.area, false, window.user);
                if (!moved) continue;
                LiveTaskCompat.Root arrivedRoot = null;
                for (LiveTaskCompat.Root root : tasks.rootsOnDisplay(displayId)) {
                    if (root.id == displaced.taskId && displaced.token.equals(root.token)) {
                        rememberTask(window, root);
                        arrivedRoot = root;
                        break;
                    }
                }
                syncWindowStatusBarInset(window, arrivedRoot);
                try { recentTasks.restoreFocusability(displaced.token); }
                catch (Exception | LinkageError ignored) {}
                Log.i("WorkbenchLive", "RECLAIM_DISPLACED_ON_RESUME from=" + displaced.displayId
                        + " to=" + displayId + " window=" + window.windowId + " task=" + displaced.taskId);
                rootSnapshots = snapshotRoots(tasks.roots());
            }
        } catch (Exception | LinkageError error) {
            Log.w("WorkbenchLive", "Unable to reclaim displaced task before resume", error);
        }
    }

    private List<CrossAppLaunchPolicy.WindowSnapshot> snapshotWindows() {
        List<CrossAppLaunchPolicy.WindowSnapshot> result = new ArrayList<>(windows.size());
        for (Window window : windows.values()) {
            CrossAppLaunchPolicy.WindowSnapshot snapshot = snapshotWindow(window);
            if (snapshot != null) result.add(snapshot);
        }
        return result;
    }

    private static CrossAppLaunchPolicy.WindowSnapshot snapshotWindow(Window window) {
        if (window == null) return null;
        ComponentName component = ComponentName.unflattenFromString(window.component);
        if (component == null) return null;
        boolean additional = window.windowId != null && new cn.paperfly.workbench.model.AppTarget(
                window.windowId, window.component, window.user).additionalInstance();
        return new CrossAppLaunchPolicy.WindowSnapshot(
                window.windowId, window.displayId(), component.getPackageName(),
                window.user, window.taskId, window.taskToken, window.active, additional);
    }

    private static List<CrossAppLaunchPolicy.RootSnapshot> snapshotRoots(List<LiveTaskCompat.Root> roots) {
        List<CrossAppLaunchPolicy.RootSnapshot> result = new ArrayList<>(roots.size());
        for (LiveTaskCompat.Root root : roots) {
            boolean isolated = false;
            try {
                isolated = CrossAppLaunchPolicy.isIsolatedOnDisplay(root.id, root.displayId, root.displayId,
                        root.userId, root.userId, root.activityType(), root.windowingMode(), root.children());
            } catch (ReflectiveOperationException ignored) {}
            result.add(new CrossAppLaunchPolicy.RootSnapshot(
                    root.id, root.displayId, root.userId, root.visible,
                    root.baseActivity == null ? null : root.baseActivity.getPackageName(),
                    root.topActivity == null ? null : root.topActivity.getPackageName(),
                    root.token, isolated));
        }
        return result;
    }

    synchronized void touch(int id, MotionEvent event) {
        if (event == null) return;
        Window window = windows.get(id);
        if (window == null) {
            touchTracker.forget(id);
            return;
        }
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_OUTSIDE) return;
        boolean activePresentable = canPresentInput(id) && window.active;
        int pointerCount = event.getPointerCount();
        if (activePresentable) {
            if (pointerCount <= 0 || pointerCount > LiveTouchTracker.MAX_POINTERS) return;
            int source = event.getSource();
            if (source == 0) {
                source = InputDevice.SOURCE_TOUCHSCREEN;
                event.setSource(source);
            }
            if (!InputPolicy.allowedPointerSource(source)) return;
        }
        LiveTouchTracker.Action decision = touchTracker.decide(
                id, action, activePresentable, pointerCount,
                action == MotionEvent.ACTION_CANCEL ? event::getPointerId : null);
        if (decision == LiveTouchTracker.Action.IGNORE) return;
        try {
            if (decision == LiveTouchTracker.Action.SYNTHESIZE_CANCEL_ONLY) {
                touchTracker.cancelActive(id, spec -> injectSynthesizedCancel(id, spec));
                return;
            }
            if (decision == LiveTouchTracker.Action.SYNTHESIZE_CANCEL_THEN_INJECT) {
                // Keep tracked state if cancel is rejected; still probing DOWN avoids permanent
                // self-deadlock if InputDispatcher already cleared its state, while a genuinely
                // stuck pointer will also reject DOWN and preserve tracker state for retry.
                touchTracker.cancelActive(id, spec -> injectSynthesizedCancel(id, spec));
            }
            if (action == MotionEvent.ACTION_DOWN) {
                if (power != null) power.input(id);
                if (focusedDisplay != id) focus(id);
            }
            if (inject(id, event) && LiveTouchTracker.isTrackedTransition(action)) {
                touchTracker.recordInjected(id, action, motionEventReader(event));
            }
        } catch (Exception e) { Log.e("WorkbenchLive", "Touch failed", e); e.printStackTrace(); }
    }
    private boolean injectSynthesizedCancel(int id, LiveTouchTracker.CancelSpec spec) throws Exception {
        MotionEvent cancel = obtainTrackedCancel(spec);
        try {
            boolean accepted = inject(id, cancel);
            if (!accepted) {
                Log.w("WorkbenchLive", "Synthesized touch cancel rejected display=" + id + " count=" + spec.count);
            }
            return accepted;
        } finally {
            cancel.recycle();
        }
    }
    private void cancelActiveTouches(int id) {
        try {
            touchTracker.cancelActive(id, spec -> injectSynthesizedCancel(id, spec));
        } catch (Exception error) {
            Log.w("WorkbenchLive", "Synthesized touch cancel failed display=" + id, error);
        }
    }
    private static LiveTouchTracker.EventReader motionEventReader(MotionEvent event) {
        return new LiveTouchTracker.EventReader() {
            @Override public int pointerCount() { return event.getPointerCount(); }
            @Override public int actionIndex() { return event.getActionIndex(); }
            @Override public long downTime() { return event.getDownTime(); }
            @Override public int source() { return event.getSource(); }
            @Override public int metaState() { return event.getMetaState(); }
            @Override public int buttonState() { return event.getButtonState(); }
            @Override public int pointerId(int index) { return event.getPointerId(index); }
            @Override public float x(int index) { return event.getX(index); }
            @Override public float y(int index) { return event.getY(index); }
            @Override public int toolType(int index) { return event.getToolType(index); }
        };
    }
    private static MotionEvent obtainTrackedCancel(LiveTouchTracker.CancelSpec spec) {
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[spec.count];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[spec.count];
        for (int i = 0; i < spec.count; i++) {
            MotionEvent.PointerProperties p = new MotionEvent.PointerProperties();
            p.id = spec.pointerIds[i];
            p.toolType = spec.toolTypes[i];
            props[i] = p;
            MotionEvent.PointerCoords c = new MotionEvent.PointerCoords();
            c.x = spec.xs[i];
            c.y = spec.ys[i];
            c.pressure = 1f;
            c.size = 1f;
            coords[i] = c;
        }
        return MotionEvent.obtain(spec.downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL,
                spec.count, props, coords, spec.metaState, spec.buttonState,
                1f, 1f, 0, 0, spec.source, 0);
    }
    synchronized void keyEvent(int id,KeyEvent event){
        if(event==null||!canPresentInput(id))return;
        Window window=windows.get(id);
        if(window==null||!window.active)return;
        if(!InputPolicy.allowedKey(event.getKeyCode())||event.getRepeatCount()>1000)return;
        if(event.getAction()!=KeyEvent.ACTION_DOWN&&event.getAction()!=KeyEvent.ACTION_UP)return;
        try{
            if(event.getAction()==KeyEvent.ACTION_DOWN&&power!=null)power.input(id);
            inject(id,event);
        }catch(Exception error){Log.w("WorkbenchLive","Keyboard input failed",error);}
    }
    boolean key(int id, int code) {
        if (code != KeyEvent.KEYCODE_BACK && code != KeyEvent.KEYCODE_ENTER
                && code != KeyEvent.KEYCODE_DEL && code != KeyEvent.KEYCODE_TAB) return false;
        final String[] expectedWindowId = {null};
        final boolean[] imeVisibleBeforeBack = {false};
        try {
            return LiveKeyCoordinator.run(code == KeyEvent.KEYCODE_BACK, new LiveKeyCoordinator.Backend() {
                @Override public boolean prepare(boolean isBackKey) throws Exception {
                    int imeDisplay = -1;
                    boolean needFocus;
                    synchronized (LiveWindowEngine.this) {
                        if (!canPresentInput(id)) return false;
                        Window current = windows.get(id);
                        if (current == null || !current.active) return false;
                        expectedWindowId[0] = current.windowId;
                        needFocus = focusedDisplay != id;
                        if (isBackKey) imeDisplay = current.area != null ? 0 : id;
                    }
                    if (needFocus) focus(id);
                    else if (power != null) power.input(id);
                    if (isBackKey && imeDisplay >= 0) {
                        Boolean imeVisible = LiveActivityLayout.readImeVisibility(
                                windowManagerCached(), imeDisplay);
                        imeVisibleBeforeBack[0] = Boolean.TRUE.equals(imeVisible);
                    }
                    return true;
                }

                @Override public boolean imeWasVisible() {
                    return imeVisibleBeforeBack[0];
                }

                @Override public void injectKey(boolean waitForFinish) throws Exception {
                    int mode = waitForFinish ? 2 : 1;
                    if (!waitForFinish) {
                        synchronized (LiveWindowEngine.this) {
                            if (!canPresentInput(id)) return;
                            Window current = windows.get(id);
                            if (current == null || !current.active) return;
                            sendKeyPair(id, code, mode);
                        }
                        return;
                    }
                    // Wait outside the engine monitor so concurrent touch streams never stall.
                    synchronized (LiveWindowEngine.this) {
                        Window current = windows.get(id);
                        if (!canPresentInput(id) || current == null || !current.active
                                || expectedWindowId[0] == null || !expectedWindowId[0].equals(current.windowId)) {
                            return;
                        }
                    }
                    sendKeyPair(id, code, mode);
                }

                @Override public void waitForRootExit() {
                    SystemClock.sleep(180);
                }

                @Override public boolean isDisplayOccupied() throws Exception {
                    LiveTaskCompat tasks = LiveTaskCompat.connect();
                    for (LiveTaskCompat.Root task : tasks.rootsOnDisplay(id)) {
                        if (task.displayId == id && task.visible && task.topActivity != null) return true;
                    }
                    return false;
                }

                @Override public boolean restoreRootIfStillEmpty() throws Exception {
                    // MAIN activities may finish at their root on a presentation display, which has no launcher.
                    // Restore only this owned app into the same display when Back leaves it empty.
                    final Window window;
                    final String windowId, componentFlat;
                    final int user;
                    synchronized (LiveWindowEngine.this) {
                        window = windows.get(id);
                        if (!canPresentInput(id) || window == null || !window.active
                                || expectedWindowId[0] == null || !expectedWindowId[0].equals(window.windowId)) {
                            return false;
                        }
                        windowId = window.windowId;
                        componentFlat = window.component;
                        user = window.user;
                    }
                    LiveTaskCompat tasks = LiveTaskCompat.connect();
                    java.util.Set<Integer> priorTaskIds = new java.util.HashSet<>();
                    for (LiveTaskCompat.Root task : tasks.rootsOnDisplay(id)) {
                        priorTaskIds.add(task.id);
                        if (task.displayId == id && task.visible && task.topActivity != null) return true;
                    }
                    ComponentName component = ComponentName.unflattenFromString(componentFlat);
                    if (component == null) return false;
                    ActivityInfo info = user == ownerUser
                            ? AppLaunchEntries.find(context.getPackageManager(), component)
                            : new CloneApplications(context, ownerUser).find(component, user);
                    if (info == null) return false;
                    boolean additional = new cn.paperfly.workbench.model.AppTarget(
                            windowId, componentFlat, user).additionalInstance();
                    synchronized (LiveWindowEngine.this) {
                        if (!canPresentInput(id) || windows.get(id) != window
                                || !window.active || !windowId.equals(window.windowId)) {
                            return false;
                        }
                    }
                    WorkbenchService.CommandResult restored = launchOnDisplay(
                            AppLaunchEntries.component(info), user, id, additional);
                    Log.i("WorkbenchLive", "BACK_ROOT_RESTORE display=" + id + " ok=" + restored.ok());
                    if (!restored.ok()) return false;
                    List<LiveTaskCompat.Root> spawnedRoots = new ArrayList<>();
                    for (LiveTaskCompat.Root task : tasks.rootsOnDisplay(id)) {
                        if (!priorTaskIds.contains(task.id) && task.displayId == id && task.userId == user
                                && task.token != null && task.baseActivity != null
                                && component.getPackageName().equals(task.baseActivity.getPackageName())) {
                            spawnedRoots.add(task);
                        }
                    }
                    boolean valid;
                    synchronized (LiveWindowEngine.this) {
                        boolean sameWindow = windows.get(id) == window && windowId.equals(window.windowId);
                        valid = stagePresented && sameWindow;
                        if (sameWindow) {
                            for (LiveTaskCompat.Root task : spawnedRoots) {
                                if (valid && window.area != null) window.area.attach(task.token);
                                rememberTask(window, task);
                            }
                        }
                    }
                    if (!valid) {
                        if (!spawnedRoots.isEmpty()) {
                            List<TaskHandoff.Task> orphaned = new ArrayList<>(spawnedRoots.size());
                            for (LiveTaskCompat.Root task : spawnedRoots) {
                                orphaned.add(new TaskHandoff.Task(task.id, id, user, task.token));
                            }
                            try { LiveTaskHandoff.returnTasksBehind(orphaned); }
                            catch (Exception | LinkageError cleanup) {
                                Log.w("WorkbenchLive", "Unable to hand off orphaned back-restore task display=" + id, cleanup);
                            }
                        }
                        return false;
                    }
                    if (!spawnedRoots.isEmpty()) {
                        syncWindowStatusBarInset(window, spawnedRoots.get(spawnedRoots.size() - 1));
                    }
                    return true;
                }
            });
        } catch (Exception e) { Log.e("WorkbenchLive", "Key failed", e); return false; }
    }
    void focus(int id){
        boolean syncVirtualFocus = false;
        synchronized (this) {
            if(id!=0&&(!canPresentInput(id)||!windows.get(id).active))return;
            if(id!=0&&power!=null)power.focus(id);
            try{
                LiveTaskCompat tasks = LiveTaskCompat.connect();
                Window window = windows.get(id);
                if (id == 0) {
                    boolean hostVisible = false;
                    for (LiveTaskCompat.Root task : tasks.roots())
                        if (task.id == host && task.displayId == 0 && task.userId == ownerUser && task.visible) hostVisible = true;
                    if (!hostVisible) return;
                }
                focusedDisplay = -1;
                int expectedUser=window==null?ownerUser:window.user;
                if (EmptyDisplayRecovery.ENABLE_FOCUS_EMPTY_RESTORE
                        && id != 0 && window != null && stagePresented && !hasVisibleTaskOnDisplay(tasks, id)
                        && isHostVisible(tasks)
                        && window.recovery.tryBeginFocusRecovery(SystemClock.uptimeMillis())) {
                    String expectedWindowId = window.windowId;
                    recoveryScheduler.execute(() -> recoverEmptyDisplay(id, window, expectedWindowId, id, "FOCUS_EMPTY_RESTORE"));
                    return;
                }
                // Fork change: a focused card whose app has exited must not silently relaunch.
                // Notify the UI so it can remove the card and return focus to the previous app.
                if (!EmptyDisplayRecovery.ENABLE_FOCUS_EMPTY_RESTORE
                        && id != 0 && window != null && stagePresented
                        && !hasVisibleTaskOnDisplay(tasks, id) && isHostVisible(tasks)) {
                    notifyWindowExited(id);
                    return;
                }
                clearWindowExited(id); // task is visible again — reset the one-shot notification
                tasks.focusDisplay(id, host, expectedUser);
                LiveTaskCompat.Root focused = tasks.focusedRoot();
                if (focused == null || focused.displayId != id || focused.userId != expectedUser) return;
                focusedDisplay = id;
                // Retain confirmed input ownership after a host menu takes focus.
                if (window != null && focused.token != null) window.inputTokens.add(focused.token);
                syncVirtualFocus = id != 0;
            }
            catch(Exception e){System.err.println("Unable to focus live display "+id);e.printStackTrace();}
        }
        if (syncVirtualFocus) {
            Object wm = cachedWindowManager;
            if (wm == null) {
                wm = windowManager();
                if (wm != null) cachedWindowManager = wm;
            }
            inputSync.sync(wm);
        }
    }
    private boolean canPresentInput(int id) {
        Window window = windows.get(id);
        return stagePresented && window != null && window.surfaceAttached && !window.restorePending;
    }
    private void sendKeyPair(int id, int code, int mode) throws Exception {
        long down = SystemClock.uptimeMillis();
        inject(id, new KeyEvent(down, down, KeyEvent.ACTION_DOWN, code, 0, 0,
                android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_FROM_SYSTEM,
                InputDevice.SOURCE_KEYBOARD), mode);
        inject(id, new KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, 0,
                android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_FROM_SYSTEM,
                InputDevice.SOURCE_KEYBOARD), mode);
    }
    private volatile boolean inputSecurityRejected;
    private static volatile Method cachedSystemPropertiesGet;
    private boolean inject(int id, InputEvent event) throws Exception { return inject(id,event,0); }
    private boolean inject(int id, InputEvent event,int mode) throws Exception {
        if (inputManager == null) {
            Class<?> type;
            try { type=Class.forName("android.hardware.input.InputManagerGlobal"); }
            catch (ClassNotFoundException ignored) { type=Class.forName("android.hardware.input.InputManager"); }
            inputManager=type.getMethod("getInstance").invoke(null);
            inject=type.getMethod("injectInputEvent",InputEvent.class,int.class);
            setDisplay=InputEvent.class.getMethod("setDisplayId",int.class);
        }
        setDisplay.invoke(event,id);
        try {
            if (((Boolean)inject.invoke(inputManager,event,mode))) {
                inputSecurityRejected=false;
                return true;
            }
            Log.w("WorkbenchLive","Input rejected display="+id);
            return false;
        } catch (Exception error) {
            if (LiveInputCompatibility.isSecurityRejection(error)) {
                inputSecurityRejected=true;
                Log.e("WorkbenchLive","Input injection denied by system display="+id,error);
            }
            throw error;
        }
    }
    Bundle inputStatus() {
        Bundle result=new Bundle();
        int uid=android.os.Process.myUid();
        if(!LiveInputCompatibility.mayNeedSecureInputGuide(Build.MANUFACTURER,uid)){
            result.putBoolean(LiveInputCompatibility.SECURE_INPUT_BLOCKED,false);
            result.putBoolean(LiveInputCompatibility.SECURE_INPUT_NOT_NEEDED,true);
            return result;
        }
        String property="";
        try {
            Method getProp=cachedSystemPropertiesGet;
            if(getProp==null){
                getProp=Class.forName("android.os.SystemProperties")
                        .getMethod("get",String.class,String.class);
                cachedSystemPropertiesGet=getProp;
            }
            property=(String)getProp.invoke(null,LiveInputCompatibility.SECURE_INPUT_PROPERTY,"");
        } catch (Exception | LinkageError unavailable) {
            Log.d("WorkbenchLive","Secure input property unavailable");
        }
        result.putBoolean(LiveInputCompatibility.SECURE_INPUT_BLOCKED,
                LiveInputCompatibility.needsSecureInputGuide(
                        Build.MANUFACTURER,uid,property,inputSecurityRejected));
        return result;
    }

    synchronized Bundle setLiveWindowsActive(int[] displayIds,boolean active){
        if (!stagePresented) {
            Bundle result = new Bundle();
            result.putBoolean("success", false);
            result.putString("detail", "工作台已暂离");
            return result;
        }
        Bundle result = changeActive(displayIds,active,true,!active);
        boolean anyActive = false;
        for (Window w : windows.values()) {
            if (w.active) { anyActive = true; break; }
        }
        if (anyActive) orientationWatcher.ensureRegistered();
        else orientationWatcher.unregister();
        return result;
    }

    private enum ReclaimOutcome { PRESENT, RECLAIMED, HOST_NOT_VISIBLE, MISSING }

    synchronized Bundle setStagePresented(boolean presented) {
        stagePresented = presented;
        focusedDisplay = -1;
        long batchFrameAfterNanos = 0L;
        if (!presented) orientationWatcher.unregister();
        else if (!windows.isEmpty()) orientationWatcher.ensureRegistered();
        List<LiveTaskCompat.Root> roots = parkedTaskSnapshot(presented);
        List<Integer> reclaimed = new ArrayList<>();
        List<Long> reclaimedFrameAfter = new ArrayList<>();
        List<Integer> failed = new ArrayList<>();
        boolean hostPending = false;
        for (Window window : windows.values()) {
            int id = window.displayId();
            try {
                if (presented) {
                    long[] revealAtNanos = { 0L };
                    ReclaimOutcome outcome = resumePresentation(window, true, revealAtNanos);
                    if (outcome == ReclaimOutcome.HOST_NOT_VISIBLE) {
                        hostPending = true;
                    } else if (revealAtNanos[0] > 0L) {
                        reclaimed.add(id);
                        reclaimedFrameAfter.add(revealAtNanos[0]);
                        batchFrameAfterNanos = Math.max(batchFrameAfterNanos, revealAtNanos[0]);
                    }
                } else {
                    cancelActiveTouches(id);
                    LiveTaskCompat.Root root = ownedRoot(window, roots);
                    if (root != null) rememberTask(window, root);
                    window.restorePending = true;
                    if (window.surfaceAttached) {
                        // DisplayManager no longer asks SurfaceFlinger to dequeue from the
                        // app-owned queue, which may stop answering while the host is frozen.
                        window.display.setSurface(null);
                        window.surfaceAttached = false;
                    }
                }
            } catch (Exception | LinkageError error) {
                failed.add(id);
                Log.w("WorkbenchLive", "Stage presentation failed display=" + id + " presented=" + presented, error);
            }
        }
        Bundle result = new Bundle();
        result.putBoolean("success", failed.isEmpty() && !hostPending);
        result.putBoolean("hostPending", hostPending);
        if (presented) {
            result.putIntArray("reclaimedDisplays", toIntArray(reclaimed));
            result.putLongArray("reclaimedFrameAfterNanos", toLongArray(reclaimedFrameAfter));
            if (batchFrameAfterNanos > 0L) result.putLong("frameAfterNanos", batchFrameAfterNanos);
        }
        result.putIntArray("failedDisplays", toIntArray(failed));
        if (!failed.isEmpty()) result.putString("detail", presented ? "部分应用窗口暂时无法接续" : "部分应用窗口暂离失败");
        Log.i("WorkbenchLive", "STAGE_PRESENTED presented=" + presented + " windows=" + windows.size()
                + " failures=" + failed + " hostPending=" + hostPending);
        return result;
    }

    synchronized Bundle reconcileStage(boolean snapshotOnly) {
        Bundle result = new Bundle();
        if (snapshotOnly) {
            orientationWatcher.unregister();
            List<LiveTaskCompat.Root> roots = parkedTaskSnapshot(false);
            for (Window window : windows.values()) {
                LiveTaskCompat.Root root = ownedRoot(window, roots);
                if (root != null) rememberTask(window, root);
                window.restorePending = true;
            }
            focusedDisplay = -1;
            result.putBoolean("success", true);
            result.putIntArray("reclaimedDisplays", new int[0]);
            result.putIntArray("failedDisplays", new int[0]);
            return result;
        }
        long batchFrameAfterNanos = 0L;
        if (stagePresented && !windows.isEmpty()) orientationWatcher.ensureRegistered();
        List<Integer> reclaimed = new ArrayList<>();
        List<Long> reclaimedFrameAfter = new ArrayList<>();
        List<Integer> failed = new ArrayList<>();
        List<Integer> wakeDisplays = new ArrayList<>();
        boolean hostPending = false;
        if (stagePresented && !windows.isEmpty()) {
            try {
                LiveTaskCompat tasks = LiveTaskCompat.connect();
                boolean hostVisible = isHostVisible(tasks);
                for (Window window : windows.values()) {
                    int id = window.displayId();
                    try {
                        long[] revealAtNanos = { 0L };
                        ReclaimOutcome outcome = reclaimWindowTask(window, tasks, hostVisible, revealAtNanos);
                        if (outcome == ReclaimOutcome.PRESENT) {
                            window.restorePending = false;
                            if (StageReclaimPolicy.shouldWakeReconciledDisplay(
                                    window.active, window.surfaceAttached, window.restorePending)) {
                                wakeDisplays.add(id);
                            }
                        } else if (outcome == ReclaimOutcome.RECLAIMED) {
                            window.restorePending = false;
                            long after = revealAtNanos[0] > 0L ? revealAtNanos[0] : System.nanoTime();
                            reclaimed.add(id);
                            reclaimedFrameAfter.add(after);
                            batchFrameAfterNanos = Math.max(batchFrameAfterNanos, after);
                            if (StageReclaimPolicy.shouldWakeReconciledDisplay(
                                    window.active, window.surfaceAttached, window.restorePending)) {
                                wakeDisplays.add(id);
                            }
                        } else if (outcome == ReclaimOutcome.HOST_NOT_VISIBLE) {
                            hostPending = true;
                        } else {
                            window.restorePending = true;
                            failed.add(id);
                        }
                    } catch (Exception | LinkageError error) {
                        window.restorePending = true;
                        failed.add(id);
                        Log.w("WorkbenchLive", "Stage task reconcile failed display=" + id, error);
                    }
                }
            } catch (Exception | LinkageError error) {
                for (Window window : windows.values()) {
                    window.restorePending = true;
                    failed.add(window.displayId());
                }
                Log.w("WorkbenchLive", "Stage task reconcile failed", error);
            }
        }
        if (power != null && !hostPending) {
            for (int displayId : wakeDisplays) {
                power.focus(displayId);
            }
        }
        if (!reclaimed.isEmpty() || !failed.isEmpty()) focusedDisplay = -1;
        result.putBoolean("success", failed.isEmpty() && !hostPending);
        result.putBoolean("hostPending", hostPending);
        if (batchFrameAfterNanos > 0L) result.putLong("frameAfterNanos", batchFrameAfterNanos);
        result.putIntArray("reclaimedDisplays", toIntArray(reclaimed));
        result.putLongArray("reclaimedFrameAfterNanos", toLongArray(reclaimedFrameAfter));
        result.putIntArray("failedDisplays", toIntArray(failed));
        if (!hostPending) {
            String unlockedId = consumeUnlockedAppLockWindowId();
            if (unlockedId != null) result.putString("appLockUnlockedWindowId", unlockedId);
        }
        if (!failed.isEmpty()) result.putString("detail", "部分应用窗口暂时无法接续");
        if (!reclaimed.isEmpty() || !failed.isEmpty() || hostPending) {
            Log.i("WorkbenchLive", "STAGE_RECONCILE windows=" + windows.size()
                    + " reclaimed=" + reclaimed + " failures=" + failed + " hostPending=" + hostPending);
        }
        return result;
    }

    private static int[] toIntArray(List<Integer> values) {
        int[] result = new int[values.size()];
        for (int i = 0; i < result.length; i++) result[i] = values.get(i);
        return result;
    }

    private static long[] toLongArray(List<Long> values) {
        long[] result = new long[values.size()];
        for (int i = 0; i < result.length; i++) result[i] = values.get(i);
        return result;
    }

    private boolean isHostVisible(LiveTaskCompat tasks) throws ReflectiveOperationException {
        for (LiveTaskCompat.Root candidate : tasks.rootsOnDisplay(0)) {
            if (isVisibleHost(candidate, host)) return true;
        }
        return false;
    }

    /** Repair an already attached task without replacing its display or Surface. */
    synchronized boolean recoverFirstFrame(int id) {
        Window window = windows.get(id);
        if (!canPresentInput(id) || !window.active || !window.reusedTask || window.frameRecoveryRequested
                || window.area != null || !window.surface.isValid()
                || !LiveCanvasPolicy.needsTaskRevealTransition(
                        Build.MANUFACTURER, Build.DEVICE, Build.VERSION.SDK_INT)) return false;

        try {
            LiveTaskCompat tasks = LiveTaskCompat.connect();
            boolean hostVisible = false;
            for (LiveTaskCompat.Root root : tasks.rootsOnDisplay(0)) {
                if (isVisibleHost(root, host)) hostVisible = true;
            }
            if (!hostVisible) return false;
            List<LiveTaskCompat.Root> roots = tasks.rootsOnDisplay(id);
            if (roots.size() != 1) return false;
            LiveTaskCompat.Root root = ownedRoot(window, roots);
            if (root == null || !root.visible || root.id != window.taskId
                    || !root.token.equals(window.taskToken)) return false;

            LiveTaskTransaction transactions = new LiveTaskTransaction();
            Object hide = transactions.create();
            transactions.setHidden(hide, root.token, true);
            window.frameRecoveryRequested = true;
            try { transactions.apply(hide); }
            finally { transactions.show(root.token, true); }
            Log.i("WorkbenchLive", "FRAME_RECOVERY display=" + id + " task=" + root.id);
            return true;
        } catch (Exception | LinkageError failure) {
            Log.w("WorkbenchLive", "Frame recovery failed display=" + id, failure);
            return false;
        }
    }

    private void handoffTasksForBackground() {
        try {
            LiveWindowActivity.Result restored = LiveWindowActivity.restoreForBackground(
                    new ArrayList<LiveWindowActivity.Window>(windows.values()), new LiveTaskVisibility());
            if (!restored.success) {
                Log.w("WorkbenchLive", "Unable to release paused tasks for background: " + restored.detail);
            }
            Map<Integer, Integer> owned = new java.util.HashMap<>();
            java.util.Set<Object> inputTokens = new java.util.HashSet<>();
            for (Window window : windows.values()) {
                window.consumeAppliedTopInsetToken();
                owned.put(window.displayId(), window.user);
                inputTokens.addAll(window.inputTokens);
            }
            if (!owned.isEmpty()) {
                LiveTaskHandoff.returnBehind(owned, inputTokens);
                Log.i("WorkbenchLive", "BACKGROUND_HANDOFF displays=" + owned.keySet());
            }
        } catch (Exception | LinkageError error) {
            Log.w("WorkbenchLive", "Unable to hand off tasks for background", error);
        }
    }

    private List<LiveTaskCompat.Root> parkedTaskSnapshot(boolean presented) {
        if (!presented && !windows.isEmpty()) {
            List<LiveTaskCompat.Root> snapshot = java.util.Collections.emptyList();
            try {
                snapshot = LiveTaskCompat.connect().roots();
                for (Window window : windows.values()) {
                    LiveTaskCompat.Root root = ownedRoot(window, snapshot);
                    if (root != null) rememberTask(window, root);
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                Log.w("WorkbenchLive", "Unable to read tasks before parking display surfaces", error);
            }
            handoffTasksForBackground();
            return snapshot;
        }
        return java.util.Collections.emptyList();
    }

    private ReclaimOutcome resumePresentation(Window window, boolean deferWhenHostHidden,
                                              long[] revealAtNanos) throws Exception {
        if (!window.surfaceAttached) {
            // If the host recreated its TextureView, rebind() will supply the new queue
            // and finish any task recovery while keeping this display.
            if (!window.surface.isValid()) return ReclaimOutcome.PRESENT;
            if (revealAtNanos != null && revealAtNanos.length > 0 && revealAtNanos[0] == 0L) {
                revealAtNanos[0] = System.nanoTime();
            }
            window.display.setSurface(window.surface);
            window.surfaceAttached = true;
        }
        if (!window.restorePending) return ReclaimOutcome.PRESENT;

        LiveTaskCompat tasks = LiveTaskCompat.connect();
        ReclaimOutcome outcome = reclaimWindowTask(window, tasks, isHostVisible(tasks), revealAtNanos);
        if (outcome == ReclaimOutcome.HOST_NOT_VISIBLE && deferWhenHostHidden) return outcome;
        if (outcome != ReclaimOutcome.PRESENT && outcome != ReclaimOutcome.RECLAIMED)
            throw new IllegalStateException("无法核实当前应用任务");
        window.restorePending = false;
        return outcome;
    }

    private ReclaimOutcome reclaimWindowTask(Window window, LiveTaskCompat tasks, boolean hostVisible)
            throws Exception {
        return reclaimWindowTask(window, tasks, hostVisible, null);
    }

    private ReclaimOutcome reclaimWindowTask(Window window, LiveTaskCompat tasks, boolean hostVisible,
                                             long[] revealAtNanos)
            throws Exception {
        int id = window.displayId();
        List<LiveTaskCompat.Root> destination = tasks.rootsOnDisplay(id);
        LiveTaskCompat.Root root = ownedRoot(window, destination);
        if (root != null) {
            rememberTask(window, root);
            syncWindowStatusBarInset(window, root);
            return pauseForPresentation(window) ? ReclaimOutcome.PRESENT : ReclaimOutcome.MISSING;
        }
        if (destination.isEmpty()) {
            if (!hostVisible) return ReclaimOutcome.HOST_NOT_VISIBLE;
            ComponentName component = ComponentName.unflattenFromString(window.component);
            if (component != null && recentTasks.restoreMovedTask(
                    component, window.taskId, window.taskToken, id, window.area, !window.active, window.user, revealAtNanos)) {
                root = ownedRoot(window, tasks.rootsOnDisplay(id));
                if (root != null) {
                    rememberTask(window, root);
                    syncWindowStatusBarInset(window, root);
                    // The Stage requests focus after the restore reply. Waking the
                    // display here can black out the game during Surface reattachment.
                    if (window.active && LiveFocusPolicy.restoreTaskFocusability(
                            Build.MANUFACTURER, Build.DEVICE, Build.VERSION.SDK_INT)) {
                        recentTasks.restoreFocusability(root.token);
                    }
                    Log.i("WorkbenchLive", "STAGE_RECLAIM display=" + id + " task=" + root.id);
                    return pauseForPresentation(window) ? ReclaimOutcome.RECLAIMED : ReclaimOutcome.MISSING;
                }
            }
        }
        return ReclaimOutcome.MISSING;
    }

    private boolean pauseForPresentation(Window window) {
        if (window.active) return true;
        try {
            LiveWindowActivity.Result paused = LiveWindowActivity.reapplyActive(
                    new ArrayList<LiveWindowActivity.Window>(windows.values()),
                    new int[]{window.displayId()}, false, new LiveTaskVisibility());
            if (paused.success) return true;
            window.restorePending = true;
            Log.w("WorkbenchLive", "Unable to restore paused presentation: " + paused.detail);
        } catch (Exception | LinkageError error) {
            window.restorePending = true;
            Log.w("WorkbenchLive", "Unable to restore paused presentation", error);
        }
        return false;
    }

    private static LiveTaskCompat.Root ownedRoot(Window window, List<LiveTaskCompat.Root> roots) {
        ComponentName component = ComponentName.unflattenFromString(window.component);
        if (component == null) return null;
        LiveTaskCompat.Root found = null;
        boolean ambiguous = false;
        for (LiveTaskCompat.Root root : roots) {
            if (root.displayId != window.displayId() || root.userId != window.user || root.token == null
                    || root.baseActivity == null
                    || !component.getPackageName().equals(root.baseActivity.getPackageName())) continue;
            if (root.id == window.taskId && root.token.equals(window.taskToken)) return root;
            if (found != null) ambiguous = true;
            found = root;
        }
        return ambiguous ? null : found;
    }

    private static void rememberTask(Window window, LiveTaskCompat.Root task) {
        window.taskId = task.id;
        window.taskToken = task.token;
    }
    private Bundle changeActive(int[] displayIds,boolean active,boolean wake){
        return changeActive(displayIds,active,wake,false);
    }
    private Bundle changeActive(int[] displayIds,boolean active,boolean wake,boolean force){
        if(active)reclaimDisplacedTasksBeforeResume(displayIds);
        else if(displayIds!=null)for(int id:displayIds)cancelActiveTouches(id);
        LiveWindowActivity.Result changed;
        try{
            int[] target=displayIds==null?null:displayIds.clone();
            List<LiveWindowActivity.Window> list=new ArrayList<LiveWindowActivity.Window>(windows.values());
            changed=force
                    ?LiveWindowActivity.reapplyActive(list,target,active,new LiveTaskVisibility())
                    :LiveWindowActivity.setActive(list,target,active,new LiveTaskVisibility());
        }catch(Exception|LinkageError error){
            Throwable cause=error;while(cause.getCause()!=null)cause=cause.getCause();
            changed=new LiveWindowActivity.Result(false,"窗口状态事务不可用："+cause);
        }
        Bundle result=new Bundle();result.putBoolean("success",changed.success);result.putString("detail",changed.detail);
        if(changed.success&&active&&wake&&power!=null)for(int id:displayIds)power.focus(id);
        Log.i("WorkbenchLive","SET_ACTIVE active="+active+" success="+changed.success+" "+changed.detail);
        return result;
    }
    private void restoreBeforeHandoff(List<Window> candidates){
        List<Integer> paused=new ArrayList<>();
        for(Window window:candidates)if(!window.active)paused.add(window.displayId());
        if(paused.isEmpty())return;
        int[] displays=new int[paused.size()];for(int i=0;i<displays.length;i++)displays[i]=paused.get(i);
        Bundle restored=changeActive(displays,true,false);
        if(!restored.getBoolean("success"))Log.w("WorkbenchLive","Unable to restore paused tasks before handoff: "+restored.getString("detail"));
    }

    synchronized String remove(int id) {
        return remove(id,true);
    }
    private String remove(int id,boolean keepHost) {
        cancelActiveTouches(id);
        touchTracker.forget(id);
        Window window=windows.get(id);
        if (window == null) return "窗口已移除";
        boolean insetCleared=clearWindowStatusBarInset(window,id);
        if(!keepHost){
            if(LiveCanvasPolicy.shouldAbortDisplayReleaseOnInsetFailure(insetCleared,true)){
                Log.w("WorkbenchLive","ABORT_CLOSE display="+id+" reason=synthetic top inset removal failed");
                return "未能清理任务顶部状态栏占位，请重试";
            }
            windows.remove(id);
            cancelPostResizeRecovery(window);
            clearWindowExited(id);
            if(focusedDisplay==id)focusedDisplay=-1;
            if(power!=null)power.forget(id);
            orientationWatcher.forget(window.taskId);
            if(windows.isEmpty())orientationWatcher.unregister();
            try { window.display.release(); }
            finally { if(window.area!=null)window.area.close();window.surface.release(); }
            Log.i("WorkbenchLive","CLOSE display="+id);
            return "应用已返回系统任务";
        }
        ComponentName component=ComponentName.unflattenFromString(window.component);
        String targetPackage=component==null?null:component.getPackageName();
        List<TaskTerminationPolicy.PeerWindow> peers=new ArrayList<>();
        java.util.Set<Integer> remainingTaskIds=new java.util.HashSet<>();
        for(Map.Entry<Integer,Window> entry:windows.entrySet()){
            if(entry.getKey()==id)continue;
            Window other=entry.getValue();
            ComponentName otherComponent=ComponentName.unflattenFromString(other.component);
            String otherPkg=otherComponent==null?null:otherComponent.getPackageName();
            if(otherPkg!=null)peers.add(new TaskTerminationPolicy.PeerWindow(otherPkg,other.user));
            if(other.taskId>=0)remainingTaskIds.add(other.taskId);
        }
        LiveTaskTermination.Result terminated=LiveTaskTermination.terminate(
                id,targetPackage,window.user,window.taskId,peers,remainingTaskIds);
        if(!insetCleared&&terminated.needsFallbackHandoff){
            insetCleared=clearWindowStatusBarInset(window,id);
        }
        if(LiveCanvasPolicy.shouldAbortDisplayReleaseOnInsetFailure(insetCleared,terminated.needsFallbackHandoff)){
            Log.w("WorkbenchLive","ABORT_CLOSE display="+id+" pkg="+targetPackage
                    +" reason=inset removal and task termination both failed; keeping display for retry");
            return "未能清理任务顶部状态栏占位，请重试";
        }
        if(!insetCleared&&!terminated.needsFallbackHandoff){
            // Task was terminated/removed so no live container can escape to Display 0; drop stale token.
            Object staleToken=window.consumeAppliedTopInsetToken();
            if(staleToken!=null)LiveTaskTransaction.untrackTopInset(staleToken);
            if(window.taskToken!=null)LiveTaskTransaction.untrackTopInset(window.taskToken);
        }
        windows.remove(id);
        cancelPostResizeRecovery(window);
        clearWindowExited(id);
        if(focusedDisplay==id)focusedDisplay=-1;
        if(power!=null)power.forget(id);
        orientationWatcher.forget(window.taskId);
        if(windows.isEmpty())orientationWatcher.unregister();
        if (window.surfaceAttached) {
            try { window.display.setSurface(null); } catch (Exception ignored) {}
            window.surfaceAttached = false;
        }
        // If any unrelated or stubborn task still remains on this display, hand it back hidden
        // so releasing the display never brings an app in front of the host.
        if(terminated.needsFallbackHandoff){
            try{LiveTaskHandoff.returnBehind(java.util.Collections.singletonMap(id,window.user),window.inputTokens);}
            catch(Exception|LinkageError error){Log.w("WorkbenchLive","Unable to return remaining task behind host",error);}
        }
        try { window.display.release(); }
        finally { if(window.area!=null)window.area.close();window.surface.release(); }
        Log.i("WorkbenchLive","CLOSE display="+id+" pkg="+targetPackage+" user="+window.user
                +" removedTasks="+terminated.removedTasks+" forceStopped="+terminated.forceStopped
                +" fallbackHandoff="+terminated.needsFallbackHandoff);
        return "应用已关闭";
    }

    Bundle memory() {
        java.util.Set<String> packages = new java.util.LinkedHashSet<>();
        for (Window window : windows.values()) {
            ComponentName component = ComponentName.unflattenFromString(window.component);
            if (component != null) packages.add(component.getPackageName());
        }
        return MemorySampler.sample(context, packages);
    }

    synchronized Bundle rebind(String component,Surface surface){
        Bundle result=new Bundle();boolean adopted=false;
        try{
            if(surface==null||!surface.isValid())throw new IllegalArgumentException("画面 Surface 不可用");
            for(Window w:windows.values())if(w.windowId.equals(component)){
                cancelActiveTouches(w.displayId());
                if (w.surfaceAttached) {
                    w.display.setSurface(null);
                    w.surfaceAttached = false;
                }
                long[] revealAtNanos = { System.nanoTime() };
                if (stagePresented) {
                    w.display.setSurface(surface);
                    w.surfaceAttached = true;
                }
                Surface old = w.surface;
                w.surface = surface;
                adopted = true;
                old.release();
                if (stagePresented) resumePresentation(w, false, revealAtNanos);
                result.putBoolean("success",true);result.putBoolean("reusedTask",true);result.putInt("displayId",w.display.getDisplay().getDisplayId());
                result.putLong("frameAfterNanos", revealAtNanos[0]);
                result.putInt("bufferEdge",w.area==null?0:w.area.bufferEdge());
                result.putString("detail","已恢复应用画面");System.out.println("REBIND display="+w.display.getDisplay().getDisplayId()+" "+component);return result;
            }
            throw new IllegalStateException("应用窗口已移出");
        }catch(Exception | LinkageError e){result.putString("detail",e.toString());Log.e("WorkbenchLive","Surface rebind failed",e);return result;}
        finally{if(!adopted&&surface!=null)surface.release();}
    }

    Bundle resizeOne(int id,int width,int height,int density,boolean fullscreen){
        Bundle result=new Bundle();result.putBoolean("resumed",false);Window w=windows.get(id);
        try{
            if(w==null||width<320||height<320||width>3200||height>3200||density<100||density>640)throw new IllegalArgumentException("窗口参数无效");
            if (!stagePresented) throw new IllegalStateException("工作台已暂离");
            boolean changed=w.width!=width||w.height!=height||w.density!=density;long[] frameAfter={0};
            LiveWindowActivity.Result resized=LiveWindowActivity.runResumed(
                    new ArrayList<LiveWindowActivity.Window>(windows.values()),new int[]{id},()->new LiveTaskVisibility(),()->{
                        if(changed)frameAfter[0]=fullscreen&&w.area==null&&Build.VERSION.SDK_INT==Build.VERSION_CODES.R
                                ?reattachResizedSurface(w,width,height,density):resizeWindow(w,width,height,density);
                        w.width=width;w.height=height;w.density=density;
                        if(changed)syncWindowStatusBarInset(w,null);
                    });
            for(int display:resized.resumedDisplays())if(display==id)result.putBoolean("resumed",true);
            result.putBoolean("success",resized.success);
            result.putInt("displayId",id);
            if(resized.success&&changed){
                result.putLong("frameAfterNanos",frameAfter[0]);
                schedulePostResizeRecovery(w,id);
            }
            if(!resized.success)result.putString("detail",resized.detail);
        }catch(Exception e){result.putString("detail",e.toString());}return result;
    }
    Bundle reconfigureOne(int id,int width,int height,int density,boolean fullscreen,boolean ignoreSizeRestrictions){
        Window w=windows.get(id);
        if(w==null||width<320||height<320||width>3200||height>3200||density<100||density>640){
            Bundle invalid=new Bundle();invalid.putString("detail","窗口参数无效");return invalid;
        }
        if(!stagePresented){
            Bundle parked=new Bundle();parked.putString("detail","工作台已暂离");return parked;
        }
        boolean targetIgnore=Build.VERSION.SDK_INT>=36&&ignoreSizeRestrictions&&w.area==null;
        if(Build.VERSION.SDK_INT<36||w.area!=null||w.ignoreSizeRestrictions==targetIgnore){
            return resizeOne(id,width,height,density,fullscreen);
        }
        Bundle result=new Bundle();result.putBoolean("resumed",false);
        int[] resultingDisplay={id};
        long[] frameAfter={0};
        try{
            LiveWindowActivity.Result swapped=LiveWindowActivity.runResumed(
                    new ArrayList<LiveWindowActivity.Window>(windows.values()),new int[]{id},()->new LiveTaskVisibility(),()->{
                        ComponentName component=ComponentName.unflattenFromString(w.component);
                        LiveTaskCompat tasks=LiveTaskCompat.connect();
                        List<LiveTaskCompat.Root> currentRoots=tasks.rootsOnDisplay(id);
                        LiveTaskCompat.Root root=currentRoots.size()==1?ownedRoot(w,currentRoots):null;
                        if(component==null||!isHostVisible(tasks)||root==null||root.token==null||w.surface==null||!w.surface.isValid()){
                            if(w.width!=width||w.height!=height||w.density!=density){
                                frameAfter[0]=resizeWindow(w,width,height,density);
                                w.width=width;w.height=height;w.density=density;
                                syncWindowStatusBarInset(w,root);
                            }
                            return;
                        }
                        VirtualDisplay oldDisplay=w.display;
                        Object wm=windowManagerCached();
                        boolean oldTrusted=LiveDisplay.isTrusted(oldDisplay);
                        if(oldTrusted)setDisplayImePolicy(wm,id,2);
                        boolean wasAttached;
                        synchronized(LiveWindowEngine.this){
                            wasAttached=w.surfaceAttached;
                            if(wasAttached){
                                oldDisplay.setSurface(null);
                                w.surfaceAttached=false;
                            }
                        }
                        VirtualDisplay newDisplay=null;
                        boolean committed=false;
                        try{
                            DisplayManager dm=context.getSystemService(DisplayManager.class);
                            newDisplay=LiveDisplay.create(dm,component.getPackageName(),width,height,density,
                                    wasAttached?w.surface:null,virtualDisplayFlagsForDevice(),targetIgnore);
                            if(newDisplay==null)throw new IllegalStateException("系统未创建应用显示器");
                            int newId=newDisplay.getDisplay().getDisplayId();
                            boolean newTrusted=LiveDisplay.isTrusted(newDisplay);
                            if(newTrusted)setDisplayImePolicy(wm,newId,0);
                            LiveTaskTransaction transactions=new LiveTaskTransaction();
                            boolean transitionReveal=LiveCanvasPolicy.needsTaskRevealTransition(
                                    Build.MANUFACTURER,Build.DEVICE,Build.VERSION.SDK_INT);
                            LiveTaskCompat.Root[] migratedRoot={null};
                            TaskRestore.run(new TaskRestore.Backend(){
                                @Override public void hide()throws Exception{
                                    Object tx=transactions.create();
                                    transactions.setHidden(tx,root.token,true);
                                    transactions.apply(tx);
                                }
                                @Override public void move()throws Exception{
                                    tasks.moveRootToDisplay(root,newId);
                                    for(LiveTaskCompat.Root candidate:tasks.rootsOnDisplay(newId)){
                                        if(candidate.id==root.id&&candidate.userId==w.user&&root.token.equals(candidate.token)){
                                            migratedRoot[0]=candidate;
                                            break;
                                        }
                                    }
                                    if(migratedRoot[0]==null)throw new IllegalStateException("显示器迁移后未找到目标任务");
                                }
                                @Override public void show()throws Exception{
                                    transactions.show(root.token,transitionReveal);
                                }
                            });
                            synchronized(LiveWindowEngine.this){
                                windows.remove(id);
                                w.display=newDisplay;
                                w.surfaceAttached=wasAttached;
                                w.width=width;w.height=height;w.density=density;
                                w.ignoreSizeRestrictions=targetIgnore&&newTrusted;
                                rememberTask(w,migratedRoot[0]);
                                windows.put(newId,w);
                                focusedDisplay=-1;
                                if(power!=null)power.forget(id);
                            }
                            committed=true;
                            resultingDisplay[0]=newId;
                            frameAfter[0]=System.nanoTime();
                            oldDisplay.release();
                            syncWindowStatusBarInset(w,migratedRoot[0]);
                            Log.i("WorkbenchLive","RECONFIGURE_DISPLAY old="+id+" new="+newId+" ignoreRestrictions="+w.ignoreSizeRestrictions);
                        }finally{
                            if(!committed){
                                if(newDisplay!=null){
                                    try{newDisplay.setSurface(null);}catch(Exception ignored){}
                                    try{newDisplay.release();}catch(Exception ignored){}
                                }
                                synchronized(LiveWindowEngine.this){
                                    if(wasAttached&&!w.surfaceAttached&&w.surface.isValid()){
                                        oldDisplay.setSurface(w.surface);
                                        w.surfaceAttached=true;
                                    }
                                }
                                if(oldTrusted)setDisplayImePolicy(wm,id,0);
                            }
                        }
                    });
            for(int display:swapped.resumedDisplays())if(display==id)result.putBoolean("resumed",true);
            result.putBoolean("success",swapped.success);
            result.putInt("displayId",resultingDisplay[0]);
            if(swapped.success&&frameAfter[0]>0){
                result.putLong("frameAfterNanos",frameAfter[0]);
                schedulePostResizeRecovery(w,resultingDisplay[0]);
            }
            if(!swapped.success)result.putString("detail",swapped.detail);
        }catch(Exception e){result.putString("detail",e.toString());}
        return result;
    }
    Bundle resize(int width,int height,int density){
        Bundle result=new Bundle();result.putIntArray("resumedDisplays",new int[0]);List<Window> changed=new ArrayList<>();
        try{
            if(width<320||height<320||width>3200||height>3200||density<100||density>640)throw new IllegalArgumentException("画布尺寸无效");
            if (!stagePresented) throw new IllegalStateException("工作台已暂离");
            List<Window> targets=new ArrayList<>(windows.values());int[] displays=new int[targets.size()];
            for(int i=0;i<displays.length;i++)displays[i]=targets.get(i).displayId();
            LiveWindowActivity.Result resized=LiveWindowActivity.runResumed(
                    new ArrayList<LiveWindowActivity.Window>(targets),displays,()->new LiveTaskVisibility(),()->{
                        try{
                            for(Window w:targets){resizeWindow(w,width,height,density);changed.add(w);}
                            for(Window w:changed){w.width=width;w.height=height;w.density=density;syncWindowStatusBarInset(w,null);}
                        }catch(Exception error){
                            for(Window w:changed)try{resizeWindow(w,w.width,w.height,w.density);}catch(Exception rollback){Log.e("WorkbenchLive","Resize rollback failed",rollback);}
                            throw error;
                        }
                    });
            result.putBoolean("success",resized.success);result.putIntArray("resumedDisplays",resized.resumedDisplays());
            if(!resized.success){result.putString("detail",resized.detail);Log.e("WorkbenchLive","Resize failed: "+resized.detail);}
            else {
                System.out.println("RESIZE windows="+changed.size()+" "+width+"x"+height+" density="+density);
                for(Window w:changed)schedulePostResizeRecovery(w,w.displayId());
            }
        }catch(Exception e){
            result.putString("detail",e.toString());Log.e("WorkbenchLive","Resize failed",e);
        }
        return result;
    }
    private boolean hasVisibleTaskOnDisplay(LiveTaskCompat tasks, int displayId) throws Exception {
        for (LiveTaskCompat.Root task : tasks.rootsOnDisplay(displayId)) {
            if (task.displayId == displayId && task.visible && task.topActivity != null) return true;
        }
        return false;
    }
    private void cancelPostResizeRecovery(Window window) {
        if (window == null || window.recoveryChecks == null) return;
        for (java.util.concurrent.ScheduledFuture<?> check : window.recoveryChecks) {
            if (check != null) check.cancel(false);
        }
        window.recoveryChecks = null;
    }
    private void schedulePostResizeRecovery(Window window, int displayId) {
        final int epoch;
        final String expectedWindowId;
        synchronized (this) {
            if (windows.get(displayId) != window) return;
            cancelPostResizeRecovery(window);
            epoch = window.recovery.onResizeCompleted(true);
            expectedWindowId = window.windowId;
            if (epoch <= 0 || expectedWindowId == null) return;
            java.util.concurrent.ScheduledFuture<?>[] scheduled =
                    new java.util.concurrent.ScheduledFuture<?>[EmptyDisplayRecovery.POST_RESIZE_CHECK_DELAYS_MS.length];
            for (int i = 0; i < EmptyDisplayRecovery.POST_RESIZE_CHECK_DELAYS_MS.length; i++) {
                scheduled[i] = recoveryScheduler.schedule(
                        () -> checkAndRecoverAfterResize(displayId, window, expectedWindowId, epoch),
                        EmptyDisplayRecovery.POST_RESIZE_CHECK_DELAYS_MS[i],
                        java.util.concurrent.TimeUnit.MILLISECONDS);
            }
            window.recoveryChecks = scheduled;
        }
    }
    private void checkAndRecoverAfterResize(int displayId, Window window, String expectedWindowId, int expectedEpoch) {
        synchronized (this) {
            if (!stagePresented || windows.get(displayId) != window || !window.active
                    || !expectedWindowId.equals(window.windowId)
                    || !window.recovery.canCheckResize(expectedEpoch)) {
                return;
            }
        }
        try {
            LiveTaskCompat tasks = LiveTaskCompat.connect();
            if (!isHostVisible(tasks) || hasVisibleTaskOnDisplay(tasks, displayId)) return;
        } catch (Exception | LinkageError error) {
            Log.w("WorkbenchLive", "Empty-display check failed display=" + displayId, error);
            return;
        }
        final int restoreFocusDisplay;
        synchronized (this) {
            if (!stagePresented || windows.get(displayId) != window || !window.active
                    || !expectedWindowId.equals(window.windowId)
                    || !window.recovery.tryBeginResizeRecovery(expectedEpoch, SystemClock.uptimeMillis())) {
                return;
            }
            restoreFocusDisplay = focusedDisplay >= 0 ? focusedDisplay : -1;
        }
        recoverEmptyDisplay(displayId, window, expectedWindowId, restoreFocusDisplay, "RESIZE_EMPTY_RESTORE");
    }
    private void recoverEmptyDisplay(int displayId, Window window, String expectedWindowId,
                                     int restoreFocusDisplay, String tag) {
        long identity = android.os.Binder.clearCallingIdentity();
        try {
            ComponentName component;
            int user;
            boolean additional;
            synchronized (this) {
                if (!stagePresented || windows.get(displayId) != window || !window.active
                        || !expectedWindowId.equals(window.windowId)) {
                    return;
                }
                component = ComponentName.unflattenFromString(window.component);
                user = window.user;
                additional = new cn.paperfly.workbench.model.AppTarget(
                        window.windowId, window.component, window.user).additionalInstance();
            }
            if (component == null) return;
            LiveTaskCompat tasks = LiveTaskCompat.connect();
            if (!isHostVisible(tasks) || hasVisibleTaskOnDisplay(tasks, displayId)) return;
            ActivityInfo info = user == ownerUser
                    ? AppLaunchEntries.find(context.getPackageManager(), component)
                    : new CloneApplications(context, ownerUser).find(component, user);
            if (info == null) return;
            WorkbenchService.CommandResult restored = launchOnDisplay(
                    AppLaunchEntries.component(info), user, displayId, additional);
            Log.i("WorkbenchLive", tag + " display=" + displayId + " pkg=" + component.getPackageName()
                    + " ok=" + restored.ok());
            if (!restored.ok()) return;
            List<LiveTaskCompat.Root> afterRoots = tasks.rootsOnDisplay(displayId);
            LiveTaskCompat.Root recoveredTask = null;
            synchronized (this) {
                if (windows.get(displayId) != window || !expectedWindowId.equals(window.windowId)) return;
                for (LiveTaskCompat.Root task : afterRoots) {
                    if (task.displayId == displayId && task.userId == user && task.baseActivity != null
                            && component.getPackageName().equals(task.baseActivity.getPackageName())) {
                        if (window.area != null) window.area.attach(task.token);
                        rememberTask(window, task);
                        recoveredTask = task;
                        if (window.active && LiveFocusPolicy.restoreTaskFocusability(
                                Build.MANUFACTURER, Build.DEVICE, Build.VERSION.SDK_INT)) {
                            recentTasks.restoreFocusability(task.token);
                        }
                    }
                }
            }
            if (recoveredTask != null) {
                syncWindowStatusBarInset(window, recoveredTask);
            }
            if (restoreFocusDisplay >= 0) {
                boolean shouldFocus;
                synchronized (this) {
                    shouldFocus = stagePresented && (restoreFocusDisplay == 0
                            || (windows.containsKey(restoreFocusDisplay) && windows.get(restoreFocusDisplay).active));
                }
                if (shouldFocus) focus(restoreFocusDisplay);
            }
        } catch (Exception | LinkageError error) {
            Log.w("WorkbenchLive", tag + " failed display=" + displayId, error);
        } finally {
            synchronized (this) {
                window.recovery.finishRecovery();
            }
            android.os.Binder.restoreCallingIdentity(identity);
        }
    }
    private long resizeWindow(Window window,int width,int height,int density)throws Exception{
        if(window.area!=null)return window.area.resize(width,height,density);
        int id=window.displayId();
        boolean refreshHiddenLocalIme=(window.width!=width||window.height!=height)
                &&LiveDisplay.isTrusted(window.display);
        Object wm=refreshHiddenLocalIme?windowManagerCached():null;
        if(wm!=null&&Boolean.TRUE.equals(LiveActivityLayout.readImeVisibility(wm,id))){
            wm=null;
        }
        // Hidden OEM SoftInputWindows skip ViewRoot traversal while GONE, retaining stale
        // mWinFrame / mSourceFrame across display resizes and breaking bottom IME insets or
        // clipping keys. Cycling local IME policy while hidden drops the stale IME WindowToken
        // so the next show binds to the updated DisplayFrames.
        if(wm!=null)setDisplayImePolicy(wm,id,2);
        try{
            // Ordinary displays have no synchronized WM transaction. Frames queued before the
            // resize call completes can still contain the previous display geometry.
            window.display.resize(width,height,density);
            return System.nanoTime();
        }finally{
            if(wm!=null){
                setDisplayImePolicy(wm,id,0);
                synchronized(this){
                    if(focusedDisplay==id)focusedDisplay=-1;
                }
            }
        }
    }
    private long reattachResizedSurface(Window window,int width,int height,int density)throws Exception{
        // Android 11 can keep the previous compositor projection after resizing in place.
        // Give its detached state a display traversal before reattaching the same producer.
        if (!window.surfaceAttached) return resizeWindow(window,width,height,density);
        window.display.setSurface(null);
        try{
            android.os.SystemClock.sleep(50);
            window.display.resize(width,height,density);
            return System.nanoTime();
        }finally{window.display.setSurface(window.surface);}
    }
    synchronized String close() {
        cancelAppLockWatch();
        long identity=android.os.Binder.clearCallingIdentity();
        try {
            restoreBeforeHandoff(new ArrayList<>(windows.values()));
            // Releasing a populated display brings its apps in front of Home. First hand our
            // tasks back while hidden, then reveal them behind the current physical foreground.
            Map<Integer,Integer> owned=new java.util.HashMap<>();
            java.util.Set<Object> inputTokens=new java.util.HashSet<>();
            for(Map.Entry<Integer,Window> entry:windows.entrySet()){
                owned.put(entry.getKey(),entry.getValue().user);
                inputTokens.addAll(entry.getValue().inputTokens);
            }
            if(!owned.isEmpty())try{LiveTaskHandoff.returnBehind(owned,inputTokens);}
            catch(Exception|LinkageError error){Log.w("WorkbenchLive","Background handoff unavailable; returning displays normally",error);}
            for (int id : new ArrayList<>(windows.keySet())) {
                try { remove(id,false); } catch (Exception e) { Log.e("WorkbenchLive","Release failed",e); }
            }
            host=-1;
            focusedDisplay = -1;
            stagePresented = true;
            touchTracker.clearAll();
            orientationWatcher.unregister();
            return "工作台已退出";
        } finally { android.os.Binder.restoreCallingIdentity(identity); }
    }

    private static String windowPackageName(Window window) {
        if (window == null || window.component == null) return null;
        ComponentName parsed = ComponentName.unflattenFromString(window.component);
        return parsed == null ? null : parsed.getPackageName();
    }

    private static boolean needsWindowStatusBarInset(Window window) {
        return LiveCanvasPolicy.needsSyntheticStatusBarInset(
                Build.MANUFACTURER, Build.VERSION.SDK_INT, windowPackageName(window));
    }

    private static boolean prefersPortraitStatusBarInset(Window window) {
        return LiveCanvasPolicy.prefersPortraitStatusBarInset(
                Build.MANUFACTURER, Build.VERSION.SDK_INT, windowPackageName(window));
    }

    @SuppressLint({"DiscouragedApi", "InternalInsetResource"})
    private int resolveSystemStatusBarTopInset(int displayWidth, int displayHeight, int displayDensity, boolean preferPortrait) {
        if (displayHeight <= 0) return 0;
        int currentPx = 0;
        int portraitPx = 0;
        try {
            android.content.res.Resources baseRes = context != null ? context.getResources() : null;
            if (baseRes == null) baseRes = android.content.res.Resources.getSystem();
            if (baseRes != null) {
                if (context != null && baseRes.getConfiguration() != null) {
                    android.content.res.Configuration windowConfig =
                            new android.content.res.Configuration(baseRes.getConfiguration());
                    if (displayDensity > 0) {
                        windowConfig.densityDpi = displayDensity;
                    }
                    int effectiveDpi = windowConfig.densityDpi > 0 ? windowConfig.densityDpi : 160;
                    if (displayWidth > 0 && displayHeight > 0) {
                        windowConfig.orientation = displayWidth > displayHeight
                                ? android.content.res.Configuration.ORIENTATION_LANDSCAPE
                                : android.content.res.Configuration.ORIENTATION_PORTRAIT;
                        int wDp = Math.max(1, Math.round(displayWidth * 160f / effectiveDpi));
                        int hDp = Math.max(1, Math.round(displayHeight * 160f / effectiveDpi));
                        windowConfig.screenWidthDp = wDp;
                        windowConfig.screenHeightDp = hDp;
                        windowConfig.smallestScreenWidthDp = Math.min(wDp, hDp);
                    }
                    Context windowContext = context.createConfigurationContext(windowConfig);
                    android.content.res.Resources windowRes =
                            windowContext != null ? windowContext.getResources() : null;
                    if (windowRes != null) {
                        int id = windowRes.getIdentifier("status_bar_height", "dimen", "android");
                        if (id > 0) currentPx = windowRes.getDimensionPixelSize(id);
                    }
                    if (preferPortrait || currentPx <= 0) {
                        android.content.res.Configuration portraitConfig =
                                new android.content.res.Configuration(windowConfig);
                        portraitConfig.orientation = android.content.res.Configuration.ORIENTATION_PORTRAIT;
                        if (portraitConfig.screenWidthDp > 0 && portraitConfig.screenHeightDp > 0
                                && portraitConfig.screenWidthDp > portraitConfig.screenHeightDp) {
                            int minDp = portraitConfig.screenHeightDp;
                            portraitConfig.screenHeightDp = portraitConfig.screenWidthDp;
                            portraitConfig.screenWidthDp = minDp;
                        }
                        Context portraitContext = context.createConfigurationContext(portraitConfig);
                        android.content.res.Resources portraitRes =
                                portraitContext != null ? portraitContext.getResources() : null;
                        if (portraitRes != null) {
                            int portraitId = portraitRes.getIdentifier("status_bar_height", "dimen", "android");
                            if (portraitId > 0) portraitPx = portraitRes.getDimensionPixelSize(portraitId);
                        }
                    }
                }
                if (currentPx <= 0) {
                    int currentId = baseRes.getIdentifier("status_bar_height", "dimen", "android");
                    if (currentId > 0) {
                        currentPx = baseRes.getDimensionPixelSize(currentId);
                    }
                }
                if (portraitPx <= 0) {
                    int directPortraitId = baseRes.getIdentifier("status_bar_height_portrait", "dimen", "android");
                    if (directPortraitId > 0) {
                        portraitPx = baseRes.getDimensionPixelSize(directPortraitId);
                    }
                }
            }
        } catch (RuntimeException | LinkageError error) {
            Log.w("WorkbenchLive", "Unable to query system status_bar_height resources", error);
        }
        int resolved = LiveCanvasPolicy.resolveSyntheticStatusBarTopInset(
                currentPx, portraitPx, displayHeight, preferPortrait);
        if (resolved <= 0) {
            Log.w("WorkbenchLive", "TASK_TOP_INSET_ZERO currentPx=" + currentPx
                    + " portraitPx=" + portraitPx + " displayHeight=" + displayHeight
                    + " displayDensity=" + displayDensity);
        }
        return resolved;
    }

    private void syncWindowStatusBarInset(Window window, LiveTaskCompat.Root verifiedRoot) {
        if (!needsWindowStatusBarInset(window)) return;
        final int displayId;
        final int width;
        final int height;
        final int density;
        try {
            displayId = window.displayId();
            width = window.width;
            height = window.height;
            density = window.density;
        } catch (RuntimeException error) {
            return;
        }
        int topInset = resolveSystemStatusBarTopInset(width, height, density, prefersPortraitStatusBarInset(window));
        if (topInset <= 0 || width <= 0) return;
        try {
            LiveTaskCompat.Root root = verifiedRoot;
            if (root == null || root.token == null || root.displayId != displayId) {
                LiveTaskCompat tasks = LiveTaskCompat.connect();
                root = ownedRoot(window, tasks.rootsOnDisplay(displayId));
                if (root != null) rememberTask(window, root);
            }
            if (root == null || root.token == null) {
                Log.w("WorkbenchLive", "TASK_TOP_INSET_DEFERRED display=" + displayId
                        + " reason=no verified root task on owned display");
                return;
            }
            if (window.matchesAppliedTopInset(root.token, width, topInset)) {
                return;
            }
            Object previousToken = window.appliedInsetToken;
            LiveTaskTransaction transactions = new LiveTaskTransaction();
            int insetType = LiveTaskTransaction.defaultStatusBarsInsetType();
            Object owner = LiveTaskTransaction.sharedInsetsOwner();
            if (previousToken != null && !previousToken.equals(root.token)
                    && LiveTaskTransaction.hasTrackedTopInset(previousToken)) {
                transactions.clearTaskTopInset(
                        previousToken, owner, LiveCanvasPolicy.SYNTHETIC_STATUS_BAR_INSET_INDEX,
                        insetType, displayId, window.taskId);
            }
            if (transactions.applyTaskTopInset(
                    root.token, owner, LiveCanvasPolicy.SYNTHETIC_STATUS_BAR_INSET_INDEX,
                    insetType, width, topInset, displayId, root.id)) {
                window.recordAppliedTopInset(root.token, width, topInset);
            }
        } catch (Exception | LinkageError error) {
            Log.w("WorkbenchLive", "Unable to sync synthetic status-bar inset display=" + displayId, error);
        }
    }

    private static boolean clearWindowStatusBarInset(Window window, int displayId) {
        if (window == null) return true;
        Object appliedToken = window.appliedInsetToken;
        Object targetToken = appliedToken != null
                ? appliedToken
                : (needsWindowStatusBarInset(window) ? window.taskToken : null);
        if (targetToken == null || !LiveTaskTransaction.hasTrackedTopInset(targetToken)) {
            window.consumeAppliedTopInsetToken();
            return true;
        }
        try {
            LiveTaskTransaction transactions = new LiveTaskTransaction();
            boolean cleared = transactions.clearTaskTopInset(
                    targetToken,
                    LiveTaskTransaction.sharedInsetsOwner(),
                    LiveCanvasPolicy.SYNTHETIC_STATUS_BAR_INSET_INDEX,
                    LiveTaskTransaction.defaultStatusBarsInsetType(),
                    displayId,
                    window.taskId);
            if (!cleared) {
                cleared = transactions.clearTaskTopInset(
                        targetToken,
                        LiveTaskTransaction.sharedInsetsOwner(),
                        LiveCanvasPolicy.SYNTHETIC_STATUS_BAR_INSET_INDEX,
                        LiveTaskTransaction.defaultStatusBarsInsetType(),
                        displayId,
                        window.taskId);
            }
            if (cleared) {
                window.consumeAppliedTopInsetToken();
                return true;
            }
            return false;
        } catch (Exception | LinkageError error) {
            Log.w("WorkbenchLive", "Unable to clear synthetic status-bar inset display=" + displayId, error);
            return false;
        }
    }
}
