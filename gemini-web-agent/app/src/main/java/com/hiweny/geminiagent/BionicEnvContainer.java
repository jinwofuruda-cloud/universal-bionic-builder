package com.hiweny.geminiagent;

import android.content.Context;
import android.content.res.AssetManager;
import android.system.Os;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Android Bionic userland container engine (no PRoot/chroot).
 * Extracts bootstrap.tar.gz + overlay/ + pkg/ into canonical files/usr,
 * relocates hardcoded com.termux prefixes, and repairs dpkg/apt metadata.
 */
public final class BionicEnvContainer {

    private static final String STAMP_VERSION = "v14_universal_bionic_super\n";
    private static final String OLD_TERMUX_PREFIX = "/data/data/com.termux/files/usr";
    private static final String OLD_AGY_PREFIX = "/data/data/com.agy/files/usr";
    private static final String OLD_TERMUX_USER0_PREFIX = "/data/user/0/com.termux/files/usr";
    private static final String OLD_AGY_USER0_PREFIX = "/data/user/0/com.agy/files/usr";

    private static volatile BionicEnvContainer sInstance;

    private final Context context;
    private final File filesDir;
    private final File prefixDir;
    private final File binDir;
    private final File tmpDir;
    private final File homeDir;
    private final File localRepoDir;
    private final File nativeLibDir;
    private final boolean isWxEnforced;
    private final File stampFile;
    private volatile boolean installing = false;

    public static synchronized void init(Context ctx) {
        if (sInstance == null && ctx != null) {
            sInstance = new BionicEnvContainer(ctx.getApplicationContext());
            if (!sInstance.isInstalled()) {
                new Thread(() -> {
                    try {
                        sInstance.ensureInstalled();
                    } catch (Throwable t) {
                        Util.log("BionicEnv auto-install gagal: " + t.getMessage());
                    }
                }, "BionicEnv-Init").start();
            }
        }
    }

    public static synchronized BionicEnvContainer get() {
        return sInstance;
    }

    public static synchronized BionicEnvContainer get(Context ctx) {
        if (sInstance == null && ctx != null) {
            init(ctx);
        }
        return sInstance;
    }

    private BionicEnvContainer(Context ctx) {
        this.context = ctx;
        File files;
        try {
            files = ctx.getFilesDir().getCanonicalFile();
        } catch (Throwable t) {
            files = ctx.getFilesDir();
        }
        this.filesDir = files;
        this.prefixDir = new File(files, "usr");
        this.binDir = new File(prefixDir, "bin");
        this.tmpDir = new File(prefixDir, "tmp");
        this.homeDir = new File(files, "home");
        this.localRepoDir = new File(files, "local-repo");
        String nld = ctx.getApplicationInfo().nativeLibraryDir;
        this.nativeLibDir = (nld != null) ? new File(nld) : new File(files, "lib");
        this.isWxEnforced = ctx.getApplicationInfo().targetSdkVersion >= 29;
        this.stampFile = new File(prefixDir, ".env_installed");
    }

    public boolean isInstalled() {
        if (!stampFile.isFile()
                || !new File(binDir, "bash").exists()
                || !new File(binDir, "pkg").exists()) {
            return false;
        }
        try {
            byte[] data = Files.readAllBytes(stampFile.toPath());
            String content = new String(data, StandardCharsets.UTF_8);
            return STAMP_VERSION.trim().equals(content.trim());
        } catch (Throwable t) {
            return false;
        }
    }

    public File getPrefixDir() { return prefixDir; }
    public File getHomeDir() { return homeDir; }
    public File getBinDir() { return binDir; }

    public synchronized JSONObject install(String ignoredUrl) {
        return forceReinstall();
    }

    public synchronized JSONObject forceReinstall() {
        if (stampFile.exists()) {
            stampFile.delete();
        }
        return ensureInstalled();
    }

    public synchronized JSONObject ensureInstalled() {
        JSONObject res = new JSONObject();
        try {
            if (isInstalled()) {
                res.put("ok", true);
                res.put("status", "already_installed");
                res.put("prefix", prefixDir.getAbsolutePath());
                return res;
            }
            if (installing) {
                res.put("ok", false);
                res.put("status", "installing");
                return res;
            }
            installing = true;

            prefixDir.mkdirs();
            binDir.mkdirs();
            tmpDir.mkdirs();
            homeDir.mkdirs();

            File archive;
            String[] tarCmd;
            if (assetExists("env/bootstrap/bootstrap.tar")) {
                archive = new File(tmpDir, "bootstrap.tar");
                copyAssetFile("env/bootstrap/bootstrap.tar", archive);
                tarCmd = new String[] {
                    "tar", "--no-same-owner", "--no-same-permissions",
                    "-xf", archive.getAbsolutePath(), "-C", prefixDir.getAbsolutePath()
                };
            } else {
                archive = new File(tmpDir, "bootstrap.tar.gz");
                copyAssetFile("env/bootstrap/bootstrap.tar.gz", archive);
                tarCmd = new String[] {
                    "tar", "--no-same-owner", "--no-same-permissions",
                    "-xzf", archive.getAbsolutePath(), "-C", prefixDir.getAbsolutePath()
                };
            }

            ProcessBuilder pb = new ProcessBuilder(tarCmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) out.append(line).append('\n');
            }
            int rc = p.waitFor();
            archive.delete();

            if (rc != 0 && !new File(binDir, "bash").exists()) {
                throw new IllegalStateException("tar extract failed (" + rc + "): " + out);
            }

            // Extract pkg modules FIRST, then overlay so overlay/bin/pkg wins.
            File rawDpkg = new File(binDir, "dpkg");
            File realDpkg = new File(binDir, "dpkg.real");
            if (rawDpkg.isFile() && !realDpkg.exists()) {
                rawDpkg.renameTo(realDpkg);
            }
            copyAssetTree("env/pkg", new File(prefixDir, "lib/pkg"));
            copyAssetTree("env/overlay", prefixDir);

            relocatePrefixFiles();
            reconstructSymlinks(new File(prefixDir, "SYMLINKS.txt"));
            if (assetDirHasEntries("local-repo")) {
                installOfflineRepoFromAssets("local-repo");
            }
            writeSourcesList(null);
            fixAptKeyringSymlinks();
            repairDpkgStatus();
            writeAptConfigOverride();
            linkNativeLibraries();

            chmodExecRecursive(binDir);
            chmodExecRecursive(new File(prefixDir, "lib/pkg"));
            chmodExecRecursive(new File(prefixDir, "libexec"));
            chmodExecRecursive(new File(prefixDir, "lib"));
            File jvmDir = new File(prefixDir, "lib/jvm");
            if (jvmDir.exists()) chmodExecRecursive(jvmDir);

            new File(prefixDir, "var/cache/apt/archives/partial").mkdirs();
            new File(prefixDir, "var/lib/apt/lists/partial").mkdirs();
            new File(prefixDir, "var/lib/dpkg/updates").mkdirs();
            new File(prefixDir, "var/lib/dpkg/triggers").mkdirs();

            int symlinkCount = countSymlinks(prefixDir);

            try (FileOutputStream fos = new FileOutputStream(stampFile)) {
                fos.write(STAMP_VERSION.getBytes(StandardCharsets.UTF_8));
            }

            res.put("ok", true);
            res.put("status", "installed");
            res.put("prefix", prefixDir.getAbsolutePath());
            res.put("symlinkCount", symlinkCount);
        } catch (Throwable t) {
            try {
                res.put("ok", false);
                res.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignore) {}
        } finally {
            installing = false;
        }
        return res;
    }

    private void relocatePrefixFiles() {
        String actualPrefix = prefixDir.getAbsolutePath();
        String[] subDirs = { "bin", "etc", "lib", "libexec", "share", "var/lib/dpkg", "var/lib/apt" };
        for (String sub : subDirs) {
            File dir = new File(prefixDir, sub);
            if (dir.exists()) {
                relocateDirRecursive(dir, actualPrefix);
            }
        }
    }

    private void relocateDirRecursive(File dir, String actualPrefix) {
        File[] files = dir.listFiles();
        if (files == null) return;

        for (File f : files) {
            try {
                if (Files.isSymbolicLink(f.toPath())) {
                    Path target = Files.readSymbolicLink(f.toPath());
                    String tStr = target.toString();
                    if (needsRelocate(tStr)) {
                        String fixed = relocateText(tStr, actualPrefix);
                        f.delete();
                        Files.createSymbolicLink(f.toPath(), new File(fixed).toPath());
                    }
                    continue;
                }

                if (f.isDirectory()) {
                    relocateDirRecursive(f, actualPrefix);
                } else if (f.isFile() && f.length() > 0 && f.length() <= 512 * 1024) {
                    byte[] raw = Files.readAllBytes(f.toPath());
                    if (raw.length >= 4 && raw[0] == 0x7F && raw[1] == 'E'
                            && raw[2] == 'L' && raw[3] == 'F') {
                        continue;
                    }
                    String text = new String(raw, StandardCharsets.UTF_8);
                    String patched = relocateText(text, actualPrefix);
                    // Fix /usr/bin/env or /bin/sh shebangs on Android Bionic if binary exists in prefix
                    if (patched.startsWith("#!/bin/bash")) {
                        patched = "#!" + actualPrefix + "/bin/bash" + patched.substring("#!/bin/bash".length());
                    } else if (patched.startsWith("#!/bin/sh\n")) {
                        patched = "#!/system/bin/sh\n" + patched.substring("#!/bin/sh\n".length());
                    }
                    if (!patched.equals(text)) {
                        try (FileOutputStream fos = new FileOutputStream(f)) {
                            fos.write(patched.getBytes(StandardCharsets.UTF_8));
                        }
                    }
                }
            } catch (Throwable ignore) {}
        }
    }

    private void fixAptKeyringSymlinks() {
        File trustedDir = new File(prefixDir, "etc/apt/trusted.gpg.d");
        File keyringDir = new File(prefixDir, "share/termux-keyring");
        if (!trustedDir.isDirectory() || !keyringDir.isDirectory()) return;

        File[] keys = keyringDir.listFiles();
        if (keys == null) return;

        for (File k : keys) {
            if (!k.getName().endsWith(".gpg")) continue;
            File link = new File(trustedDir, k.getName());
            try {
                if (link.exists() || Files.isSymbolicLink(link.toPath())) {
                    link.delete();
                }
                Files.createSymbolicLink(link.toPath(), k.toPath());
            } catch (Throwable ignore) {
                try {
                    copyRawFile(k, link);
                } catch (Throwable ignore2) {}
            }
        }
    }

    private void repairDpkgStatus() {
        File statusFile = new File(prefixDir, "var/lib/dpkg/status");
        if (!statusFile.isFile()) return;
        try {
            File libExpat = new File(prefixDir, "lib/libexpat.so.1");
            File libExpatAlt = new File(prefixDir, "lib/libexpat.so");
            boolean hasRealLibExpat = libExpat.exists() || libExpatAlt.exists();
            if (!hasRealLibExpat) {
                // Remove stale fake libexpat metadata so `pkg install libexpat` installs the real package.
                String status = new String(
                        Files.readAllBytes(statusFile.toPath()), StandardCharsets.UTF_8);
                String cleaned = status.replaceAll("(?s)\\n?Package: libexpat\\n(?:(?!\\nPackage:).)*", "");
                if (!cleaned.equals(status)) {
                    try (FileOutputStream fos = new FileOutputStream(statusFile)) {
                        fos.write(cleaned.getBytes(StandardCharsets.UTF_8));
                    }
                }
                File fakeMeta = new File(prefixDir, "var/lib/pkg/db/libexpat.meta");
                if (fakeMeta.isFile()) fakeMeta.delete();
                File fakeList = new File(prefixDir, "var/lib/pkg/db/libexpat.list");
                if (fakeList.isFile()) fakeList.delete();
            }
        } catch (Throwable ignore) {}
    }

    private void writeAptConfigOverride() {
        try {
            File aptDir = new File(prefixDir, "etc/apt");
            aptDir.mkdirs();
            String pfx = prefixDir.getAbsolutePath();
            String cacheDir = new File(prefixDir, "var/cache/apt").getAbsolutePath();
            String stateDir = new File(prefixDir, "var/lib/apt").getAbsolutePath();
            String conf =
                    "Dir \"" + pfx + "\";\n" +
                    "Dir::State \"" + stateDir + "\";\n" +
                    "Dir::State::status \"" + pfx + "/var/lib/dpkg/status\";\n" +
                    "Dir::Cache \"" + cacheDir + "\";\n" +
                    "Dir::Etc \"" + pfx + "/etc/apt\";\n" +
                    "Dir::Bin::methods \"" + pfx + "/lib/apt/methods\";\n" +
                    "Dir::Bin::dpkg \"" + pfx + "/bin/dpkg\";\n" +
                    "Acquire::https::CaInfo \"" + pfx + "/etc/tls/cert.pem\";\n";
            try (FileOutputStream fos =
                         new FileOutputStream(new File(aptDir, "apt.conf"))) {
                fos.write(conf.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignore) {}
    }

    private int countSymlinks(File dir) {
        int count = 0;
        File[] files = dir.listFiles();
        if (files == null) return 0;
        for (File f : files) {
            if (Files.isSymbolicLink(f.toPath())) {
                count++;
            } else if (f.isDirectory()) {
                count += countSymlinks(f);
            }
        }
        return count;
    }

    private void copyRawFile(File src, File dst) throws Exception {
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        }
    }

    public JSONObject status() {
        JSONObject o = new JSONObject();
        try {
            o.put("engine", "universal-bionic-env");
            o.put("installed", isInstalled());
            o.put("installing", installing);
            o.put("prefix", prefixDir.getAbsolutePath());
            o.put("home", homeDir.getAbsolutePath());
            o.put("native_lib_dir", nativeLibDir.getAbsolutePath());
            o.put("local_repo_exists", localRepoDir.isDirectory());
            o.put("wx_enforced", isWxEnforced);
            o.put("target_sdk", context.getApplicationInfo().targetSdkVersion);
            o.put("symlinkCount", isInstalled() ? countSymlinks(prefixDir) : 0);
        } catch (Throwable ignore) {}
        return o;
    }

    public JSONObject installOfflineRepoFromAssets(String assetFolderName) {
        JSONObject o = new JSONObject();
        try {
            copyAssetTree(assetFolderName, localRepoDir);
            writeSourcesList(null);
            o.put("ok", true);
            o.put("local_repo", localRepoDir.getAbsolutePath());
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {}
        }
        return o;
    }

    public JSONObject mountExternalRepo(File sdcardRepoDir) {
        JSONObject o = new JSONObject();
        try {
            if (sdcardRepoDir == null || !sdcardRepoDir.isDirectory()) {
                o.put("ok", false);
                o.put("error", "Direktori repo tidak ditemukan: " + (sdcardRepoDir == null ? "null" : sdcardRepoDir.getAbsolutePath()));
                return o;
            }
            writeSourcesList(sdcardRepoDir);
            o.put("ok", true);
            o.put("mounted_repo", sdcardRepoDir.getAbsolutePath());
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {}
        }
        return o;
    }

    public JSONObject installPackage(String packageName, int timeoutSec) {
        if (packageName == null || !packageName.matches("^[a-zA-Z0-9.+_-]+$")) {
            JSONObject err = new JSONObject();
            try {
                err.put("ok", false);
                err.put("error", "Nama paket tidak valid: " + packageName);
            } catch (Throwable ignored) {}
            return err;
        }
        return exec("pkg install " + packageName, filesDir.getAbsolutePath(), Math.max(30, timeoutSec));
    }

    public void repairPermissionsAndLinks() {
        chmodExecRecursive(binDir);
        chmodExecRecursive(new File(prefixDir, "libexec"));
        chmodExecRecursive(new File(prefixDir, "lib/apt/methods"));
        chmodExecRecursive(new File(prefixDir, "lib"));
        File jvmDir = new File(prefixDir, "lib/jvm");
        if (jvmDir.exists()) chmodExecRecursive(jvmDir);
        linkNativeLibraries();
        File lockFile = new File(prefixDir, "var/lib/dpkg/lock-frontend");
        if (lockFile.exists() && lockFile.length() == 0L) lockFile.delete();
    }

    public void linkNativeLibraries() {
        if (!nativeLibDir.isDirectory()) return;
        binDir.mkdirs();
        String[][] mapping = {
            {"libbash.so", "bash"}, {"libnode.so", "node"}, {"libpython3.so", "python3"},
            {"libgit.so", "git"}, {"libcurl.so", "curl"}, {"libffmpeg.so", "ffmpeg"},
            {"libsqlite3.so", "sqlite3"}, {"libssh.so", "ssh"}, {"libphp.so", "php"},
            {"libjava.so", "java"}, {"libninja.so", "ninja"}, {"libcmake.so", "cmake"},
            {"libclang.so", "clang"}
        };
        for (String[] pair : mapping) {
            File soFile = new File(nativeLibDir, pair[0]);
            File link = new File(binDir, pair[1]);
            if (soFile.exists() && !link.exists()) {
                try { Os.symlink(soFile.getAbsolutePath(), link.getAbsolutePath()); } catch (Throwable ignored) {}
            }
        }
    }

    private void reconstructSymlinks(File symlinksFile) {
        if (!symlinksFile.isFile()) return;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(symlinksFile), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                int sep = line.indexOf('\u2190');
                if (sep <= 0) continue;
                String target = line.substring(0, sep);
                String rel = line.substring(sep + 1);
                File linkFile = new File(filesDir, rel);
                File parent = linkFile.getParentFile();
                if (parent != null) parent.mkdirs();
                if (linkFile.exists() || Files.isSymbolicLink(linkFile.toPath())) linkFile.delete();
                try { Os.symlink(target, linkFile.getAbsolutePath()); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private void writeSourcesList(File extraRepoDir) {
        try {
            File aptDir = new File(prefixDir, "etc/apt");
            aptDir.mkdirs();
            String pkg = context.getPackageName();
            StringBuilder sb = new StringBuilder();
            sb.append("deb [trusted=yes] file://").append(localRepoDir.getAbsolutePath()).append(" stable main\n");
            sb.append("deb [trusted=yes] file:///sdcard/Android/data/").append(pkg).append("/files/repo stable main\n");
            if (extraRepoDir != null) {
                sb.append("deb [trusted=yes] file://").append(extraRepoDir.getAbsolutePath()).append(" stable main\n");
            }
            try (FileOutputStream fos = new FileOutputStream(new File(aptDir, "sources.list"))) {
                fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
    }

    private boolean assetDirHasEntries(String assetDir) {
        try {
            String[] list = context.getAssets().list(assetDir);
            return list != null && list.length > 0;
        } catch (Exception e) {
            return false;
        }
    }

    public JSONObject exec(String command, String workdir, int timeoutSec) {
        JSONObject o = new JSONObject();
        Process p = null;
        try {
            if (!isInstalled()) {
                JSONObject inst = ensureInstalled();
                if (!inst.optBoolean("ok", false)) return inst;
            }

            File directBash = new File(binDir, "bash");
            File nativeBash = new File(nativeLibDir, "libbash.so");
            String[] cmdVec;
            if (!isWxEnforced && directBash.exists() && directBash.canExecute()) {
                cmdVec = new String[] { directBash.getAbsolutePath(), "-c", command };
            } else if (nativeBash.exists()) {
                cmdVec = new String[] { nativeBash.getAbsolutePath(), "-c", command };
            } else if (directBash.exists()) {
                cmdVec = new String[] { "/system/bin/linker64", directBash.getAbsolutePath(), "-c", command };
            } else {
                cmdVec = new String[] { "/system/bin/sh", "-c", command };
            }

            File cwd = (workdir != null && !workdir.isEmpty())
                    ? resolvePath(workdir) : homeDir;
            if (!cwd.exists()) cwd.mkdirs();
            if (!cwd.isDirectory()) cwd = homeDir;
            if (!cwd.exists()) cwd.mkdirs();

            ProcessBuilder pb = new ProcessBuilder(cmdVec);
            pb.directory(cwd);
            pb.redirectErrorStream(true);

            Map<String, String> env = pb.environment();
            String pfx = prefixDir.getAbsolutePath();
            String libDir = new File(prefixDir, "lib").getAbsolutePath();

            env.put("PREFIX", pfx);
            env.put("HOME", homeDir.getAbsolutePath());
            env.put("TMPDIR", tmpDir.getAbsolutePath());
            env.put("TERM", "xterm-256color");
            env.put("LANG", "en_US.UTF-8");
            String pathEnv = binDir.getAbsolutePath() + ":/system/bin:/system/xbin";
            File jvm17 = new File(prefixDir, "lib/jvm/java-17-openjdk");
            File jvm21 = new File(prefixDir, "lib/jvm/java-21-openjdk");
            if (jvm17.isDirectory()) {
                env.put("JAVA_HOME", jvm17.getAbsolutePath());
                pathEnv = jvm17.getAbsolutePath() + "/bin:" + pathEnv;
            } else if (jvm21.isDirectory()) {
                env.put("JAVA_HOME", jvm21.getAbsolutePath());
                pathEnv = jvm21.getAbsolutePath() + "/bin:" + pathEnv;
            }
            env.put("PATH", pathEnv + ":" + nativeLibDir.getAbsolutePath());
            env.put("LD_LIBRARY_PATH", nativeLibDir.getAbsolutePath() + ":" + libDir);
            env.put("GRADLE_USER_HOME", new File(homeDir, ".gradle").getAbsolutePath());
            env.put("GRADLE_OPTS", "-Xmx512m -Djava.io.tmpdir=" + tmpDir.getAbsolutePath() + " -Dorg.gradle.daemon=false");
            env.put("PYTHONHOME", pfx);
            env.put("NODE_PATH", pfx + "/lib/node_modules");
            env.put("APT_CONFIG", pfx + "/etc/apt/apt.conf");
            env.put("DPKG_ADMINDIR", pfx + "/var/lib/dpkg");
            env.put("TERMUX_PREFIX", pfx);
            env.put("DEBIAN_FRONTEND", "noninteractive");
            env.put("PIP_NO_INPUT", "1");
            env.put("PIP_DISABLE_PIP_VERSION_CHECK", "1");
            env.put("GIT_TERMINAL_PROMPT", "0");
            // v8: fix hardcoded Termux paths for tools that use compiled-in defaults
            env.put("GIT_EXEC_PATH", new File(prefixDir, "libexec/git-core").getAbsolutePath());
            env.put("GIT_TEMPLATE_DIR", new File(prefixDir, "share/git-core/templates").getAbsolutePath());
            env.put("PERL5LIB", new File(prefixDir, "share/perl5").getAbsolutePath()
                    + ":" + new File(prefixDir, "lib/perl5/site_perl/5.44.0/aarch64-android").getAbsolutePath()
                    + ":" + new File(prefixDir, "lib/perl5/site_perl/5.44.0").getAbsolutePath()
                    + ":" + new File(prefixDir, "lib/perl5/5.44.0/aarch64-android").getAbsolutePath()
                    + ":" + new File(prefixDir, "lib/perl5/5.44.0").getAbsolutePath());
            env.put("TERMINFO", new File(prefixDir, "share/terminfo").getAbsolutePath());
            env.put("TERMINFO_DIRS", new File(prefixDir, "share/terminfo").getAbsolutePath());

            StringBuilder preload = new StringBuilder();
            File termuxExec = new File(prefixDir, "lib/libtermux-exec.so");
            if (!termuxExec.exists()) {
                termuxExec = new File(prefixDir, "lib/libtermux-exec-ld-preload.so");
            }
            if (termuxExec.exists()) {
                preload.append(termuxExec.getAbsolutePath());
            }
            File fixPath = new File(prefixDir, "lib/libtermux-fixpath.so");
            if (fixPath.exists()) {
                if (preload.length() > 0) preload.append(':');
                preload.append(fixPath.getAbsolutePath());
            }
            if (preload.length() > 0) {
                env.put("LD_PRELOAD", preload.toString());
            }

            File opensslCnf = new File(prefixDir, "etc/tls/openssl.cnf");
            if (opensslCnf.isFile()) {
                env.put("OPENSSL_CONF", opensslCnf.getAbsolutePath());
            }
            File certPem = new File(prefixDir, "etc/tls/cert.pem");
            if (certPem.isFile()) {
                String certPath = certPem.getAbsolutePath();
                env.put("SSL_CERT_FILE", certPath);
                env.put("CURL_CA_BUNDLE", certPath);
                env.put("GIT_SSL_CAINFO", certPath);
            }

            p = pb.start();
            try { p.getOutputStream().close(); } catch (Throwable ignored) {}

            final StringBuilder out = new StringBuilder();
            final Process proc = p;
            Thread reader = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        synchronized (out) {
                            if (out.length() < MAX_EXEC_OUTPUT) {
                                out.append(line).append('\n');
                                if (out.length() >= MAX_EXEC_OUTPUT) {
                                    out.append("...[output truncated]...\n");
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }, "bionic-exec-reader");
            reader.setDaemon(true);
            reader.start();

            boolean done = p.waitFor(Math.max(1, timeoutSec), TimeUnit.SECONDS);
            if (!done) {
                killTree(p);
                p.destroyForcibly();
                try { p.getInputStream().close(); } catch (Throwable ignored) {}
                try { reader.join(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                o.put("ok", false);
                o.put("timeout", true);
                o.put("output", snapshot(out));
                return o;
            }

            try { p.getInputStream().close(); } catch (Throwable ignored) {}
            try { reader.join(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            int code = p.exitValue();
            o.put("ok", code == 0);
            o.put("exitCode", code);
            o.put("output", snapshot(out));
        } catch (Throwable t) {
            try {
                if (p != null) {
                    killTree(p);
                    p.destroyForcibly();
                }
                o.put("ok", false);
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignore) {}
        }
        return o;
    }

    private static final int MAX_EXEC_OUTPUT = 200_000;

    private static String snapshot(StringBuilder sb) {
        synchronized (sb) { return sb.toString(); }
    }

    private static void killTree(Process p) {
        try {
            int pid = -1;
            try {
                java.lang.reflect.Field f = p.getClass().getDeclaredField("pid");
                f.setAccessible(true);
                pid = f.getInt(p);
            } catch (Throwable ignored) {}
            if (pid > 0) {
                ProcessBuilder kb = new ProcessBuilder("/system/bin/sh", "-c",
                        "pkill -9 -P " + pid + " >/dev/null 2>&1; kill -9 " + pid + " >/dev/null 2>&1");
                Process kp = kb.start();
                kp.waitFor(1, TimeUnit.SECONDS);
            }
        } catch (Throwable ignored) {}
    }

    public JSONObject writeFile(String path, String content) {
        JSONObject o = new JSONObject();
        try {
            File target = resolvePath(path);
            File parent = target.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            byte[] data = (content == null ? "" : content).getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(data);
            }
            o.put("ok", true);
            o.put("path", target.getAbsolutePath());
            o.put("bytes", data.length);
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {}
        }
        return o;
    }

    public JSONObject readFile(String path, int maxChars) {
        JSONObject o = new JSONObject();
        try {
            File target = resolvePath(path);
            if (!target.isFile()) {
                o.put("ok", false);
                o.put("error", "File tidak ditemukan: " + target.getAbsolutePath());
                return o;
            }
            int limit = maxChars > 0 ? maxChars : 200_000;
            StringBuilder sb = new StringBuilder();
            boolean truncated = false;
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(new FileInputStream(target),
                            StandardCharsets.UTF_8))) {
                char[] buf = new char[4096];
                int n;
                while ((n = r.read(buf)) != -1) {
                    if (sb.length() >= limit) {
                        truncated = true;
                        break;
                    }
                    int take = Math.min(n, limit - sb.length());
                    sb.append(buf, 0, take);
                    if (take < n) {
                        truncated = true;
                        break;
                    }
                }
            }
            o.put("ok", true);
            o.put("path", target.getAbsolutePath());
            o.put("content", sb.toString());
            o.put("truncated", truncated);
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignore) {}
        }
        return o;
    }

    private static boolean needsRelocate(String s) {
        return s.contains(OLD_TERMUX_PREFIX)
                || s.contains(OLD_AGY_PREFIX)
                || s.contains(OLD_TERMUX_USER0_PREFIX)
                || s.contains(OLD_AGY_USER0_PREFIX);
    }

    private static String relocateText(String s, String actualPrefix) {
        return s.replace(OLD_TERMUX_PREFIX, actualPrefix)
                .replace(OLD_AGY_PREFIX, actualPrefix)
                .replace(OLD_TERMUX_USER0_PREFIX, actualPrefix)
                .replace(OLD_AGY_USER0_PREFIX, actualPrefix);
    }

    public JSONObject listDir(String path) {
        JSONObject o = new JSONObject();
        try {
            File target = resolvePath(path);
            if (!target.exists()) {
                o.put("ok", false);
                o.put("error", "Direktori tidak ditemukan: " + target.getAbsolutePath());
                return o;
            }
            if (!target.isDirectory()) {
                o.put("ok", false);
                o.put("error", "Path bukan direktori: " + target.getAbsolutePath());
                return o;
            }
            File[] files = target.listFiles();
            org.json.JSONArray entries = new org.json.JSONArray();
            if (files != null) {
                java.util.Arrays.sort(files, (a, b) -> {
                    if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                    return a.getName().compareToIgnoreCase(b.getName());
                });
                for (File f : files) {
                    JSONObject item = new JSONObject();
                    item.put("name", f.getName());
                    item.put("isDir", f.isDirectory());
                    if (f.isFile()) item.put("size", f.length());
                    entries.put(item);
                }
            }
            o.put("ok", true);
            o.put("path", target.getAbsolutePath());
            o.put("count", entries.length());
            o.put("entries", entries);
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {}
        }
        return o;
    }

    public JSONObject deleteFile(String path, boolean recursive) {
        JSONObject o = new JSONObject();
        try {
            File target = resolvePath(path);
            File canonicalTarget = target.getCanonicalFile();
            if ("/".equals(canonicalTarget.getAbsolutePath())
                    || canonicalTarget.equals(prefixDir.getCanonicalFile())
                    || canonicalTarget.equals(homeDir.getCanonicalFile())) {
                o.put("ok", false);
                o.put("error", "Menolak menghapus direktori root sistem/container: " + canonicalTarget.getAbsolutePath());
                return o;
            }
            if (!target.exists()) {
                o.put("ok", false);
                o.put("error", "File/direktori tidak ditemukan: " + target.getAbsolutePath());
                return o;
            }
            boolean deleted = recursive ? deleteRecursive(target) : target.delete();
            o.put("ok", deleted);
            o.put("path", target.getAbsolutePath());
            if (!deleted) {
                o.put("error", "Gagal menghapus (mungkin direktori tidak kosong, gunakan recursive=true).");
            }
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {}
        }
        return o;
    }

    private boolean deleteRecursive(File f) {
        if (f.isDirectory() && !Files.isSymbolicLink(f.toPath())) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    if (!deleteRecursive(c)) return false;
                }
            }
        }
        return f.delete();
    }

    public JSONObject replaceInFile(String path, String targetContent, String replacementContent, boolean allowMultiple) {
        JSONObject o = new JSONObject();
        try {
            File target = resolvePath(path);
            if (!target.isFile()) {
                o.put("ok", false);
                o.put("error", "File tidak ditemukan: " + target.getAbsolutePath());
                return o;
            }
            if (targetContent == null || targetContent.isEmpty()) {
                o.put("ok", false);
                o.put("error", "target_content tidak boleh kosong.");
                return o;
            }
            String content = new String(Files.readAllBytes(target.toPath()), StandardCharsets.UTF_8);
            int idx = content.indexOf(targetContent);
            if (idx < 0) {
                o.put("ok", false);
                o.put("error", "target_content tidak ditemukan di file.");
                return o;
            }
            String repl = replacementContent == null ? "" : replacementContent;
            int count = 0;
            String updated;
            if (allowMultiple) {
                int pos = 0;
                while ((pos = content.indexOf(targetContent, pos)) >= 0) {
                    count++;
                    pos += targetContent.length();
                }
                updated = content.replace(targetContent, repl);
            } else {
                int second = content.indexOf(targetContent, idx + targetContent.length());
                if (second >= 0) {
                    o.put("ok", false);
                    o.put("error", "target_content ditemukan lebih dari satu kali. Gunakan allow_multiple=true atau beri konteks lebih spesifik.");
                    return o;
                }
                updated = content.substring(0, idx) + repl + content.substring(idx + targetContent.length());
                count = 1;
            }
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(updated.getBytes(StandardCharsets.UTF_8));
            }
            o.put("ok", true);
            o.put("path", target.getAbsolutePath());
            o.put("replacements", count);
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {}
        }
        return o;
    }

    public JSONObject multiReplaceInFile(String path, org.json.JSONArray chunks) {
        JSONObject o = new JSONObject();
        try {
            File target = resolvePath(path);
            if (!target.isFile()) {
                o.put("ok", false);
                o.put("error", "File tidak ditemukan: " + target.getAbsolutePath());
                return o;
            }
            if (chunks == null || chunks.length() == 0) {
                o.put("ok", false);
                o.put("error", "replacement_chunks tidak boleh kosong.");
                return o;
            }
            String content = new String(Files.readAllBytes(target.toPath()), StandardCharsets.UTF_8);
            int applied = 0;
            for (int i = 0; i < chunks.length(); i++) {
                JSONObject c = chunks.optJSONObject(i);
                if (c == null) continue;
                String t = c.optString("target_content", c.optString("target", ""));
                String r = c.optString("replacement_content", c.optString("replacement", ""));
                boolean multi = c.optBoolean("allow_multiple", false);
                if (t.isEmpty()) {
                    o.put("ok", false);
                    o.put("error", "Chunk #" + (i + 1) + " memiliki target_content kosong.");
                    return o;
                }
                int idx = content.indexOf(t);
                if (idx < 0) {
                    o.put("ok", false);
                    o.put("error", "Chunk #" + (i + 1) + " tidak ditemukan di file.");
                    return o;
                }
                if (multi) {
                    content = content.replace(t, r);
                } else {
                    content = content.substring(0, idx) + r + content.substring(idx + t.length());
                }
                applied++;
            }
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(content.getBytes(StandardCharsets.UTF_8));
            }
            o.put("ok", true);
            o.put("path", target.getAbsolutePath());
            o.put("chunks_applied", applied);
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {}
        }
        return o;
    }

    public File resolvePath(String path) {
        if (path == null || path.isEmpty() || path.equals("~")) return homeDir;
        if (path.startsWith("~/")) return new File(homeDir, path.substring(2));
        if (path.equals("/root") || path.equals("/root/")) return homeDir;
        if (path.startsWith("/root/")) return new File(homeDir, path.substring(6));
        File f = new File(path);
        return f.isAbsolute() ? f : new File(homeDir, path);
    }

    private boolean assetExists(String assetPath) {
        try (InputStream in = context.getAssets().open(assetPath)) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void copyAssetFile(String assetPath, File dest) throws Exception {
        dest.getParentFile().mkdirs();
        try (InputStream in = context.getAssets().open(assetPath);
             OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        }
    }

    private void copyAssetTree(String assetDir, File destDir) throws Exception {
        AssetManager am = context.getAssets();
        String[] entries = am.list(assetDir);
        if (entries == null || entries.length == 0) {
            try {
                copyAssetFile(assetDir, destDir);
            } catch (Exception ignore) {
                destDir.mkdirs();
            }
            return;
        }
        destDir.mkdirs();
        for (String name : entries) {
            String childAsset = assetDir + "/" + name;
            File childDest = new File(destDir, name);
            String[] sub = am.list(childAsset);
            if (sub != null && sub.length > 0) {
                copyAssetTree(childAsset, childDest);
            } else {
                copyAssetFile(childAsset, childDest);
            }
        }
    }

    private void chmodExecRecursive(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) chmodExecRecursive(f);
            else {
                try {
                    Os.chmod(f.getAbsolutePath(), 0b111_101_101);
                } catch (Throwable ignored) {
                    f.setExecutable(true, false);
                }
            }
        }
    }
}
