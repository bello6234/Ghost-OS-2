package android.util;

public class Log {
    public static void e(String tag, String msg) {
        System.err.println(tag + ": " + msg);
    }

    public static void e(String tag, String msg, Throwable tr) {
        System.err.println(tag + ": " + msg);
        tr.printStackTrace();
    }

    public static void d(String tag, String msg) {
        System.out.println(tag + ": " + msg);
    }

    public static void i(String tag, String msg) {
        System.out.println(tag + ": " + msg);
    }

    public static void w(String tag, String msg) {
        System.out.println(tag + ": " + msg);
    }
}