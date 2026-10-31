# DSHM v2.1.47: fail-closed startup maintenance

Base: `stable/v2.1.46` (`21380cf`). Same package and existing release signing identity. No releases or default branches are modified by the build.

## Why restart did not upgrade DSH

The old hook joined its log reader for 120 seconds, killed only the parent Bash, returned `exit=-1`, and ignored that failure. A long-running Node backup could survive while the App launched the old DSH. Also, the bootstrap compared installed and bundled versions for equality and could downgrade a separately upgraded SDK on a later restart.

## Changes

- Wait for the actual maintenance exit, streaming logs and a 15-second heartbeat; cold backup may take minutes. Hard deadline: 45 minutes.
- Nonzero exit, spawn failure, timeout, or user cancellation blocks server startup. A failed hook never falls through to an online runtime switch.
- Timeout/cancellation sends TERM then KILL only to the owned process tree, verifying `/proc` birth identity before every signal; unrelated processes are untouched.
- Stop/restart cancels active maintenance. Preserve its error instead of overwriting it with a server-ready error.
- A valid installed SDK with a different version (including newer DSH 0.2.1) is not overwritten with the older APK SDK. Keep the existing runtime build stamp.
- This is an **App-only in-place upgrade**: the APK reuses every native library from the verified existing release, and does not bundle or reinstall a DSH SDK. Existing plugins, credentials and sessions remain on device. It is not a fresh-install runtime distribution.

## Tests and signing

`StartupMaintenanceTest.java` launches real shell/child/grandchild processes. It covers completion, nonzero and spawn failures, TERM-resistant children, timeout escalation, cancellation, unrelated-process isolation, and installed-version selection. CI runs these before building. The APK verifier checks package, increased versionCode, exact original signing certificate, and all original native-library bytes. No debug-key fallback is allowed.

## Device rollout and rollback

Install over the existing App; **never uninstall or clear App data**. The paused per-device DSH upgrade must first be revalidated and rearmed. On the next complete App stop/start, the private rescue helper takes a new offline snapshot, then switches to the separately tested DSH 0.2.1 deployment. Do not treat the APK version as proof that the DSH runtime has switched; inspect the actual runtime package and rescue journal, then test real sessions and plugin pages.

The independent DSH rescue helper restores the retained 0.1.7 runtime and cold home, keeping post-upgrade sessions in a separate archive. App v2.1.47 also runs the restored 0.1.7 runtime. An older APK file is retained for provenance, but Android may reject versionCode downgrades: do not uninstall to force an APK rollback.
