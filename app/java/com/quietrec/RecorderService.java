package com.quietrec;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 静录后台录制服务。
 *
 * 设计要点（都是为了"不打扰游戏"）：
 *  - 不创建任何悬浮窗 / 覆盖层，只在通知栏留一条静默通知；
 *  - 硬件 H.264 编码 + 直通 MediaMuxer，不落中间文件、不做实时缩放；
 *  - 游戏内声音用 AudioPlaybackCapture 直采，CPU 占用极低；
 *  - 屏幕旋转（竖屏 App -> 横屏游戏）时自动重建编码管线，避免录出旋转画面。
 */
public class RecorderService extends Service {

    public static final String TAG = "QuietRec";
    public static final String ACTION_START = "com.quietrec.START";
    public static final String ACTION_STOP = "com.quietrec.STOP";
    public static final String ACTION_STATE = "com.quietrec.STATE";

    public static final String EXTRA_CODE = "code";
    public static final String EXTRA_DATA = "data";
    public static final String EXTRA_QUALITY = "quality";
    public static final String EXTRA_AUDIO = "audio";

    private static final int NOTIF_ID = 0x51;
    private static final String CHANNEL = "rec";
    private static final int ARATE = 44100;
    private static final int ACH = 2;
    private static final long MIN_KEEP_MS = 1000;

    public static volatile boolean recording = false;
    public static volatile String lastMessage = "";
    public static volatile String lastFile = "";

    private MediaProjection projection;
    private VirtualDisplay vDisplay;
    private ContentResolver cr;
    private DisplayManager dm;
    private Handler ui;

    private Pipeline pipe;
    private volatile boolean restarting;
    private int quality = 1;
    private boolean audioWanted = true;
    private long startElapsed;
    private int curW = -1;
    private int curH = -1;
    private int curDpi = 320;

    private final Runnable ticker = new Runnable() {
        public void run() {
            if (recording) {
                updateNotif();
                ui.postDelayed(this, 1000);
            }
        }
    };

    private File logFile;
    private final Object logLock = new Object();
    private final StringBuilder logBuf = new StringBuilder();

    /** 把关键事件追加写到 App 外部目录 recorder.log，方便在电脑上用工具排查。 */
    private void log(String msg) {
        Log.i(TAG, msg);
        try {
            synchronized (logLock) {
                if (logBuf.length() > 200_000) logBuf.delete(0, 100_000);
                logBuf.append(new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date()))
                        .append(" ").append(msg).append("\n");
            }
            if (logFile == null) {
                File dir = getExternalFilesDir(null);
                if (dir != null) logFile = new File(dir, "recorder.log");
            }
            if (logFile != null) {
                synchronized (logLock) {
                    try {
                        if (logFile.length() > 512 * 1024) logFile.delete();
                    } catch (Throwable ignore) {
                    }
                    FileOutputStream fos = new FileOutputStream(logFile, true);
                    try {
                        String line = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
                                .format(new Date()) + " " + msg + "\n";
                        fos.write(line.getBytes("UTF-8"));
                    } finally {
                        try {
                            fos.close();
                        } catch (Throwable ignore) {
                        }
                    }
                }
            }
        } catch (Throwable ignore) {
        }
    }

    /** 把日志导出到 下载/DSH-Go/quietrec-log.txt（MediaStore，无需存储权限）。 */
    private void exportLog() {
        try {
            String data;
            synchronized (logLock) {
                data = logBuf.toString();
            }
            if (data.length() == 0) return;
            try {
                cr.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        MediaStore.MediaColumns.DISPLAY_NAME + "=? AND "
                                + MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                        new String[]{"quietrec-log.txt", "Download/DSH-Go/"});
            } catch (Throwable ignore) {
            }
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, "quietrec-log.txt");
            cv.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/DSH-Go");
            Uri u = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (u == null) return;
            OutputStream os = cr.openOutputStream(u);
            if (os != null) {
                os.write(data.getBytes("UTF-8"));
                os.close();
            }
        } catch (Throwable t) {
            Log.w(TAG, "exportLog: " + t);
        }
    }

    /** 一条"录制管线"：一次开始/一次旋转重建 = 一个新文件。 */
    private static final class Pipeline {
        final Object lock = new Object();
        MediaCodec vCodec;
        MediaCodec aCodec;
        AudioRecord record;
        Surface surface;
        MediaMuxer muxer;
        ParcelFileDescriptor pfd;
        Uri uri;
        MediaFormat vFormat;
        MediaFormat aFormat;
        boolean vReady;
        boolean aReady;
        boolean started;
        boolean audioOn;
        int vTrack = -1;
        int aTrack = -1;
        volatile boolean stop;
        volatile boolean videoFirst;
        Thread vt;
        Thread at;
        long vBase = -1;
        long aBase = -1;
        long lastV = -1;
        long lastA = -1;
        int w;
        int h;
        int dpi;
        int fps;
        int br;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        cr = getContentResolver();
        dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        ui = new Handler(Looper.getMainLooper());
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopRecording();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            if (!recording) begin(intent);
            return START_NOT_STICKY;
        }
        return START_NOT_STICKY;
    }

    // ---------------- 启动 / 停止 ----------------

    private void begin(Intent it) {
        quality = it.getIntExtra(EXTRA_QUALITY, 1);
        audioWanted = it.getBooleanExtra(EXTRA_AUDIO, true);
        log("begin quality=" + quality + " audio=" + audioWanted);
        int code = it.getIntExtra(EXTRA_CODE, Activity.RESULT_OK);
        Intent data = it.getParcelableExtra(EXTRA_DATA);
        try {
            if (code != Activity.RESULT_OK || data == null) {
                throw new IllegalStateException("录屏授权无效");
            }
            startForeground(NOTIF_ID, buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            MediaProjectionManager mpm =
                    (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            projection = mpm.getMediaProjection(code, data);
            if (projection == null) throw new IllegalStateException("录屏授权失效，请重试");
            projection.registerCallback(callback, ui);
            dm.registerDisplayListener(displayListener, ui);

            startPipeline();
            startElapsed = SystemClock.elapsedRealtime();
            recording = true;
            lastMessage = "录制中 · " + lastFile;
            log("recording started, file=" + lastFile);
            ui.post(ticker);
            broadcast();
        } catch (Throwable t) {
            Log.e(TAG, "start failed", t);
            log("begin FAILED: " + Log.getStackTraceString(t));
            exportLog();
            recording = false;
            lastMessage = "启动失败：" + t.getClass().getSimpleName();
            try {
                stopPipeline(true, false);
                releaseProjection();
            } catch (Throwable ignore) {
            }
            broadcast();
            stopForeground(true);
            stopSelf();
        }
    }

    private void stopRecording() {
        if (!recording && pipe == null) {
            stopForeground(true);
            stopSelf();
            return;
        }
        log("stopRecording (was recording=" + recording + ")");
        recording = false;
        stopPipeline(false, true);
        releaseProjection();
        ui.removeCallbacks(ticker);
        lastMessage = "已保存 · " + lastFile;
        log("stopped, saved=" + lastFile);
        exportLog();
        broadcast();
        stopForeground(true);
        stopSelf();
    }

    private void releaseProjection() {
        try {
            dm.unregisterDisplayListener(displayListener);
        } catch (Throwable ignore) {
        }
        try {
            if (vDisplay != null) vDisplay.release();
        } catch (Throwable ignore) {
        }
        vDisplay = null;
        try {
            if (projection != null) projection.stop();
        } catch (Throwable ignore) {
        }
        projection = null;
        curW = -1;
        curH = -1;
    }

    // ---------------- 管线 ----------------

    private void startPipeline() {
        int[] g = geometry();
        Pipeline p = new Pipeline();
        p.w = g[0];
        p.h = g[1];
        p.dpi = g[2];
        p.fps = g[3];
        p.br = g[4];
        log("pipeline start " + p.w + "x" + p.h + " dpi=" + p.dpi + " fps=" + p.fps + " br=" + p.br);
        try {
            createMuxer(p);
            createVideoCodec(p);
            p.audioOn = audioWanted && createAudio(p);

            p.vt = new Thread(new Runnable() {
                public void run() {
                    videoLoop(p);
                }
            }, "qr-video");
            p.vt.start();
            if (p.audioOn) {
                p.at = new Thread(new Runnable() {
                    public void run() {
                        audioLoop(p);
                    }
                }, "qr-audio");
                p.at.start();
            }
            attachDisplay(p);
            pipe = p;
            curW = p.w;
            curH = p.h;
            curDpi = p.dpi;
            log("pipeline ready file=" + lastFile);
        } catch (Throwable t) {
            Log.e(TAG, "pipeline failed", t);
            log("pipeline FAILED: " + Log.getStackTraceString(t));
            p.stop = true;
            join(p.vt, 1200);
            join(p.at, 800);
            finishFile(p, true, false);
            releaseCodecs(p);
            throw new RuntimeException(t);
        }
    }

    private void stopPipeline(boolean failed, boolean keepShort) {
        Pipeline p = pipe;
        pipe = null;
        if (p == null) return;
        p.stop = true;
        try {
            if (p.record != null) p.record.stop();
        } catch (Throwable ignore) {
        }
        join(p.vt, 2500);
        join(p.at, 1500);
        try {
            if (vDisplay != null) vDisplay.setSurface(null);
        } catch (Throwable ignore) {
        }
        finishFile(p, failed, keepShort);
        releaseCodecs(p);
    }

    private void createMuxer(Pipeline p) throws Exception {
        String name = "静录_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date()) + ".mp4";
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.Video.Media.DISPLAY_NAME, name);
        cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        cv.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/静录");
        cv.put(MediaStore.Video.Media.IS_PENDING, 1);
        Uri uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
        if (uri == null) throw new IllegalStateException("无法创建视频文件");
        p.uri = uri;
        p.pfd = cr.openFileDescriptor(uri, "rw");
        if (p.pfd == null) throw new IllegalStateException("无法写入视频文件");
        p.muxer = new MediaMuxer(p.pfd.getFileDescriptor(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        lastFile = name;
    }

    private void createVideoCodec(Pipeline p) {
        try {
            MediaCodec c = MediaCodec.createEncoderByType("video/avc");
            MediaFormat f = MediaFormat.createVideoFormat("video/avc", p.w, p.h);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            f.setInteger(MediaFormat.KEY_BIT_RATE, p.br);
            f.setInteger(MediaFormat.KEY_FRAME_RATE, p.fps);
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            p.surface = c.createInputSurface();
            c.start();
            p.vCodec = c;
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    private boolean createAudio(Pipeline p) {
        AudioRecord rec = null;
        try {
            AudioPlaybackCaptureConfiguration cfg =
                    new AudioPlaybackCaptureConfiguration.Builder(projection)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                            .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(ARATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build();
            int min = AudioRecord.getMinBufferSize(ARATE, AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) min = 8192;
            rec = new AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(cfg)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(Math.max(min * 2, 16384))
                    .build();
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                rec.release();
                return false;
            }
            MediaCodec ac = MediaCodec.createEncoderByType("audio/mp4a-latm");
            MediaFormat af = MediaFormat.createAudioFormat("audio/mp4a-latm", ARATE, ACH);
            af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            af.setInteger(MediaFormat.KEY_BIT_RATE, 128000);
            af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
            ac.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            ac.start();
            // v1.1: 这里不立刻 startRecording，等视频首帧出现后再开始收音，
            // 否则音频会提前 1 秒多，录出来音轨比视频轨长（结尾画面停住声音还在）。
            p.record = rec;
            p.aCodec = ac;
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "audio unavailable: " + t, t);
            try {
                if (rec != null) rec.release();
            } catch (Throwable ignore) {
            }
            return false;
        }
    }

    private void attachDisplay(Pipeline p) {
        if (vDisplay == null) {
            vDisplay = projection.createVirtualDisplay("QuietRec", p.w, p.h, p.dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, p.surface, null, null);
            if (vDisplay == null) throw new IllegalStateException("无法创建录屏画面");
        } else {
            vDisplay.resize(p.w, p.h, p.dpi);
            vDisplay.setSurface(p.surface);
        }
    }

    private void releaseCodecs(Pipeline p) {
        try {
            if (p.vCodec != null) {
                p.vCodec.stop();
                p.vCodec.release();
            }
        } catch (Throwable ignore) {
        }
        p.vCodec = null;
        try {
            if (p.aCodec != null) {
                p.aCodec.stop();
                p.aCodec.release();
            }
        } catch (Throwable ignore) {
        }
        p.aCodec = null;
        try {
            if (p.record != null) p.record.release();
        } catch (Throwable ignore) {
        }
        p.record = null;
        try {
            if (p.surface != null) p.surface.release();
        } catch (Throwable ignore) {
        }
        p.surface = null;
    }

    private void finishFile(Pipeline p, boolean failed, boolean keepShort) {
        long durMs = p.lastV > 0 ? p.lastV / 1000 : 0;
        boolean usable = !failed && p.started && (keepShort || p.lastV >= MIN_KEEP_MS * 1000L);
        try {
            if (p.muxer != null && p.started) p.muxer.stop();
        } catch (Throwable t) {
            Log.w(TAG, "muxer stop: " + t);
        }
        try {
            if (p.muxer != null) p.muxer.release();
        } catch (Throwable ignore) {
        }
        p.muxer = null;
        try {
            if (p.pfd != null) p.pfd.close();
        } catch (Throwable ignore) {
        }
        p.pfd = null;
        try {
            if (p.uri != null) {
                if (usable) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Video.Media.IS_PENDING, 0);
                    if (durMs > 0) cv.put(MediaStore.Video.Media.DURATION, durMs);
                    cr.update(p.uri, cv, null, null);
                } else {
                    cr.delete(p.uri, null, null);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "finalize: " + t);
        }
        log("finishFile uri=" + p.uri + " started=" + p.started + " usable=" + usable
                + " video=" + (p.lastV / 1000) + "ms audio=" + (p.lastA / 1000) + "ms");
        p.uri = null;
        p.started = false;
        p.vReady = false;
        p.aReady = false;
    }

    // ---------------- 编码线程 ----------------

    private void videoLoop(Pipeline p) {
        MediaCodec c = p.vCodec;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean eos = false;
        boolean eosSent = false;
        long deadline = -1;
        long lastFrameAt = SystemClock.elapsedRealtime();
        boolean stallWarned = false;
        while (!eos) {
            try {
                int idx = c.dequeueOutputBuffer(info, 15000);
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized (p.lock) {
                        p.vFormat = c.getOutputFormat();
                        p.vReady = true;
                    }
                    maybeStart(p);
                    continue;
                }
                if (idx >= 0) {
                    ByteBuffer b = c.getOutputBuffer(idx);
                    if (b != null && info.size > 0
                            && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        if (!p.videoFirst) {
                            p.videoFirst = true;
                            log("first video frame");
                        }
                        lastFrameAt = SystemClock.elapsedRealtime();
                        stallWarned = false;
                        writeSample(p, false, b, info);
                    }
                    c.releaseOutputBuffer(idx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) eos = true;
                    continue;
                }
                if (!p.stop && !stallWarned
                        && SystemClock.elapsedRealtime() - lastFrameAt > 5000) {
                    stallWarned = true;
                    log("WARN no video frames for 5s (display may be off or capture paused)");
                }
                if (p.stop) {
                    if (!eosSent) {
                        try {
                            c.signalEndOfInputStream();
                        } catch (Throwable ignore) {
                        }
                        eosSent = true;
                        deadline = SystemClock.elapsedRealtime() + 2000;
                    } else if (SystemClock.elapsedRealtime() > deadline) {
                        break;
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "videoLoop: " + t, t);
                log("videoLoop ERROR: " + Log.getStackTraceString(t));
                break;
            }
        }
        log("videoLoop exit eos=" + eos + " stop=" + p.stop);
        if (!eos && !p.stop) {
            log("videoLoop unexpected end -> auto stop");
            ui.post(new Runnable() {
                public void run() {
                    if (recording) {
                        lastMessage = "画面编码异常，已自动停止";
                        stopRecording();
                    }
                }
            });
        }
    }

    private void audioLoop(Pipeline p) {
        final int frameBytes = ACH * 2;
        MediaCodec c = p.aCodec;
        AudioRecord rec = p.record;
        byte[] pcm = new byte[8192];
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long frames = 0;
        boolean eos = false;
        boolean eosSent = false;
        long deadline = -1;
        // v1.1: 与视频首帧对齐——等第一帧视频真正出来再开始收音，最多等 3 秒
        long waitStart = SystemClock.elapsedRealtime();
        while (!p.videoFirst && !p.stop && SystemClock.elapsedRealtime() - waitStart < 3000) {
            sleep(5);
        }
        if (p.stop) return;
        if (!p.videoFirst) log("audio wait timeout, start anyway");
        try {
            rec.startRecording();
            log("audio recording started (waited " + (SystemClock.elapsedRealtime() - waitStart) + "ms)");
        } catch (Throwable t) {
            Log.w(TAG, "audio start failed: " + t);
            log("audio start failed: " + t);
            return;
        }
        while (!eos) {
            try {
                if (!p.stop) {
                    int n = rec.read(pcm, 0, pcm.length);
                    if (n > 0) {
                        long pts = frames * 1_000_000L / ARATE;
                        frames += n / frameBytes;
                        int in = c.dequeueInputBuffer(10000);
                        if (in >= 0) {
                            ByteBuffer ib = c.getInputBuffer(in);
                            if (ib != null) {
                                ib.clear();
                                ib.put(pcm, 0, n);
                                c.queueInputBuffer(in, 0, n, pts, 0);
                            } else {
                                c.queueInputBuffer(in, 0, 0, pts, 0);
                            }
                        }
                    } else if (n == AudioRecord.ERROR_DEAD_OBJECT
                            || n == AudioRecord.ERROR_INVALID_OPERATION) {
                        break;
                    } else {
                        sleep(5);
                    }
                } else if (!eosSent) {
                    try {
                        c.signalEndOfInputStream();
                    } catch (Throwable ignore) {
                    }
                    eosSent = true;
                    deadline = SystemClock.elapsedRealtime() + 1500;
                }
                while (true) {
                    int out = c.dequeueOutputBuffer(info, 0);
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        synchronized (p.lock) {
                            p.aFormat = c.getOutputFormat();
                            p.aReady = true;
                        }
                        maybeStart(p);
                        continue;
                    }
                    if (out < 0) break;
                    ByteBuffer ob = c.getOutputBuffer(out);
                    if (ob != null && info.size > 0
                            && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        writeSample(p, true, ob, info);
                    }
                    c.releaseOutputBuffer(out, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        eos = true;
                        break;
                    }
                }
                if (p.stop && eosSent && SystemClock.elapsedRealtime() > deadline) break;
            } catch (Throwable t) {
                Log.e(TAG, "audioLoop: " + t, t);
                log("audioLoop ERROR: " + Log.getStackTraceString(t));
                break;
            }
        }
        log("audioLoop exit stop=" + p.stop);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignore) {
        }
    }

    private void writeSample(Pipeline p, boolean audio, ByteBuffer buf, MediaCodec.BufferInfo info) {
        if (info.size <= 0) return;
        if (audio) {
            if (p.aBase < 0) p.aBase = info.presentationTimeUs;
            long pts = info.presentationTimeUs - p.aBase;
            if (pts <= p.lastA) pts = p.lastA + 1000;
            p.lastA = pts;
            info.presentationTimeUs = pts;
        } else {
            if (p.vBase < 0) p.vBase = info.presentationTimeUs;
            long pts = info.presentationTimeUs - p.vBase;
            if (pts <= p.lastV) pts = p.lastV + 1000;
            p.lastV = pts;
            info.presentationTimeUs = pts;
        }
        waitForMuxer(p);
        synchronized (p.lock) {
            if (!p.started) return;
            int track = audio ? p.aTrack : p.vTrack;
            if (track < 0) return;
            try {
                buf.position(info.offset);
                buf.limit(info.offset + info.size);
                p.muxer.writeSampleData(track, buf, info);
            } catch (Throwable t) {
                Log.w(TAG, "writeSample: " + t);
            }
        }
    }

    private void waitForMuxer(Pipeline p) {
        long t0 = SystemClock.elapsedRealtime();
        synchronized (p.lock) {
            maybeStartLocked(p);
            while (!p.started && !p.stop) {
                try {
                    p.lock.wait(20);
                } catch (InterruptedException e) {
                    return;
                }
                if (p.audioOn && !p.aReady && SystemClock.elapsedRealtime() - t0 > 1500) {
                    p.audioOn = false;
                }
                maybeStartLocked(p);
            }
        }
    }

    private void maybeStart(Pipeline p) {
        synchronized (p.lock) {
            maybeStartLocked(p);
        }
    }

    private void maybeStartLocked(Pipeline p) {
        if (p.started || p.muxer == null || !p.vReady) return;
        if (p.audioOn && !p.aReady) return;
        try {
            p.vTrack = p.muxer.addTrack(p.vFormat);
            if (p.audioOn) p.aTrack = p.muxer.addTrack(p.aFormat);
            p.muxer.start();
            p.started = true;
            p.lock.notifyAll();
        } catch (Throwable t) {
            Log.e(TAG, "muxer start: " + t, t);
            p.stop = true;
        }
    }

    // ---------------- 尺寸 / 旋转 ----------------

    private int[] geometry() {
        Point pt = new Point();
        Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
        d.getRealSize(pt);
        int rot = d.getRotation();
        int w = pt.x;
        int h = pt.y;
        if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
            int t = w;
            w = h;
            h = t;
        }
        int shortSide = Math.min(w, h);
        int targetShort;
        int fps;
        if (quality == 0) {
            targetShort = 540;
            fps = 24;
        } else if (quality == 2) {
            targetShort = shortSide;
            fps = 30;
        } else {
            targetShort = 720;
            fps = 30;
        }
        double sc = targetShort / (double) shortSide;
        int ew = even((int) Math.round(w * sc));
        int eh = even((int) Math.round(h * sc));
        long br = (long) (ew * (double) eh * fps * 0.20);
        br = Math.max(3_000_000L, Math.min(30_000_000L, br));
        int dpi = (int) Math.round(getResources().getDisplayMetrics().densityDpi * sc);
        if (dpi < 120) dpi = 120;
        return new int[]{ew, eh, dpi, fps, (int) br};
    }

    private static int even(int v) {
        if (v < 2) return 2;
        return (v % 2 == 0) ? v : v - 1;
    }

    private final Runnable rotationCheck = new Runnable() {
        public void run() {
            if (!recording || restarting) return;
            int[] g = geometry();
            log("rotationCheck geometry=" + g[0] + "x" + g[1] + " cur=" + curW + "x" + curH);
            if (g[0] == curW && g[1] == curH) return;
            restarting = true;
            lastMessage = "屏幕方向变化，正在切换…";
            broadcast();
            doRestart();
        }
    };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        public void onDisplayAdded(int displayId) {
        }

        public void onDisplayRemoved(int displayId) {
        }

        public void onDisplayChanged(int displayId) {
            if (displayId != Display.DEFAULT_DISPLAY) return;
            log("displayChanged id=" + displayId + " recording=" + recording);
            if (!recording || restarting) return;
            // 旋转事件有时早于实际分辨率变化，延迟一点再比对
            ui.removeCallbacks(rotationCheck);
            ui.postDelayed(rotationCheck, 250);
        }
    };

    private void doRestart() {
        log("doRestart begin");
        try {
            stopPipeline(false, false);
            startPipeline();
            lastMessage = "录制中 · " + lastFile;
            log("doRestart done file=" + lastFile);
            broadcast();
        } catch (Throwable t) {
            Log.e(TAG, "restart failed", t);
            log("doRestart FAILED: " + Log.getStackTraceString(t));
            recording = false;
            lastMessage = "切换方向失败，录制已停止";
            try {
                stopPipeline(true, false);
                releaseProjection();
            } catch (Throwable ignore) {
            }
            ui.removeCallbacks(ticker);
            broadcast();
            stopForeground(true);
            stopSelf();
        } finally {
            restarting = false;
        }
    }

    // ---------------- 通知 ----------------

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "录屏状态",
                NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        ch.setSound(null, null);
        ch.enableVibration(false);
        ch.setDescription("录制中的静默提示：不弹窗、不响铃、不挡画面");
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification() {
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle("静录 · 录制中")
                .setContentText("0:00 · 点此停止")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(pi)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setPriority(Notification.PRIORITY_LOW)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel, "停止", stopIntent()).build())
                .build();
    }

    private PendingIntent stopIntent() {
        return PendingIntent.getService(this, 1,
                new Intent(this, RecorderService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void updateNotif() {
        try {
            long sec = Math.max(0, (SystemClock.elapsedRealtime() - startElapsed) / 1000);
            String t = String.format(Locale.US, "%d:%02d", sec / 60, sec % 60);
            Notification n = new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(android.R.drawable.presence_video_online)
                    .setContentTitle("静录 · 录制中")
                    .setContentText(t + (audioWanted ? " · 含游戏声" : " · 无声音")
                            + " · " + curW + "×" + curH)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setShowWhen(false)
                    .setCategory(Notification.CATEGORY_SERVICE)
                    .setPriority(Notification.PRIORITY_LOW)
                    .addAction(new Notification.Action.Builder(
                            android.R.drawable.ic_menu_close_clear_cancel, "停止", stopIntent()).build())
                    .build();
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NOTIF_ID, n);
        } catch (Throwable ignore) {
        }
    }

    private void broadcast() {
        try {
            Intent i = new Intent(ACTION_STATE);
            i.setPackage(getPackageName());
            sendBroadcast(i);
        } catch (Throwable ignore) {
        }
    }

    private final MediaProjection.Callback callback = new MediaProjection.Callback() {
        @Override
        public void onStop() {
            Log.w(TAG, "projection stopped by system");
            if (recording) {
                lastMessage = "系统结束了录屏，文件已保存";
                ui.post(new Runnable() {
                    public void run() {
                        stopRecording();
                    }
                });
            }
        }
    };

    @Override
    public void onDestroy() {
        try {
            recording = false;
            stopPipeline(false, true);
            releaseProjection();
        } catch (Throwable ignore) {
        }
        ui.removeCallbacks(ticker);
        exportLog();
        super.onDestroy();
    }

    private static void join(Thread t, long ms) {
        if (t == null) return;
        try {
            t.join(ms);
        } catch (InterruptedException ignore) {
        }
    }
}
