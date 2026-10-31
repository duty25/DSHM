package com.siliconleap.app.runtime;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
public final class StartupMaintenanceTest {
 static int passed=0;
 static void check(boolean value,String name) { if(!value)throw new AssertionError(name); passed++;System.out.println("PASS "+name); }
 static BiConsumer<Long,Integer> signal=(pid,sig)->{try{new ProcessBuilder("/bin/kill","-"+sig,pid.toString()).start().waitFor();}catch(Exception e){throw new RuntimeException(e);}};
 static boolean live(long pid)throws Exception {Path p=Path.of("/proc/"+pid+"/stat");if(!Files.exists(p))return false;String s=Files.readString(p);return s.charAt(s.lastIndexOf(')')+2)!='Z';}
 public static void main(String[] args)throws Exception {
  List<String> logs=Collections.synchronizedList(new ArrayList<>());
  long before=System.nanoTime();
  var ok=StartupMaintenance.run(new ProcessBuilder("/bin/sh","-c","sleep .5; echo DONE"),2000,new AtomicBoolean(),logs::add,signal);
  check(ok.canStart()&&logs.contains("DONE")&&(System.nanoTime()-before)>400_000_000L,"wait for real completion, not reader timing");
  var failed=StartupMaintenance.run(new ProcessBuilder("/bin/sh","-c","echo FAILURE; exit 7"),2000,new AtomicBoolean(),logs::add,signal);
  check(!failed.canStart()&&failed.exitCode==7,"nonzero exit blocks server");
  var missing=StartupMaintenance.run(new ProcessBuilder("/dshm-no-such-executable"),100,new AtomicBoolean(),logs::add,signal);
  check(!missing.canStart()&&missing.error!=null,"spawn error blocks server");
  Path dir=Files.createTempDirectory("dshm-maintenance-test-");
  Path child=dir.resolve("child.pid"),grandchild=dir.resolve("grandchild.pid");
  // Both descendants ignore TERM. The supervisor must escalate only these owned PIDs.
  String command="sh -c 'trap \"\" TERM; sleep 60 & echo $! > \""+grandchild+"\"; wait' & echo $! > \""+child+"\"; wait";
  Process unrelated=new ProcessBuilder("/bin/sleep","60").start();
  try {
   var timeout=StartupMaintenance.run(new ProcessBuilder("/bin/sh","-c",command),1200,new AtomicBoolean(),logs::add,signal);
   check(!timeout.canStart()&&timeout.timedOut&&timeout.cleanupComplete,"timeout blocks startup and confirms owned-tree cleanup");
   check(!live(Long.parseLong(Files.readString(child).trim()))&&!live(Long.parseLong(Files.readString(grandchild).trim())),"child and grandchild cannot continue an upgrade after timeout");
   check(unrelated.isAlive(),"unrelated processes are untouched");
   AtomicBoolean cancel=new AtomicBoolean();Thread t=new Thread(()->{try{Thread.sleep(800);}catch(Exception ignored){}cancel.set(true);});t.start();
   var cancelled=StartupMaintenance.run(new ProcessBuilder("/bin/sh","-c",command),10000,cancel,logs::add,signal);t.join();
   check(!cancelled.canStart()&&cancelled.cancelled&&cancelled.cleanupComplete,"user cancellation blocks startup and terminates owned children");
  } finally {unrelated.destroyForcibly();unrelated.waitFor();Files.deleteIfExists(child);Files.deleteIfExists(grandchild);Files.delete(dir);}
  check(StartupMaintenance.shouldInstallBundled(false,null,null,"0.1.7","build"),"fresh installation may install bundled SDK");
  check(!StartupMaintenance.shouldInstallBundled(true,"0.2.1-rc.5","custom","0.1.7-rc.1","build"),"newer user SDK must not be downgraded");
  check(!StartupMaintenance.shouldInstallBundled(true,null,null,"0.1.7-rc.1","build"),"unknown installed version is not overwritten");
  check(!StartupMaintenance.shouldInstallBundled(true,"0.1.7-rc.1","build","0.1.7-rc.1","build"),"matching SDK is preserved");
  check(StartupMaintenance.shouldInstallBundled(true,"0.1.7-rc.1","old","0.1.7-rc.1","build"),"same-version explicit bundled fixes remain available");
  System.out.println("PASS TOTAL "+passed);
 }
}
