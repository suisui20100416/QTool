package cc.hicore.qtool.XposedInit;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.os.Message;

import com.github.kyuubiran.ezxhelper.utils.parasitics.ActivityProxyManager;
import com.github.kyuubiran.ezxhelper.utils.parasitics.MyHandler;
import com.github.kyuubiran.ezxhelper.utils.parasitics.MyInstrumentation;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Compatibility guards around EzXHelper 1.0.3's Activity proxy hooks.
 */
final class ActivityProxyCompat {
    private static final String TAG = "[QTool]ActivityProxyCompat";
    private static final AtomicBoolean loggedTransactionError = new AtomicBoolean();
    private static final AtomicBoolean loggedRecordFallback = new AtomicBoolean();
    private static final AtomicBoolean loggedContextFallback = new AtomicBoolean();
    private static volatile Context hostContext;
    private static boolean installed;

    private ActivityProxyCompat() {
    }

    static void prepareContextFallback(Context context) {
        if (context != null) hostContext = context;
    }

    static synchronized boolean install(Context context) {
        if (context == null) return false;
        hostContext = context;
        if (installed) return true;

        try {
            XposedHelpers.findAndHookMethod(MyInstrumentation.class, "getContext", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    applyContextFallback(param, "getContext");
                }
            });
            XposedHelpers.findAndHookMethod(MyInstrumentation.class, "getTargetContext", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    applyContextFallback(param, "getTargetContext");
                }
            });
            XposedHelpers.findAndHookMethod(MyHandler.class, "handleMessage", Message.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Message message = (Message) param.args[0];
                            if (message.what != 159) return;
                            try {
                                restoreProxyIntents(message.obj);
                            } catch (Throwable e) {
                                if (loggedTransactionError.compareAndSet(false, true)) {
                                    XposedBridge.log(TAG + " transaction intent restore failed: "
                                            + e.getClass().getSimpleName());
                                }
                            }
                        }
                    });
            installed = true;
            return true;
        } catch (Throwable e) {
            XposedBridge.log(TAG + " hook install failed: " + e.getClass().getSimpleName());
            return false;
        }
    }

    private static void applyContextFallback(XC_MethodHook.MethodHookParam param, String methodName) {
        if (!param.hasThrowable() && param.getResult() != null) return;
        Context fallback = hostContext;
        if (fallback == null) return;
        param.setResult(fallback);
        if (loggedContextFallback.compareAndSet(false, true)) {
            XposedBridge.log(TAG + " using host context fallback for Instrumentation." + methodName);
        }
    }

    private static void restoreProxyIntents(Object transaction) throws Exception {
        if (transaction == null) return;
        List<?> callbacks = (List<?>) findMethod(transaction.getClass(), "getCallbacks").invoke(transaction);
        if (callbacks == null) return;

        String proxyExtra = ActivityProxyManager.INSTANCE.getACTIVITY_PROXY_INTENT();
        String proxyActivity = ActivityProxyManager.INSTANCE.getHOST_ACTIVITY_PROXY_NAME();
        ClassLoader appClassLoader = hostContext != null
                ? hostContext.getClassLoader() : ActivityProxyManager.INSTANCE.getHOST_CLASS_LOADER();
        for (Object callback : callbacks) {
            if (callback == null || !callback.getClass().getName().contains("LaunchActivityItem")) continue;
            Field intentField = findField(callback.getClass(), "mIntent");
            Object intentValue = intentField.get(callback);
            if (!(intentValue instanceof Intent)) continue;

            Intent intent = (Intent) intentValue;
            if (appClassLoader != null) intent.setExtrasClassLoader(appClassLoader);

            ComponentName component = intent.getComponent();
            if (component == null || !proxyActivity.equals(component.getClassName())) continue;
            if (!intent.hasExtra(proxyExtra)) continue;

            Intent originalIntent = intent.getParcelableExtra(proxyExtra);
            if (originalIntent == null) continue;
            if (appClassLoader != null) originalIntent.setExtrasClassLoader(appClassLoader);
            updateActivityRecord(transaction, originalIntent);
            intentField.set(callback, originalIntent);
        }
    }

    private static void updateActivityRecord(Object transaction, Intent originalIntent) {
        try {
            Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
            Object activityThread = findField(activityThreadClass, "sCurrentActivityThread").get(null);
            if (activityThread == null) return;
            Object token = findMethod(transaction.getClass(), "getActivityToken").invoke(transaction);
            if (!(token instanceof IBinder)) return;

            Object record = null;
            try {
                record = findMethod(activityThreadClass, "getLaunchingActivity", IBinder.class)
                        .invoke(activityThread, token);
            } catch (Throwable e) {
                XposedBridge.log(TAG + " getLaunchingActivity unavailable; using mActivities fallback");
                Object activities = findField(activityThreadClass, "mActivities").get(activityThread);
                if (activities instanceof Map) record = ((Map<?, ?>) activities).get(token);
            }

            if (record != null) {
                findField(record.getClass(), "intent").set(record, originalIntent);
            }
        } catch (Throwable e) {
            if (loggedRecordFallback.compareAndSet(false, true)) {
                XposedBridge.log(TAG + " ActivityClientRecord update skipped: "
                        + e.getClass().getSimpleName());
            }
        }
    }

    private static Field findField(Class<?> owner, String name) throws NoSuchFieldException {
        Class<?> current = owner;
        while (current != null) {
            try {
                Field field = current.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchFieldException(owner.getName() + "." + name);
    }

    private static Method findMethod(Class<?> owner, String name, Class<?>... parameterTypes)
            throws NoSuchMethodException {
        Class<?> current = owner;
        while (current != null) {
            try {
                Method method = current.getDeclaredMethod(name, parameterTypes);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchMethodException(owner.getName() + "." + name);
    }
}
