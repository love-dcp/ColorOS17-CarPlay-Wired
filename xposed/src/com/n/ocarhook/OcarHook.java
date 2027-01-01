package com.n.ocarhook;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Keeps OCar's connect engine alive on the CarPlay virtual-display path.
 *
 * OCar (com.oplus.ocar) runs ConnectionEngine$startProcessAliveChecker inside
 * the ":connect" process.  Every ~5 minutes it reads ConnectionEngine.p() and
 * if ConnectionState.isCasting() is false it calls System.exit(0).  On CarLife
 * the engine reaches CONNECTED/CASTING so this never fires; on the CarPlay
 * path OCar only runs its cast UI, the engine stays INIT, so :connect dies
 * exactly 6:00 after start -> OCar tears down its car display and kills the
 * cast app (map/music) -> the picture flashes back to the OCar home screen.
 *
 * This hook makes isCasting() answer true *only* when called from that alive
 * checker coroutine, so the engine takes its "process state is casting."
 * branch and simply keeps waiting.  Every other caller keeps the real state.
 */
public class OcarHook implements IXposedHookLoadPackage {

    private static final String TAG = "OcarHook";
    private static final String TARGET_PKG = "com.oplus.ocar";
    private static final String STATE_CLASS =
            "com.oplus.ocar.connect.engine.ConnectionState";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam)
            throws Throwable {
        if (lpparam == null || !TARGET_PKG.equals(lpparam.packageName)) return;
        try {
            final Class<?> stateClass = lpparam.classLoader.loadClass(STATE_CLASS);
            XposedHelpers.findAndHookMethod(stateClass, "isCasting",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (calledFromAliveChecker()) {
                                param.setResult(Boolean.TRUE);
                                XposedBridge.log(TAG + ": isCasting forced true "
                                        + "(alive checker) pid="
                                        + android.os.Process.myPid());
                            }
                        }
                    });
            XposedBridge.log(TAG + ": installed in process="
                    + lpparam.processName + " pid=" + android.os.Process.myPid());
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": install failed in process="
                    + lpparam.processName + " err=" + t);
        }
    }

    /** True only for the ProcessAliveChecker coroutine's call site. */
    private static boolean calledFromAliveChecker() {
        try {
            final StackTraceElement[] st = new Throwable().getStackTrace();
            for (int i = 0; i < st.length; i++) {
                final String cn = st[i].getClassName();
                if (cn != null && cn.indexOf("startProcessAliveChecker") >= 0) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }
}
