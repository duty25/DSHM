package com.siliconleap.app.runtime;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Android-compatible process supervisor, tested on real child processes without Android mocks. */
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
    public static boolean shouldInstallBundled(boolean installed, String version, String build, String expectedVersion, String expectedBuild) {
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
