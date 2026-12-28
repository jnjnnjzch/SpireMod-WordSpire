package WordSpire.helpers;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public class UrlAudioPlayer {
    private static final Logger logger = LogManager.getLogger(UrlAudioPlayer.class);
    private static final ThreadPoolExecutor downloads = new ThreadPoolExecutor(
            1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1), task -> {
                Thread thread = new Thread(task, "WordSpire-audio-download");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardOldestPolicy());

    public static void play(String word, String audioUrl) {
        long request = WordAudioPlayer.player.stop();
        if (word == null || word.trim().isEmpty()) return;
        File local = WordAudioPlayer.findLocalFile(word);
        if (local != null) {
            WordAudioPlayer.player.play(request, local);
        } else if (audioUrl != null && !audioUrl.isEmpty()) {
            downloads.execute(() -> downloadAndPlay(request, word, audioUrl));
        }
    }

    private static void downloadAndPlay(long request, String word, String audioUrl) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(audioUrl);
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)");
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(5000);

            String path = url.getPath().toLowerCase(Locale.ROOT);
            String extension = path.endsWith(".ogg") || path.endsWith(".wav") || path.endsWith(".aac")
                    ? path.substring(path.lastIndexOf('.')) : ".mp3";
            File target = new File(WordAudioPlayer.AUDIO_DIR, word + extension);
            Files.createDirectories(WordAudioPlayer.AUDIO_DIR.toPath());
            // A new question may arrive during the download. Only publish a complete file.
            File partial = new File(target.getPath() + ".part");
            try (InputStream in = connection.getInputStream()) {
                Files.copy(in, partial.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            WordAudioPlayer.player.play(request, target);
        } catch (Exception e) {
            logger.warn("WordSpire: 无法下载发音 " + word, e);
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    static void shutdown() {
        downloads.shutdownNow();
    }
}
