package com.zfold8.controller.shizuku;

import android.view.Surface;

interface IVirtualHidService {
    void destroy() = 16777114;
    boolean startGamepad() = 1;
    void sendReport(in byte[] report) = 2;
    void stopGamepad() = 3;
    boolean isRunning() = 4;
    String getLastError() = 5;
    int startSecondaryDisplay(in Surface surface, int width, int height, int dpi) = 6;
    void resizeSecondaryDisplay(int width, int height, int dpi) = 7;
    void stopSecondaryDisplay() = 8;
    void injectSecondaryTouch(int action, float x, float y, long downTime, long eventTime) = 9;
    String getLastDisplayError() = 10;
}
