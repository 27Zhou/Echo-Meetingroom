import com.meeting.config.AppConfig;
import com.meeting.service.WhisperService;

import java.nio.file.Path;
import java.nio.file.Paths;

/** 无界面冒烟：验证 whisper 本地转写在「中文路径 + 相对路径」下能跑通。 */
public class WhisperSmoke {

    public static void main(String[] args) throws Exception {
        System.out.println("user.dir = " + System.getProperty("user.dir"));
        System.out.println("bin      = " + AppConfig.whisperBinaryPath());
        System.out.println("model    = " + AppConfig.whisperModelPath());
        System.out.println("cliPath  = " + AppConfig.cliPath(AppConfig.whisperModelPath()));

        Path wav = Paths.get(args.length > 0 ? args[0] : "data/tmp/tone.wav");
        System.out.println("audio    = " + wav + "  exists=" + java.nio.file.Files.exists(wav));

        WhisperService svc = new WhisperService();
        long t0 = System.currentTimeMillis();
        WhisperService.Transcript tr = svc.transcribe(wav, msg -> System.out.println("  [log] " + msg));
        System.out.println("elapsed  = " + (System.currentTimeMillis() - t0) + " ms");
        System.out.println("provider = " + tr.getProvider());
        System.out.println("text     = '" + tr.getText() + "'");
        System.out.println("segments = " + tr.getSegments().size());
        System.out.println("OK");
    }
}
