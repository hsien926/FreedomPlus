// Java · NativeEmojiPalette.java · JVM 11 / Android 24+ · GIF 调色板 JNI 包装
package io.github.fplus.core.hook.logic.gif;

import java.io.IOException;

/** 库由宿主从模块 APK 提取并校验后显式加载；没有加载时保留纯 Java 路径。 */
public final class NativeEmojiPalette {
    private static volatile boolean ready;

    private NativeEmojiPalette() { }

    public static synchronized boolean load(String absolute_path) {
        if (ready) return true;
        if (absolute_path == null || absolute_path.isEmpty()) return false;
        try {
            System.load(absolute_path);
            ready = true;
            return true;
        } catch (UnsatisfiedLinkError | SecurityException error) {
            return false;
        }
    }

    /** 已加载后的异常向上传播，避免出错后悄悄退回耗时 Java 编码。 */
    public static byte[] palette(int[] argb, int width, int height, boolean transparency) throws IOException {
        if (!ready) return null;
        final byte[] result;
        try {
            result = native_palette(argb, width, height, transparency);
        } catch (UnsatisfiedLinkError error) {
            throw new IOException("Native palette entry is unavailable", error);
        }
        if (result == null || result.length != 768L + (long) width * height) {
            throw new IOException("Native palette returned an incomplete frame");
        }
        return result;
    }

    private static native byte[] native_palette(int[] argb, int width, int height, boolean transparency) throws IOException;
}
