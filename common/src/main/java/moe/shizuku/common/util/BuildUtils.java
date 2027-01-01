package moe.shizuku.common.util;

import android.os.Build;

public final class BuildUtils {

    private static final int SDK = Build.VERSION.SDK_INT;
    private static final int PREVIEW_SDK = Build.VERSION.PREVIEW_SDK_INT;

    private BuildUtils() {
    }

    public static boolean atLeast36() {
        return SDK >= Build.VERSION_CODES.BAKLAVA;
    }

    public static boolean atLeast35() {
        return SDK >= Build.VERSION_CODES.VANILLA_ICE_CREAM;
    }

    public static boolean atLeast34() {
        return SDK >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE;
    }

    public static boolean atLeast33() {
        return SDK >= Build.VERSION_CODES.TIRAMISU;
    }

    public static boolean atLeast31() {
        return SDK >= Build.VERSION_CODES.S
                || (SDK == Build.VERSION_CODES.R && PREVIEW_SDK > 0);
    }

    public static boolean atLeast30() {
        return SDK >= Build.VERSION_CODES.R;
    }

    public static boolean atLeast29() {
        return SDK >= Build.VERSION_CODES.Q;
    }

    public static boolean atLeast28() {
        return SDK >= Build.VERSION_CODES.P;
    }

    public static boolean atLeast26() {
        return SDK >= Build.VERSION_CODES.O;
    }

    public static boolean atLeast24() {
        return SDK >= Build.VERSION_CODES.N;
    }

    public static boolean atLeast23() {
        return SDK >= Build.VERSION_CODES.M;
    }
}
