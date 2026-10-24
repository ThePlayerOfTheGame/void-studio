package player.studiodroid;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import com.github.luben.zstd.ZstdInputStream;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.zip.GZIPInputStream;

/**
 * Runs the long jobs in the background while the app may be out of view: first-time setup of the
 * Linux runtime, installing Roblox Studio with Roblox's own installer, and running Studio and the
 * touch editor. Progress goes to files/logs/*.log, which the home screen shows.
 */
public class RuntimeService extends Service {
    static final String ACTION_SETUP = "setup";        // runtime + Studio install
    static final String ACTION_STUDIO = "studio";      // start Studio (if not running)
    static final String ACTION_WEBSTUDIO = "webstudio"; // start the touch editor server
    static final String ACTION_LINK = "link";            // pass a roblox-studio(-auth): link to Studio
    static final String ACTION_OPEN = "open";            // open a place (link or file) from the place picker
    static final String ACTION_CLOSE = "close";          // close the current Studio session
    private static final String TAG = "StudioDroid";
    private static final String CHANNEL = "runtime";

    // Pinned root filesystems. ALARM publishes only a rolling tarball, checked against its own .md5.
    private static final String ARCH_X86_64_URL =
            "https://archive.archlinux.org/iso/2026.10.01/archlinux-bootstrap-2026.10.01-x86_64.tar.zst";
    private static final String ARCH_X86_64_SHA = "0c9c97b7a58a8a023c9e07f84cb307a9e8006e65d8fc4c17b83ddc8010b45c10";
    // os.archlinuxarm.org's certificate does not name that host and archlinuxarm.org redirects to
    // plain-HTTP mirrors, so use mirrors that serve HTTPS (each checked against its own .md5).
    private static final String[] ALARM_URLS = {
            "https://fl.us.mirror.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz",
            "https://ca.us.mirror.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz",
    };

    private static Thread setupThread;
    private static Process studio, webstudio;
    /** Prevent the background warm launch from winning a service queue race with a place request. */
    private static volatile boolean placeOpenPending;

    static synchronized boolean busy() {
        return setupThread != null && setupThread.isAlive();
    }

    static synchronized boolean studioRunning() {
        return studio != null && studio.isAlive();
    }

    static synchronized boolean placePending() {
        return placeOpenPending;
    }

    static boolean ready(Context ctx) {
        File root = Runtime.rootfs(ctx);
        File ready = new File(root, "opt/studio-droid/.ready");
        File engine = new File(root, "opt/studio-droid/.engine");
        if (!ready.exists() || !engine.exists())
            return false;
        try {
            return Runtime.engine(ctx).equals(new String(java.nio.file.Files.readAllBytes(engine.toPath())).trim());
        } catch (IOException e) {
            return false;
        }
    }

    /** Links Studio asks to open (xdg-open in the rootfs drops them here) go to Android's browser. */
    private android.os.FileObserver linkWatcher;

    private void watchLinks() {
        File dir = new File(XServerService.tmpDir(this), "studio-droid-open");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        linkWatcher = new android.os.FileObserver(dir, android.os.FileObserver.MOVED_TO) {
            @Override
            public void onEvent(int event, String name) {
                if (name == null || !name.endsWith(".url"))
                    return;
                File f = new File(dir, name);
                try {
                    String url = new String(java.nio.file.Files.readAllBytes(f.toPath())).trim();
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                    if (url.startsWith("https://") || url.startsWith("http://"))
                        startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    else if (url.startsWith("roblox-studio"))
                        passLink(url);
                } catch (Exception e) {
                    Log.e(TAG, "cannot open link", e);
                }
            }
        };
        linkWatcher.startWatching();
    }

    /**
     * A place from the place picker. One place at a time: each open place is a Studio process of its own
     * (over 2 GB), and two of them get the app killed for memory. So the open one is closed first, the
     * way its close button would (Studio asks about unsaved changes), and Studio starts again with the
     * new place once it has exited. If the user keeps the open place (Cancel), nothing else opens.
     */
    private void open(String target) {
        if (target == null || !ready(this))
            return;
        if (placeOpenPending)
            return;
        placeOpenPending = true;
        Log.i(TAG, "open requested: " + target);
        new Thread(() -> {
            try {
                Process running;
                synchronized (RuntimeService.class) {
                    running = studio;
                }
                if (running != null && running.isAlive()) {
                    // The close helper can return "no Studio window" during the start-page transition
                    // while the original studio.sh process remains alive. Waiting only on that process
                    // used to leave the loading cover up forever and never launch the requested place.
                    Process closer = Runtime.script(this, false, "studio.sh", "close")
                            .redirectOutput(Runtime.logFile(this, "close")).start();
                    if (!closer.waitFor(12, java.util.concurrent.TimeUnit.SECONDS))
                        closer.destroyForcibly();
                    if (running.waitFor(35, java.util.concurrent.TimeUnit.SECONDS)) {
                        Log.i(TAG, "closed the current Studio session before opening " + target);
                    } else {
                        Log.w(TAG, "Studio did not close cleanly; terminating the old session before opening " + target);
                        running.destroyForcibly();
                        running.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
                    }
                    synchronized (RuntimeService.class) {
                        if (studio == running)
                            studio = null;
                    }
                }
                startStudio(target);
            } catch (IOException | InterruptedException e) {
                Log.e(TAG, "cannot close the open place", e);
            } finally {
                placeOpenPending = false;
            }
        }, "open place").start();
    }

    /** Close the current Studio session, e.g. the temporary start page used for sign-in. */
    private void closeStudio() {
        new Thread(() -> {
            Process running;
            synchronized (RuntimeService.class) {
                running = studio;
            }
            if (running == null || !running.isAlive())
                return;
            try {
                Process closer = Runtime.script(this, false, "studio.sh", "close")
                        .redirectOutput(Runtime.logFile(this, "close")).start();
                if (!closer.waitFor(12, java.util.concurrent.TimeUnit.SECONDS))
                    closer.destroyForcibly();
                if (!running.waitFor(35, java.util.concurrent.TimeUnit.SECONDS)) {
                    running.destroyForcibly();
                    running.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
                }
            } catch (IOException | InterruptedException e) {
                Log.e(TAG, "cannot close Studio", e);
            }
            synchronized (RuntimeService.class) {
                if (studio == running)
                    studio = null;
            }
        }, "close Studio").start();
    }

    private void passLink(String uri) {
        if (uri == null || !(uri.startsWith("roblox-studio:") || uri.startsWith("roblox-studio-auth:")) || !ready(this))
            return;
        try {
            Runtime.script(this, false, "studio.sh", "link", uri)
                    .redirectOutput(Runtime.logFile(this, "link")).start();
        } catch (IOException e) {
            Log.e(TAG, "cannot pass link to Studio", e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        MobileOverlay.install();
        watchLinks();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Roblox Studio", NotificationManager.IMPORTANCE_LOW));
        startForeground(2, new Notification.Builder(this, CHANNEL)
                .setContentTitle(getString(R.string.lorie_app_name))
                .setContentText("Running Roblox Studio tools")
                .setSmallIcon(android.R.drawable.ic_menu_manage)
                .setOngoing(true)
                .build());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_SETUP.equals(action))
            startSetup();
        else if (ACTION_STUDIO.equals(action) && !placeOpenPending)
            startStudio(intent.getStringExtra("arg"));
        else if (ACTION_WEBSTUDIO.equals(action))
            startWebStudio();
        else if (ACTION_LINK.equals(action))
            passLink(intent.getStringExtra("uri"));
        else if (ACTION_CLOSE.equals(action))
            closeStudio();
        else if (ACTION_OPEN.equals(action))
            open(intent.getStringExtra("target"));
        return START_NOT_STICKY;
    }

    private synchronized void startSetup() {
        if (busy())
            return;
        setupThread = new Thread(() -> {
            File log = Runtime.logFile(this, "setup");
            try (PrintStream out = new PrintStream(new FileOutputStream(log, false), true)) {
                try {
                    setup(out);
                    out.println("[studio-droid] setup finished");
                } catch (Throwable e) {  // Errors too: a crash here would take the whole app down
                    out.println("[studio-droid] setup failed: " + e);
                    Log.e(TAG, "setup failed", e);
                }
            } catch (IOException e) {
                Log.e(TAG, "cannot write setup log", e);
            }
        }, "setup");
        setupThread.start();
    }

    private void setup(PrintStream out) throws Exception {
        out.println("[studio-droid] setup started (" + Runtime.arch() + ", " + Runtime.engine(this) + ")");
        File root = Runtime.rootfs(this);
        File marker = new File(root, "opt/studio-droid/.rootfs");
        startForegroundService(new Intent(this, XServerService.class));
        if (!marker.exists()) {
            File dl = new File(getFilesDir(), "downloads");
            //noinspection ResultOfMethodCallIgnored
            dl.mkdirs();
            boolean x86 = Runtime.arch().equals("x86_64");
            File archive = new File(dl, x86 ? "rootfs.tar.zst" : "rootfs.tar.gz");
            if (x86)
                download(ARCH_X86_64_URL, archive, ARCH_X86_64_SHA, "SHA-256", out);
            else {
                Exception last = null;
                for (String url : ALARM_URLS) {
                    try {
                        download(url, archive, fetchText(url + ".md5").split("\\s+")[0], "MD5", out);
                        last = null;
                        break;
                    } catch (Exception e) {
                        out.println("[studio-droid] " + url + " failed: " + e.getMessage());
                        last = e;
                    }
                }
                if (last != null)
                    throw last;
            }
            out.println("[studio-droid] unpacking the Linux runtime");
            try (InputStream raw = new BufferedInputStream(new FileInputStream(archive), 1 << 16);
                 InputStream in = x86 ? new ZstdInputStream(raw) : new GZIPInputStream(raw, 1 << 16)) {
                final int[] count = {0};
                new TarExtractor(root, x86 ? 1 : 0).extract(in, name -> {
                    if (++count[0] % 5000 == 0)
                        out.println("[studio-droid]   " + count[0] + " files");
                });
            }
            //noinspection ResultOfMethodCallIgnored
            archive.delete();
            //noinspection ResultOfMethodCallIgnored
            marker.getParentFile().mkdirs();
            //noinspection ResultOfMethodCallIgnored
            marker.createNewFile();
        }
        installAssets(this, root);
        if (Runtime.arch().equals("aarch64")) {
            // box64, Turnip (kgsl) and FEX parts built for this app; not in any distro repository.
            out.println("[studio-droid] unpacking box64, Turnip and FEX");
            try (InputStream in = new GZIPInputStream(getAssets().open("rootfs-extra-aarch64.tgz"))) {
                new TarExtractor(root, 0).extract(in, null);
            }
        }
        run(out, true, "setup.sh", "packages");
        run(out, false, "setup.sh", "components");
        //noinspection ResultOfMethodCallIgnored
        new File(root, "opt/studio-droid/.ready").createNewFile();
        if (!studioInstalled(root) || !webView2Installed(root)) {
            out.println("[studio-droid] installing Roblox Studio with Roblox's installer");
            // The installer opens its own window and then starts Studio: keep the display up.
            startActivity(new Intent(this, com.termux.x11.MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            synchronized (RuntimeService.class) {
                studio = Runtime.script(this, false, "studio.sh", "install")
                        .redirectOutput(Runtime.logFile(this, "studio")).start();
            }
        }
    }

    static boolean studioInstalled(File root) {
        File users = new File(root, "root/prefix/drive_c/users");
        File[] versions = new File(users, "user/AppData/Local/Roblox/Versions").listFiles();
        if (versions != null)
            for (File v : versions)
                if (new File(v, "RobloxStudioBeta.exe").exists())
                    return true;
        return false;
    }

    /** Studio's sign-in page needs the WebView2 runtime, which Roblox's installer sets up (and redoes). */
    static boolean webView2Installed(File root) {
        File dir = new File(root, "root/prefix/drive_c/Program Files (x86)/Microsoft/EdgeWebView/Application");
        String[] versions = dir.list();
        if (versions != null && versions.length > 0)
            return true;
        // Microsoft's Fixed Version runtime, unpacked by setup where the installer cannot run (ARM).
        File[] fixed = new File(root, "root/prefix/drive_c/webview2").listFiles();
        if (fixed != null)
            for (File f : fixed)
                if (new File(f, "msedgewebview2.exe").exists())
                    return true;
        return false;
    }

    /** Scripts and the touch editor ship inside the APK; refresh them in the rootfs on every start. */
    static synchronized void installAssets(Context ctx, File root) throws IOException {
        File scripts = new File(root, "opt/studio-droid/scripts");
        //noinspection ResultOfMethodCallIgnored
        scripts.mkdirs();
        // Each file is written beside and renamed over the old one: a running bash script (studio.sh while
        // Studio runs) keeps reading its own copy instead of a file changing under it.
        for (String name : ctx.getAssets().list("scripts")) {
            File part = new File(scripts, name + ".part");
            try (InputStream in = ctx.getAssets().open("scripts/" + name);
                 OutputStream os = new FileOutputStream(part)) {
                copy(in, os);
            }
            if (!part.renameTo(new File(scripts, name)))
                throw new IOException("cannot replace " + name);
        }
        File web = new File(root, "opt/webstudio");
        File stamp = new File(web, ".version");
        String version = String.valueOf(BuildConfig.VERSION_CODE) + "-" + new File(ctx.getApplicationInfo().sourceDir).lastModified();
        if (!stamp.exists() || !version.equals(new String(java.nio.file.Files.readAllBytes(stamp.toPath())))) {
            try (InputStream in = new GZIPInputStream(ctx.getAssets().open("webstudio.tgz"))) {
                new TarExtractor(web, 0).extract(in, null);
            }
            java.nio.file.Files.write(stamp.toPath(), version.getBytes());
        }
    }

    private void run(PrintStream out, boolean fakeRoot, String script, String... args) throws Exception {
        out.println("[studio-droid] " + script + " " + String.join(" ", args));
        Process p = Runtime.script(this, fakeRoot, script, args).start();
        try (InputStream in = p.getInputStream()) {
            copy(in, out);
        }
        int rc = p.waitFor();
        if (rc != 0)
            throw new IOException(script + " " + String.join(" ", args) + " failed (" + rc + ")");
    }

    private synchronized void startStudio(String arg) {
        if (studioRunning() || !ready(this))
            return;
        Log.i(TAG, "starting Studio with " + (arg == null ? "no place" : arg));
        startForegroundService(new Intent(this, XServerService.class));
        try {
            installAssets(this, Runtime.rootfs(this));
            studio = (arg == null ? Runtime.script(this, false, "studio.sh", "run")
                    : Runtime.script(this, false, "studio.sh", "run", arg))
                    .redirectOutput(Runtime.logFile(this, "studio")).start();
        } catch (IOException e) {
            Log.e(TAG, "cannot start Studio", e);
        }
    }

    private synchronized void startWebStudio() {
        if ((webstudio != null && webstudio.isAlive()) || !ready(this))
            return;
        try {
            installAssets(this, Runtime.rootfs(this));
            webstudio = Runtime.script(this, false, "webstudio.sh")
                    .redirectOutput(Runtime.logFile(this, "webstudio")).start();
        } catch (IOException e) {
            Log.e(TAG, "cannot start WebStudio", e);
        }
    }

    private static String fetchText(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(30000);
        c.setReadTimeout(60000);
        try (InputStream in = c.getInputStream()) {
            java.io.ByteArrayOutputStream text = new java.io.ByteArrayOutputStream();
            copy(in, text);  // InputStream.readAllBytes() needs Android 13
            return text.toString().trim();
        } finally {
            c.disconnect();
        }
    }

    private static void download(String url, File to, String digest, String algorithm, PrintStream out) throws Exception {
        out.println("[studio-droid] downloading " + url);
        MessageDigest md = MessageDigest.getInstance(algorithm);
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(30000);
        c.setReadTimeout(60000);
        long total = c.getContentLengthLong(), got = 0, shown = 0;
        try (InputStream in = c.getInputStream(); OutputStream os = new FileOutputStream(to)) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) {
                os.write(buf, 0, n);
                md.update(buf, 0, n);
                got += n;
                if (got - shown > 32 << 20) {
                    shown = got;
                    out.println("[studio-droid]   " + (got >> 20) + " / " + (total >> 20) + " MB");
                }
            }
        } finally {
            c.disconnect();
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : md.digest())
            hex.append(String.format("%02x", b));
        if (!hex.toString().equalsIgnoreCase(digest)) {
            //noinspection ResultOfMethodCallIgnored
            to.delete();
            throw new IOException("checksum mismatch for " + url);
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[1 << 16];
        for (int n; (n = in.read(buf)) > 0; )
            out.write(buf, 0, n);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
