package moe.shizuku.manager.shell

import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import rikka.rish.Rish
import rikka.rish.RishConfig
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants
import kotlin.system.exitProcess

class Shell : Rish() {

    override fun requestPermission(onGrantedRunnable: Runnable) {
        when {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> {
                onGrantedRunnable.run()
            }
            Shizuku.shouldShowRequestPermissionRationale() -> {
                denyAndExit()
            }
            else -> {
                val listener = object : Shizuku.OnRequestPermissionResultListener {
                    override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                        Shizuku.removeRequestPermissionResultListener(this)
                        if (grantResult == PackageManager.PERMISSION_GRANTED) {
                            onGrantedRunnable.run()
                        } else {
                            denyAndExit()
                        }
                    }
                }
                Shizuku.addRequestPermissionResultListener(listener)
                Shizuku.requestPermission(0)
            }
        }
    }

    private fun denyAndExit(): Nothing {
        System.err.println("Permission denied")
        System.err.flush()
        exitProcess(1)
    }

    companion object {
        private const val RISH_TIMEOUT_MS = 30_000
        private const val MIN_RISH_SERVER_VERSION = 12

        @JvmStatic
        fun main(args: Array<String>, packageName: String, binder: IBinder, handler: Handler) {
            RishConfig.init(binder, ShizukuApiConstants.BINDER_DESCRIPTOR, RISH_TIMEOUT_MS)
            Shizuku.onBinderReceived(binder, packageName)
            Shizuku.addBinderReceivedListenerSticky {
                val version = Shizuku.getVersion()
                if (version < MIN_RISH_SERVER_VERSION) {
                    System.err.println("Rish requires server $MIN_RISH_SERVER_VERSION (running $version)")
                    System.err.flush()
                    exitProcess(1)
                }
                Shell().start(args)
            }
        }
    }
}
