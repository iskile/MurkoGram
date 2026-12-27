package tw.nekomimi.nekogram;

import org.telegram.messenger.BuildConfig;

import tw.nekomimi.nekogram.helpers.UserHelper;

public class Extra {

    public static int APP_ID = BuildConfig.API_ID;
    public static String APP_HASH = BuildConfig.API_HASH;
    public static String SENTRY_DSN = BuildConfig.SENTRY_DSN;

    public static boolean FORCE_ANALYTICS = "play".equals(BuildConfig.BUILD_TYPE);

    private static final UserHelper.BotInfo HELPER_BOT = new UserHelper.BotInfo() {
        @Override
        public long getId() {
            return BuildConfig.HELPER_BOT_ID;
        }

        @Override
        public String getUsername() {
            return BuildConfig.HELPER_BOT_USERNAME;
        }
    };

    public static UserHelper.BotInfo getHelperBot() {
        // a build without the bot has the id 0, which Telegram reads as the current user, and the username "" or "null"
        var username = BuildConfig.HELPER_BOT_USERNAME;
        if (BuildConfig.HELPER_BOT_ID == 0 || username == null || username.isEmpty() || "null".equals(username)) {
            return null;
        }
        return HELPER_BOT;
    }

    // fork: the bot of the official app, whose cloud storage in the user's account holds the settings saved there.
    // It is asked only for them, and only when the user restores them.
    private static final UserHelper.BotInfo OFFICIAL_BOT = new UserHelper.BotInfo() {
        @Override
        public long getId() {
            return 1190800416L;
        }

        @Override
        public String getUsername() {
            return "nekonotificationbot";
        }
    };

    public static UserHelper.BotInfo getOfficialBot() {
        return OFFICIAL_BOT;
    }

    public static boolean isDirectApp() {
        return "release".equals(BuildConfig.BUILD_TYPE) || "debug".equals(BuildConfig.BUILD_TYPE);
    }

    public static boolean isTrustedBot(long id) {
        return id != 0 && id == BuildConfig.HELPER_BOT_ID;
    }
}
