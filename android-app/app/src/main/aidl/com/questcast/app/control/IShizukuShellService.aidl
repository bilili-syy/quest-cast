package com.questcast.app.control;

import android.view.Surface;

interface IShizukuShellService {
    boolean ping();
    String getLastError();
    boolean injectTap(int x, int y, long durationMs, int displayId);
    boolean injectSwipe(int x1, int y1, int x2, int y2, long durationMs, int displayId);
    boolean injectKeyEvent(int keyCode, int displayId);
    boolean injectText(String text, int displayId);
    int createVirtualDisplay(String name, int width, int height, int dpi, in Surface surface);
    void releaseVirtualDisplay(int displayId);
    boolean launchAppOnDisplay(String packageName, String activityClass, int displayId);
    void destroy();
}
