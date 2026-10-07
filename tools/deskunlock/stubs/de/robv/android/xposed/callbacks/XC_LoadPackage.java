package de.robv.android.xposed.callbacks;
public class XC_LoadPackage extends de.robv.android.xposed.XC_MethodHook {
    public static class LoadPackageParam {
        public String packageName;
        public ClassLoader classLoader;
        public boolean isFirstApplication;
    }
}
