package com.wechip.screenshare;

interface IDisplayPowerService {
    boolean setScreenPower(boolean on);
    void destroy();
}
