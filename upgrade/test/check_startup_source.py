from pathlib import Path
r=Path(__file__).resolve().parents[2]
s=(r/'android/app/src/main/java/com/siliconleap/app/runtime/RuntimeManager.kt').read_text()
sub=(r/'android/app/src/main/java/com/siliconleap/app/runtime/SubsystemManager.kt').read_text()
gradle=(r/'android/app/build.gradle.kts').read_text()

assert 'if (!maintenanceHook()) return' in s
assert s.index('if (!maintenanceHook()) return') < s.index('val command = listOf(node.absolutePath')
assert 'reader.join(120000L)' not in s
assert 'if (_state.value.phase != ServerPhase.STARTING) return' in s
assert 'maintenanceCancellation?.set(true)' in s
assert 'pb.environment()["DSHM_APP_VERSION_CODE"] = BuildConfig.VERSION_CODE.toString()' in s
assert 'StartupMaintenance.shouldInstallBundled(' in s
assert 'versionCode = 2015000' in gradle
# Keep the previous build marker: an App-only update must not silently reinstall the SDK.
assert '"0.1.7-rc.1+dshm.2.1.46' in gradle
print('PASS startup wiring and no automatic runtime downgrade')

# v2.1.48: 就绪等待必须持续等待，不能再保留固定超时判失败
assert 'SLOW_START_NOTICE_MS = 300_000L' in s
assert 'READY_TIMEOUT_MS' not in s
assert '服务启动超时' not in s
assert 'while (true)' in s

# v2.1.50: 软链安全删除与外部/高版本运行时覆盖硬保护（彻底防止清空 0.2.2 部署目录）
assert '.deleteRecursively()' not in s, 'RuntimeManager.kt must not use symlink-following deleteRecursively()'
assert '.deleteRecursively()' not in sub, 'SubsystemManager.kt must not use symlink-following deleteRecursively()'
assert 'StartupMaintenance.deleteTreeNoFollow(' in s
assert 'StartupMaintenance.isSymlinkRuntime(' in s
assert 'StartupMaintenance.shouldAllowRuntimeReplace(' in s
assert 'StartupMaintenance.shouldShowRuntimeUpdate(' in s
assert 'isExternallyManagedRuntime()' in s
print('PASS v2.1.50 symlink-safe deletion and external runtime protection guards')
