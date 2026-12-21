package com.lllue.bridge;

// Runs in a Shizuku UserService process with shell (uid 2000) identity.
interface IShellService {
    void destroy() = 16777114;
    // Run a command (argv, no shell interpolation). Returns "exit\n<output>".
    String exec(in String[] cmd) = 1;
    // screencap main display, scaled JPEG bytes (empty array on failure).
    byte[] screenshotJpeg(int maxWidth) = 2;
    // Experimental virtual display. Returns displayId or -1.
    int vdispCreate(int width, int height, int dpi) = 3;
    byte[] vdispScreenshotJpeg(int maxWidth) = 4;
    void vdispDestroy() = 5;
    int vdispId() = 6;
}
