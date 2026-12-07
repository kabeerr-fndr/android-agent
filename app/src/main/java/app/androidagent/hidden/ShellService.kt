package app.androidagent.hidden

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.view.Surface
import kotlin.system.exitProcess

/**
 * Shizuku user service: this class runs in a separate process as the shell user (like `adb shell`), so it can
 * start activities on any display and create public virtual displays. The app talks to it over [IShellService].
 */
class ShellService() : IShellService.Stub() {

    private var context: Context? = null
    private val displays = mutableMapOf<Int, VirtualDisplay>()
    @Volatile private var error = ""

    /** Shizuku passes a context when the service has this constructor (API 13+). */
    constructor(context: Context) : this() {
        this.context = context
    }

    override fun destroy() {
        displays.values.forEach { runCatching { it.release() } }
        exitProcess(0)
    }

    override fun exec(command: String): String = try {
        val p = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        "$code\n$out"
    } catch (e: Exception) {
        "-1\n${e.javaClass.simpleName}: ${e.message}"
    }

    override fun createDisplay(name: String, width: Int, height: Int, dpi: Int, surface: Surface, flags: Int): Int {
        val ctx = context ?: run { error = "No context in the shell service."; return -1 }
        // The display manager checks the package against the calling uid, so ask as the shell package.
        val shell = try { ctx.createPackageContext("com.android.shell", 0) } catch (_: Exception) { ctx }
        return try {
            val vd = shell.getSystemService(DisplayManager::class.java).createVirtualDisplay(name, width, height, dpi, surface, flags)
                ?: run { error = "createVirtualDisplay returned null"; return -1 }
            displays[vd.display.displayId] = vd
            vd.display.displayId
        } catch (e: Exception) {
            error = "${e.javaClass.simpleName}: ${e.message}"
            -1
        }
    }

    override fun releaseDisplay(displayId: Int) {
        displays.remove(displayId)?.release()
    }

    override fun lastError(): String = error
}
