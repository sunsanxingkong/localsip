package com.localsip.app;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Size;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Collections;

/** Camera2 preview frames, encoded upright for both the local view and the peer. */
final class CameraCapture {
    interface Listener {
        void onJpeg(byte[] jpeg);
        void onLog(String line);
        void onFailure(String reason);
    }

    private final Context context;
    private final Listener listener;
    private volatile Capture active;
    private volatile int extraRotation;

    CameraCapture(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    boolean isRunning() { return active != null; }

    void setRotation(int degrees) {
        extraRotation = ((degrees / 90) & 3) * 90;
    }

    synchronized void start() {
        if (active != null) return;
        active = new Capture();
        active.handler.post(active::open);
    }

    synchronized void stop() {
        Capture old = active;
        active = null;
        if (old != null) old.handler.post(old::close);
    }

    // A delayed callback from an earlier camera open must never touch a new session.
    private final class Capture extends CameraDevice.StateCallback {
        final HandlerThread thread = new HandlerThread("camera-capture");
        final Handler handler;
        final Runnable timeout = () -> fail("摄像头长时间没有画面");
        final ByteArrayOutputStream jpeg = new ByteArrayOutputStream(16384);
        final WindowManager window = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        CameraDevice camera;
        ImageReader reader;
        boolean opening, front;
        int sensorDegrees;
        long nextFrame;
        byte[] nv21;

        Capture() {
            thread.start();
            handler = new Handler(thread.getLooper());
        }

        void open() {
            if (active != this) return;
            try {
                CameraManager manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
                String chosen = null;
                Size size = null;
                for (String id : manager.getCameraIdList()) {
                    CameraCharacteristics info = manager.getCameraCharacteristics(id);
                    boolean isFront = Integer.valueOf(CameraCharacteristics.LENS_FACING_FRONT)
                            .equals(info.get(CameraCharacteristics.LENS_FACING));
                    if (chosen != null && !isFront) continue;
                    StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                    if (map == null) continue;
                    Size preview = previewSize(map.getOutputSizes(ImageFormat.YUV_420_888));
                    if (preview == null) continue;
                    chosen = id;
                    size = preview;
                    front = isFront;
                    Integer sensor = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
                    sensorDegrees = sensor == null ? 0 : sensor;
                    if (front) break;
                }
                if (chosen == null) {
                    fail("没找到支持视频预览的摄像头");
                    return;
                }
                reader = ImageReader.newInstance(size.getWidth(), size.getHeight(),
                        ImageFormat.YUV_420_888, 3);
                reader.setOnImageAvailableListener(this::frame, handler);
                handler.postDelayed(timeout, 7000);
                manager.openCamera(chosen, this, handler);
                opening = true;
            } catch (SecurityException e) {
                fail("摄像头权限未允许");
            } catch (Exception e) {
                fail("打开摄像头失败: " + e);
            }
        }

        @Override public void onOpened(CameraDevice device) {
            opening = false;
            camera = device;
            if (active != this) {
                close();
                return;
            }
            try {
                device.createCaptureSession(Collections.singletonList(reader.getSurface()),
                        new CameraCaptureSession.StateCallback() {
                            @Override public void onConfigured(CameraCaptureSession session) {
                                if (active != Capture.this) return;
                                try {
                                    CaptureRequest.Builder request = device.createCaptureRequest(
                                            CameraDevice.TEMPLATE_PREVIEW);
                                    request.addTarget(reader.getSurface());
                                    session.setRepeatingRequest(request.build(), null, handler);
                                } catch (Exception e) {
                                    fail("摄像头预览失败: " + e);
                                }
                            }

                            @Override public void onConfigureFailed(CameraCaptureSession session) {
                                fail("摄像头配置失败");
                            }
                        }, handler);
            } catch (Exception e) {
                fail("摄像头会话失败: " + e);
            }
        }

        @Override public void onDisconnected(CameraDevice device) {
            opening = false;
            camera = device;
            fail("摄像头连接已断开");
        }

        @Override public void onError(CameraDevice device, int error) {
            opening = false;
            camera = device;
            fail("摄像头错误 " + error);
        }

        void frame(ImageReader source) {
            if (active != this) return;
            try (Image image = source.acquireLatestImage()) {
                long now = SystemClock.elapsedRealtime();
                if (image == null || now < nextFrame) return;
                int display = window.getDefaultDisplay().getRotation() * 90;
                int rotation = (sensorDegrees + (front ? display : -display)
                        + extraRotation + 360) % 360;
                int width = image.getWidth(), height = image.getHeight();
                // Bound bandwidth and memory even if only large previews are supported.
                int step = (Math.max(width, height) + 639) / 640;
                int w = (width / step) & ~1, h = (height / step) & ~1;
                if (nv21 == null) nv21 = new byte[w * h * 3 / 2];
                Image.Plane[] planes = image.getPlanes();
                for (int i = 0; i < 3; i++) {
                    Image.Plane p = planes[i];
                    int scale = i == 0 ? 1 : 2;
                    // YUV_420_888 planes are Y,U,V; NV21 interleaves V then U.
                    copyPlane(p.getBuffer(), p.getRowStride() * step, p.getPixelStride() * step,
                            w / scale, h / scale, rotation, nv21,
                            i == 0 ? 0 : w * h + (2 - i), scale);
                }
                int outW = rotation % 180 == 0 ? w : h;
                int outH = rotation % 180 == 0 ? h : w;
                YuvImage yuv = new YuvImage(nv21, ImageFormat.NV21, outW, outH, null);
                jpeg.reset();
                if (!yuv.compressToJpeg(new Rect(0, 0, outW, outH), 55, jpeg)) {
                    throw new IllegalStateException("JPEG 编码失败");
                }
                if (active != this) return;
                if (nextFrame == 0) listener.onLog("摄像头已开（视频）");
                nextFrame = now + 180;
                handler.removeCallbacks(timeout);
                handler.postDelayed(timeout, 5000);
                listener.onJpeg(jpeg.toByteArray());
            } catch (Exception e) {
                fail("摄像头画面处理失败: " + e);
            }
        }

        void fail(String reason) {
            boolean notify;
            synchronized (CameraCapture.this) {
                notify = active == this;
                if (notify) active = null;
            }
            close();
            if (notify) listener.onFailure(reason);
        }

        void close() {
            handler.removeCallbacks(timeout);
            if (camera != null) camera.close();
            camera = null;
            if (reader != null) reader.close();
            reader = null;
            // Camera2 may still deliver an opened device after the user pressed stop.
            if (!opening) thread.quitSafely();
        }
    }

    private static Size previewSize(Size[] sizes) {
        Size best = null;
        if (sizes != null) {
            for (Size size : sizes) {
                if (((size.getWidth() | size.getHeight()) & 1) != 0) continue;
                if (best == null || distance(size) < distance(best)) best = size;
            }
        }
        return best;
    }

    private static int distance(Size size) {
        return Math.abs(size.getWidth() - 320) + Math.abs(size.getHeight() - 240);
    }

    // Rotate the actual pixels: Android BitmapFactory and browsers disagree on EXIF.
    static void copyPlane(ByteBuffer input, int rowStride, int pixelStride,
                          int w, int h, int rotation, byte[] output, int offset, int stride) {
        int start, dx, dy;
        switch (rotation) {
            case 90:  start = h - 1; dx = h; dy = -1; break;
            case 180: start = w * h - 1; dx = -1; dy = -w; break;
            case 270: start = (w - 1) * h; dx = -h; dy = 1; break;
            default:  start = 0; dx = 1; dy = w;
        }
        for (int y = 0; y < h; y++) {
            int src = input.position() + y * rowStride;
            int dst = offset + (start + y * dy) * stride;
            for (int x = 0; x < w; x++, dst += dx * stride) {
                output[dst] = input.get(src + x * pixelStride);
            }
        }
    }
}
