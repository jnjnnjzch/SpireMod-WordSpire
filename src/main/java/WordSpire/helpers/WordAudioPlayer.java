package WordSpire.helpers;

import WordSpire.WordSpireInitializer;
import com.megacrit.cardcrawl.core.CardCrawlGame;
import com.megacrit.cardcrawl.localization.UIStrings;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;

public class WordAudioPlayer {
    private static final Logger logger = LogManager.getLogger(WordAudioPlayer.class);
    static final File AUDIO_DIR = new File(WordSpireInitializer.USER_DICT_PATH, "audio");
    static final PronunciationPlayer player = new PronunciationPlayer();
    private static final String[] EXTENSIONS = {".ogg", ".mp3", ".wav", ".aac"};

    public static void playByWordId(String wordUiStringId) {
        long request = player.stop();
        if (wordUiStringId == null) return;
        UIStrings strings = CardCrawlGame.languagePack.getUIString(wordUiStringId);
        if (strings != null && strings.TEXT_DICT != null) {
            playLocal(request, strings.TEXT_DICT.get("AUDIO"));
        }
    }

    public static void play(String word) {
        playLocal(player.stop(), word);
    }

    private static void playLocal(long request, String name) {
        if (name == null || name.trim().isEmpty()) return;
        File file = findLocalFile(name);
        if (file != null) {
            player.play(request, file);
        } else {
            logger.warn("WordSpire: 找不到发音文件 " + name);
        }
    }

    static File findLocalFile(String name) {
        File exact = new File(AUDIO_DIR, name);
        if (exact.isFile()) return exact;
        String stem = name;
        for (String extension : EXTENSIONS) {
            int index = name.length() - extension.length();
            if (index > 0 && name.regionMatches(true, index, extension, 0, extension.length())) {
                stem = name.substring(0, index);
                break;
            }
        }
        for (String extension : EXTENSIONS) {
            File file = new File(AUDIO_DIR, stem + extension);
            if (file.isFile()) return file;
        }
        return null;
    }

    public static void stop() {
        player.stop();
    }

    public static void shutdown() {
        player.shutdown();
        UrlAudioPlayer.shutdown();
    }
}
