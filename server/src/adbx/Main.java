package adbx;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.os.Build;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

/**
 * Entry point, run by app_process:
 * {@code app_process / adbx.Main <dex sha256> <idle seconds>}.
 */
public final class Main {
    static final String TAG = "adbx";
    /** UiAutomationConnection's defaults that must survive adding interactive windows. */
    private static final int REQUIRED_FLAGS = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
    private static final long WINDOWS_TIMEOUT_MS = 3000;
    /** Android 14: UiAutomation.clearCache, which every read relies on, is API 34. */
    private static final int MIN_SDK = 34;

    private Main() {}

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Hidden.StartupError e) {
            Log.e(TAG, "startup failed at stage " + e.stage + ": " + e.getMessage(), e);
            System.exit(1);
        } catch (Throwable t) {
            Log.e(TAG, "server failed", t);
            System.exit(1);
        }
    }

    @SuppressWarnings("deprecation") // Looper.prepareMainLooper, as the system uiautomator does
    private static void run(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("usage: adbx.Main <dex sha256> <idle seconds>");
        }
        String sha256 = args[0];
        int idleSeconds = Integer.parseInt(args[1]);
        Log.i(TAG, "starting pid=" + Process.myPid() + " sha256=" + sha256);
        if (Build.VERSION.SDK_INT < MIN_SDK) {
            throw new Hidden.StartupError("api_level", "needs Android 14 (API " + MIN_SDK
                    + ") or newer, this device is API " + Build.VERSION.SDK_INT, null);
        }

        // Same as the system uiautomator: prepare the main looper without looping it; this thread
        // then serves requests. Accessibility callbacks arrive on the HandlerThread.
        Looper.prepareMainLooper();
        HandlerThread callbacks = new HandlerThread("adbx-a11y");
        callbacks.start();

        UiAutomation automation = Hidden.connect(callbacks.getLooper(),
                UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
        enableWindows(automation);
        Toasts toasts = new Toasts();
        automation.setOnAccessibilityEventListener(toasts);
        Screen screen = new Screen(automation, Hidden.defaultDisplay());

        Commands commands = new Commands(automation, screen, toasts, sha256, idleSeconds);
        new Server(automation, commands).run();
    }

    /**
     * Adds FLAG_RETRIEVE_INTERACTIVE_WINDOWS to the existing config, verifies it took effect
     * (setServiceInfo only logs its errors), then waits for the first window list.
     */
    private static void enableWindows(UiAutomation automation) throws Hidden.StartupError {
        AccessibilityServiceInfo info = automation.getServiceInfo();
        if (info == null) {
            throw new Hidden.StartupError("service_info", "getServiceInfo returned null", null);
        }
        info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        automation.setServiceInfo(info);
        AccessibilityServiceInfo applied = automation.getServiceInfo();
        if (applied == null || (applied.flags & REQUIRED_FLAGS) != REQUIRED_FLAGS) {
            String got = applied == null ? "null" : "0x" + Integer.toHexString(applied.flags);
            throw new Hidden.StartupError("service_info", "flags not applied, got " + got, null);
        }
        long deadline = SystemClock.uptimeMillis() + WINDOWS_TIMEOUT_MS;
        while (automation.getWindows().isEmpty()) {
            if (SystemClock.uptimeMillis() > deadline) {
                throw new Hidden.StartupError("windows", "no windows reported within " + WINDOWS_TIMEOUT_MS + "ms", null);
            }
            SystemClock.sleep(50);
        }
    }
}
