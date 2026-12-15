package top.nephari.shell;

import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.util.Log;

import top.nephari.priv.adb.BinderContainer;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.SecureRandom;

/**
 * adb 档 · shell 侧 runner（uid 2000 / u:r:shell:s0）  v0.1（2026-09-26 作者）
 *
 * 跑法（电脑 adb 一次；**不需要 native .so 启动器**，app_process 直接敲即可）：
 *   adb push nephari-shell.dex /data/local/tmp/
 *   adb shell chmod 400 /data/local/tmp/nephari-shell.dex     # Android 14+ 硬要求
 *   adb shell CLASSPATH=/data/local/tmp/nephari-shell.dex \
 *       app_process /system/bin --nice-name=nephari_shell top.nephari.shell.ShellMain
 *
 * 通道（照 Shizuku）：拿 App 的锚点 provider → provider.call("register", BinderContainer(本进程 binder))
 *   ⇒ App 侧真收到 shell 的 binder ⇒ App ←→ shell 双向活着。
 *
 * 红线：不 exec 任意命令（能力固定两个）· 不开端口 · 不补 sepolicy。
 */
public class ShellMain {

    static final String TAG = "NephariAdb";
    static final String AUTHORITY = "top.nephari.shell";
    static final String IFACE = "top.nephari.shell.binder";
    static final int TX_CALL = 1;

    static final String OP_ID = "cap.id";
    static final String OP_PKGLIST = "cap.pm.list_third_party";
    // ★ r168：通用执行 —— **就是 shell uid 2000**（与 su 档同一条链，只是助手身份不同）
    static final String OP_SHELL = "cap.shell";
    static final String OP_ADMIN = "admin.selftest";

    static volatile String token = "";
    static volatile int allowedAppUid = -1;
    static volatile int appMainPid = -1;

    // ★ 2026-09-26（本轮）：「常驻 + App 重启后认领」
    static volatile LocalBinder lb;
    static volatile Object icp;
    static volatile long lastRegAt = 0;
    static volatile int registerCount = 0;
    static volatile boolean needRereg = true;
    static volatile IBinder appWatcher = null;
    static volatile IBinder.DeathRecipient watcherRecipient = null;
    /** 心跳周期（linkToDeath 未 armed 时的兜底） */
    static final int HEARTBEAT_MS = 15000;

    public static void main(String[] args) {
        try {
            Looper.prepareMainLooper();

            String ctx = readFile("/proc/self/attr/current");
            log("=== nephari adb-shell 起来 ===");
            log("uid  = " + Process.myUid());
            log("pid  = " + Process.myPid());
            log("attr = " + ctx);
            log("id   = " + runFixed("id"));

            token = randomHex(16);
            lb = new LocalBinder();

            // ★ 首次认领（App 在就成；不在就交给认领循环，等 App 出现）
            if (registerOnce()) adminSelfTest();
            else log("首次认领没成（App 还没起来？）⇒ 认领循环会替它接着试");

            // ★ 常驻：App 死了/重启了 ⇒ 重新把 binder 递进去（不重新点火）
            startReregisterLoop();

            log("SHELL-READY 助手常驻（Looper.loop）；App 重启/被杀后由 linkToDeath+心跳自动重新认领");
            Looper.loop();
        } catch (Throwable t) {
            log("FATAL " + t);
            t.printStackTrace();
        }
    }

    // ---------------- 认领 / 常驻（★ 本轮新增） ----------------

    /**
     * 认领一次：把本进程 binder 递进 App。App 重启后由本方法**重新拿 binder**（而不是重新点火）。
     * @return true = 这次认领成功（App 收到并回了回执）
     */
    static boolean registerOnce() {
        try {
            Object p = getProvider(AUTHORITY, myUserId());
            if (p == null) { log("认领：拿不到锚点 provider（App 还没起来？稍后重试）"); return false; }
            icp = p;
            Bundle ex = new Bundle();
            ex.putParcelable("binder", new BinderContainer(lb));
            ex.putString("token", token);
            ex.putInt("shellUid", Process.myUid());
            ex.putInt("shellPid", Process.myPid());
            ex.putString("shellCtx", readFile("/proc/self/attr/current"));
            Bundle reply = callProvider(p, "register", null, ex);
            if (reply == null) { log("认领：register 无回执"); return false; }
            allowedAppUid = reply.getInt("appUid", -1);
            appMainPid = reply.getInt("appPid", -1);
            lastRegAt = System.currentTimeMillis();
            registerCount++;
            needRereg = false;
            log("认领#" + registerCount + " 回执：appUid=" + allowedAppUid + " appPid=" + appMainPid
                    + " msg=" + reply.getString("msg"));
            armAppWatcher(reply);
            return true;
        } catch (Throwable t) {
            log("认领异常：" + t);
            return false;
        }
    }

    /** 拿 App 回赠的「存活锚点」binder 挂 linkToDeath ⇒ App 进程一死就重新认领（且旧锚点要摘） */
    static void armAppWatcher(Bundle reply) {
        try {
            reply.setClassLoader(BinderContainer.class.getClassLoader());
            Object o = reply.getParcelable("watcher");
            if (!(o instanceof BinderContainer)) { log("armAppWatcher：回执无 watcher（旧版 App？）"); return; }
            IBinder w = ((BinderContainer) o).binder;
            if (w == null) return;
            if (w == appWatcher && watcherRecipient != null) return;   // 同一个锚点，已 armed
            if (appWatcher != null && watcherRecipient != null) {
                try { appWatcher.unlinkToDeath(watcherRecipient, 0); } catch (Throwable ignored) {}
            }
            appWatcher = w;
            IBinder.DeathRecipient dr = new IBinder.DeathRecipient() {
                @Override public void binderDied() {
                    log("⚑ App 进程死了（linkToDeath）⇒ 立刻重新认领");
                    needRereg = true;
                }
            };
            w.linkToDeath(dr, 0);
            watcherRecipient = dr;
            log("已挂 App 存活锚点：linkToDeath armed");
        } catch (Throwable t) {
            log("armAppWatcher 失败：" + t);
        }
    }

    /** 常驻循环：App 死了 ⇒ 立刻改派；否则每 HEARTBEAT_MS 心跳一次（兜底） */
    static void startReregisterLoop() {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (true) {
                    try {
                        Thread.sleep(3000);
                        if (needRereg) {
                            registerOnce();              // 成功时内部会把 needRereg 置 false
                        } else if (System.currentTimeMillis() - lastRegAt > HEARTBEAT_MS) {
                            registerOnce();              // 心跳（防 linkToDeath 没 armed 的场合）
                        }
                    } catch (InterruptedException ie) {
                        return;
                    } catch (Throwable e) {
                        log("认领循环异常：" + e);
                    }
                }
            }
        });
        t.setDaemon(true);
        t.setName("nephari-reregister");
        t.start();
    }

    /** 闸④ 自测：shell（uid 2000 ≠ App）调 admin.* ⇒ 应被 provider 拒 */
    static void adminSelfTest() {
        try {
            Bundle r4 = callProvider(icp, OP_ADMIN, null, new Bundle());
            log("闸④ 自测（shell→provider admin.selftest）⇒ "
                    + (r4 == null ? "null" : ("code=" + r4.getInt("code", -1) + " msg=" + r4.getString("msg"))));
        } catch (Throwable t) {
            log("闸④ 自测异常：" + t);
        }
    }

    // ---------------- 能力分派（白名单外一律拒 —— 闸②） ----------------
    static String runOp(String op, String arg) {
        if (OP_ID.equals(op)) {
            return "uid=" + Process.myUid() + " context=" + readFile("/proc/self/attr/current").trim();
        }
        if (OP_PKGLIST.equals(op)) {
            String out = runFixed("pm list packages -3");
            int n = 0;
            for (String line : out.split("\n")) if (line.startsWith("package:")) n++;
            return "count=" + n + " :: " + out.replace("\n", " | ");
        }
        if (OP_SHELL.equals(op)) {                                    // ★ r168
            if (arg == null || arg.trim().isEmpty()) return "err: empty cmd";
            String out = runFixed(arg);
            return "uid=" + Process.myUid()
                    + " context=" + readFile("/proc/self/attr/current").trim()
                    + " :: " + out.replace("\n", " | ");
        }
        return null;
    }

    // ---------------- 本地 binder（App → shell 的反向调用） ----------------
    static class LocalBinder extends Binder {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code != TX_CALL) return false;
            int uid = Binder.getCallingUid();
            int pid = Binder.getCallingPid();
            data.enforceInterface(IFACE);
            String tok = data.readString();
            String op = data.readString();
            String opArg = data.readString();        // ★ r168：与 ShellBinderHub 的写入顺序一致

            Bundle out = new Bundle();
            if (allowedAppUid >= 0 && uid != allowedAppUid) {          // 闸①（shell 侧复核）
                reject(out, "gate1_uid", "caller uid=" + uid + " expected=" + allowedAppUid);
            } else if (!token.equals(tok)) {                            // 闸③
                reject(out, "gate3_token", "token mismatch");
            } else if (op == null || !(OP_ID.equals(op) || OP_PKGLIST.equals(op) || OP_SHELL.equals(op))) {  // 闸②
                reject(out, "gate2_cap", "cap not allowed: " + op);
            } else if (op.startsWith("admin.") && pid != appMainPid) {  // 闸④
                reject(out, "gate4_admin", "admin only from app main process（pid=" + pid + "）");
            } else {
                String d = runOp(op, opArg);
                out.putBoolean("ok", true);
                out.putInt("code", 200);
                out.putString("msg", "ok");
                out.putString("data", d);
                log("能力放行 " + op + " → " + (d == null ? "null" : d.substring(0, Math.min(120, d.length()))));
            }
            reply.writeNoException();
            reply.writeBundle(out);
            return true;
        }
    }

    static void reject(Bundle out, String code, String msg) {
        out.putBoolean("ok", false);
        out.putInt("code", 403);
        out.putString("msg", code + ": " + msg);
        log("闸被拒 " + code + " : " + msg);
    }

    // ---------------- 反射取锚点 provider ----------------
    static int myUserId() {
        int uid = Process.myUid();
        return uid / 100000;
    }

    static Object getProvider(String authority, int userId) {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method getService = sm.getMethod("getService", String.class);
            IBinder act = (IBinder) getService.invoke(null, "activity");
            if (act == null) { log("activity 服务 = null"); return null; }
            Class<?> stub = Class.forName("android.app.IActivityManager$Stub");
            Object iam = stub.getMethod("asInterface", IBinder.class).invoke(null, act);

            Object holder = null;
            Method m = findMethod(iam.getClass(), "getContentProviderExternal", 4);
            if (m != null) {
                holder = m.invoke(iam, authority, userId, null, "nephari");
            } else {
                m = findMethod(iam.getClass(), "getContentProviderExternal", 3);
                if (m == null) { log("找不到 getContentProviderExternal"); return null; }
                holder = m.invoke(iam, authority, userId, null);
            }
            if (holder == null) { log("ContentProviderHolder = null（provider 没声明/没导出？）"); return null; }
            Field f = holder.getClass().getField("provider");
            return f.get(holder);
        } catch (Throwable t) {
            log("getProvider 异常：" + t);
            return null;
        }
    }

    static Bundle callProvider(Object icp, String method, String arg, Bundle extras) {
        try {
            Method m = findCallMethod(icp.getClass());
            if (m == null) m = findCallMethodByName();
            if (m == null) { log("找不到 IContentProvider.call 签名"); return null; }
            m.setAccessible(true);
            if (!dumped) { dumped = true; log("call 签名 = " + sig(m)); }
            return (Bundle) m.invoke(icp, buildCallArgs(m, method, arg, extras));
        } catch (Throwable t) {
            log("callProvider 异常：" + t + (t.getCause() != null ? " / cause=" + t.getCause() : ""));
            return null;
        }
    }
    static volatile boolean dumped = false;

    static String sig(Method m) {
        StringBuilder sb = new StringBuilder(m.getName()).append('(');
        for (Class<?> c : m.getParameterTypes()) sb.append(c.getSimpleName()).append(',');
        return sb.append(')').toString();
    }

    /**
     * 按签名拼参数（Android 版本间 call() 的前几个参数在变）：
     *   末尾固定  extras, arg, method, authority
     *   更前面的（0..n-5）是 callingPkg / attributionTag(String) 或 AttributionSource
     */
    static Object[] buildCallArgs(Method m, String method, String arg, Bundle extras) {
        Class<?>[] p = m.getParameterTypes();
        int n = p.length;
        Object[] a = new Object[n];
        a[n - 1] = extras;
        a[n - 2] = arg;
        a[n - 3] = method;
        a[n - 4] = AUTHORITY;
        for (int i = 0; i <= n - 5; i++) {
            if ("android.content.AttributionSource".equals(p[i].getName())) {
                a[i] = makeAttributionSource();
            } else {
                a[i] = "top.nephari";
            }
        }
        return a;
    }

    /** AttributionSource（Android 12+ 的 call() 第一个参数换成它了） */
    static Object makeAttributionSource() {
        try {
            Class<?> b = Class.forName("android.content.AttributionSource$Builder");
            Object builder = b.getConstructor(int.class).newInstance(Process.myUid());
            try { b.getMethod("setPackageName", String.class).invoke(builder, "com.android.shell"); } catch (Throwable ignored) {}
            try { b.getMethod("setAttributionTag", String.class).invoke(builder, (Object) null); } catch (Throwable ignored) {}
            return b.getMethod("build").invoke(builder);
        } catch (Throwable t) {
            log("makeAttributionSource 失败：" + t);
            return null;
        }
    }

    static Method findCallMethod(Class<?> c) {
        for (Method m : c.getMethods()) {
            if (!"call".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            if ((p.length == 5 || p.length == 6) && p[p.length - 1] == Bundle.class) return m;
        }
        return null;
    }

    static Method findCallMethodByName() {
        try {
            return findCallMethod(Class.forName("android.content.IContentProvider"));
        } catch (Throwable t) {
            return null;
        }
    }

    static Method findMethod(Class<?> c, String name, int n) {
        for (Method m : c.getMethods()) {
            if (m.getName().equals(name) && m.getParameterTypes().length == n) return m;
        }
        return null;
    }

    // ---------------- 小工具 ----------------
    static String readFile(String path) {
        try {
            StringBuilder sb = new StringBuilder();
            BufferedReader r = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(path)));
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            return sb.toString().replace("\u0000", "");
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    static String runFixed(String cmd) {
        try {
            java.lang.Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", cmd});
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            p.waitFor();
            return sb.toString().trim();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    static void log(String s) {
        System.out.println("[adb-shell] " + s);
        try { Log.i(TAG, "shell| " + s); } catch (Throwable ignored) {}
    }
}
