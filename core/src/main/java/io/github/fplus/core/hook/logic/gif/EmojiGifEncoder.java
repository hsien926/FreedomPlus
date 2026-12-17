// Java · EmojiGifEncoder.java · JVM 11 / Android 24+ · Glide GIF 帧写入适配
package io.github.fplus.core.hook.logic.gif;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * GIF89a 块布局来自 Glide 3.8.0 AnimatedGifEncoder (Kevin Weiner 1.03, 2003)。
 * LZW 和 NeuQuant 使用同版上游源码；本适配改为读取完整 ARGB 帧及保留透明索引。
 * 上游声明及 NeuQuant 授权见 assets/licenses/glide-3.8.0-gif-encoder.txt。
 */
public final class EmojiGifEncoder {
    private static final int[] BAYER_4 = {0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5};
    private static final int TRANSPARENT_INDEX = 0;
    private final OutputStream output;
    private final int width;
    private final int height;
    private final int repeat;
    private final boolean transparency;
    private boolean first = true;
    private boolean finished;

    public EmojiGifEncoder(OutputStream output, int width, int height, int repeat, boolean transparency) {
        if (width < 1 || height < 1 || width > 65535 || height > 65535 ||
                (long) width * height > 1_048_576 || repeat < -1 || repeat > 65535) {
            throw new IllegalArgumentException("无效的 GIF 画布或循环次数");
        }
        this.output = output;
        this.width = width;
        this.height = height;
        this.repeat = repeat;
        this.transparency = transparency;
    }

    public void addFrame(int[] argb, int delayCs) throws IOException {
        if (finished || argb.length != width * height || delayCs < 1 || delayCs > 65535) {
            throw new IOException("GIF 帧尺寸、时间或写入状态无效");
        }
        Palette frame = palette(argb);
        if (first) {
            ascii("GIF89a");
            shortLe(width);
            shortLe(height);
            output.write(0xf7); // 全局 256 色表，透明序列使用背景索引 0
            output.write(TRANSPARENT_INDEX);
            output.write(0);
            output.write(frame.rgb);
            if (repeat >= 0) {
                output.write(0x21);
                output.write(0xff);
                output.write(11);
                ascii("NETSCAPE2.0");
                output.write(3);
                output.write(1);
                shortLe(repeat);
                output.write(0);
            }
        }
        output.write(0x21);
        output.write(0xf9);
        output.write(4);
        // 完整画布帧。含透明轨时恢复透明背景，防止上一帧残留。
        output.write(transparency ? ((2 << 2) | 1) : (1 << 2));
        shortLe(delayCs);
        output.write(TRANSPARENT_INDEX);
        output.write(0);
        output.write(0x2c);
        shortLe(0);
        shortLe(0);
        shortLe(width);
        shortLe(height);
        output.write(first ? 0 : 0x87);
        if (!first) output.write(frame.rgb);
        new LZWEncoder(width, height, frame.indices, 8).encode(output);
        first = false;
    }

    public void finish() throws IOException {
        if (first || finished) throw new IOException("GIF 编码尚未开始或已结束");
        output.write(0x3b);
        output.flush();
        finished = true;
    }

    private Palette palette(int[] argb) throws IOException {
        byte[] accelerated = NativeEmojiPalette.palette(argb, width, height, transparency);
        if (accelerated != null) {
            if (accelerated.length != 768 + argb.length) throw new IOException("原生调色板长度无效");
            return new Palette(java.util.Arrays.copyOfRange(accelerated, 0, 768),
                    java.util.Arrays.copyOfRange(accelerated, 768, accelerated.length));
        }
        int start = transparency ? 1 : 0;
        byte[] indices = new byte[argb.length];
        byte[] rgb = new byte[768];
        Map<Integer, Integer> exact = new HashMap<>(256);
        boolean quantize = false;
        for (int i = 0; i < argb.length; i++) {
            int pixel = argb[i];
            if (clear(pixel)) continue;
            int color = pixel & 0xffffff;
            Integer entry = exact.get(color);
            if (entry == null) {
                if (start + exact.size() == 256) { quantize = true; break; }
                entry = start + exact.size();
                exact.put(color, entry);
                rgb[entry * 3] = (byte) (color >> 16);
                rgb[entry * 3 + 1] = (byte) (color >> 8);
                rgb[entry * 3 + 2] = (byte) color;
            }
            indices[i] = entry.byteValue();
        }
        if (!quantize) return new Palette(rgb, indices);

        byte[] bgr = new byte[argb.length * 3];
        int length = 0;
        for (int pixel : argb) {
            if (clear(pixel)) continue;
            bgr[length++] = (byte) pixel;
            bgr[length++] = (byte) (pixel >> 8);
            bgr[length++] = (byte) (pixel >> 16);
        }
        NeuQuant quantizer = new NeuQuant(bgr, length, 6);
        byte[] learned = quantizer.process();
        int non_transparent = transparency ? nearest_other(learned, TRANSPARENT_INDEX) : 0;
        for (int i = 0; i < learned.length; i += 3) {
            rgb[i] = learned[i + 2];
            rgb[i + 1] = learned[i + 1];
            rgb[i + 2] = learned[i];
        }
        if (transparency) rgb[0] = rgb[1] = rgb[2] = 0;
        for (int y = 0, i = 0; y < height; y++) {
            for (int x = 0; x < width; x++, i++) {
                int pixel = argb[i];
                if (clear(pixel)) { indices[i] = TRANSPARENT_INDEX; continue; }
                int b = pixel & 255, g = (pixel >> 8) & 255, r = (pixel >> 16) & 255;
                int mapped = quantizer.map(b, g, r);
                if (distance(learned, mapped, b, g, r) > 36) {
                    int dither = BAYER_4[(y & 3) * 4 + (x & 3)] / 2 - 3;
                    mapped = quantizer.map(clamp(b + dither), clamp(g + dither), clamp(r + dither));
                }
                if (transparency && mapped == TRANSPARENT_INDEX) mapped = non_transparent;
                indices[i] = (byte) mapped;
            }
        }
        return new Palette(rgb, indices);
    }

    private boolean clear(int argb) { return transparency && (argb >>> 24) < 128; }

    private static int nearest_other(byte[] map, int omitted) {
        int b = map[omitted * 3] & 255, g = map[omitted * 3 + 1] & 255, r = map[omitted * 3 + 2] & 255;
        int closest = 1, best = Integer.MAX_VALUE;
        for (int i = 0; i < 256; i++) {
            if (i == omitted) continue;
            int diff = distance(map, i, b, g, r);
            if (diff < best) { best = diff; closest = i; }
        }
        return closest;
    }

    private static int distance(byte[] map, int index, int b, int g, int r) {
        int db = b - (map[index * 3] & 255);
        int dg = g - (map[index * 3 + 1] & 255);
        int dr = r - (map[index * 3 + 2] & 255);
        return db * db + dg * dg + dr * dr;
    }

    private static int clamp(int value) { return Math.max(0, Math.min(255, value)); }
    private void shortLe(int value) throws IOException { output.write(value & 255); output.write(value >>> 8); }
    private void ascii(String value) throws IOException { output.write(value.getBytes(StandardCharsets.US_ASCII)); }

    private static final class Palette {
        final byte[] rgb;
        final byte[] indices;
        Palette(byte[] rgb, byte[] indices) { this.rgb = rgb; this.indices = indices; }
    }
}
