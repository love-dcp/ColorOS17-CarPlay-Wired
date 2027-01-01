package de.robv.android.xposed;

/** Compile-time stub of the Xposed API (never packaged into the module APK). */
public class XC_MethodHook {

    public static abstract class MethodHookParam {
        public Object thisObject;
        public java.lang.reflect.Member method;
        public Object[] args;

        public Object getResult() { return null; }
        public void setResult(Object result) {}
        public boolean returnEarly() { return false; }
    }

    public class Unhook {
        public void unhook() {}
    }

    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {}
    protected void afterHookedMethod(MethodHookParam param) throws Throwable {}
}
