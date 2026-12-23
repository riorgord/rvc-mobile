package com.rvc.app.shizuku;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Looper;
import android.os.Process;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Random;

/**
 * 在官方 Shizuku 拉起的 root app_process 中运行（uid=0）。
 *
 * 职责：
 *   1. 通过隐藏 API 创建 system context 并注册仅匹配目标 UID 的 recorder loopback AudioPolicy；
 *   2. 用 AudioPolicy.createAudioTrackSource 创建注入 AudioTrack；
 *   3. 以目标 App 的 attribution（uid + package）打开 uid=0 的 MIC AudioRecord，
 *      通过 socket 把 48k mono PCM16 原始麦克风音频发给 App 做 RVC；
 *   4. 从 App（loopback socket）接收完成 RVC 变声的 48k mono PCM16，
 *      转 stereo 写入注入轨道；空闲/全零时写入约 -80dBFS 的舒适底噪，
 *      避免微信等目标 App 把全零 PCM 当成“麦克风被禁用”；
 *   5. 退出/断开/被系统杀死时释放策略，目标 App 自动恢复真实麦克风（fail-open）。
 *
 * attribution 伪装使 AOSP 的 AttributionSource.checkCallingUid() 仍接受 root（uid=0），
 * 同时 AudioFlinger 会把该采集端口识别为可忽略 MIUI 静音的 appType，从而在微信并发录音时
 * 仍能拿到真实麦克风 PCM。该采集不注册任何系统 hook，也不修改 MIUI/系统分区。
 */
public final class ShizukuMicHelper {
    private static final int SR = 48000;
    private static final int FRAME_SAMPLES = 960; // 20ms @48k
    private static final int STEREO_BYTES_PER_FRAME = 4;
    private static final int CHUNK_STEREO_BYTES = FRAME_SAMPLES * STEREO_BYTES_PER_FRAME;
    // 低延迟注入：最多保留 2 个 370ms 真实音频块（约 0.74s）。旧机架由音频回调实时
    // 消费、每段清队列；这里不能沿用 1MB(约10.9s) 上限，否则消费略慢时会越积越久。
    private static final int MAX_QUEUE_BYTES = 2 * 17760 * 2;
    private static final int MAX_FRAME_BYTES = 4 * 1024 * 1024;

    private static final int TYPE_SET_TARGET = 1;
    private static final int TYPE_AUDIO = 2;
    private static final int TYPE_STOP = 3;
    private static final int TYPE_CAPTURE = 5;

    private static final int TYPE_HELLO = 10;
    private static final int TYPE_TARGET_OK = 11;
    private static final int TYPE_TARGET_ERR = 12;
    private static final int TYPE_FATAL = 13;
    private static final int TYPE_BYE = 14;

    private static final Object lock = new Object();
    private static final Object outLock = new Object();
    private static final Object captureLock = new Object();
    private static final ArrayDeque<byte[]> queue = new ArrayDeque<>();
    private static final Random noiseRnd = new Random();

    private static Context sysCtx;
    private static AudioManager audioManager;
    private static Object policy;
    private static Object mix;
    private static AudioTrack track;
    private static DataOutputStream out;
    private static Socket socketRef;
    private static int queueBytes = 0;
    private static long droppedAudioChunks = 0L;
    private static long idleSkippedChunks = 0L;
    private static long recordingStarts = 0L;
    private static long recordingStops = 0L;
    private static long epochDroppedChunks = 0L;
    private static long recordingPollErrors = 0L;
    private static volatile int capturePortId = -1;
    private static volatile boolean targetRecording = false;
    private static volatile int recordingEpoch = 0;
    private static volatile boolean running = false;
    private static volatile boolean captureRunning = false;
    private static AudioRecord captureRec;
    private static Thread captureThread;
    private static volatile int currentTargetUid = -1;

    private ShizukuMicHelper() {
    }

    public static void main(String[] args) {
        try {
            if (args.length > 0 && "--probe".equals(args[0])) {
                runProbe();
            } else if (args.length > 0 && "--capture-probe".equals(args[0])) {
                runCaptureProbe(args);
            } else if (args.length > 0 && "--loopback-probe".equals(args[0])) {
                runLoopbackProbe(args);
            } else if (args.length >= 2) {
                int port = Integer.parseInt(args[0]);
                runMain(port, args[1]);
            } else {
                log("usage: ShizukuMicHelper --probe | --capture-probe [seconds] | <port> <token>");
            }
        } catch (Throwable t) {
            log("FATAL " + t);
        }
        System.out.flush();
        System.exit(0);
    }

    private static void runProbe() {
        exposeHiddenApis();
        Looper.prepareMainLooper();
        int perm = -999;
        try {
            Context ctx = makeSystemContext();
            if (ctx == null) throw new IllegalStateException("system context null");
            perm = ctx.checkPermission("android.permission.MODIFY_AUDIO_ROUTING",
                    Process.myPid(), Process.myUid());
        } catch (Throwable t) {
            log("PROBE_ERR " + t);
        }
        // 固定格式供 App 解析；System.out 由 App 进程读取。
        System.out.println("P| PROBE uid=" + Process.myUid() + " perm=" + perm
                + " sdk=" + Build.VERSION.SDK_INT);
        System.out.flush();
    }

    /**
     * 一次性诊断探针：直接在 uid=0 的 helper 进程里开 48k mono PCM16 MIC AudioRecord，
     * 每秒打印 RMS/peak 以及当前活跃录音配置（uid/port/source/silenced）。
     * 用于验证“MIUI 只静音普通 App uid、对 root/audioserver 采集不静音”的假设。
     * 不参与正式语音链路，不带 socket/policy。
     */
    private static void runCaptureProbe(String[] args) {
        int seconds = 120;
        int source = MediaRecorder.AudioSource.MIC;
        Boolean privacySensitive = null;
        int spoofUid = -1;
        String spoofPkg = null;
        if (args.length >= 2) {
            try {
                seconds = Math.max(5, Integer.parseInt(args[1]));
            } catch (Throwable ignored) {
            }
        }
        if (args.length >= 3) {
            try {
                source = Integer.parseInt(args[2]);
            } catch (Throwable ignored) {
            }
        }
        if (args.length >= 4) {
            privacySensitive = "1".equals(args[3]) || "true".equalsIgnoreCase(args[3]);
        }
        if (args.length >= 5) {
            try {
                spoofUid = Integer.parseInt(args[4]);
            } catch (Throwable ignored) {
            }
        }
        if (args.length >= 6) {
            spoofPkg = args[5];
        }
        AudioRecord rec = null;
        try {
            exposeHiddenApis();
            Looper.prepareMainLooper();
            Context ctx = makeSystemContext();
            if (ctx == null) throw new IllegalStateException("system context null");
            int permRecord = ctx.checkPermission("android.permission.RECORD_AUDIO",
                    Process.myPid(), Process.myUid());
            int permRoute = ctx.checkPermission("android.permission.MODIFY_AUDIO_ROUTING",
                    Process.myPid(), Process.myUid());
            int permCaptureOut = ctx.checkPermission("android.permission.CAPTURE_AUDIO_OUTPUT",
                    Process.myPid(), Process.myUid());
            log("PROBE_START uid=" + Process.myUid() + " pid=" + Process.myPid()
                    + " sdk=" + Build.VERSION.SDK_INT + " secs=" + seconds
                    + " source=" + source
                    + " privacySensitive=" + privacySensitive
                    + " opPkg=" + ctx.getOpPackageName());
            log("PROBE_PERM RECORD_AUDIO=" + permRecord
                    + " MODIFY_AUDIO_ROUTING=" + permRoute
                    + " CAPTURE_AUDIO_OUTPUT=" + permCaptureOut);
            Context recCtx = ctx;
            if (spoofUid >= 0) {
                String pkg = spoofPkg != null ? spoofPkg : "android";
                Class<?> asb = Class.forName("android.content.AttributionSource$Builder");
                Object bld = asb.getConstructor(int.class).newInstance(spoofUid);
                bld = bld.getClass().getMethod("setPackageName", String.class).invoke(bld, pkg);
                final AttributionSource spoof = (AttributionSource)
                        bld.getClass().getMethod("build").invoke(bld);
                log("PROBE_SPOOF attribution=" + spoof);
                recCtx = new ContextWrapper(ctx) {
                    @Override
                    public AttributionSource getAttributionSource() {
                        return spoof;
                    }
                };
            }

            int minBuf = AudioRecord.getMinBufferSize(SR,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) throw new IllegalStateException("getMinBufferSize=" + minBuf);
            int bufBytes = Math.max(minBuf * 2, SR * 2);
            AudioFormat fmt = new AudioFormat.Builder()
                    .setSampleRate(SR)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build();
            AudioRecord.Builder b = new AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(bufBytes);
            if (privacySensitive != null) {
                try {
                    b.getClass().getMethod("setPrivacySensitive", boolean.class).invoke(b, privacySensitive);
                    log("PROBE privacySensitive=" + privacySensitive);
                } catch (Throwable t) {
                    log("PROBE setPrivacySensitive_err " + t);
                }
            } else {
                log("PROBE privacySensitive=default");
            }
            try {
                b.getClass().getMethod("setContext", Context.class).invoke(b, recCtx);
                log("PROBE setContext ok");
            } catch (Throwable t) {
                log("PROBE setContext_err " + t);
            }

            rec = b.build();
            if (rec == null) throw new IllegalStateException("AudioRecord null");
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                int st = rec.getState();
                throw new IllegalStateException("AudioRecord not initialized state=" + st);
            }
            String portStr = "?";
            try {
                portStr = String.valueOf(AudioRecord.class.getMethod("getPortId").invoke(rec));
            } catch (Throwable t) {
                portStr = "err:" + t.getClass().getSimpleName();
            }
            rec.startRecording();
            if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException("startRecording failed recState="
                        + rec.getRecordingState());
            }
            String sessionStr = "?";
            try {
                sessionStr = String.valueOf(AudioRecord.class.getMethod("getSessionId").invoke(rec));
            } catch (Throwable t) {
                sessionStr = "err:" + t.getClass().getSimpleName();
            }
            log("PROBE_STARTED state=" + rec.getState() + " recState=" + rec.getRecordingState()
                    + " session=" + sessionStr + " sr=" + rec.getSampleRate()
                    + " ch=" + rec.getChannelCount() + " buf=" + bufBytes
                    + " portId=" + portStr);

            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            Class<?> cfgCls = Class.forName("android.media.AudioRecordingConfiguration");
            Method getUid = cfgCls.getMethod("getClientUid");
            Method getPort = cfgCls.getMethod("getClientPortId");
            Method getSrc = cfgCls.getMethod("getClientAudioSource");
            Method getSil = cfgCls.getMethod("isClientSilenced");

            short[] buf = new short[FRAME_SAMPLES];
            long endMs = System.currentTimeMillis() + seconds * 1000L;
            long dbgMs = System.currentTimeMillis();
            long dbgSamples = 0L;
            long dbgSq = 0L;
            int dbgPeak = 0;
            long totalSamples = 0L;
            while (System.currentTimeMillis() < endMs) {
                int n = rec.read(buf, 0, buf.length, AudioRecord.READ_BLOCKING);
                if (n < 0) {
                    log("PROBE_READ_ERR " + n);
                    break;
                }
                for (int i = 0; i < n; i++) {
                    int s = buf[i];
                    dbgSq += (long) s * s;
                    if (s > dbgPeak) dbgPeak = s;
                    if (-s > dbgPeak) dbgPeak = -s;
                }
                dbgSamples += n;
                totalSamples += n;
                long now = System.currentTimeMillis();
                if (now - dbgMs >= 1000L) {
                    double rms = dbgSamples > 0 ? Math.sqrt((double) dbgSq / dbgSamples) : 0.0;
                    StringBuilder cfgs = new StringBuilder();
                    try {
                        List<?> configs = am.getActiveRecordingConfigurations();
                        if (configs == null || configs.isEmpty()) {
                            cfgs.append("none");
                        } else {
                            for (Object c : configs) {
                                if (c == null) continue;
                                Object uid = getUid.invoke(c);
                                Object port = getPort.invoke(c);
                                Object src = getSrc.invoke(c);
                                Object sil = getSil.invoke(c);
                                if (cfgs.length() > 0) cfgs.append(',');
                                cfgs.append(uid).append(':').append(port).append(':')
                                        .append(src).append(':').append(sil);
                            }
                        }
                    } catch (Throwable t) {
                        cfgs.append("err=").append(t.getClass().getSimpleName());
                    }
                    log("PROBE rms=" + String.format(java.util.Locale.US, "%.1f", rms)
                            + " peak=" + dbgPeak + " samples=" + dbgSamples
                            + " total=" + totalSamples + " cfg=" + cfgs);
                    dbgMs = now;
                    dbgSamples = 0L;
                    dbgSq = 0L;
                    dbgPeak = 0;
                }
            }
            log("PROBE_DONE total=" + totalSamples);
        } catch (Throwable t) {
            log("PROBE_FATAL " + t);
            StackTraceElement[] st = t.getStackTrace();
            if (st != null) {
                for (int i = 0; i < Math.min(st.length, 8); i++) {
                    log("PROBE_AT " + st[i]);
                }
            }
            Throwable c = t.getCause();
            if (c != null) log("PROBE_CAUSE " + c);
        } finally {
            if (rec != null) {
                try {
                    rec.stop();
                } catch (Throwable ignored) {
                }
                try {
                    rec.release();
                } catch (Throwable ignored) {
                }
            }
            log("PROBE_EXIT");
        }
    }

    /**
     * Probe: register the real recorder loopback mix for targetUid, then capture
     * AUDIO_SOURCE_REMOTE_SUBMIX (source 8) as uid 0 and report RMS/active configs.
     * Used to test whether a recorder mix can route mic input to remote submix
     * without MIUI silencing the helper capture port.
     */
    private static void runLoopbackProbe(String[] args) {
        int seconds = 30;
        int targetUid = 10248;
        if (args.length >= 2) {
            try {
                seconds = Math.max(5, Integer.parseInt(args[1]));
            } catch (Throwable ignored) {
            }
        }
        if (args.length >= 3) {
            try {
                targetUid = Integer.parseInt(args[2]);
            } catch (Throwable ignored) {
            }
        }
        AudioRecord rec = null;
        try {
            exposeHiddenApis();
            Looper.prepareMainLooper();
            sysCtx = makeSystemContext();
            if (sysCtx == null) throw new IllegalStateException("system context null");
            audioManager = (AudioManager) sysCtx.getSystemService(Context.AUDIO_SERVICE);
            if (audioManager == null) throw new IllegalStateException("AudioManager null");
            log("LOOPBACK_START uid=" + Process.myUid() + " pid=" + Process.myPid()
                    + " secs=" + seconds + " targetUid=" + targetUid);
            registerPolicyLocked(targetUid);

            int minBuf = AudioRecord.getMinBufferSize(SR,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufBytes = Math.max(minBuf * 2, SR * 2);
            AudioFormat fmt = new AudioFormat.Builder()
                    .setSampleRate(SR)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build();
            AudioRecord.Builder b = new AudioRecord.Builder()
                    .setAudioSource(8) // MediaRecorder.AudioSource.REMOTE_SUBMIX
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(bufBytes);
            try {
                b.getClass().getMethod("setContext", Context.class).invoke(b, sysCtx);
            } catch (Throwable t) {
                log("LOOPBACK setContext_err " + t);
            }
            rec = b.build();
            if (rec == null || rec.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IllegalStateException("AudioRecord not init state="
                        + (rec == null ? -1 : rec.getState()));
            }
            String portStr = "?";
            try {
                portStr = String.valueOf(AudioRecord.class.getMethod("getPortId").invoke(rec));
            } catch (Throwable t) {
                portStr = "err:" + t.getClass().getSimpleName();
            }
            rec.startRecording();
            log("LOOPBACK_REC_STARTED state=" + rec.getState()
                    + " recState=" + rec.getRecordingState()
                    + " buf=" + bufBytes + " portId=" + portStr);

            Class<?> cfgCls = Class.forName("android.media.AudioRecordingConfiguration");
            Method getUid = cfgCls.getMethod("getClientUid");
            Method getPort = cfgCls.getMethod("getClientPortId");
            Method getSrc = cfgCls.getMethod("getClientAudioSource");
            Method getSil = cfgCls.getMethod("isClientSilenced");

            short[] buf = new short[FRAME_SAMPLES];
            long endMs = System.currentTimeMillis() + seconds * 1000L;
            long dbgMs = System.currentTimeMillis();
            long dbgSamples = 0L;
            long dbgSq = 0L;
            int dbgPeak = 0;
            long totalSamples = 0L;
            while (System.currentTimeMillis() < endMs) {
                int n = rec.read(buf, 0, buf.length, AudioRecord.READ_BLOCKING);
                if (n < 0) {
                    log("LOOPBACK_READ_ERR " + n);
                    break;
                }
                for (int i = 0; i < n; i++) {
                    int s = buf[i];
                    dbgSq += (long) s * s;
                    if (s > dbgPeak) dbgPeak = s;
                    if (-s > dbgPeak) dbgPeak = -s;
                }
                dbgSamples += n;
                totalSamples += n;
                long now = System.currentTimeMillis();
                if (now - dbgMs >= 1000L) {
                    double rms = dbgSamples > 0 ? Math.sqrt((double) dbgSq / dbgSamples) : 0.0;
                    StringBuilder cfgs = new StringBuilder();
                    try {
                        List<?> configs = audioManager.getActiveRecordingConfigurations();
                        if (configs == null || configs.isEmpty()) {
                            cfgs.append("none");
                        } else {
                            for (Object c : configs) {
                                if (c == null) continue;
                                if (cfgs.length() > 0) cfgs.append(',');
                                cfgs.append(getUid.invoke(c)).append(':')
                                        .append(getPort.invoke(c)).append(':')
                                        .append(getSrc.invoke(c)).append(':')
                                        .append(getSil.invoke(c));
                            }
                        }
                    } catch (Throwable t) {
                        cfgs.append("err=").append(t.getClass().getSimpleName());
                    }
                    log("LOOPBACK rms=" + String.format(java.util.Locale.US, "%.1f", rms)
                            + " peak=" + dbgPeak + " samples=" + dbgSamples
                            + " total=" + totalSamples + " cfg=" + cfgs);
                    dbgMs = now;
                    dbgSamples = 0L;
                    dbgSq = 0L;
                    dbgPeak = 0;
                }
            }
            log("LOOPBACK_DONE total=" + totalSamples);
        } catch (Throwable t) {
            log("LOOPBACK_FATAL " + t);
            StackTraceElement[] st = t.getStackTrace();
            if (st != null) {
                for (int i = 0; i < Math.min(st.length, 8); i++) log("LOOPBACK_AT " + st[i]);
            }
            Throwable c = t.getCause();
            if (c != null) log("LOOPBACK_CAUSE " + c);
        } finally {
            if (rec != null) {
                try {
                    rec.stop();
                } catch (Throwable ignored) {
                }
                try {
                    rec.release();
                } catch (Throwable ignored) {
                }
            }
            synchronized (lock) {
                cleanupPolicyLocked();
            }
            log("LOOPBACK_EXIT");
        }
    }

    private static void runMain(int port, String token) {
        Socket sock = null;
        Thread writer = null;
        try {
            exposeHiddenApis();
            Looper.prepareMainLooper();
            sysCtx = makeSystemContext();
            if (sysCtx == null) throw new IllegalStateException("system context null");
            audioManager = (AudioManager) sysCtx.getSystemService(Context.AUDIO_SERVICE);
            if (audioManager == null) throw new IllegalStateException("AudioManager null");
            int perm = sysCtx.checkPermission("android.permission.MODIFY_AUDIO_ROUTING",
                    Process.myPid(), Process.myUid());
            log("START uid=" + Process.myUid() + " pid=" + Process.myPid()
                    + " sdk=" + Build.VERSION.SDK_INT + " perm=" + perm + " port=" + port);

            sock = new Socket();
            socketRef = sock;
            sock.connect(new InetSocketAddress("127.0.0.1", port), 5000);
            sock.setTcpNoDelay(true);
            DataInputStream in = new DataInputStream(new BufferedInputStream(sock.getInputStream()));
            out = new DataOutputStream(new BufferedOutputStream(sock.getOutputStream()));

            sendText(TYPE_HELLO, "token=" + token + " uid=" + Process.myUid()
                    + " perm=" + perm + " sdk=" + Build.VERSION.SDK_INT);

            if (perm != PackageManager.PERMISSION_GRANTED) {
                String msg = "need_root: MODIFY_AUDIO_ROUTING perm=" + perm
                        + " uid=" + Process.myUid();
                log("FATAL " + msg);
                sendText(TYPE_FATAL, msg);
                return;
            }
            if (Process.myUid() != 0) {
                String msg = "need_root: helper uid=" + Process.myUid()
                        + "；请在 Shizuku 中启用 Root 模式";
                log("FATAL " + msg);
                sendText(TYPE_FATAL, msg);
                return;
            }

            running = true;
            writer = new Thread(ShizukuMicHelper::writerLoop, "shizuku-mic-writer");
            writer.setDaemon(true);
            writer.start();
            Thread recMon = new Thread(ShizukuMicHelper::recordingMonitorLoop,
                    "shizuku-mic-recmon");
            recMon.setDaemon(true);
            recMon.start();

            while (running) {
                int type;
                try {
                    type = in.readInt();
                } catch (EOFException e) {
                    log("EOF from app");
                    break;
                }
                int len = in.readInt();
                if (len < 0 || len > MAX_FRAME_BYTES) {
                    throw new IOException("bad frame len=" + len);
                }
                byte[] payload = new byte[len];
                if (len > 0) in.readFully(payload);
                if (type == TYPE_SET_TARGET) {
                    if (len < 4) {
                        log("SET_TARGET short payload=" + len);
                        continue;
                    }
                    int uid = ByteBuffer.wrap(payload).getInt();
                    String pkg = len > 4
                            ? new String(payload, 4, len - 4, StandardCharsets.UTF_8)
                            : "";
                    handleSetTarget(uid, pkg);
                } else if (type == TYPE_AUDIO) {
                    enqueueAudio(payload);
                } else if (type == TYPE_STOP) {
                    log("STOP from app");
                    try {
                        sendText(TYPE_BYE, "bye");
                    } catch (Throwable ignored) {
                    }
                    break;
                } else {
                    log("UNKNOWN type=" + type + " len=" + len);
                }
            }
        } catch (Throwable t) {
            log("EXIT_ERR " + t);
            try {
                sendText(TYPE_FATAL, String.valueOf(t));
            } catch (Throwable ignored) {
            }
        } finally {
            running = false;
            stopCapture();
            synchronized (lock) {
                cleanupPolicyLocked();
                queue.clear();
                queueBytes = 0;
                lock.notifyAll();
            }
            try {
                if (out != null) {
                    synchronized (outLock) {
                        out.flush();
                    }
                }
            } catch (Throwable ignored) {
            }
            try {
                if (sock != null) sock.close();
            } catch (Throwable ignored) {
            }
            log("EXIT");
        }
    }

    // ---------------- target / policy ----------------

    private static void handleSetTarget(int uid, String requestedPkg) {
        log("SET_TARGET uid=" + uid + " pkg=" + requestedPkg);
        boolean ok = false;
        String err = null;
        AudioRecord newRec = null;
        String targetPkg = null;
        // 旧目标的采集先停掉；stopCapture 会 join 采集线程，必须在 lock 外执行。
        stopCapture();
        synchronized (lock) {
            cleanupPolicyLocked();
            queue.clear();
            queueBytes = 0;
            // 切换目标等于旧录音段结束：清队列并让 writer 丢弃旧 generation 的在途输出。
            targetRecording = false;
            recordingEpoch++;
            try {
                targetPkg = resolveTargetPackage(uid, requestedPkg);
                registerPolicyLocked(uid);
                currentTargetUid = uid;
                newRec = openCaptureRecord(uid, targetPkg);
                synchronized (captureLock) {
                    captureRec = newRec;
                }
                ok = true;
            } catch (Throwable t) {
                err = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                log("TARGET_ERR uid=" + uid + " err=" + err);
                log("TARGET_ERR_STACK " + t);
                StackTraceElement[] st = t.getStackTrace();
                if (st != null) {
                    for (int i = 0; i < Math.min(st.length, 8); i++) log("TARGET_ERR_AT " + st[i]);
                }
                if (newRec != null) {
                    try {
                        newRec.release();
                    } catch (Throwable ignored) {
                    }
                    synchronized (captureLock) {
                        if (captureRec == newRec) captureRec = null;
                    }
                }
                cleanupPolicyLocked();
            }
            lock.notifyAll();
        }
        try {
            if (ok) {
                sendText(TYPE_TARGET_OK, "uid=" + uid);
                startCaptureThread(newRec, uid, targetPkg);
            } else {
                sendText(TYPE_TARGET_ERR, "uid=" + uid + " err=" + (err == null ? "unknown" : err));
            }
        } catch (Throwable t) {
            log("ACK_ERR " + t);
            running = false;
            closeSocketQuietly();
        }
    }

    private static String resolveTargetPackage(int uid, String requestedPkg) {
        String pkg = requestedPkg == null ? "" : requestedPkg.trim();
        if (!pkg.isEmpty()) return pkg;
        try {
            String[] pkgs = sysCtx.getPackageManager().getPackagesForUid(uid);
            if (pkgs != null && pkgs.length > 0 && pkgs[0] != null && !pkgs[0].isEmpty()) {
                log("TARGET_PKG resolved uid=" + uid + " pkg=" + pkgs[0]);
                return pkgs[0];
            }
        } catch (Throwable t) {
            log("TARGET_PKG_ERR uid=" + uid + " " + t);
        }
        throw new IllegalStateException("cannot resolve target package for uid=" + uid);
    }

    /**
     * 以目标 App 的 attribution（uid + package）打开真实麦克风采集。
     * AudioRecord 的 AudioPolicy client uid 仍是调用者 root(0)，所以不会命中目标 App 的
     * recorder loopback mix；MIUI 静音却会因 attribution/appType 被 AudioFlinger 忽略。
     */
    private static AudioRecord openCaptureRecord(int targetUid, String targetPkg) throws Exception {
        if (sysCtx == null) throw new IllegalStateException("system context null");
        Class<?> asb = Class.forName("android.content.AttributionSource$Builder");
        Object bld = asb.getConstructor(int.class).newInstance(targetUid);
        bld = bld.getClass().getMethod("setPackageName", String.class).invoke(bld, targetPkg);
        final AttributionSource spoof = (AttributionSource)
                bld.getClass().getMethod("build").invoke(bld);
        Context recCtx = new ContextWrapper(sysCtx) {
            @Override
            public AttributionSource getAttributionSource() {
                return spoof;
            }
        };
        int minBuf = AudioRecord.getMinBufferSize(SR,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) throw new IllegalStateException("getMinBufferSize=" + minBuf);
        int bufBytes = Math.max(minBuf * 2, SR * 2);
        AudioFormat fmt = new AudioFormat.Builder()
                .setSampleRate(SR)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build();
        AudioRecord.Builder b = new AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(bufBytes);
        try {
            b.getClass().getMethod("setPrivacySensitive", boolean.class).invoke(b, false);
        } catch (Throwable t) {
            log("CAP privacySensitive unavailable " + t);
        }
        b.getClass().getMethod("setContext", Context.class).invoke(b, recCtx);
        AudioRecord rec = b.build();
        if (rec == null || rec.getState() != AudioRecord.STATE_INITIALIZED) {
            int state = rec == null ? -1 : rec.getState();
            if (rec != null) {
                try { rec.release(); } catch (Throwable ignored) {}
            }
            throw new IllegalStateException("AudioRecord not initialized state=" + state);
        }
        try {
            rec.startRecording();
            if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException("startRecording failed recState=" + rec.getRecordingState());
            }
        } catch (Throwable t) {
            try { rec.release(); } catch (Throwable ignored) {}
            throw t;
        }
        String portStr = "?";
        int portId = -1;
        try {
            Object pv = AudioRecord.class.getMethod("getPortId").invoke(rec);
            portStr = String.valueOf(pv);
            if (pv instanceof Number) portId = ((Number) pv).intValue();
        } catch (Throwable t) {
            portStr = "err:" + t.getClass().getSimpleName();
        }
        capturePortId = portId;
        log("CAP_OPEN targetUid=" + targetUid + " pkg=" + targetPkg
                + " attributionUid=" + spoof.getUid() + " port=" + portStr
                + " sr=" + SR + " ch=1 buf=" + bufBytes);
        return rec;
    }

    private static void startCaptureThread(AudioRecord rec, int targetUid, String targetPkg) {
        Thread th = new Thread(() -> captureLoop(rec, targetUid), "shizuku-mic-capture");
        th.setDaemon(true);
        synchronized (captureLock) {
            if (captureRec != rec || !running) {
                log("CAP_START_SKIPPED stale rec");
                return;
            }
            captureRunning = true;
            captureThread = th;
        }
        th.start();
        log("CAP_START targetUid=" + targetUid + " pkg=" + targetPkg + " sr=" + SR + " ch=1");
    }

    private static void stopCapture() {
        AudioRecord rec;
        Thread th;
        synchronized (captureLock) {
            captureRunning = false;
            rec = captureRec;
            captureRec = null;
            th = captureThread;
            captureThread = null;
            capturePortId = -1;
        }
        if (rec != null) {
            try {
                rec.stop();
            } catch (Throwable ignored) {
            }
            try {
                rec.release();
            } catch (Throwable ignored) {
            }
        }
        if (th != null && th != Thread.currentThread()) {
            try {
                th.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (rec != null) log("CAP_STOP");
    }

    private static void captureLoop(AudioRecord rec, int targetUid) {
        short[] buf = new short[FRAME_SAMPLES];
        long dbgLastMs = System.currentTimeMillis();
        long dbgSamples = 0L;
        long dbgSq = 0L;
        int dbgPeak = 0;
        try {
            while (running && captureRunning && captureRec == rec) {
                int n = rec.read(buf, 0, buf.length, AudioRecord.READ_BLOCKING);
                if (n < 0) {
                    boolean current;
                    synchronized (captureLock) {
                        current = running && captureRunning && captureRec == rec;
                    }
                    if (current) {
                        log("CAP_READ_ERR " + n);
                        failCapture(rec, "read_err " + n);
                    }
                    break;
                }
                if (n == 0) continue;
                byte[] pcm = new byte[n * 2];
                for (int i = 0; i < n; i++) {
                    int s = buf[i];
                    pcm[i * 2] = (byte) (s & 0xff);
                    pcm[i * 2 + 1] = (byte) ((s >> 8) & 0xff);
                    dbgSq += (long) s * s;
                    if (s > dbgPeak) dbgPeak = s;
                    if (-s > dbgPeak) dbgPeak = -s;
                }
                dbgSamples += n;
                sendBinary(TYPE_CAPTURE, pcm);
                long now = System.currentTimeMillis();
                if (now - dbgLastMs >= 1000L) {
                    double rms = dbgSamples > 0 ? Math.sqrt((double) dbgSq / dbgSamples) : 0.0;
                    log("CAP uid=" + targetUid + " rms=" + String.format(java.util.Locale.US, "%.1f", rms)
                            + " peak=" + dbgPeak + " samples=" + dbgSamples);
                    dbgLastMs = now;
                    dbgSamples = 0L;
                    dbgSq = 0L;
                    dbgPeak = 0;
                }
            }
        } catch (Throwable t) {
            boolean current;
            synchronized (captureLock) {
                current = running && captureRunning && captureRec == rec;
            }
            if (current) {
                log("CAP_ERR " + t);
                failCapture(rec, String.valueOf(t));
            }
        } finally {
            log("CAP_LOOP_EXIT uid=" + targetUid);
        }
    }

    private static void failCapture(AudioRecord rec, String why) {
        synchronized (captureLock) {
            if (captureRec != rec) return;
            captureRunning = false;
        }
        log("CAP_FAIL " + why);
        try {
            sendText(TYPE_FATAL, "capture_failed " + why);
        } catch (Throwable ignored) {
        }
        closeSocketQuietly();
    }

    private static void sendBinary(int type, byte[] payload) throws IOException {
        synchronized (outLock) {
            if (out == null) throw new IOException("socket output null");
            out.writeInt(type);
            out.writeInt(payload.length);
            out.write(payload);
            out.flush();
        }
    }

    private static void registerPolicyLocked(int targetUid) throws Exception {
        Class<?> intCls = int.class;
        Class<?> ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule");
        Class<?> ruleBCls = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        Class<?> mixCls = Class.forName("android.media.audiopolicy.AudioMix");
        Class<?> mixBCls = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        Class<?> polCls = Class.forName("android.media.audiopolicy.AudioPolicy");
        Class<?> polBCls = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");

        Object rb = ruleBCls.getConstructor().newInstance();
        boolean roleSet = false;
        try {
            Method m = ruleBCls.getMethod("setTargetMixRole", intCls);
            m.invoke(rb, ruleCls.getField("MIX_ROLE_INJECTOR").getInt(null));
            roleSet = true;
            log("RULE setTargetMixRole=MIX_ROLE_INJECTOR");
        } catch (Throwable t) {
            log("RULE setTargetMixRole unavailable: " + t);
        }
        if (!roleSet) {
            Method m = ruleBCls.getMethod("setTargetMixType", intCls);
            m.invoke(rb, mixCls.getField("MIX_TYPE_RECORDERS").getInt(null));
            log("RULE setTargetMixType=MIX_TYPE_RECORDERS");
        }
        int ruleUid = ruleCls.getField("RULE_MATCH_UID").getInt(null);
        ruleBCls.getMethod("addMixRule", intCls, Object.class)
                .invoke(rb, ruleUid, Integer.valueOf(targetUid));
        log("RULE addMixRule RULE_MATCH_UID=" + targetUid);
        Object rule = ruleBCls.getMethod("build").invoke(rb);

        AudioFormat fmt = new AudioFormat.Builder()
                .setSampleRate(SR)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build();
        Object mb = mixBCls.getConstructor(ruleCls).newInstance(rule);
        mixBCls.getMethod("setRouteFlags", intCls)
                .invoke(mb, mixCls.getField("ROUTE_FLAG_LOOP_BACK").getInt(null));
        mixBCls.getMethod("setFormat", AudioFormat.class).invoke(mb, fmt);
        Object newMix = mixBCls.getMethod("build").invoke(mb);

        Object pb = polBCls.getConstructor(Context.class).newInstance(sysCtx);
        polBCls.getMethod("addMix", mixCls).invoke(pb, newMix);
        Object newPolicy = polBCls.getMethod("build").invoke(pb);
        Object rc = AudioManager.class.getMethod("registerAudioPolicy", polCls)
                .invoke(audioManager, newPolicy);
        log("POLICY_REGISTER rc=" + rc + " uid=" + targetUid);
        if (!(rc instanceof Integer) || ((Integer) rc) != 0) {
            throw new IllegalStateException("registerAudioPolicy rc=" + rc);
        }
        policy = newPolicy;
        mix = newMix;

        Method createTrack = newPolicy.getClass().getMethod("createAudioTrackSource", mixCls);
        AudioTrack newTrack = (AudioTrack) createTrack.invoke(newPolicy, newMix);
        if (newTrack == null || newTrack.getState() != AudioTrack.STATE_INITIALIZED) {
            throw new IllegalStateException("inject AudioTrack not initialized: "
                    + (newTrack == null ? "null" : "state=" + newTrack.getState()));
        }
        newTrack.play();
        track = newTrack;
        log("TRACK_READY state=" + newTrack.getState() + " play=" + newTrack.getPlayState()
                + " sr=" + newTrack.getSampleRate() + " ch=" + newTrack.getChannelCount());
    }

    private static void cleanupPolicyLocked() {
        if (track != null) {
            try {
                track.stop();
            } catch (Throwable ignored) {
            }
            try {
                track.release();
            } catch (Throwable ignored) {
            }
            track = null;
        }
        if (policy != null && audioManager != null && sysCtx != null) {
            try {
                Class<?> polCls = Class.forName("android.media.audiopolicy.AudioPolicy");
                AudioManager.class.getMethod("unregisterAudioPolicy", polCls)
                        .invoke(audioManager, policy);
                log("POLICY_UNREGISTERED uid=" + currentTargetUid);
            } catch (Throwable t) {
                log("POLICY_UNREGISTER_ERR " + t);
            }
        }
        policy = null;
        mix = null;
        currentTargetUid = -1;
    }

    // ---------------- audio path ----------------

    private static void enqueueAudio(byte[] payload) {
        if (payload == null || payload.length < 2) return;
        // 对齐旧机架动态静音语义：全零静音块不进注入队列。writer 在队列空时本来
        // 就会持续写舒适底噪，预热期补发的静音没必要排在真实变声前面增加延迟。
        if (isAllZero(payload)) return;
        synchronized (lock) {
            if (track == null) return;
            // 目标没在录音时不要把引擎输出囤到注队列里：空闲期 remote-submix 轨道消费
            // 约 0.94×，囤满会挤占下一次录音的开头；旧机架也在每段录音开始时复位队列。
            if (!targetRecording) {
                idleSkippedChunks++;
                return;
            }
            queue.addLast(payload);
            queueBytes += payload.length;
            // 活跃录音期仍保留低延迟上限；正常情况下 start 时队列为空，短语音不会触顶。
            while (queueBytes > MAX_QUEUE_BYTES && !queue.isEmpty()) {
                byte[] old = queue.removeFirst();
                queueBytes -= old.length;
                droppedAudioChunks++;
            }
            lock.notifyAll();
        }
    }

    /**
     * 对齐旧 HAL 的每段录音复位：轮询目标 App 是否有活跃 AudioRecord。
     * helper 自己的伪装采集也用目标 UID 的 attribution 打开，所以按录音端口
     * 排除自己的 capturePortId，只把目标 App 自己的录音端口视为 recording。
     */
    private static void recordingMonitorLoop() {
        Method getUid = null;
        Method getPort = null;
        Method getSrc = null;
        Method getSil = null;
        try {
            Class<?> cfgCls = Class.forName("android.media.AudioRecordingConfiguration");
            getUid = cfgCls.getMethod("getClientUid");
            getPort = cfgCls.getMethod("getClientPortId");
            try { getSrc = cfgCls.getMethod("getClientAudioSource"); } catch (Throwable ignored) {}
            try { getSil = cfgCls.getMethod("isClientSilenced"); } catch (Throwable ignored) {}
        } catch (Throwable t) {
            log("REC_INIT_ERR " + t);
        }
        String lastCfg = "";
        long lastErrMs = 0L;
        while (running) {
            boolean ok = false;
            boolean active = false;
            String dbg = "none";
            int tuid = currentTargetUid;
            int capPort = capturePortId;
            try {
                List<?> configs = audioManager == null
                        ? null : audioManager.getActiveRecordingConfigurations();
                StringBuilder sb = new StringBuilder();
                if (configs != null) {
                    for (Object c : configs) {
                        if (c == null) continue;
                        int cuid = -1;
                        int port = -1;
                        Object src = "?";
                        Object sil = "?";
                        try { cuid = ((Number) getUid.invoke(c)).intValue(); } catch (Throwable ignored) {}
                        try { port = ((Number) getPort.invoke(c)).intValue(); } catch (Throwable ignored) {}
                        if (getSrc != null) {
                            try { src = getSrc.invoke(c); } catch (Throwable ignored) {}
                        }
                        if (getSil != null) {
                            try { sil = getSil.invoke(c); } catch (Throwable ignored) {}
                        }
                        if (sb.length() > 0) sb.append(',');
                        sb.append(cuid).append(':').append(port).append(':')
                                .append(src).append(':').append(sil);
                        if (getUid != null && getPort != null
                                && cuid == tuid && port >= 0 && port != capPort) {
                            active = true;
                        }
                    }
                }
                dbg = sb.length() == 0 ? "none" : sb.toString();
                ok = getUid != null && getPort != null;
            } catch (Throwable t) {
                recordingPollErrors++;
                long now = System.currentTimeMillis();
                if (now - lastErrMs >= 1000L) {
                    lastErrMs = now;
                    log("REC_POLL_ERR " + t);
                }
                ok = false;
            }
            if (ok) {
                boolean changed = false;
                synchronized (lock) {
                    if (targetRecording != active) {
                        targetRecording = active;
                        queue.clear();
                        queueBytes = 0;
                        recordingEpoch++;
                        if (active) recordingStarts++; else recordingStops++;
                        changed = true;
                        lock.notifyAll();
                    }
                }
                if (changed) {
                    log("REC_STATE active=" + (active ? 1 : 0)
                            + " epoch=" + recordingEpoch + " capPort=" + capPort
                            + " targetUid=" + tuid + " cfg=" + dbg);
                } else if (!dbg.equals(lastCfg)) {
                    log("REC_CFG active=" + (targetRecording ? 1 : 0)
                            + " capPort=" + capPort + " targetUid=" + tuid + " cfg=" + dbg);
                }
                lastCfg = dbg;
            }
            try {
                Thread.sleep(30L);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static void writerLoop() {
        long dbgLastMs = System.currentTimeMillis();
        long dbgWritten = 0L;
        long dbgZeroWrites = 0L;
        long dbgShortWrites = 0L;
        long dbgSleepMs = 0L;
        int zeroStreak = 0;
        int dbgDataFrames = 0;
        int dbgComfortFrames = 0;
        double dbgDataSq = 0.0;
        long dbgDataSamples = 0L;
        AudioTrack dbgTrack = null;
        while (running) {
            AudioTrack tr;
            byte[] data;
            int dataEpoch;
            synchronized (lock) {
                while (running && track == null) {
                    try {
                        lock.wait(20);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                if (!running) break;
                tr = track;
                data = queue.pollFirst();
                if (data != null) queueBytes -= data.length;
                dataEpoch = recordingEpoch;
            }
            if (tr == null) continue;
            byte[] stereo;
            if (data == null || isAllZero(data)) {
                stereo = comfortNoiseStereo();
                dbgComfortFrames++;
            } else {
                stereo = monoToStereo(data);
                dbgDataFrames++;
                int ns = data.length / 2;
                for (int i = 0; i < ns; i++) {
                    int lo = data[i * 2] & 0xff;
                    int hi = data[i * 2 + 1];
                    int s = (short) ((hi << 8) | lo);
                    dbgDataSq += (double) s * (double) s;
                }
                dbgDataSamples += ns;
            }
            int off = 0;
            while (off < stereo.length && running) {
                int len = Math.min(stereo.length - off, CHUNK_STEREO_BYTES);
                len = (len / STEREO_BYTES_PER_FRAME) * STEREO_BYTES_PER_FRAME;
                if (len <= 0) break;
                if (data != null && recordingEpoch != dataEpoch) {
                    // 录音开始/结束/切换目标已经推进 generation：不再把旧段剩余音频写进新段。
                    epochDroppedChunks++;
                    break;
                }
                // 不在持锁状态下阻塞写：目标 App 未开录音时 remote-submix 没有 reader，
                // 阻塞写会卡住 reader 线程/IPC，导致目标切换与 APP 音频发送一起僵死。
                int w = tr.write(stereo, off, len, AudioTrack.WRITE_BLOCKING);
                if (w < 0) {
                    boolean current;
                    synchronized (lock) {
                        current = running && track == tr;
                    }
                    if (current) {
                        log("WRITE_ERR " + w);
                        running = false;
                        try {
                            sendText(TYPE_FATAL, "inject_write_error " + w);
                        } catch (Throwable ignored) {
                        }
                        closeSocketQuietly();
                    }
                    break;
                }
                if (w == 0) {
                    // WRITE_BLOCKING 偶发返回 0：旧实现固定 sleep(20) 会丢约 4~5% 的消费速度，
                    // 导致注入队列随服务运行时间不断积压。活跃时用 1ms 快速重试；长时间
                    // 无 reader（目标未录音）时退避到 20ms，避免空转烧 CPU。
                    dbgZeroWrites++;
                    zeroStreak++;
                    long sleepMs = zeroStreak < 10 ? 1L : 20L;
                    try {
                        Thread.sleep(sleepMs);
                        dbgSleepMs += sleepMs;
                    } catch (InterruptedException e) {
                        return;
                    }
                } else {
                    zeroStreak = 0;
                    if (w < len) dbgShortWrites++;
                    off += w;
                    dbgWritten += w;
                }
            }
            long now = System.currentTimeMillis();
            if (now - dbgLastMs >= 1000L) {
                dbgLastMs = now;
                dbgTrack = tr;
                double rms = dbgDataSamples > 0 ? Math.sqrt(dbgDataSq / dbgDataSamples) : 0.0;
                String head = "?";
                String under = "?";
                String play = "?";
                try {
                    head = String.valueOf(dbgTrack.getPlaybackHeadPosition());
                    under = String.valueOf(dbgTrack.getUnderrunCount());
                    play = String.valueOf(dbgTrack.getPlayState());
                } catch (Throwable ignored) {
                }
                log("WRITER data=" + dbgDataFrames + " comfort=" + dbgComfortFrames
                        + " dataRms=" + Math.round(rms) + " written=" + dbgWritten
                        + " queue=" + queueBytes + " head=" + head + " underrun=" + under
                        + " play=" + play + " zero=" + dbgZeroWrites
                        + " short=" + dbgShortWrites + " sleepMs=" + dbgSleepMs
                        + " dropped=" + droppedAudioChunks
                        + " rec=" + (targetRecording ? 1 : 0)
                        + " idleSkip=" + idleSkippedChunks
                        + " recStarts=" + recordingStarts
                        + " recStops=" + recordingStops
                        + " epochDrop=" + epochDroppedChunks
                        + " pollErr=" + recordingPollErrors);
                dbgWritten = 0L;
                dbgZeroWrites = 0L;
                dbgShortWrites = 0L;
                dbgSleepMs = 0L;
                dbgDataFrames = 0;
                dbgComfortFrames = 0;
                dbgDataSq = 0.0;
                dbgDataSamples = 0L;
            }
        }
    }

    private static boolean isAllZero(byte[] data) {
        for (byte b : data) {
            if (b != 0) return false;
        }
        return true;
    }

    /** mono PCM16 LE → stereo PCM16 LE（每样本复制到左右声道）。 */
    private static byte[] monoToStereo(byte[] mono) {
        int samples = mono.length / 2;
        byte[] out = new byte[samples * STEREO_BYTES_PER_FRAME];
        int o = 0;
        for (int i = 0; i < samples; i++) {
            byte lo = mono[i * 2];
            byte hi = mono[i * 2 + 1];
            out[o++] = lo;
            out[o++] = hi;
            out[o++] = lo;
            out[o++] = hi;
        }
        return out;
    }

    /** 20ms 舒适底噪（±3 LSB，约 -80dBFS），防止目标 App 将全零 PCM 当作禁用麦克风。 */
    private static byte[] comfortNoiseStereo() {
        byte[] out = new byte[CHUNK_STEREO_BYTES];
        int o = 0;
        for (int i = 0; i < FRAME_SAMPLES; i++) {
            int l = noiseRnd.nextInt(7) - 3;
            int r = noiseRnd.nextInt(7) - 3;
            out[o++] = (byte) (l & 0xff);
            out[o++] = (byte) ((l >> 8) & 0xff);
            out[o++] = (byte) (r & 0xff);
            out[o++] = (byte) ((r >> 8) & 0xff);
        }
        return out;
    }

    // ---------------- IPC ----------------

    private static void sendText(int type, String text) throws IOException {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        synchronized (outLock) {
            if (out == null) return;
            out.writeInt(type);
            out.writeInt(payload.length);
            out.write(payload);
            out.flush();
        }
    }

    private static void closeSocketQuietly() {
        try {
            Socket s = socketRef;
            if (s != null) s.close();
        } catch (Throwable ignored) {
        }
    }

    // ---------------- Android internals ----------------

    private static void exposeHiddenApis() {
        try {
            Class<?> vm = Class.forName("dalvik.system.VMRuntime");
            Object rt = vm.getMethod("getRuntime").invoke(null);
            vm.getMethod("setHiddenApiExemptions", String[].class)
                    .invoke(rt, (Object) new String[]{"L"});
        } catch (Throwable t) {
            log("HIDDEN_API_EXEMPT_ERR " + t);
        }
    }

    private static Context makeSystemContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("systemMain").invoke(null);
            return (Context) at.getMethod("getSystemContext").invoke(thread);
        } catch (Throwable t) {
            log("SYSTEM_MAIN_ERR " + t);
            return null;
        }
    }

    private static void log(String msg) {
        System.out.println("P| " + msg);
        System.out.flush();
    }
}
