package adbx;

import android.app.UiAutomation;
import android.graphics.Typeface;
import android.os.Looper;
import android.view.Display;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.TimeoutException;

/** All reflection on hidden framework APIs lives here. */
final class Hidden {
    /** Startup failure with the stage it happened in, so `open` can tell the user where it broke. */
    static final class StartupError extends Exception {
        final String stage;

        StartupError(String stage, String message, Throwable cause) {
            super(message, cause);
            this.stage = stage;
        }
    }

    private Hidden() {}

    /** Same construction as the system uiautomator's UiAutomationShellWrapper, minus the flags. */
    static UiAutomation connect(Looper looper, int flags) throws StartupError {
        Class<?> connectionClass = load("android.app.UiAutomationConnection");
        Class<?> connectionInterface = load("android.app.IUiAutomationConnection");
        Constructor<?> connectionCtor = constructor(connectionClass);
        Constructor<?> automationCtor = constructor(UiAutomation.class, Looper.class, connectionInterface);
        Method connect = method(UiAutomation.class, "connect", int.class);

        Object connection = construct(connectionCtor);
        UiAutomation automation = (UiAutomation) construct(automationCtor, looper, connection);
        try {
            connect.invoke(automation, flags);
        } catch (IllegalAccessException e) {
            throw new StartupError("access_denied", "UiAutomation.connect(int)", e);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause != null && cause.getCause() instanceof TimeoutException) {
                throw new StartupError("connect_timeout", String.valueOf(cause.getMessage()), cause);
            }
            throw new StartupError("connect_failed", String.valueOf(cause), cause);
        }
        return automation;
    }

    static void disconnect(UiAutomation automation) throws ReflectiveOperationException {
        Method disconnect = UiAutomation.class.getDeclaredMethod("disconnect");
        disconnect.setAccessible(true);
        try {
            disconnect.invoke(automation);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw e;
        }
    }

    /**
     * Loads the system fonts the way the zygote does. Apps get them from system_server when they
     * start; an app_process has none, and drawing text then aborts the process in native code
     * ("gDefaultTypeface == nullptr").
     */
    static void loadSystemFonts() throws ReflectiveOperationException {
        Method load = Typeface.class.getDeclaredMethod("loadPreinstalledSystemFontMap");
        load.setAccessible(true);
        load.invoke(null);
    }

    static Display defaultDisplay() throws StartupError {
        Class<?> globalClass = load("android.hardware.display.DisplayManagerGlobal");
        Method getInstance = method(globalClass, "getInstance");
        Method getRealDisplay = method(globalClass, "getRealDisplay", int.class);
        try {
            Object global = getInstance.invoke(null);
            Display display = (Display) getRealDisplay.invoke(global, Display.DEFAULT_DISPLAY);
            if (display == null) {
                throw new StartupError("display", "default display not found", null);
            }
            return display;
        } catch (IllegalAccessException e) {
            throw new StartupError("access_denied", "DisplayManagerGlobal", e);
        } catch (InvocationTargetException e) {
            throw new StartupError("display", String.valueOf(e.getCause()), e.getCause());
        }
    }

    private static Class<?> load(String name) throws StartupError {
        try {
            return Class.forName(name);
        } catch (ClassNotFoundException e) {
            throw new StartupError("class_not_found", name, e);
        }
    }

    private static Constructor<?> constructor(Class<?> owner, Class<?>... params) throws StartupError {
        try {
            Constructor<?> ctor = owner.getDeclaredConstructor(params);
            ctor.setAccessible(true);
            return ctor;
        } catch (NoSuchMethodException e) {
            throw new StartupError("method_not_found", owner.getName() + " constructor (missing or blocked hidden API)", e);
        } catch (SecurityException e) {
            throw new StartupError("access_denied", owner.getName() + " constructor", e);
        }
    }

    private static Method method(Class<?> owner, String name, Class<?>... params) throws StartupError {
        try {
            Method method = owner.getDeclaredMethod(name, params);
            method.setAccessible(true);
            return method;
        } catch (NoSuchMethodException e) {
            throw new StartupError("method_not_found", owner.getName() + "." + name + " (missing or blocked hidden API)", e);
        } catch (SecurityException e) {
            throw new StartupError("access_denied", owner.getName() + "." + name, e);
        }
    }

    private static Object construct(Constructor<?> ctor, Object... args) throws StartupError {
        try {
            return ctor.newInstance(args);
        } catch (IllegalAccessException e) {
            throw new StartupError("access_denied", ctor.toString(), e);
        } catch (InstantiationException e) {
            throw new StartupError("connect_failed", ctor.toString(), e);
        } catch (InvocationTargetException e) {
            throw new StartupError("connect_failed", String.valueOf(e.getCause()), e.getCause());
        }
    }
}
