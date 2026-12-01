import com.utter.voice.WhisperLib;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * CI check: loads Utter's Whisper JNI library (desktop build), transcribes a sample
 * recording with a real model, and fails unless the expected words come out.
 * Usage: java -Djava.library.path=DIR WhisperSmoke model.bin sample.wav "expected words"
 */
public class WhisperSmoke {
    public static void main(String[] args) throws IOException {
        System.loadLibrary("utterwhisper");
        float[] audio = readWav16kMono(args[1]);
        System.out.printf("Audio: %.1f s%n", audio.length / 16000.0);

        long missing = WhisperLib.nativeInit("/nonexistent/model.bin");
        if (missing != 0) fail("Expected 0 for a missing model");

        long ctx = WhisperLib.nativeInit(args[0]);
        if (ctx == 0) fail("Model failed to load");
        long t0 = System.currentTimeMillis();
        byte[] out = WhisperLib.nativeTranscribe(ctx, audio, "en", 4, "Hello. How are you? I'm fine, thanks.");
        long ms = System.currentTimeMillis() - t0;
        if (out == null) fail("Transcription returned null");
        String text = new String(out, StandardCharsets.UTF_8).trim();
        System.out.println("Transcript (" + ms + " ms): " + text);

        // Language auto-detection path.
        byte[] auto = WhisperLib.nativeTranscribe(ctx, audio, "auto", 4, "");
        System.out.println("Auto-detect: " + (auto == null ? "null" : new String(auto, StandardCharsets.UTF_8).trim()));
        WhisperLib.nativeFree(ctx);

        for (String word : args[2].toLowerCase().split(" ")) {
            if (!text.toLowerCase().contains(word)) fail("Missing expected word: " + word);
        }
        System.out.println("OK");
    }

    static float[] readWav16kMono(String path) throws IOException {
        ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(Paths.get(path))).order(ByteOrder.LITTLE_ENDIAN);
        b.position(12);
        while (b.remaining() >= 8) {
            byte[] id = new byte[4];
            b.get(id);
            int len = b.getInt();
            String chunk = new String(id, StandardCharsets.US_ASCII);
            if (chunk.equals("fmt ")) {
                int start = b.position();
                b.getShort();
                int channels = b.getShort();
                int rate = b.getInt();
                if (channels != 1 || rate != 16000) fail("Sample must be 16 kHz mono, got " + rate + " Hz x" + channels);
                b.position(start + len);
            } else if (chunk.equals("data")) {
                float[] out = new float[len / 2];
                for (int i = 0; i < out.length; i++) out[i] = b.getShort() / 32768f;
                return out;
            } else {
                b.position(b.position() + len);
            }
        }
        fail("No data chunk in WAV");
        return null;
    }

    static void fail(String msg) {
        System.err.println("FAIL: " + msg);
        System.exit(1);
    }
}
