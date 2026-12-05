package com.siliconleap.app.runtime;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Android-compatible process supervisor & symlink-safe runtime guard, tested on real processes/symlinks without Android mocks. */
public final class StartupMaintenance {
    private StartupMaintenance() {}
    public static final class Result {
        public final Integer exitCode;
        public final boolean timedOut, cancelled, cleanupComplete;
        public final String error;
        Result(Integer code, boolean timeout, boolean cancel, boolean clean, String error) {
            this.exitCode=code; this.timedOut=timeout; this.cancelled=cancel;
            this.cleanupComplete=clean; this.error=error;
        }
        public boolean canStart() { return exitCode != null && exitCode == 0 && !timedOut && !cancelled && error == null; }
    }

    /**
     * Symlink-safe recursive deletion: never follows symbolic links into external directories.
     * Any symbolic link (even pointing to a directory) is unlinked directly without touching its target.
     */
    public static boolean deleteTreeNoFollow(Path root) {
        if (root == null) return true;
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return true;
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.deleteIfExists(root);
            } catch (IOException ignored) {
                return false;
            }
            return !Files.exists(root, LinkOption.NOFOLLOW_LINKS);
        }
        final AtomicBoolean allOk = new AtomicBoolean(true);
        try {
            Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), Integer.MAX_VALUE, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    // Defense-in-depth: never descend into a symlinked directory.
                    if (Files.isSymbolicLink(dir)) {
                        try { Files.deleteIfExists(dir); } catch (IOException e) { allOk.set(false); }
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    try { Files.deleteIfExists(file); } catch (IOException e) { allOk.set(false); }
                    return FileVisitResult.CONTINUE;
                }
                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    try { Files.deleteIfExists(file); } catch (IOException e) { allOk.set(false); }
                    return FileVisitResult.CONTINUE;
                }
                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                    try { Files.deleteIfExists(dir); } catch (IOException e) { allOk.set(false); }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            allOk.set(false);
        }
        return allOk.get() && !Files.exists(root, LinkOption.NOFOLLOW_LINKS);
    }

    /** True when prefix/lib/node_modules is a symbolic link (externally / manually managed runtime). */
    public static boolean isSymlinkRuntime(Path prefix) {
        if (prefix == null) return false;
        return Files.isSymbolicLink(prefix.resolve("lib").resolve("node_modules"));
    }

    /** Returns the symlink target of prefix/lib/node_modules if it is a symbolic link, else null. */
    public static String readRuntimeLinkTarget(Path prefix) {
        if (prefix == null) return null;
        Path modules = prefix.resolve("lib").resolve("node_modules");
        if (!Files.isSymbolicLink(modules)) return null;
        try {
            return Files.readSymbolicLink(modules).toString();
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * SemVer comparison: returns > 0 if a > b, < 0 if a < b, 0 if equal.
     * Supports optional leading 'v', '+build' metadata, and dot-separated prerelease identifiers (e.g. 0.2.2-rc.5).
     */
    public static int compareSemVer(String a, String b) {
        if (Objects.equals(a, b)) return 0;
        if (a == null || a.isBlank()) return (b == null || b.isBlank()) ? 0 : -1;
        if (b == null || b.isBlank()) return 1;
        String ca = a.trim();
        if (ca.startsWith("v") || ca.startsWith("V")) ca = ca.substring(1);
        int plusA = ca.indexOf('+');
        if (plusA >= 0) ca = ca.substring(0, plusA);
        String cb = b.trim();
        if (cb.startsWith("v") || cb.startsWith("V")) cb = cb.substring(1);
        int plusB = cb.indexOf('+');
        if (plusB >= 0) cb = cb.substring(0, plusB);

        int dashA = ca.indexOf('-');
        String coreA = dashA >= 0 ? ca.substring(0, dashA) : ca;
        String preA = dashA >= 0 ? ca.substring(dashA + 1) : "";
        int dashB = cb.indexOf('-');
        String coreB = dashB >= 0 ? cb.substring(0, dashB) : cb;
        String preB = dashB >= 0 ? cb.substring(dashB + 1) : "";

        String[] aNums = coreA.split("\\.");
        String[] bNums = coreB.split("\\.");
        int len = Math.max(aNums.length, bNums.length);
        for (int i = 0; i < len; i++) {
            int na = parseIntOrZero(i < aNums.length ? aNums[i] : "0");
            int nb = parseIntOrZero(i < bNums.length ? bNums[i] : "0");
            if (na != nb) return Integer.compare(na, nb);
        }
        if (preA.equals(preB)) return 0;
        if (preA.isEmpty()) return 1;
        if (preB.isEmpty()) return -1;
        String[] pa = preA.split("\\.");
        String[] pb = preB.split("\\.");
        int pLen = Math.max(pa.length, pb.length);
        for (int i = 0; i < pLen; i++) {
            if (i >= pa.length) return -1;
            if (i >= pb.length) return 1;
            Integer ia = tryParseInt(pa[i]);
            Integer ib = tryParseInt(pb[i]);
            int cmp = (ia != null && ib != null) ? Integer.compare(ia, ib) : pa[i].compareTo(pb[i]);
            if (cmp != 0) return cmp;
        }
        return 0;
    }

    public static boolean isNewerSemVer(String candidate, String current) {
        if (candidate == null || candidate.isBlank() || current == null || current.isBlank()) return false;
        return compareSemVer(candidate, current) > 0;
    }

    private static int parseIntOrZero(String s) {
        Integer v = tryParseInt(s);
        return v != null ? v : 0;
    }

    private static Integer tryParseInt(String s) {
        if (s == null || s.isEmpty()) return null;
        try { return Integer.valueOf(s); } catch (NumberFormatException e) { return null; }
    }

    /**
     * Gate before any runtime download/extraction/replacement.
     * Refuses to overwrite when:
     * 1. prefix/lib/node_modules is a symbolic link (externally managed runtime such as 0.2.x deployment), or
     * 2. installedVersion is strictly newer than incomingVersion (prevents silent downgrade), or
     * 3. installedVersion is major >= 0.2.x while incomingVersion is 0.1.x.
     */
    public static boolean shouldAllowRuntimeReplace(Path prefix, String installedVersion, String incomingVersion) {
        if (isSymlinkRuntime(prefix)) return false;
        if (installedVersion != null && !installedVersion.isBlank()
                && incomingVersion != null && !incomingVersion.isBlank()
                && isNewerSemVer(installedVersion, incomingVersion)) {
            return false;
        }
        return true;
    }

    /** Whether the home screen should show the "update runtime" prompt. Never prompt for symlinked or newer runtimes. */
    public static boolean shouldShowRuntimeUpdate(boolean symlinkRuntime, String installedVersion, String expectedVersion) {
        if (symlinkRuntime) return false;
        return isNewerSemVer(expectedVersion, installedVersion);
    }

    public static boolean shouldInstallBundled(boolean installed, String version, String build, String expectedVersion, String expectedBuild) {
        return shouldInstallBundled(installed, false, version, build, expectedVersion, expectedBuild);
    }

    public static boolean shouldInstallBundled(boolean installed, boolean symlinkRuntime, String version, String build, String expectedVersion, String expectedBuild) {
        if (symlinkRuntime) return false;
        if (!installed) return true;
        // Unknown or different installed versions require an explicit decision, never an automatic overwrite.
        if (!Objects.equals(version, expectedVersion)) return false;
        return !Objects.equals(build, expectedBuild);
    }

    private static final class Identity {
        final long pid, parent; final String birth;
        Identity(long pid,long parent,String birth) { this.pid=pid; this.parent=parent; this.birth=birth; }
    }
    private static Identity identity(long pid) {
        try {
            String text=new String(java.nio.file.Files.readAllBytes(new File("/proc/"+pid+"/stat").toPath()), StandardCharsets.UTF_8);
            String[] fields=text.substring(text.lastIndexOf(')')+1).trim().split(" +");
            if (fields[0].equals("Z")) return null;
            return new Identity(pid,Long.parseLong(fields[1]),fields[19]);
        } catch (Exception ignored) { return null; }
    }
    private static Long pid(Process process) {
        try { return ((Number)Process.class.getMethod("pid").invoke(process)).longValue(); } catch (Exception ignored) {}
        // Android's Java Process does not universally expose Java 9 Process.pid().
        for (Class<?> type=process.getClass(); type!=null; type=type.getSuperclass()) {
            try { java.lang.reflect.Field f=type.getDeclaredField("pid"); f.setAccessible(true); return ((Number)f.get(process)).longValue(); }
            catch (Exception ignored) {}
        }
        return null;
    }
    private static void discover(Map<Long,Identity> owned, Long root) {
        if (root==null) return;
        Identity original=owned.get(root), now=identity(root);
        if (original==null && now!=null) owned.put(root,now);
        List<Identity> all=new ArrayList<>();
        File[] files=new File("/proc").listFiles();
        if (files==null) return;
        for (File file:files) {
            try { Identity value=identity(Long.parseLong(file.getName())); if (value!=null) all.add(value); }
            catch (NumberFormatException ignored) {}
        }
        boolean changed;
        do {
            changed=false;
            for (Identity item:all) {
                Identity parent=owned.get(item.parent), live=parent==null?null:identity(parent.pid);
                if (parent!=null && live!=null && live.birth.equals(parent.birth) && !owned.containsKey(item.pid)) {
                    owned.put(item.pid,item); changed=true;
                }
            }
        } while(changed);
    }
    private static boolean alive(Identity item) {
        Identity current=identity(item.pid);
        return current!=null && current.birth.equals(item.birth);
    }
    private static boolean terminate(Process process, Map<Long,Identity> owned, Long root, BiConsumer<Long,Integer> signal) {
        discover(owned,root);
        // Snapshot birth identity before killing the shell: descendants may then be reparented.
        for (Identity item:new ArrayList<>(owned.values())) if (!Objects.equals(item.pid,root) && alive(item)) {
            try { signal.accept(item.pid,15); } catch (Exception ignored) {}
        }
        process.destroy();
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime()<until && (process.isAlive() || owned.values().stream().anyMatch(StartupMaintenance::alive))) {
            try { Thread.sleep(25); } catch (InterruptedException ignored) { break; }
        }
        for (Identity item:owned.values()) if (alive(item)) {
            try { signal.accept(item.pid,9); } catch (Exception ignored) {}
        }
        process.destroyForcibly();
        try { process.waitFor(2,TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        long killUntil=System.nanoTime()+TimeUnit.SECONDS.toNanos(1);
        while (System.nanoTime()<killUntil && owned.values().stream().anyMatch(StartupMaintenance::alive)) {
            try { Thread.sleep(25); } catch (InterruptedException ignored) { break; }
        }
        return !process.isAlive() && root!=null && owned.values().stream().noneMatch(StartupMaintenance::alive);
    }
    public static Result run(ProcessBuilder builder,long timeoutMs,AtomicBoolean cancellation,Consumer<String> logger,BiConsumer<Long,Integer> signal) {
        Process process=null; Thread reader=null; Map<Long,Identity> owned=new LinkedHashMap<>();
        boolean timeout=false,cancelled=false,clean=true; Integer code=null; String error=null;
        try {
            builder.redirectErrorStream(true);
            process=builder.start(); final Process child=process;
            Long root=pid(process); discover(owned,root);
            logger.accept("[DSHM] maintenance pid="+root);
            reader=new Thread(()->{
                try (BufferedReader input=new BufferedReader(new InputStreamReader(child.getInputStream(),StandardCharsets.UTF_8))) {
                    String line; while ((line=input.readLine())!=null) logger.accept(line);
                } catch (IOException ignored) {} // Closed deliberately on failure/cancellation.
            },"dshm-maintenance-output");
            reader.setDaemon(true); reader.start();
            long start=System.nanoTime(), lastProgress=start, lastScan=start;
            while (!process.waitFor(100,TimeUnit.MILLISECONDS)) {
                long now=System.nanoTime();
                if (now-lastScan>=TimeUnit.MILLISECONDS.toNanos(500)) { discover(owned,root); lastScan=now; }
                cancelled=cancellation.get(); timeout=now-start>=TimeUnit.MILLISECONDS.toNanos(timeoutMs);
                if (cancelled||timeout) { clean=terminate(process,owned,root,signal); break; }
                if (now-lastProgress>=TimeUnit.SECONDS.toNanos(15)) {
                    logger.accept("[DSHM] 维护仍在进行（已等待 "+TimeUnit.NANOSECONDS.toSeconds(now-start)+" 秒）；完成前不会启动服务");
                    lastProgress=now;
                }
            }
            cancelled=cancelled||cancellation.get();
            if (cancelled && !timeout) clean=terminate(process,owned,root,signal);
            if (!process.isAlive()) code=process.exitValue();
        } catch (Exception failure) {
            error=failure.getClass().getSimpleName()+": "+failure.getMessage();
            if (process!=null) clean=terminate(process,owned,pid(process),signal);
        } finally {
            if (reader!=null) {
                try { reader.join(1000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                // A successful hook may deliberately launch a redirected profile watcher.
                // Do not kill such daemons; also never wait indefinitely for an inherited pipe.
                if (reader.isAlive() && process!=null) try { process.getInputStream().close(); } catch (IOException ignored) {}
            }
        }
        logger.accept("[DSHM] maintenance exit="+code+" timeout="+timeout+" cancelled="+cancelled+" cleanup="+clean);
        return new Result(code,timeout,cancelled,clean,error);
    }
}
