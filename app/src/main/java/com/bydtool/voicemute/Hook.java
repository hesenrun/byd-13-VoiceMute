package com.bydtool.voicemute;

import android.content.Context;
import android.content.res.Resources;
import android.os.Handler;
import android.os.Message;

import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

/**
 * Silences exactly one spoken reminder from {@code com.android.voicereminder}:
 * “请勿在行驶中切换挡位” (do not shift gears while driving). Every other
 * reminder — seat belt, door open, service, tyre pressure — keeps working.
 *
 * <p>Observed call chain (head unit build 13.1.22.2601230.1, DiLink 4.0):
 *
 * <pre>
 *   Message what=0x196
 *     -&gt; play(resId=0x7f03000c, "请勿在行驶中切换挡位")
 *     -&gt; Message what=0x403 arg1=0x7f03000c
 *     -&gt; do_play(resId=0x7f03000c)
 *     -&gt; synth("请勿在行驶中切换挡位", "XiaoKun_")     // 云知声 TTS
 *     -&gt; playPendlingList()
 * </pre>
 *
 * <p>The reminder is synthesised by TTS, so there is no audio file and no
 * notification to suppress: the only workable point is the call chain itself.
 * The module therefore installs hooks on the service methods and on every
 * {@link Handler} declared by the service, and blocks a call as soon as either
 * the resolved text or the known resource id matches.
 *
 * <p>Matching on the resolved string (not only the id) keeps the module working
 * after a firmware update renumbers resources; the ids are only a fast path.
 */
public final class Hook implements IXposedHookLoadPackage {

    private static final String TAG = "BYD-VoiceMute";

    /** Only this package is ever touched. Keep the LSPosed scope identical. */
    private static final String TARGET_PACKAGE = "com.android.voicereminder";
    private static final String SERVICE_CLASS = TARGET_PACKAGE + ".ReminderService";

    /**
     * Anonymous handler classes seen on the reference build. They are discovered
     * through {@link Class#getDeclaredClasses()} at runtime; these names are only
     * a fallback for the (unlikely) case that discovery finds nothing.
     */
    private static final String[] HANDLER_CLASS_FALLBACK = {
            SERVICE_CLASS + "$4",
            SERVICE_CLASS + "$5",
    };

    /** Resource id of the sentence on the reference build — fast path only. */
    private static final int RES_GEAR_SHIFT = 0x7f03000c;
    /** "gear shift happened" trigger message. */
    private static final int MSG_GEAR_SHIFT = 0x196;
    /** "play this resource id" message. */
    private static final int MSG_DO_PLAY = 0x403;

    /** Text fragments of the target sentence (Chinese firmware). */
    private static final String[] TEXT_ZH = {
            "请勿在行驶中切换挡位",
            "行驶中切换挡位",
            "切换挡位",
    };

    /** Text fragments used by English localisations. */
    private static final String[] TEXT_EN = {
            "shift gear",
            "change gear",
            "shift gears",
    };

    /**
     * Diagnostic mode: when {@code true} the module only logs what the service
     * plays and never blocks anything. Rebuild with {@code \build.ps1 -Diagnostic}
     * to trace a firmware update that changed ids or wording.
     */
    private static boolean sDiagnostic = false;

    /** Resources resolver cache; the service instance is stable per process. */
    private static volatile Resources sResources;

    @Override
    public void handleLoadPackage(LoadPackageParam lpparam) {
        if (!TARGET_PACKAGE.equals(lpparam.packageName)) return;
        log("loaded into " + lpparam.packageName);

        final Class<?> service;
        try {
            service = XposedHelpers.findClass(SERVICE_CLASS, lpparam.classLoader);
        } catch (Throwable t) {
            log("findClass(" + SERVICE_CLASS + ") failed: " + t);
            return;
        }

        hookServiceMethod(service, "play");
        hookServiceMethod(service, "do_play");
        hookServiceMethod(service, "checkPlay");
        hookServiceMethod(service, "synth");

        int handlers = hookMessageHandlers(service);
        log("hooks installed (4 methods + " + handlers + " handler class(es))"
                + (sDiagnostic ? " [DIAGNOSTIC: no blocking]" : ""));
    }

    // ------------------------------------------------------------------ hooks

    /**
     * Hooks every overload of one service method. A call is blocked when any
     * argument matches: an {@code int} that resolves to the target sentence (or
     * equals the known id), or a {@link CharSequence} that contains a fragment.
     */
    private static void hookServiceMethod(Class<?> service, final String name) {
        try {
            XposedBridge.hookAllMethods(service, name, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (sDiagnostic) {
                        log("call " + name + describe(param));
                        return;
                    }
                    if (!shouldBlock(param)) return;
                    log("BLOCK " + name + describe(param));
                    suppress(param);
                }
            });
        } catch (Throwable t) {
            log("hook " + name + " failed: " + t);
        }
    }

    /**
     * Hooks {@code handleMessage} on every {@link Handler} declared by the
     * service, so renumbering the anonymous classes (ReminderService$4, $5, …)
     * does not break the module.
     */
    private static int hookMessageHandlers(Class<?> service) {
        Set<Class<?>> targets = new LinkedHashSet<Class<?>>();
        try {
            for (Class<?> inner : service.getDeclaredClasses()) {
                if (Handler.class.isAssignableFrom(inner)) targets.add(inner);
            }
        } catch (Throwable t) {
            log("handler discovery failed: " + t);
        }
        if (targets.isEmpty()) {
            for (String name : HANDLER_CLASS_FALLBACK) {
                try {
                    targets.add(XposedHelpers.findClass(name, service.getClassLoader()));
                } catch (Throwable ignored) {
                    // class does not exist on this firmware; keep going
                }
            }
        }

        int hooked = 0;
        for (Class<?> target : targets) {
            try {
                XposedBridge.hookAllMethods(target, "handleMessage", HANDLER_HOOK);
                hooked++;
                if (sDiagnostic) log("handler hooked: " + target.getName());
            } catch (Throwable t) {
                log("hook " + target.getName() + " failed: " + t);
            }
        }
        return hooked;
    }

    private static final XC_MethodHook HANDLER_HOOK = new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
            Object first = param.args.length > 0 ? param.args[0] : null;
            if (!(first instanceof Message)) return;
            Message msg = (Message) first;

            boolean gearShift = msg.what == MSG_GEAR_SHIFT;
            boolean explicitPlay = msg.what == MSG_DO_PLAY
                    && (msg.arg1 == RES_GEAR_SHIFT
                    || isTarget(resolve(resOf(param.thisObject), msg.arg1)));

            if (sDiagnostic) {
                log("msg what=0x" + Integer.toHexString(msg.what)
                        + " arg1=0x" + Integer.toHexString(msg.arg1)
                        + " arg2=0x" + Integer.toHexString(msg.arg2));
                return;
            }
            if (gearShift || explicitPlay) {
                log("BLOCK msg what=0x" + Integer.toHexString(msg.what)
                        + " arg1=0x" + Integer.toHexString(msg.arg1));
                suppress(param);
            }
        }
    };

    // -------------------------------------------------------------- matching

    private static boolean shouldBlock(XC_MethodHook.MethodHookParam param) {
        for (Object arg : param.args) {
            if (arg instanceof Integer) {
                int id = (Integer) arg;
                if (id == RES_GEAR_SHIFT) return true;
                if (isTarget(resolve(resOf(param.thisObject), id))) return true;
            } else if (arg instanceof CharSequence) {
                if (isTarget(arg.toString())) return true;
            }
        }
        return false;
    }

    private static boolean isTarget(String text) {
        if (text == null) return false;
        for (String fragment : TEXT_ZH) {
            if (text.contains(fragment)) return true;
        }
        String lower = text.toLowerCase(Locale.US);
        for (String fragment : TEXT_EN) {
            if (lower.contains(fragment)) return true;
        }
        return false;
    }

    private static String resolve(Resources res, int resId) {
        if (res == null) return null;
        try {
            return res.getString(resId);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Finds the Resources of a service, or of the outer instance of a handler. */
    private static Resources resOf(Object obj) {
        Resources cached = sResources;
        if (cached != null) return cached;

        Object current = obj;
        for (int depth = 0; current != null && depth < 4; depth++) {
            try {
                if (current instanceof Context) {
                    Resources res = ((Context) current).getResources();
                    sResources = res;
                    return res;
                }
                Object res = XposedHelpers.callMethod(current, "getResources");
                if (res instanceof Resources) {
                    sResources = (Resources) res;
                    return (Resources) res;
                }
            } catch (Throwable ignored) {
                // not a Context; try the outer instance below
            }
            try {
                current = XposedHelpers.getObjectField(current, "this$0");
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    // --------------------------------------------------------------- plumbing

    /**
     * Skips the hooked call with a result that fits its declared return type,
     * so a blocking hook never causes an unboxing NullPointerException.
     */
    private static void suppress(XC_MethodHook.MethodHookParam param) {
        Class<?> type = null;
        Member member = param.method;
        if (member instanceof Method) type = ((Method) member).getReturnType();

        if (type == null || type == void.class || !type.isPrimitive()) {
            param.setResult(null);
        } else if (type == boolean.class) {
            param.setResult(Boolean.FALSE);
        } else if (type == long.class) {
            param.setResult(Long.valueOf(0L));
        } else if (type == int.class) {
            param.setResult(Integer.valueOf(0));
        } else if (type == short.class) {
            param.setResult(Short.valueOf((short) 0));
        } else if (type == byte.class) {
            param.setResult(Byte.valueOf((byte) 0));
        } else if (type == char.class) {
            param.setResult(Character.valueOf('\0'));
        } else if (type == float.class) {
            param.setResult(Float.valueOf(0f));
        } else {
            param.setResult(Double.valueOf(0d));
        }
    }

    private static String describe(XC_MethodHook.MethodHookParam param) {
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < param.args.length; i++) {
            if (i > 0) sb.append(", ");
            Object arg = param.args[i];
            if (arg instanceof Integer) {
                sb.append("0x").append(Integer.toHexString((Integer) arg));
            } else if (arg instanceof CharSequence) {
                sb.append('"').append(arg).append('"');
            } else {
                sb.append(arg);
            }
        }
        return sb.append(')').toString();
    }

    private static void log(String line) {
        XposedBridge.log(TAG + ": " + line);
    }
}
