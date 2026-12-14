package com.meeting.service;

import com.meeting.config.AppConfig;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.Line;
import javax.sound.sampled.Mixer;
import javax.sound.sampled.TargetDataLine;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Java Sound 麦克风录音兜底。
 * <p>
 * 某些 Windows 机器上音频驱动没有注册 DirectShow 采集滤镜，FFmpeg dshow 会报
 * "Could not enumerate audio only devices"，但 Windows 的音频端点（WASAPI / DirectSound）
 * 仍然可用。Java 自带的 Java Sound 可以访问这些端点，因此这里提供一个不依赖 FFmpeg 的
 * WAV 录音器：固定 16 kHz / 16-bit / 单声道（正是 whisper.cpp 需要的格式）。
 * <p>
 * 设计要点：
 * <ul>
 *   <li>手动写 WAV 头，停止时回填真实长度，避免依赖 {@code AudioSystem.write} 的流关闭行为；</li>
 *   <li>停止时先让读线程退出，再 join 收尾，保证 WAV 文件完整；</li>
 *   <li>所有异常都返回 false / 记录日志，不抛出到 UI 线程。</li>
 * </ul>
 */
public final class JavaSoundRecorder {

    private static final float SAMPLE_RATE = 16000f;
    private static final int SAMPLE_BITS = 16;
    private static final int CHANNELS = 1;
    private static final int BUFFER_BYTES = 3200;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private TargetDataLine line;
    private Thread worker;
    private volatile String deviceName = "";
    private volatile long capturedBytes = 0;

    private static AudioFormat format() {
        return new AudioFormat(SAMPLE_RATE, SAMPLE_BITS, CHANNELS, true, false);
    }

    /** 列出 Java Sound 可见的采集混音器名称（诊断用）。 */
    public static List<String> listCaptureDevices() {
        List<String> names = new ArrayList<>();
        for (Mixer.Info mi : AudioSystem.getMixerInfo()) {
            try {
                Mixer mixer = AudioSystem.getMixer(mi);
                for (Line.Info li : mixer.getTargetLineInfo()) {
                    if (li instanceof DataLine.Info dli
                            && dli.getLineClass() == TargetDataLine.class) {
                        names.add(mi.getName());
                        break;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return names;
    }

    /** 当前系统是否支持录音。 */
    public static boolean isAvailable() {
        try {
            DataLine.Info info = new DataLine.Info(TargetDataLine.class, format());
            return AudioSystem.isLineSupported(info);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 开始录音，写入 {@code wav}（16 kHz / 16-bit / 单声道）。
     *
     * @return true 表示已开始；false 表示不可用或被占用（原因已写入日志回调）
     */
    public synchronized boolean start(Path wav, Consumer<String> logSink) {
        if (running.get()) {
            return false;
        }
        try {
            AudioFormat fmt = format();
            DataLine.Info info = new DataLine.Info(TargetDataLine.class, fmt);
            if (!AudioSystem.isLineSupported(info)) {
                log(logSink, "[JavaSound] 当前系统不支持 16kHz/16bit/单声道录音");
                return false;
            }
            TargetDataLine target = openBestLine(info);
            target.open(fmt);
            deviceName = detectMixerName(info);
            Path abs = wav.toAbsolutePath();
            if (abs.getParent() != null) {
                Files.createDirectories(abs.getParent());
            }
            FileOutputStream fos = new FileOutputStream(abs.toFile());
            fos.write(new byte[44]);   // 占位头，停止时回填
            target.start();
            this.line = target;
            capturedBytes = 0;
            running.set(true);
            worker = new Thread(() -> recordLoop(target, fos, logSink), "java-sound-recorder");
            worker.setDaemon(true);
            worker.start();
            log(logSink, "[JavaSound] 开始录音：" + deviceName + " → " + abs.getFileName());
            return true;
        } catch (Exception e) {
            stop();
            log(logSink, "[JavaSound] 无法开始录音：" + e.getMessage());
            return false;
        }
    }

    private void recordLoop(TargetDataLine target, FileOutputStream fos, Consumer<String> logSink) {
        byte[] buf = new byte[BUFFER_BYTES];
        long total = 0;
        try {
            int n;
            while (running.get() && (n = target.read(buf, 0, buf.length)) > 0) {
                fos.write(buf, 0, n);
                total += n;
            }
        } catch (Exception e) {
            log(logSink, "[JavaSound] 录音异常：" + e.getMessage());
        } finally {
            try {
                fos.flush();
            } catch (Exception ignored) {
            }
            try {
                target.stop();
            } catch (Exception ignored) {
            }
            try {
                target.close();
            } catch (Exception ignored) {
            }
            try {
                writeWavHeader(fos, total);
                fos.close();
            } catch (Exception e) {
                log(logSink, "[JavaSound] 写 WAV 头失败：" + e.getMessage());
            }
            capturedBytes = total;
            running.set(false);
        }
    }

    /** 停止录音并等待 WAV 收尾（最多 3 秒）。线程安全，可重复调用。 */
    public void stop() {
        TargetDataLine l = line;
        running.set(false);
        if (l != null) {
            try {
                l.stop();
            } catch (Exception ignored) {
            }
            try {
                l.close();
            } catch (Exception ignored) {
            }
        }
        Thread w = worker;
        if (w != null && w != Thread.currentThread()) {
            try {
                w.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        line = null;
        worker = null;
    }

    public boolean isRecording() {
        return running.get();
    }

    public String getDeviceName() {
        return deviceName;
    }

    public long getCapturedBytes() {
        return capturedBytes;
    }

    /* ==================== 设备选择与 WAV 头 ==================== */

    private static TargetDataLine openBestLine(DataLine.Info info) throws Exception {
        Mixer.Info chosen = selectMixer(info);
        if (chosen != null) {
            return (TargetDataLine) AudioSystem.getMixer(chosen).getLine(info);
        }
        return (TargetDataLine) AudioSystem.getLine(info);
    }

    /**
     * 选择 Java Sound 录音混音器：
     * <ol>
     *   <li>若显式设置环境变量 {@code ECHO_MIC_DEVICE}，按名称/品牌匹配（例如 "iKF-V11 Pro"）；</li>
     *   <li>否则优先 DirectSound 的「主声音捕获驱动程序」，它跟随 Windows 默认录音设备；</li>
     *   <li>再否则交给 Java Sound 默认线路。</li>
     * </ol>
     * 注意：不能用 {@link AppConfig#micDevice()} 的默认 ffmpeg 名称来选 Java Sound 设备，
     * 否则 Windows 默认麦克风是 USB 耳机时会被强制切到板载阵列。
     */
    private static Mixer.Info selectMixer(DataLine.Info info) {
        String explicit = System.getenv("ECHO_MIC_DEVICE");
        if (explicit != null && !explicit.isBlank()) {
            String wantLower = explicit.toLowerCase(Locale.ROOT);
            for (Mixer.Info mi : AudioSystem.getMixerInfo()) {
                try {
                    Mixer mixer = AudioSystem.getMixer(mi);
                    if (!mixer.isLineSupported(info)) {
                        continue;
                    }
                    String name = (mi.getName() + " " + mi.getDescription()).toLowerCase(Locale.ROOT);
                    if (matches(name, wantLower)) {
                        return mi;
                    }
                } catch (Exception ignored) {
                }
            }
        }
        // Windows 默认录音设备：DirectSound 主声音捕获驱动
        for (Mixer.Info mi : AudioSystem.getMixerInfo()) {
            try {
                Mixer mixer = AudioSystem.getMixer(mi);
                if (!mixer.isLineSupported(info)) {
                    continue;
                }
                String name = (mi.getName() + " " + mi.getDescription()).toLowerCase(Locale.ROOT);
                if (name.contains("主声音捕获") || name.contains("primary sound capture")) {
                    return mi;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    /** 名称匹配：配置项里括号内的设备名命中，或整体包含即可。 */
    private static boolean matches(String mixerNameLower, String wantLower) {
        if (mixerNameLower.contains(wantLower)) {
            return true;
        }
        int l = wantLower.indexOf('(');
        int r = wantLower.lastIndexOf(')');
        if (l >= 0 && r > l + 1) {
            String brand = wantLower.substring(l + 1, r).trim();
            return !brand.isEmpty() && mixerNameLower.contains(brand);
        }
        return false;
    }

    private static String detectMixerName(DataLine.Info info) {
        Mixer.Info chosen = selectMixer(info);
        if (chosen != null) {
            String name = chosen.getName();
            if (name.contains("主声音捕获") || name.toLowerCase(Locale.ROOT)
                    .contains("primary sound capture")) {
                return "Windows 默认录音设备（" + name + "）";
            }
            return name;
        }
        for (Mixer.Info mi : AudioSystem.getMixerInfo()) {
            try {
                Mixer mixer = AudioSystem.getMixer(mi);
                if (mixer.isLineSupported(info)) {
                    return mi.getName();
                }
            } catch (Exception ignored) {
            }
        }
        return "默认录音设备";
    }

    private static void writeWavHeader(FileOutputStream fos, long dataLen) throws IOException {
        long riff = dataLen + 36;
        int dataLenInt = (int) Math.min(dataLen, Integer.MAX_VALUE);
        ByteBuffer h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        h.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        h.putInt((int) Math.min(riff, Integer.MAX_VALUE));
        h.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        h.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        h.putInt(16);
        h.putShort((short) 1);                       // PCM
        h.putShort((short) CHANNELS);
        h.putInt((int) SAMPLE_RATE);
        h.putInt((int) (SAMPLE_RATE * CHANNELS * SAMPLE_BITS / 8));
        h.putShort((short) (CHANNELS * SAMPLE_BITS / 8));
        h.putShort((short) SAMPLE_BITS);
        h.put("data".getBytes(StandardCharsets.US_ASCII));
        h.putInt(dataLenInt);
        fos.getChannel().position(0);
        fos.write(h.array());
        fos.getChannel().position(44 + dataLen);
        try {
            fos.getChannel().truncate(44 + dataLen);
        } catch (Exception ignored) {
        }
        fos.flush();
    }

    private static void log(Consumer<String> logSink, String msg) {
        if (logSink != null) {
            try {
                logSink.accept(msg);
            } catch (Exception ignored) {
            }
        }
    }
}
