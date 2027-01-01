package com.localsip.app;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Surface;
import android.view.TextureView;
import android.widget.FrameLayout;

import java.io.ByteArrayOutputStream;

/** Decode on a worker. The TextureView is attached behind the opaque Compose UI;
 * only the same JPEG that's sent to the peer is displayed in the preview. */
final class MovieCapture implements TextureView.SurfaceTextureListener {
    private final FrameLayout root;
    private final Uri uri;
    private final CameraCapture.Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread decoder = new HandlerThread("movie-source");
    private final TextureView texture;
    private Handler worker;
    private MediaPlayer player;
    private Surface surface;
    private volatile boolean stopped, encoding;
    private volatile int width, height, angle;
    private long nextFrame;
    private final Runnable timeout = () -> fail("视频没有画面，请检查格式或网络地址");

    MovieCapture(FrameLayout root, Uri uri, CameraCapture.Listener listener) {
        this.root = root;
        this.uri = uri;
        this.listener = listener;
        texture = new TextureView(root.getContext());
    }

    void setRotation(int value) { angle = value; }

    void start() {
        decoder.start();
        worker = new Handler(decoder.getLooper());
        texture.setSurfaceTextureListener(this);
        root.addView(texture, 0, new FrameLayout.LayoutParams(2, 2));
        main.postDelayed(timeout, 18000);
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture input, int w, int h) {
        if (stopped) return;
        surface = new Surface(input);
        worker.post(() -> {
            if (stopped) return;
            try {
                MediaPlayer p = player = new MediaPlayer();
                p.setSurface(surface);
                p.setVolume(0f,0f);
                p.setLooping(true);
                p.setOnErrorListener((ignored,what,extra) -> {
                    fail("视频播放失败，请换用可播放的 MP4 文件或 HTTPS 直链");
                    return true;
                });
                p.setOnVideoSizeChangedListener((ignored, x, y) -> { width=x; height=y; });
                p.setOnPreparedListener(ready -> {
                    if (stopped) return;
                    try {
                        width=ready.getVideoWidth(); height=ready.getVideoHeight();
                        ready.setVolume(0f,0f);
                        ready.start();
                    } catch (RuntimeException ex) { fail("视频无法开始播放"); }
                });
                p.setDataSource(root.getContext().getApplicationContext(),uri);
                if (!stopped) p.prepareAsync();
            } catch (Exception e) { fail("无法读取视频，请检查文件或网络地址"); }
        });
    }

    @Override public void onSurfaceTextureUpdated(SurfaceTexture input) {
        long now = SystemClock.elapsedRealtime();
        int w=width, h=height;
        if (stopped || encoding || now < nextFrame || w<=0 || h<=0) return;
        nextFrame=now+180;
        float scale=Math.min(1f,480f/Math.max(w,h));
        Bitmap frame;
        try { frame=texture.getBitmap(Math.max(1,Math.round(w*scale)),Math.max(1,Math.round(h*scale))); }
        catch (RuntimeException e) { fail("无法获取视频画面"); return; }
        if (frame==null) return;
        main.removeCallbacks(timeout);
        main.postDelayed(timeout,8000);
        encoding=true;
        worker.post(() -> {
            Bitmap rotated=frame;
            try {
                if (stopped) return;
                int rotation=angle;
                if (rotation!=0) {
                    Matrix m=new Matrix(); m.setRotate(rotation);
                    rotated=Bitmap.createBitmap(frame,0,0,frame.getWidth(),frame.getHeight(),m,true);
                }
                ByteArrayOutputStream out=new ByteArrayOutputStream(16384);
                if (!rotated.compress(Bitmap.CompressFormat.JPEG,58,out)) throw new IllegalStateException();
                if (!stopped) listener.onJpeg(out.toByteArray());
            } catch (RuntimeException e) { fail("视频画面编码失败"); }
            finally {
                if (rotated!=frame) rotated.recycle();
                frame.recycle();
                encoding=false;
            }
        });
    }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture input, int w, int h) {}
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture input) {
        fail("视频输出已中断");
        return true;
    }
    private void fail(String detail) {
        main.post(() -> {
            if (stopped) return;
            stop();
            listener.onFailure(detail);
        });
    }
    void stop() {
        if (stopped) return;
        stopped=true;
        main.removeCallbacks(timeout);
        texture.setSurfaceTextureListener(null);
        root.removeView(texture);
        worker.post(() -> {
            if (player!=null) player.release();
            if (surface!=null) surface.release();
            decoder.quitSafely();
        });
    }
}
