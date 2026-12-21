package com.lllue.bridge;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;

/**
 * Shizuku UserService: this code runs in a separate process with shell
 * (uid 2000) identity, spawned by Shizuku. It can run shell commands
 * (input/am/cmd/screencap) and try to create a trusted virtual display.
 *
 * Virtual display is EXPERIMENTAL and unverified on the target tablet
 * (OPPO OPD2401, Android 17): whether DisplayManager.createVirtualDisplay
 * with trusted flags is permitted for shell, whether apps render on it
 * while the physical screen is off, and whether screencap/input -d work
 * there all need on-device testing. Failures return -1/empty and must not
 * affect the accessibility main path.
 */
public class ShellUserService extends IShellService.Stub {
    private static final String TAG = "lllueBridgeShell";

    private final Context context;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private int virtualDisplayId = -1;
    private int vdispWidth;
    private int vdispHeight;

    public ShellUserService() {
        this.context = null;
    }

    public ShellUserService(Context context) {
        this.context = context;
    }

    @Override
    public void destroy() {
        vdispDestroy();
        System.exit(0);
    }

    @Override
    public String exec(String[] cmd) {
        if (cmd == null || cmd.length == 0) return "-1\nempty command";
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            StringBuilder out = new StringBuilder();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), "UTF-8"));
            String line;
            long deadline = System.currentTimeMillis() + 20000;
            while ((line = reader.readLine()) != null) {
                out.append(line).append('\n');
                if (out.length() > 200000) break;
                if (System.currentTimeMillis() > deadline) break;
            }
            boolean done = p.waitFor(5, TimeUnit.SECONDS);
            int exit = done ? p.exitValue() : -2;
            if (!done) p.destroyForcibly();
            return exit + "\n" + out.toString();
        } catch (Exception e) {
            return "-1\n" + e.getClass().getSimpleName();
        }
    }

    @Override
    public byte[] screenshotJpeg(int maxWidth) {
        try {
            Process p = new ProcessBuilder("screencap", "-p").start();
            InputStream in = p.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) >= 0) bos.write(buf, 0, n);
            p.waitFor(10, TimeUnit.SECONDS);
            byte[] png = bos.toByteArray();
            if (png.length == 0) return new byte[0];
            Bitmap bmp = android.graphics.BitmapFactory.decodeByteArray(png, 0, png.length);
            if (bmp == null) return new byte[0];
            return scaleJpeg(bmp, maxWidth);
        } catch (Exception e) {
            Log.w(TAG, "screencap failed");
            return new byte[0];
        }
    }

    private byte[] scaleJpeg(Bitmap bmp, int maxWidth) {
        try {
            Bitmap out = bmp;
            if (maxWidth > 0 && bmp.getWidth() > maxWidth) {
                int h = Math.max(1, Math.round(
                        bmp.getHeight() * (float) maxWidth / bmp.getWidth()));
                out = Bitmap.createScaledBitmap(bmp, maxWidth, h, true);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            out.compress(Bitmap.CompressFormat.JPEG, 70, bos);
            if (out != bmp) out.recycle();
            bmp.recycle();
            return bos.toByteArray();
        } catch (Exception e) {
            return new byte[0];
        }
    }

    // ---------- experimental virtual display ----------

    private static int flag(String name, int fallback) {
        try {
            Field f = DisplayManager.class.getField(name);
            return f.getInt(null);
        } catch (Exception e) {
            return fallback;
        }
    }

    @Override
    public synchronized int vdispCreate(int width, int height, int dpi) {
        try {
            if (virtualDisplay != null && virtualDisplayId >= 0) return virtualDisplayId;
            if (context == null) {
                Log.w(TAG, "vdisp: no context");
                return -1;
            }
            DisplayManager dm = (DisplayManager)
                    context.getSystemService(Context.DISPLAY_SERVICE);
            if (dm == null) return -1;
            vdispWidth = width > 0 ? width : 1600;
            vdispHeight = height > 0 ? height : 2560;
            int density = dpi > 0 ? dpi : 320;
            imageReader = ImageReader.newInstance(
                    vdispWidth, vdispHeight, PixelFormat.RGBA_8888, 3);
            Surface surface = imageReader.getSurface();

            int trusted = flag("VIRTUAL_DISPLAY_FLAG_TRUSTED", 1024)
                    | flag("VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY", 8)
                    | flag("VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH", 64)
                    | flag("VIRTUAL_DISPLAY_FLAG_OWN_FOCUS", 16384)
                    | flag("VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED", 4096)
                    | flag("VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS", 512)
                    | flag("VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL", 256);
            int[] attempts = new int[]{
                    trusted,
                    flag("VIRTUAL_DISPLAY_FLAG_PUBLIC", 1)
                            | flag("VIRTUAL_DISPLAY_FLAG_PRESENTATION", 2)
                            | flag("VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY", 8),
                    0
            };
            for (int flags : attempts) {
                try {
                    virtualDisplay = dm.createVirtualDisplay(
                            "lllue-vdisp", vdispWidth, vdispHeight, density,
                            surface, flags);
                    if (virtualDisplay != null) break;
                } catch (Exception e) {
                    Log.w(TAG, "vdisp create failed flags=" + flags
                            + " err=" + e.getClass().getSimpleName());
                    virtualDisplay = null;
                }
            }
            if (virtualDisplay == null) {
                imageReader.close();
                imageReader = null;
                return -1;
            }
            Display display = virtualDisplay.getDisplay();
            virtualDisplayId = display == null ? -1 : display.getDisplayId();
            Log.i(TAG, "vdisp created id=" + virtualDisplayId + " uid=" + android.os.Process.myUid());
            return virtualDisplayId;
        } catch (Exception e) {
            Log.w(TAG, "vdisp create exception " + e.getClass().getSimpleName());
            return -1;
        }
    }

    @Override
    public synchronized byte[] vdispScreenshotJpeg(int maxWidth) {
        try {
            if (imageReader == null || virtualDisplay == null) return new byte[0];
            Image image = null;
            // Wait briefly for a fresh frame.
            for (int i = 0; i < 20 && image == null; i++) {
                image = imageReader.acquireLatestImage();
                if (image == null) Thread.sleep(100);
            }
            if (image == null) return new byte[0];
            try {
                Image.Plane plane = image.getPlanes()[0];
                ByteBuffer buffer = plane.getBuffer();
                int pixelStride = plane.getPixelStride();
                int rowStride = plane.getRowStride();
                int rowPadding = rowStride - pixelStride * vdispWidth;
                int bitmapWidth = vdispWidth + rowPadding / pixelStride;
                Bitmap bmp = Bitmap.createBitmap(
                        bitmapWidth, vdispHeight, Bitmap.Config.ARGB_8888);
                bmp.copyPixelsFromBuffer(buffer);
                Bitmap cropped = Bitmap.createBitmap(bmp, 0, 0, vdispWidth, vdispHeight);
                if (cropped != bmp) bmp.recycle();
                return scaleJpeg(cropped, maxWidth);
            } finally {
                image.close();
            }
        } catch (Exception e) {
            Log.w(TAG, "vdisp screenshot failed");
            return new byte[0];
        }
    }

    @Override
    public synchronized void vdispDestroy() {
        try {
            if (virtualDisplay != null) virtualDisplay.release();
        } catch (Exception ignored) {
        }
        try {
            if (imageReader != null) imageReader.close();
        } catch (Exception ignored) {
        }
        virtualDisplay = null;
        imageReader = null;
        virtualDisplayId = -1;
    }

    @Override
    public int vdispId() {
        return virtualDisplayId;
    }
}
