package com.orsaymirror.app;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

public class ScreenMirrorService extends Service {

    public static final String ACTION_START = "com.orsaymirror.app.ACTION_START";
    public static final String ACTION_STOP = "com.orsaymirror.app.ACTION_STOP";
    public static final String ACTION_UPDATE_CONFIG = "com.orsaymirror.app.ACTION_UPDATE_CONFIG";

    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_DATA_INTENT = "data_intent";
    public static final String EXTRA_MAX_DIM = "max_dim";
    public static final String EXTRA_FPS = "fps";
    public static final String EXTRA_QUALITY = "quality";

    private static final String CHANNEL_ID = "orsay_mirror_channel";
    private static final int NOTIF_ID = 7021;

    private MediaProjectionManager projectionManager;
    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private DisplayManager displayManager;

    private HandlerThread captureThread;
    private Handler captureHandler;
    private Handler mainHandler;

    private volatile int maxDim = 960;
    private volatile int targetFps = 15;
    private volatile int jpegQuality = 72;

    private int capWidth = 0;
    private int capHeight = 0;
    private int screenDensity = 320;
    private long lastEncodeMs = 0;
    private int fpsCount = 0;
    private long fpsWindowStartMs = 0;
    private int measuredFps = 0;

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int displayId) {
        }

        @Override
        public void onDisplayRemoved(int displayId) {
        }

        @Override
        public void onDisplayChanged(int displayId) {
            if (displayId == Display.DEFAULT_DISPLAY && mediaProjection != null) {
                reconfigureCaptureSurfaceIfSizeChanged();
            }
        }
    };

    private final MediaProjection.Callback projectionCallback = new MediaProjection.Callback() {
        @Override
        public void onStop() {
            stopMirrorInternal();
            stopSelf();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        mainHandler = new Handler(Looper.getMainLooper());
        projectionManager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        if (displayManager != null) {
            displayManager.registerDisplayListener(displayListener, mainHandler);
        }
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopMirrorInternal();
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_UPDATE_CONFIG.equals(action)) {
            maxDim = intent.getIntExtra(EXTRA_MAX_DIM, maxDim);
            targetFps = Math.max(4, Math.min(30, intent.getIntExtra(EXTRA_FPS, targetFps)));
            jpegQuality = Math.max(35, Math.min(95, intent.getIntExtra(EXTRA_QUALITY, jpegQuality)));
            reconfigureCaptureSurfaceIfSizeChanged();
            return START_NOT_STICKY;
        }

        if (ACTION_START.equals(action)) {
            maxDim = intent.getIntExtra(EXTRA_MAX_DIM, 960);
            targetFps = Math.max(4, Math.min(30, intent.getIntExtra(EXTRA_FPS, 15)));
            jpegQuality = Math.max(35, Math.min(95, intent.getIntExtra(EXTRA_QUALITY, 72)));

            int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED);
            Intent dataIntent = intent.getParcelableExtra(EXTRA_DATA_INTENT);
            if (resultCode != Activity.RESULT_OK || dataIntent == null) {
                stopSelf();
                return START_NOT_STICKY;
            }

            startForegroundCompat();
            startCapture(resultCode, dataIntent);
        }
        return START_NOT_STICKY;
    }

    private void startForegroundCompat() {
        Intent openIntent = new Intent(this, MainActivity.class);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent, piFlags);

        Notification.Builder nb = (Build.VERSION.SDK_INT >= 26)
            ? new Notification.Builder(this, CHANNEL_ID)
            : new Notification.Builder(this);

        Notification notif = nb
            .setContentTitle("Orsay Mirror Aktif")
            .setContentText("Telefon ekrani TV'ye yansitiliyor")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pi)
            .setOngoing(true)
            .build();

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIF_ID, notif);
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "Orsay Ekran Yansitma",
                    NotificationManager.IMPORTANCE_LOW
                );
                nm.createNotificationChannel(ch);
            }
        }
    }

    private void startCapture(int resultCode, Intent dataIntent) {
        stopCaptureResourcesOnly();

        if (captureThread == null) {
            captureThread = new HandlerThread("OrsayMirrorCapture");
            captureThread.start();
            captureHandler = new Handler(captureThread.getLooper());
        }

        mediaProjection = projectionManager.getMediaProjection(resultCode, dataIntent);
        if (mediaProjection == null) {
            stopSelf();
            return;
        }
        mediaProjection.registerCallback(projectionCallback, mainHandler);

        computeTargetSize();
        createImageReaderAndVirtualDisplay();

        LocalMirrorServer srv = LocalMirrorServer.getInstance(getApplicationContext());
        srv.start();
        srv.setMirroringActive(true, 0);
        srv.setCastState("screen", "", "Telefon Ekrani", "", "");
    }

    private void computeTargetSize() {
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        DisplayMetrics dm = new DisplayMetrics();
        if (wm != null && wm.getDefaultDisplay() != null) {
            wm.getDefaultDisplay().getRealMetrics(dm);
        } else {
            dm.widthPixels = 1080;
            dm.heightPixels = 1920;
            dm.densityDpi = 320;
        }
        screenDensity = dm.densityDpi > 0 ? dm.densityDpi : 320;
        int rawW = Math.max(320, dm.widthPixels);
        int rawH = Math.max(320, dm.heightPixels);
        int longest = Math.max(rawW, rawH);
        double scale = longest > maxDim ? ((double) maxDim / (double) longest) : 1.0;

        int w = ((int) Math.round(rawW * scale)) & ~1;
        int h = ((int) Math.round(rawH * scale)) & ~1;
        capWidth = Math.max(160, w);
        capHeight = Math.max(160, h);
    }

    private void createImageReaderAndVirtualDisplay() {
        imageReader = ImageReader.newInstance(capWidth, capHeight, PixelFormat.RGBA_8888, 2);
        imageReader.setOnImageAvailableListener(reader -> processAvailableFrame(reader), captureHandler);

        virtualDisplay = mediaProjection.createVirtualDisplay(
            "OrsayMirrorDisplay",
            capWidth,
            capHeight,
            screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader.getSurface(),
            null,
            captureHandler
        );
    }

    private void reconfigureCaptureSurfaceIfSizeChanged() {
        int oldW = capWidth;
        int oldH = capHeight;
        computeTargetSize();
        if (capWidth == oldW && capHeight == oldH) {
            return;
        }
        if (virtualDisplay == null || mediaProjection == null) {
            return;
        }
        ImageReader oldReader = imageReader;
        ImageReader newReader = ImageReader.newInstance(capWidth, capHeight, PixelFormat.RGBA_8888, 2);
        newReader.setOnImageAvailableListener(reader -> processAvailableFrame(reader), captureHandler);
        imageReader = newReader;
        virtualDisplay.setSurface(newReader.getSurface());
        virtualDisplay.resize(capWidth, capHeight, screenDensity);
        if (oldReader != null) {
            try { oldReader.close(); } catch (Exception ignored) {}
        }
    }

    private void processAvailableFrame(ImageReader reader) {
        Image img = null;
        try {
            img = reader.acquireLatestImage();
            if (img == null) {
                return;
            }
            long now = System.currentTimeMillis();
            long minInterval = Math.max(33, 1000 / Math.max(1, targetFps));
            if ((now - lastEncodeMs) < minInterval) {
                return;
            }
            lastEncodeMs = now;

            Image.Plane[] planes = img.getPlanes();
            if (planes == null || planes.length == 0) {
                return;
            }
            ByteBuffer buffer = planes[0].getBuffer();
            int pixelStride = planes[0].getPixelStride();
            int rowStride = planes[0].getRowStride();
            int w = img.getWidth();
            int h = img.getHeight();
            int rowPadding = rowStride - pixelStride * w;

            Bitmap rawBmp = Bitmap.createBitmap(
                w + (rowPadding / pixelStride),
                h,
                Bitmap.Config.ARGB_8888
            );
            rawBmp.copyPixelsFromBuffer(buffer);

            Bitmap finalBmp = (rowPadding == 0)
                ? rawBmp
                : Bitmap.createBitmap(rawBmp, 0, 0, w, h);

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            finalBmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos);
            if (finalBmp != rawBmp) {
                finalBmp.recycle();
            }
            rawBmp.recycle();

            if (fpsWindowStartMs == 0) {
                fpsWindowStartMs = now;
            }
            fpsCount += 1;
            if ((now - fpsWindowStartMs) >= 1000) {
                measuredFps = fpsCount;
                fpsCount = 0;
                fpsWindowStartMs = now;
            }

            LocalMirrorServer srv = LocalMirrorServer.getExisting();
            if (srv != null) {
                srv.updateFrame(baos.toByteArray(), measuredFps);
            }
        } catch (Exception ignored) {
        } finally {
            if (img != null) {
                try { img.close(); } catch (Exception ignored2) {}
            }
        }
    }

    private void stopCaptureResourcesOnly() {
        if (virtualDisplay != null) {
            try { virtualDisplay.release(); } catch (Exception ignored) {}
            virtualDisplay = null;
        }
        if (imageReader != null) {
            try { imageReader.close(); } catch (Exception ignored) {}
            imageReader = null;
        }
        if (mediaProjection != null) {
            try {
                mediaProjection.unregisterCallback(projectionCallback);
                mediaProjection.stop();
            } catch (Exception ignored) {}
            mediaProjection = null;
        }
    }

    private void stopMirrorInternal() {
        stopCaptureResourcesOnly();
        LocalMirrorServer srv = LocalMirrorServer.getExisting();
        if (srv != null) {
            srv.setMirroringActive(false, 0);
            srv.setCastState("idle", "", "", "", "");
        }
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
    }

    @Override
    public void onDestroy() {
        if (displayManager != null) {
            try { displayManager.unregisterDisplayListener(displayListener); } catch (Exception ignored) {}
        }
        stopMirrorInternal();
        if (captureThread != null) {
            captureThread.quitSafely();
            captureThread = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
