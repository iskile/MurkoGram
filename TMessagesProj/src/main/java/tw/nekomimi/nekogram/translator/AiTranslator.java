package tw.nekomimi.nekogram.translator;

import android.text.TextUtils;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Semaphore;

import app.nekogram.translator.GoogleAppTranslator;
import tw.nekomimi.nekogram.NekoConfig;
import tw.nekomimi.nekogram.summary.AiClient;
import tw.nekomimi.nekogram.summary.AiCoreClient;
import tw.nekomimi.nekogram.summary.AiPrompts;
import tw.nekomimi.nekogram.summary.AiProtocol;
import tw.nekomimi.nekogram.summary.SummaryPrompt;
import tw.nekomimi.nekogram.translator.html.TranslationEntities;

/** Translates with the model from the AI settings, on the device too. */
public class AiTranslator implements Translator.ITranslator {

    // characters with the tags: an answer has a limit too, and Cyrillic takes about a token for two letters
    private static final int CLOUD_CHARS = 8000;
    private static final int DEVICE_CHARS = 2000;
    private static final int CORE_CHARS = 1000;
    private static final int MIN_CHARS = 300;

    // automatic translation asks for every message on the screen at once
    private static final Semaphore cloud = new Semaphore(4, true);
    private static final Semaphore device = new Semaphore(1, true);

    private static final class InstanceHolder {
        private static final AiTranslator instance = new AiTranslator();
    }

    public static AiTranslator getInstance() {
        return InstanceHolder.instance;
    }

    public static AiClient.Target getTarget() {
        return AiClient.getTarget(NekoConfig.AI_CHATS_TRANSLATION);
    }

    @Override
    public Translator.TranslationResult translate(TLRPC.TL_textWithEntities query, String fl, String tl) throws Exception {
        if (TextUtils.isEmpty(query.text)) {
            return Translator.TranslationResult.of(query, null);
        }
        var target = getTarget();
        if (!target.isReady()) {
            throw new IOException(target.getNotReadyText());
        }
        var queue = target.isDevice ? device : cloud;
        queue.acquire();
        try {
            int limit = target.provider == NekoConfig.AI_PROVIDER_AICORE ? CORE_CHARS : target.isDevice ? DEVICE_CHARS : CLOUD_CHARS;
            var parts = new ArrayList<TLRPC.TL_textWithEntities>();
            translate(target, query, getLanguageName(tl), limit, parts);
            return Translator.TranslationResult.of(TranslationEntities.join(parts.toArray(new TLRPC.TL_textWithEntities[0])), null);
        } finally {
            queue.release();
        }
    }

    private static void translate(AiClient.Target target, TLRPC.TL_textWithEntities query, String language, int limit, List<TLRPC.TL_textWithEntities> result) throws IOException {
        for (var part : TranslationEntities.split(query, limit)) {
            if (part.text.trim().isEmpty()) {
                result.add(part);
                continue;
            }
            var source = TranslationEntities.encode(part, TranslationEntities.Format.ID);
            boolean tags = !source.equals(part.text);
            // the native library of the downloaded models cannot read emoji
            var hidden = new ArrayList<String>();
            boolean hide = target.provider == NekoConfig.AI_PROVIDER_DEVICE;
            var text = hide ? SummaryPrompt.basicPlane(AiPrompts.hideEmoji(source, hidden)) : source;
            AiProtocol.Answer answer;
            try {
                answer = AiClient.ask(target, AiPrompts.translate(language, tags, !hidden.isEmpty()), text);
            } catch (AiCoreClient.BlockedException e) {
                // the downloaded model has no content filter
                var other = AiClient.getUnfilteredDeviceTarget();
                if (other == null) {
                    throw e;
                }
                translate(other, part, language, limit, result);
                continue;
            }
            if (answer.getCut()) {
                int half = Math.min(limit, source.length()) / 2;
                if (half < MIN_CHARS || TranslationEntities.split(part, half).size() < 2) {
                    throw new IOException(LocaleController.getString(R.string.AiSummaryCut));
                }
                translate(target, part, language, half, result);
                continue;
            }
            var translated = AiPrompts.showEmoji(AiPrompts.cleanTranslation(source, answer.getText()), hidden);
            var decoded = TranslationEntities.decode(part, translated, TranslationEntities.Format.ID);
            if (decoded == null || TextUtils.isEmpty(decoded.text)) {
                throw new IOException(LocaleController.getString(R.string.TranslateFailed));
            }
            result.add(decoded);
        }
    }

    private static String getLanguageName(String code) {
        return switch (code) {
            case "zh", "zh-CN", "zh-Hans" -> "Simplified Chinese";
            case "zh-TW", "zh-HK", "zh-Hant" -> "Traditional Chinese";
            default -> Locale.forLanguageTag(code).getDisplayName(Locale.ENGLISH);
        };
    }

    @Override
    public boolean supportLanguage(String language) {
        return GoogleAppTranslator.INSTANCE.supportLanguage(language);
    }

    @Override
    public List<String> getTargetLanguages() {
        return GoogleAppTranslator.INSTANCE.getTargetLanguages();
    }
}
