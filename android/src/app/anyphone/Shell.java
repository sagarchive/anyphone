// android/src/app/anyphone/Shell.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.annotation.SuppressLint;
import android.content.AttributionSource;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.hardware.display.DisplayManager;
import android.media.AudioManager;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.util.Log;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/**
 * What a program started by Android's {@code shell} user needs before it can use Android's services:
 * a context that says who it is, and a way to reach an app. All of it through interfaces the public
 * SDK does not list, so every use names the versions it was checked against.
 */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi"})
final class Shell extends ContextWrapper {
    static final String PACKAGE = "com.android.shell";

    private Shell(Context base) {
        super(base);
    }

    /** Services check that the package a caller names belongs to its user number. */
    static Context context() throws ReflectiveOperationException {
        Class<?> thread = Class.forName("android.app.ActivityThread");
        Object main = thread.getMethod("systemMain").invoke(null);
        return new Shell((Context) thread.getMethod("getSystemContext").invoke(main));
    }

    @Override public String getPackageName() {
        return PACKAGE;
    }

    @Override public String getOpPackageName() {
        return PACKAGE;
    }

    @Override public Context getApplicationContext() {
        return this;
    }

    @Override public Context createAttributionContext(String tag) {
        return this;
    }

    @Override public AttributionSource getAttributionSource() {
        return new AttributionSource.Builder(Process.SHELL_UID).setPackageName(PACKAGE).build();
    }

    private final Map<String, Object> own = new HashMap<>();

    /** These remember the context they were made with and name its package to Android. */
    @Override public Object getSystemService(String name) {
        Object o = own.get(name);
        if (o != null) return o;
        try {
            switch (name) {
                case AUDIO_SERVICE:
                    o = AudioManager.class.getConstructor(Context.class).newInstance(this);
                    break;
                case DISPLAY_SERVICE:
                    o = DisplayManager.class.getConstructor(Context.class).newInstance(this);
                    break;
                case CLIPBOARD_SERVICE:
                    o = ClipboardManager.class.getConstructor(Context.class, Handler.class)
                            .newInstance(this, new Handler(Looper.getMainLooper()));
                    break;
                default:
                    return super.getSystemService(name);
            }
        } catch (ReflectiveOperationException e) {
            Log.w(LinkService.TAG, name, e);
            return super.getSystemService(name);
        }
        own.put(name, o);
        return o;
    }

    static Object call(Object on, String name, Class<?>[] types, Object... args) throws ReflectiveOperationException {
        Method m = on.getClass().getMethod(name, types);
        m.setAccessible(true);
        return m.invoke(on, args);
    }

    /** Calls a method of one of AnyPhone's content providers, although this process is no app. Android 10 to 16. */
    static Bundle callProvider(String authority, String method, Bundle extras) throws ReflectiveOperationException {
        Object manager = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
        int user = Process.myUserHandle().hashCode();
        Object holder = manager.getClass()
                .getMethod("getContentProviderExternal", String.class, int.class, IBinder.class, String.class)
                .invoke(manager, authority, user, new Binder(), "*anyphone*");
        if (holder == null) return null;
        Object provider = holder.getClass().getField("provider").get(holder);
        if (provider == null) return null;
        Class<?> type = Class.forName("android.content.IContentProvider");
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                return (Bundle) type.getMethod("call", AttributionSource.class, String.class, String.class, String.class, Bundle.class)
                        .invoke(provider, new AttributionSource.Builder(Process.myUid()).setPackageName(PACKAGE).build(), authority, method, null, extras);
            }
            if (Build.VERSION.SDK_INT == 30) {
                return (Bundle) type.getMethod("call", String.class, String.class, String.class, String.class, String.class, Bundle.class)
                        .invoke(provider, PACKAGE, null, authority, method, null, extras);
            }
            return (Bundle) type.getMethod("call", String.class, String.class, String.class, String.class, Bundle.class)
                    .invoke(provider, PACKAGE, authority, method, null, extras);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException) throw (RuntimeException) e.getCause();
            throw e;
        }
    }
}
