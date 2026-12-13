package player.studiodroid.home;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.core.content.FileProvider;
import androidx.core.content.pm.PackageInfoCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks GitHub Releases at https://github.com/ThePlayerOfTheGame/void-studio for newer Void Studio APKs,
 * downloads them (on demand or automatically when auto-update is enabled), verifies SHA-256 when provided,
 * and hands the APK to Android's package installer.
 */
public final class AppUpdater {
    private static final String TAG = "AppUpdater";
    public static final String REPO_URL = "https://github.com/ThePlayerOfTheGame/void-studio";
    public static final String RELEASES_PAGE_URL = REPO_URL + "/releases";
    private static final String LATEST_API = "https://api.github.com/repos/ThePlayerOfTheGame/void-studio/releases/latest";
    private static final String ALL_RELEASES_API = "https://api.github.com/repos/ThePlayerOfTheGame/void-studio/releases?per_page=10";
    private static final String PREFS = "runtime";
    private static final String KEY_AUTO_UPDATE = "appAutoUpdate";
    private static final String KEY_PRERELEASES = "appIncludePrereleases";
    private static final long CHECK_EVERY_MS = 6L * 60 * 60 * 1000;
    private static final int CONNECT_TIMEOUT_MS = 12_000;
    private static final int READ_TIMEOUT_MS = 25_000;

    private static final Pattern SEMVER = Pattern.compile("(?<![0-9.])v?(\\d+\\.\\d+(?:\\.\\d+)*)(-[0-9A-Za-z.-]+)?");
    private static final Pattern BUILD_NUM = Pattern.compile("\\b(?:android\\s+)?build\\s+(\\d+)\\b", Pattern.CASE_INSENSITIVE);

    public interface Listener {
        void onAppUpdateChanged();
    }

    public static final class ReleaseInfo {
        public final String tag;
        public final String name;
        public final String body;
        public final String htmlUrl;
        public final boolean prerelease;
        public final String apkName;
        public final String apkUrl;
        public final long apkSize;
        public final String sha256;

        public ReleaseInfo(String tag, String name, String body, String htmlUrl, boolean prerelease,
                           String apkName, String apkUrl, long apkSize, String sha256) {
            this.tag = tag;
            this.name = name;
            this.body = body;
            this.htmlUrl = htmlUrl;
            this.prerelease = prerelease;
            this.apkName = apkName;
            this.apkUrl = apkUrl;
            this.apkSize = apkSize;
            this.sha256 = sha256;
        }

        public String displayVersion() {
            if (tag != null && !tag.isEmpty()) return tag;
            return name != null && !name.isEmpty() ? name : "new release";
        }
    }

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    /** idle, checking, up_to_date, available, downloading, ready, error */
    public static volatile String state = "idle";
    public static volatile ReleaseInfo release;
    public static volatile String progress = "";
    public static volatile float fraction = -1f;
    public static volatile String error = "";
    public static volatile File downloadedApk;
    public static volatile boolean dismissed;
    public static volatile boolean autoInstallPending;
    public static volatile boolean waitingForInstallPermission;
    private static volatile long checkedAt;
    private static volatile boolean lastCheckManual;
    private static volatile int channel;   // counts changes of the pre-release setting

    private AppUpdater() {}

    public static void addListener(Listener l) {
        if (l != null) listeners.addIfAbsent(l);
    }

    public static void removeListener(Listener l) {
        listeners.remove(l);
    }

    private static void notifyListeners() {
        main.post(() -> {
            for (Listener l : listeners) l.onAppUpdateChanged();
        });
    }

    public static boolean isAutoUpdate(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_UPDATE, false);
    }

    public static void setAutoUpdate(Context ctx, boolean enabled) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_AUTO_UPDATE, enabled).apply();
        notifyListeners();
        if (enabled && "available".equals(state) && release != null) {
            startDownload(ctx, true);
        }
    }

    public static boolean includePrereleases(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PRERELEASES, false);
    }

    public static void setIncludePrereleases(Context ctx, boolean enabled) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_PRERELEASES, enabled).apply();
        checkedAt = 0;
        // What is on offer, or being looked for, came from the other set of releases. A download already
        // running is left to finish: it is held against this setting when it does.
        if ("downloading".equals(state)) {
            notifyListeners();
            return;
        }
        channel++;
        release = null;
        autoInstallPending = false;
        waitingForInstallPermission = false;
        state = "idle";
        check(ctx, true);
    }

    public static String currentVersionName(Context ctx) {
        try {
            PackageInfo info = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return info.versionName != null ? info.versionName : "0";
        } catch (Exception e) {
            return "0";
        }
    }

    public static long currentVersionCode(Context ctx) {
        try {
            PackageInfo info = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return PackageInfoCompat.getLongVersionCode(info);   // the platform call needs Android 9
        } catch (Exception e) {
            return 0;
        }
    }

    public static String currentVersionLabel(Context ctx) {
        return "v" + currentVersionName(ctx) + " (build " + currentVersionCode(ctx) + ")";
    }

    /** Clean up stale downloaded APKs once we are already running a newer or equal build. */
    public static void cleanupCache(Context ctx) {
        if ("downloading".equals(state) || "ready".equals(state)) return;
        File dir = new File(ctx.getCacheDir(), "updates");
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    /** Background startup check, throttled to CHECK_EVERY_MS. */
    public static void maybeCheck(Context ctx) {
        if ("checking".equals(state) || "downloading".equals(state)) return;
        long now = System.currentTimeMillis();
        if (now - checkedAt < CHECK_EVERY_MS) return;
        check(ctx, false);
    }

    /** Check GitHub Releases for a newer Void Studio release. */
    public static void check(Context ctx, boolean manual) {
        if ("checking".equals(state) || "downloading".equals(state)) return;
        final Context app = ctx.getApplicationContext();
        final boolean pre = includePrereleases(app);
        final boolean auto = isAutoUpdate(app);
        final String curVer = currentVersionName(app);
        final long curCode = currentVersionCode(app);
        checkedAt = System.currentTimeMillis();
        lastCheckManual = manual;
        if (manual) dismissed = false;
        state = "checking";
        error = "";
        notifyListeners();

        final int asked = channel;
        new Thread(() -> {
            ReleaseInfo fetched = null;
            Exception failure = null;
            try {
                fetched = fetchLatestRelease(pre);
            } catch (Exception e) {
                Log.w(TAG, "update check failed", e);
                failure = e;
            }
            final ReleaseInfo found = fetched;
            final Exception failed = failure;
            // Applied on the main thread, where the setting changes: a check overtaken by one is dropped.
            main.post(() -> {
                if (asked != channel) return;
                if (failed != null) {
                    error = failed.getMessage() != null ? failed.getMessage() : "Could not reach GitHub";
                    // Silent failure on background startup checks; show error on manual checks.
                    state = manual ? "error" : "idle";
                } else if (found != null && isNewer(curVer, curCode, found.tag, found.name, found.body,
                        found.prerelease)) {
                    release = found;
                    if (downloadedApk != null && downloadedApk.isFile()
                            && downloadedApk.getName().equals(safeApkFileName(found))) {
                        state = "ready";
                        if (auto) autoInstallPending = true;
                    } else if (auto) {
                        startDownload(app, true);
                        return;
                    } else {
                        state = "available";
                    }
                } else {
                    release = null;
                    state = manual ? "up_to_date" : "idle";
                }
                notifyListeners();
            });
        }, "void-studio-update-check").start();
    }

    /** Download the release APK into cache/updates/ and verify its SHA-256 if GitHub provides one. */
    public static void startDownload(Context ctx, boolean autoInstall) {
        ReleaseInfo target = release;
        if (target == null || target.apkUrl == null || target.apkUrl.isEmpty()) return;
        if ("downloading".equals(state)) return;
        final Context app = ctx.getApplicationContext();
        state = "downloading";
        progress = "";
        fraction = -1f;
        error = "";
        dismissed = false;
        autoInstallPending = autoInstall;
        notifyListeners();

        new Thread(() -> {
            File dir = new File(app.getCacheDir(), "updates");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File part = new File(dir, safeApkFileName(target) + ".part");
            File dest = new File(dir, safeApkFileName(target));
            HttpURLConnection conn = null;
            try {
                conn = openConnection(target.apkUrl);
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new IOException("Download failed (HTTP " + code + ")");
                }
                long total = conn.getContentLengthLong();
                if (total <= 0) total = target.apkSize;
                MessageDigest sha = target.sha256 != null ? MessageDigest.getInstance("SHA-256") : null;
                long done = 0;
                long lastUi = 0;
                try (InputStream in = new BufferedInputStream(conn.getInputStream());
                     FileOutputStream out = new FileOutputStream(part)) {
                    byte[] buf = new byte[32 * 1024];
                    for (int n; (n = in.read(buf)) != -1; ) {
                        out.write(buf, 0, n);
                        if (sha != null) sha.update(buf, 0, n);
                        done += n;
                        long now = System.currentTimeMillis();
                        if (now - lastUi >= 180) {
                            lastUi = now;
                            if (total > 0) {
                                fraction = Math.min(1f, done / (float) total);
                                progress = formatMb(done) + " / " + formatMb(total) + " MB";
                            } else {
                                fraction = -1f;
                                progress = formatMb(done) + " MB";
                            }
                            notifyListeners();
                        }
                    }
                }
                if (sha != null) {
                    String got = toHex(sha.digest());
                    if (!got.equalsIgnoreCase(target.sha256)) {
                        //noinspection ResultOfMethodCallIgnored
                        part.delete();
                        throw new IOException("APK checksum mismatch");
                    }
                }
                if (dest.exists()) //noinspection ResultOfMethodCallIgnored
                    dest.delete();
                if (!part.renameTo(dest)) {
                    throw new IOException("Could not save update file");
                }
                if (target.prerelease && !includePrereleases(app)) {
                    // Turned off while this one was downloading: no longer wanted.
                    //noinspection ResultOfMethodCallIgnored
                    dest.delete();
                    release = null;
                    autoInstallPending = false;
                    state = "idle";
                    main.post(() -> check(app, true));
                    return;
                }
                downloadedApk = dest;
                fraction = 1f;
                progress = "";
                state = "ready";
                notifyListeners();
            } catch (Exception e) {
                Log.w(TAG, "APK download failed", e);
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                error = e.getMessage() != null ? e.getMessage() : "Download failed";
                autoInstallPending = false;
                state = "error";
                notifyListeners();
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "void-studio-update-download").start();
    }

    /**
     * Hand the downloaded APK to Android's package installer.
     * Returns false when nothing was opened: the "Install unknown apps" permission is missing
     * (waitingForInstallPermission is then set), or the downloaded file is gone.
     */
    public static boolean launchInstaller(Activity activity) {
        File apk = downloadedApk;
        if (apk == null || !apk.isFile()) {
            // Android can clear the cache under us: offer the download again, not a button that does nothing.
            downloadedApk = null;
            autoInstallPending = false;
            waitingForInstallPermission = false;
            if ("ready".equals(state)) {
                state = release != null ? "available" : "idle";
                notifyListeners();
            }
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !activity.getPackageManager().canRequestPackageInstalls()) {
            waitingForInstallPermission = true;
            return false;
        }
        waitingForInstallPermission = false;
        autoInstallPending = false;
        Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".updates", apk);
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        activity.startActivity(intent);
        return true;
    }

    public static boolean wasManualCheck() {
        return lastCheckManual;
    }

    private static ReleaseInfo fetchLatestRelease(boolean includePrereleases) throws Exception {
        if (!includePrereleases) {
            HttpResult res = httpGet(LATEST_API);
            if (res.code == 404) return null;   // no published stable release yet
            if (res.code < 200 || res.code >= 300) {
                throw new IOException("GitHub returned HTTP " + res.code);
            }
            return parseRelease(new JSONObject(res.body));
        }
        HttpResult res = httpGet(ALL_RELEASES_API);
        if (res.code == 404) return null;
        if (res.code < 200 || res.code >= 300) {
            throw new IOException("GitHub returned HTTP " + res.code);
        }
        JSONArray arr = new JSONArray(res.body);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null || obj.optBoolean("draft")) continue;
            ReleaseInfo info = parseRelease(obj);
            if (info != null) return info;
        }
        return null;
    }

    static ReleaseInfo parseRelease(JSONObject obj) {
        if (obj == null || obj.optBoolean("draft")) return null;
        JSONArray assets = obj.optJSONArray("assets");
        JSONObject best = pickApkAsset(assets);
        if (best == null) return null;
        String url = best.optString("browser_download_url", "");
        if (url.isEmpty()) return null;
        String digest = best.optString("digest", "");
        String sha = digest.toLowerCase(Locale.US).startsWith("sha256:") ? digest.substring(7).trim() : null;
        return new ReleaseInfo(
                obj.optString("tag_name", ""),
                obj.optString("name", ""),
                obj.optString("body", ""),
                obj.optString("html_url", RELEASES_PAGE_URL),
                obj.optBoolean("prerelease"),
                best.optString("name", "void-studio.apk"),
                url,
                best.optLong("size", 0),
                sha
        );
    }

    static JSONObject pickApkAsset(JSONArray assets) {
        if (assets == null) return null;
        JSONObject best = null;
        int bestScore = -1;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject a = assets.optJSONObject(i);
            if (a == null) continue;
            String name = a.optString("name", "").toLowerCase(Locale.US);
            if (!name.endsWith(".apk")) continue;
            int score = 10;
            if (name.contains("arm64")) score += 4;
            if (name.contains("universal")) score += 2;
            if (!name.contains("debug")) score += 3;
            if (score > bestScore) {
                bestScore = score;
                best = a;
            }
        }
        return best;
    }

    /**
     * Compare an installed version against a GitHub release.
     * Supports semantic versions (v0.3.5 vs 0.3.4-void-prerelease) and "Android build N" fallback.
     */
    static boolean isNewer(String currentVersion, long currentCode, String releaseTag, String releaseName,
                           String releaseBody, boolean releasePrerelease) {
        ParsedVersion cur = parseSemver(currentVersion);
        // The version is read from the tag or the title only. Notes name other versions too (what this
        // fixes, what it was tried with), and the first one found offered the installed build again.
        ParsedVersion rel = parseSemver(releaseTag);
        if (rel == null) rel = parseSemver(releaseName);

        if (cur != null && rel != null) {
            int cmp = compareNums(rel.nums, cur.nums);
            if (cmp != 0) return cmp > 0;
            // Same numeric version: stable beats prerelease (e.g. 0.3.4 > 0.3.4-void-prerelease).
            // GitHub's own pre-release mark counts, whatever the tag is spelled like.
            boolean relPre = rel.prerelease || releasePrerelease;
            if (cur.prerelease && !relPre) return true;
            if (!cur.prerelease && relPre) return false;
        }
        long relBuild = parseBuildNumber(releaseName);
        if (relBuild <= 0) relBuild = parseBuildNumber(releaseBody);
        if (relBuild > 0 && currentCode > 0) {
            return relBuild > currentCode;
        }
        return false;
    }

    private static final class ParsedVersion {
        final List<Integer> nums;
        final boolean prerelease;

        ParsedVersion(List<Integer> nums, boolean prerelease) {
            this.nums = nums;
            this.prerelease = prerelease;
        }
    }

    private static ParsedVersion parseSemver(String s) {
        if (s == null || s.isEmpty()) return null;
        Matcher m = SEMVER.matcher(s);
        if (!m.find()) return null;
        String[] parts = m.group(1).split("\\.");
        List<Integer> nums = new ArrayList<>(parts.length);
        for (String p : parts) {
            try {
                nums.add(Integer.parseInt(p));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        String suffix = m.group(2);
        return new ParsedVersion(nums, suffix != null && !suffix.isEmpty());
    }

    private static long parseBuildNumber(String s) {
        if (s == null || s.isEmpty()) return -1;
        Matcher m = BUILD_NUM.matcher(s);
        if (!m.find()) return -1;
        try {
            return Long.parseLong(m.group(1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static int compareNums(List<Integer> a, List<Integer> b) {
        int n = Math.max(a.size(), b.size());
        for (int i = 0; i < n; i++) {
            int av = i < a.size() ? a.get(i) : 0;
            int bv = i < b.size() ? b.get(i) : 0;
            if (av != bv) return Integer.compare(av, bv);
        }
        return 0;
    }

    private static String safeApkFileName(ReleaseInfo info) {
        String tag = (info.tag != null ? info.tag : "update").replaceAll("[^A-Za-z0-9._-]", "_");
        return "void-studio-" + tag + ".apk";
    }

    private static String formatMb(long bytes) {
        return String.format(Locale.US, "%.1f", bytes / (1024f * 1024f));
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        return sb.toString();
    }

    private static final class HttpResult {
        final int code;
        final String body;
        HttpResult(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private static HttpURLConnection openConnection(String urlStr) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("User-Agent", "VoidStudio-Android");
        return conn;
    }

    private static HttpResult httpGet(String urlStr) throws IOException {
        HttpURLConnection conn = openConnection(urlStr);
        try {
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream();
            String body = "";
            if (in != null) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) != -1; ) out.write(buf, 0, n);
                body = new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
            return new HttpResult(code, body);
        } finally {
            conn.disconnect();
        }
    }
}
