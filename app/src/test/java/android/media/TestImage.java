package android.media;

import android.graphics.PixelFormat;
import android.graphics.Rect;

import java.nio.ByteBuffer;

/**
 * 测试用内存像素帧（仅单元测试源集，不进正式包）。
 *
 * 放在 android.media 包下是因为 {@link Image} 与 {@link Image.Plane} 的构造器是包私有
 * 的，包外无法子类化，而 Robolectric 的 ImageReader 影子类不能产帧。像素规格与录屏
 * 帧一致：RGBA_8888、行距 = 宽×4、像素步长 = 4，供帧管线的分流方法直接消费。
 */
public final class TestImage extends Image {

    private final int width;
    private final int height;
    private final ByteBuffer buf;

    /** [argb] 为逐行排列的 0xAARRGGBB 像素，长度须为 width×height */
    public TestImage(int width, int height, int[] argb) {
        if (argb.length != width * height) {
            throw new IllegalArgumentException("像素数与尺寸不符：" + argb.length + " ≠ " + width + "×" + height);
        }
        this.width = width;
        this.height = height;
        buf = ByteBuffer.allocate(width * height * 4);
        for (int i = 0; i < argb.length; i++) {
            buf.put(i * 4, (byte) (argb[i] >> 16));
            buf.put(i * 4 + 1, (byte) (argb[i] >> 8));
            buf.put(i * 4 + 2, (byte) argb[i]);
            buf.put(i * 4 + 3, (byte) 0xFF);
        }
    }

    @Override
    public int getWidth() {
        return width;
    }

    @Override
    public int getHeight() {
        return height;
    }

    @Override
    public int getFormat() {
        return PixelFormat.RGBA_8888;
    }

    @Override
    public long getTimestamp() {
        return 0L;
    }

    @Override
    public Plane[] getPlanes() {
        return new Plane[] {
            new Plane() {
                @Override
                public ByteBuffer getBuffer() {
                    return buf;
                }

                @Override
                public int getPixelStride() {
                    return 4;
                }

                @Override
                public int getRowStride() {
                    return width * 4;
                }
            }
        };
    }

    @Override
    public void close() {
    }

    @Override
    public void setCropRect(Rect cropRect) {
    }
}
