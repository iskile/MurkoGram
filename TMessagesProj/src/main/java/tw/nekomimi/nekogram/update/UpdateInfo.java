package tw.nekomimi.nekogram.update;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.annotations.SerializedName;

import java.util.ArrayList;
import java.util.List;

/**
 * What the latest release says about itself, see .github/scripts/release.py. No Android dependencies, unit-tested on
 * the JVM.
 */
final class UpdateInfo {

    static final String FILE = "update.json";

    private static final long MAX_SIZE = 1024L * 1024 * 1024;
    private static final int MAX_CHANGES = 15;
    private static final int MAX_CHANGE_LENGTH = 200;

    static final class Changes {
        @SerializedName("build")
        int build;
        @SerializedName("lines")
        List<String> lines;
    }

    /** Number of the build: the version changes only with the code of Telegram. */
    @SerializedName("build")
    int build;
    @SerializedName("version")
    String version;
    @SerializedName("version_code")
    long versionCode;
    @SerializedName("min_sdk")
    int minSdk;
    @SerializedName("abi")
    String abi;
    @SerializedName("file")
    String file;
    @SerializedName("size")
    long size;
    @SerializedName("sha256")
    String sha256;
    /** Of this build and of some before it, the newest first. */
    @SerializedName("changes")
    List<Changes> changes;

    private UpdateInfo() {
    }

    /** Null if the text is not what the build writes. */
    static UpdateInfo parse(String json) {
        UpdateInfo info;
        try {
            info = new Gson().fromJson(json, UpdateInfo.class);
        } catch (JsonParseException e) {
            return null;
        }
        if (info == null || info.build <= 0 || info.size <= 0 || info.size > MAX_SIZE
                || info.abi == null || info.version == null || !info.version.matches("[0-9A-Za-z._-]{1,40}")
                || info.file == null || !info.file.matches("[0-9A-Za-z_-][0-9A-Za-z._-]{0,199}")
                || info.sha256 == null || !info.sha256.matches("[0-9a-f]{64}")) {
            return null;
        }
        return info;
    }

    /** The system does not install a smaller version code over a bigger one. */
    boolean isFor(int build, long versionCode, int sdk, String[] abis) {
        return this.build > build && this.versionCode >= versionCode && minSdk <= sdk && List.of(abis).contains(abi);
    }

    String getUrl(String repository) {
        return "https://github.com/" + repository + "/releases/download/build-" + build + "/" + file;
    }

    static String getLatestUrl(String repository) {
        return "https://github.com/" + repository + "/releases/latest/download/" + FILE;
    }

    /** What is new since the build with this number, a line for each change; empty if it is not known. */
    String getChanges(int since) {
        var lines = new ArrayList<String>();
        if (changes != null) {
            for (var part : changes) {
                if (part == null || part.build <= since || part.lines == null) {
                    continue;
                }
                for (var line : part.lines) {
                    var text = line == null ? "" : line.replaceAll("\\s+", " ").trim();
                    if (text.isEmpty()) {
                        continue;
                    }
                    lines.add("• " + (text.length() > MAX_CHANGE_LENGTH ? text.substring(0, MAX_CHANGE_LENGTH) + "…" : text));
                }
            }
        }
        if (lines.size() > MAX_CHANGES) {
            return String.join("\n", lines.subList(0, MAX_CHANGES)) + "\n…";
        }
        return String.join("\n", lines);
    }
}
