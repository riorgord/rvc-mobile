package com.rvc.control;

interface IRvcControl {
    String ping();
    String getStatus();
    String getRoles();
    String prepareRole(String roleId);
    String startTakeover(String roleId, int key, float rms, float idx, float prot, String f0, int brightness);
    String setParams(int key, float rms, float idx, float prot, String f0, int brightness);
    String getParams();
    String setEarMonitor(boolean enabled);
    String startAudition(String roleId);
    String stopAudition();
    String cancelAudition();
    String stopTakeover();
    String openApp();
}
