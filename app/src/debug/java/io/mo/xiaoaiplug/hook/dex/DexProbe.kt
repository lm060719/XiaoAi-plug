package io.mo.xiaoaiplug.hook.dex

import org.luckypray.dexkit.DexKitBridge

/** Read-only on-device verification via app_process, without installing or restarting the host. */
object DexProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        // app_process 启动前将调试版 libdexkit.so 所在目录加入 LD_LIBRARY_PATH。
        require(args.size == 1) { "Usage: DexProbe <apkPath> (libdexkit.so on LD_LIBRARY_PATH)" }
        System.loadLibrary("dexkit")
        val result = DexKitBridge.create(args[0]).use { DexFingerprints.scan(it, TargetSymbols()) }
        println(result.diagnosticText())
        println("DEX_PROBE_RESULT ${result.matchedCount}/${DexScanResult.REQUIRED_KEYS.size} complete=${result.cacheable}")
    }
}
