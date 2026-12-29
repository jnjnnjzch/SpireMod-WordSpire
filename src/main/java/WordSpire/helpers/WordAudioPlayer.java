package WordSpire.helpers;

import WordSpire.WordSpireInitializer;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.audio.Sound;
import com.badlogic.gdx.files.FileHandle;
import com.megacrit.cardcrawl.core.CardCrawlGame;
import com.megacrit.cardcrawl.localization.UIStrings;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;

public class WordAudioPlayer {
    private static final Logger logger = LogManager.getLogger(WordAudioPlayer.class);
    private static final String AUDIO_DIR = WordSpireInitializer.USER_DICT_PATH + "audio/";
    private static final String[] EXTENSIONS = {".ogg", ".mp3", ".aac"};
    private static Sound currentSound;
    private static final PronunciationPlayer AAC_PLAYER = new PronunciationPlayer();

    public static void playByWordId(String wordUiStringId) {
        if (wordUiStringId == null) {
            stop();
            return;
        }
        UIStrings strings = CardCrawlGame.languagePack.getUIString(wordUiStringId);
        if (strings != null && strings.TEXT_DICT != null) {
            play(strings.TEXT_DICT.get("AUDIO"));
        } else {
            stop();
        }
    }

    public static void play(String word) {
        long request = AAC_PLAYER.stop();
        stopCurrentSound();
        if (word == null || word.trim().isEmpty()) return;
        File file = findLocalFile(word);
        if (file == null) {
            logger.warn("WordSpire: 找不到发音文件 " + word);
            return;
        }
        try {
            if (WordAudioDecoder.isAac(file)) {
                AAC_PLAYER.play(request, file);
            } else {
                FileHandle handle = Gdx.files.absolute(file.getAbsolutePath());
                currentSound = Gdx.audio.newSound(handle);
                currentSound.play(1.0f);
            }
        } catch (Exception e) {
            logger.warn("WordSpire: 无法播放发音 " + file.getName(), e);
        }
    }

    private static File findLocalFile(String name) {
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
        AAC_PLAYER.stop();
        stopCurrentSound();
    }

    private static void stopCurrentSound() {
        if (currentSound != null) {
            currentSound.stop();
            currentSound.dispose();
            currentSound = null;
        }
    }

    public static void shutdown() {
        stopCurrentSound();
        AAC_PLAYER.shutdown();
    }
}
