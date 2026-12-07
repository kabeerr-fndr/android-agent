package app.androidagent.hidden

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.IBinder
import android.view.Surface
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Experimental: runs apps on a hidden virtual display, using Shizuku for adb shell permissions, so the agent
 * can work in an app while the real screen stays on whatever the user is doing.
 */
class HiddenScreen(private val context: Context) {

    @Volatile var shell: IShellService? = null
        private set
    private var connection: ServiceConnection? = null

    val installed: Boolean get() = try {
        context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0); true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    val running: Boolean get() = try { Shizuku.pingBinder() } catch (_: Throwable) { false }

    val permitted: Boolean get() = running && !Shizuku.isPreV11() &&
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED

    fun version(): Int = try { Shizuku.getVersion() } catch (_: Throwable) { -1 }

    /** Asks Shizuku for permission; the answer comes to [listener] on the main thread. */
    fun requestPermission(listener: Shizuku.OnRequestPermissionResultListener) {
        Shizuku.addRequestPermissionResultListener(listener)
        Shizuku.requestPermission(REQUEST_CODE)
    }

    private fun args() = Shizuku.UserServiceArgs(ComponentName(context.packageName, ShellService::class.java.name))
        .daemon(false)
        .processNameSuffix("shell")
        .debuggable(false)
        .version(SERVICE_VERSION)

    /** Starts the shell service and waits for it. Call off the main thread. */
    fun bind(timeoutMs: Long = 10_000): IShellService? {
        shell?.let { if (it.asBinder().pingBinder()) return it }
        val latch = CountDownLatch(1)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder != null && binder.pingBinder()) shell = IShellService.Stub.asInterface(binder)
                latch.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName?) { shell = null }
        }
        connection = conn
        Shizuku.bindUserService(args(), conn)
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return shell
    }

    fun unbind() {
        connection?.let { runCatching { Shizuku.unbindUserService(args(), it, true) } }
        connection = null
        shell = null
    }

    /** Runs a shell command; returns (exit code, output). */
    fun exec(command: String): Pair<Int, String> {
        val s = shell ?: return -1 to "Shell service not connected."
        val raw = s.exec(command)
        val code = raw.substringBefore('\n').toIntOrNull() ?: -1
        return code to raw.substringAfter('\n', "").trim()
    }

    /** A private display owned by this app: no special permission, but other apps may not be visible to accessibility. */
    fun createPrivateDisplay(width: Int, height: Int, dpi: Int, surface: Surface, flags: Int): VirtualDisplay? =
        context.getSystemService(DisplayManager::class.java).createVirtualDisplay("agent-hidden", width, height, dpi, surface, flags)

    /** Starts an activity on a display, as the shell user. */
    fun start(displayId: Int, intentArgs: String): Pair<Int, String> = exec("am start --display $displayId -W $intentArgs")

    companion object {
        const val REQUEST_CODE = 41
        private const val SERVICE_VERSION = 1

        // VirtualDisplay flags. Values from the platform; several are hidden from the public SDK.
        const val FLAG_PUBLIC = 1
        const val FLAG_OWN_CONTENT_ONLY = 1 shl 3
        const val FLAG_SUPPORTS_TOUCH = 1 shl 6
        const val FLAG_ROTATES_WITH_CONTENT = 1 shl 7
        const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        const val FLAG_TRUSTED = 1 shl 10
        const val FLAG_OWN_DISPLAY_GROUP = 1 shl 11
        const val FLAG_ALWAYS_UNLOCKED = 1 shl 12
        const val FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13
    }
}
