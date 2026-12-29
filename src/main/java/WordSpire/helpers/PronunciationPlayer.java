package WordSpire.helpers;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Plays one pronunciation at a time outside the game's OpenAL context. */
final class PronunciationPlayer {
    private static final Logger logger = LogManager.getLogger(PronunciationPlayer.class);

    interface Decoder {
        AudioInputStream decode(File file, BooleanSupplier cancelled) throws Exception;
    }

    interface Lines {
        SourceDataLine get(AudioFormat format) throws Exception;
    }

    private final Decoder decoder;
    private final Lines lines;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1), task -> {
                Thread thread = new Thread(task, "WordSpire-pronunciation");
                thread.setDaemon(true);
                return thread;
            });
    private volatile long generation;

    PronunciationPlayer() {
        this(WordAudioDecoder::decode, AudioSystem::getSourceDataLine);
    }

    PronunciationPlayer(Decoder decoder, Lines lines) {
        this.decoder = decoder;
        this.lines = lines;
    }

    synchronized long stop() {
        ++generation;
        worker.getQueue().clear();
        return generation;
    }

    synchronized void play(long request, File file) {
        if (request == generation && !worker.isShutdown()) {
            worker.execute(() -> playFile(file, () -> request != generation));
        }
    }

    synchronized void shutdown() {
        stop();
        worker.shutdown();
    }

    private void playFile(File file, BooleanSupplier cancelled) {
        try (AudioInputStream pcm = decoder.decode(file, cancelled)) {
            if (cancelled.getAsBoolean()) return;
            AudioFormat format = pcm.getFormat();
            try (SourceDataLine line = lines.get(format)) {
                line.open(format, Math.max(1, (int) format.getFrameRate() / 20) * format.getFrameSize());
                if (cancelled.getAsBoolean()) return;
                line.start();
                try {
                    write(pcm, line, cancelled);
                } finally {
                    line.stop();
                    line.flush();
                }
            }
        } catch (Exception | LinkageError e) {
            if (!cancelled.getAsBoolean()) {
                logger.warn("WordSpire: 无法播放发音 " + file.getName(), e);
            }
        }
    }

    private static void write(AudioInputStream pcm, SourceDataLine line, BooleanSupplier cancelled)
            throws IOException, InterruptedException {
        int frameSize = pcm.getFormat().getFrameSize();
        byte[] block = new byte[1024 * frameSize];
        long lastProgress = System.nanoTime();
        while (!cancelled.getAsBoolean()) {
            int available = Math.min(block.length, line.available());
            if (available < frameSize) {
                if (System.nanoTime() - lastProgress > TimeUnit.SECONDS.toNanos(2)) {
                    throw new IOException("Audio output stalled");
                }
                Thread.sleep(5);
                continue;
            }
            int count = pcm.read(block, 0, available - available % frameSize);
            if (count < 0) {
                line.drain();
                return;
            }
            if (cancelled.getAsBoolean()) return;
            if (count == 0 || line.write(block, 0, count) != count) {
                throw new IOException("Incomplete audio write");
            }
            lastProgress = System.nanoTime();
        }
    }
}
