package WordSpire.patches;

import WordSpire.helpers.WordAudioPlayer;
import com.evacipated.cardcrawl.modthespire.lib.SpirePatch;
import com.evacipated.cardcrawl.modthespire.lib.SpirePrefixPatch;
import com.megacrit.cardcrawl.core.CardCrawlGame;

@SpirePatch(clz = CardCrawlGame.class, method = "dispose", paramtypez = {void.class})
public class WordAudioLifecyclePatch {
    @SpirePrefixPatch
    public static void Prefix() {
        WordAudioPlayer.shutdown();
    }
}
