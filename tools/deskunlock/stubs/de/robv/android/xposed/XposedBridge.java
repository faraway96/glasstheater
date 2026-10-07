package de.robv.android.xposed;
import java.lang.reflect.Member;
public final class XposedBridge {
    public static Object[] hookAllMethods(Class<?> c, String m, XC_MethodHook h) { return null; }
    public static Object hookMethod(Member m, XC_MethodHook h) { return null; }
    public static void log(String s) { }
}
