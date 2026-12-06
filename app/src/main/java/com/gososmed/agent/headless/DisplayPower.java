package com.gososmed.agent.headless;

import java.io.File;
import java.lang.reflect.Method;

/**
 * Hardware display power toggle executed via `app_process` as UID 2000 (shell).
 *
 * Supports:
 * - Android 15+ (API 35+): DisplayManagerGlobal.requestDisplayPower(int, boolean)
 *   and requestDisplayPower(int, int) (holds daemon while LOCK_FILE exists).
 * - Android 14-15 (API 34-35): DisplayControl loaded from /system/framework/services.jar
 *   via ClassLoaderFactory + SurfaceControl.setDisplayPowerMode(IBinder, int).
 * - Android 10-13 (API 29-33): SurfaceControl.getPhysicalDisplayIds/getInternalDisplayToken
 *   + SurfaceControl.setDisplayPowerMode(IBinder, int).
 * - Android 8-9 (API 26-28): SurfaceControl.getBuiltInDisplay(0) + setDisplayPowerMode.
 */
public class DisplayPower {
    private static final String LOCK_FILE = "/data/local/tmp/headless_display.lock";
    private static final int POWER_MODE_OFF = 0;
    private static final int POWER_MODE_NORMAL = 2;

    public static void main(String[] args) {
        try {
            boolean turnOff = args.length > 0 && args[0].equalsIgnoreCase("off");
            if (!turnOff) {
                File lock = new File(LOCK_FILE);
                if (lock.exists()) lock.delete();
                if (tryRequestDisplayPower(true) || trySurfaceControlPower(true)) {
                    System.out.println("SUCCESS: Display turned ON");
                    System.exit(0);
                }
                System.err.println("ERROR: Unable to turn display ON via any backend");
                System.exit(1);
            }

            File lock = new File(LOCK_FILE);
            if (!lock.exists()) {
                lock.createNewFile();
            }

            if (tryRequestDisplayPower(false)) {
                System.out.println("SUCCESS: Display turned OFF via DisplayManagerGlobal (holding daemon)");
                while (lock.exists()) {
                    Thread.sleep(500);
                }
                tryRequestDisplayPower(true);
                System.out.println("SUCCESS: Daemon exiting, restored display power");
                System.exit(0);
            }

            if (trySurfaceControlPower(false)) {
                System.out.println("SUCCESS: Display turned OFF via SurfaceControl");
                System.exit(0);
            }

            if (lock.exists()) lock.delete();
            System.err.println("ERROR: No supported display power API found on this Android build");
            System.exit(1);
        } catch (Throwable t) {
            t.printStackTrace();
            System.exit(1);
        }
    }

    private static boolean tryRequestDisplayPower(boolean on) {
        try {
            Class<?> dmg = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Method getInstance = dmg.getDeclaredMethod("getInstance");
            getInstance.setAccessible(true);
            Object dmgInstance = getInstance.invoke(null);
            if (dmgInstance == null) return false;

            try {
                Method reqBool = dmg.getMethod("requestDisplayPower", int.class, boolean.class);
                reqBool.setAccessible(true);
                Object res = reqBool.invoke(dmgInstance, 0, on);
                return !(res instanceof Boolean) || (Boolean) res;
            } catch (NoSuchMethodException ignored) {
            }

            try {
                Method reqInt = dmg.getMethod("requestDisplayPower", int.class, int.class);
                reqInt.setAccessible(true);
                Object res = reqInt.invoke(dmgInstance, 0, on ? POWER_MODE_NORMAL : POWER_MODE_OFF);
                return !(res instanceof Boolean) || (Boolean) res;
            } catch (NoSuchMethodException ignored) {
            }

            return false;
        } catch (Throwable t) {
            System.err.println("DisplayManagerGlobal.requestDisplayPower failed: " + t);
            return false;
        }
    }

    private static boolean trySurfaceControlPower(boolean on) {
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            Class<?> iBinderClass = Class.forName("android.os.IBinder");
            Object token = resolveDisplayToken(sc);
            if (token == null) {
                System.err.println("SurfaceControl: unable to resolve physical/internal display token");
                return false;
            }
            Method setMode = sc.getMethod("setDisplayPowerMode", iBinderClass, int.class);
            setMode.setAccessible(true);
            setMode.invoke(null, token, on ? POWER_MODE_NORMAL : POWER_MODE_OFF);
            return true;
        } catch (Throwable t) {
            System.err.println("SurfaceControl.setDisplayPowerMode failed: " + t);
            return false;
        }
    }

    private static Object resolveDisplayToken(Class<?> sc) {
        // 1. Android 14-15: com.android.server.display.DisplayControl inside /system/framework/services.jar
        Object token = tryDisplayControlFromServicesJar();
        if (token != null) return token;

        // 2. Android 10-13: SurfaceControl.getPhysicalDisplayIds / getPhysicalDisplayToken
        token = tryPhysicalDisplayToken(sc);
        if (token != null) return token;

        // 3. Android 10-13 fallback: SurfaceControl.getInternalDisplayToken()
        try {
            Method m = sc.getMethod("getInternalDisplayToken");
            m.setAccessible(true);
            Object t = m.invoke(null);
            if (t != null) return t;
        } catch (Throwable ignored) {
        }

        // 4. Android 8-9: SurfaceControl.getBuiltInDisplay(0)
        try {
            Method m = sc.getMethod("getBuiltInDisplay", int.class);
            m.setAccessible(true);
            Object t = m.invoke(null, 0);
            if (t != null) return t;
        } catch (Throwable ignored) {
        }

        return null;
    }

    // Executed solely under app_process (UID 2000 shell) from assets/display_power.jar, never inside the app process.
    @android.annotation.SuppressLint("BlockedPrivateApi")
    private static Object tryDisplayControlFromServicesJar() {
        try {
            Class<?> cf = Class.forName("com.android.internal.os.ClassLoaderFactory");
            Method create = cf.getDeclaredMethod(
                "createClassLoader",
                String.class,
                String.class,
                String.class,
                ClassLoader.class,
                int.class,
                boolean.class,
                String.class
            );
            create.setAccessible(true);
            ClassLoader cl = (ClassLoader) create.invoke(
                null,
                "/system/framework/services.jar",
                null,
                null,
                ClassLoader.getSystemClassLoader(),
                0,
                true,
                null
            );
            Class<?> dc = cl.loadClass("com.android.server.display.DisplayControl");
            try {
                Method load = Runtime.class.getDeclaredMethod("loadLibrary0", Class.class, String.class);
                load.setAccessible(true);
                load.invoke(Runtime.getRuntime(), dc, "android_servers");
            } catch (Throwable ignored) {
                try {
                    System.loadLibrary("android_servers");
                } catch (Throwable ignored2) {
                }
            }
            return tryPhysicalDisplayToken(dc);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object tryPhysicalDisplayToken(Class<?> cls) {
        try {
            Method getIds = cls.getMethod("getPhysicalDisplayIds");
            getIds.setAccessible(true);
            long[] ids = (long[]) getIds.invoke(null);
            if (ids != null && ids.length > 0) {
                Method getToken = cls.getMethod("getPhysicalDisplayToken", long.class);
                getToken.setAccessible(true);
                return getToken.invoke(null, ids[0]);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
