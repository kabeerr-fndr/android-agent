package app.androidagent.hidden;

import android.view.Surface;

// Runs in Shizuku's shell process (uid 2000), with adb shell permissions.
interface IShellService {
    void destroy() = 16777114;

    // Runs a shell command; returns exit code, then stdout and stderr.
    String exec(String command) = 1;

    // Creates a virtual display as the shell user. Returns the display id, or -1 (see lastError).
    int createDisplay(String name, int width, int height, int dpi, in Surface surface, int flags) = 2;

    void releaseDisplay(int displayId) = 3;

    String lastError() = 4;
}
