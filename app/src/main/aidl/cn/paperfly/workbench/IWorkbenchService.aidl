package cn.paperfly.workbench;

import android.os.Bundle;
import android.view.Surface;
import android.view.MotionEvent;
import android.view.KeyEvent;
import cn.paperfly.workbench.IWindowExitCallback;

interface IWorkbenchService {
    String diagnostics() = 1;
    String launch(in String[] components, in int[] bounds) = 2;
    Bundle switchStage(in String[] components, int index, in int[] bounds, int hostTask, IBinder session, boolean stableSwitching) = 3;
    String endStage(int hostTask, boolean returnToHost) = 4;
    Bundle openLiveWindow(String component, in Surface surface, int width, int height, int density, int hostTask, IBinder session) = 5;
    oneway void liveTouch(int displayId, in MotionEvent event, IBinder session) = 6;
    oneway void liveKey(int displayId, int keyCode, IBinder session) = 7;
    String closeLiveStage(IBinder session) = 8;
    String closeLiveWindow(int displayId, IBinder session) = 9;
    oneway void focusLiveWindow(int displayId, IBinder session) = 10;
    Bundle liveMemory(IBinder session) = 11;
    Bundle resizeLiveStage(int width, int height, int density, IBinder session) = 12;
    Bundle rebindLiveSurface(String component, in Surface surface, IBinder session) = 13;
    Bundle resizeLiveWindow(int displayId, int width, int height, int density, IBinder session) = 14;
    Bundle backLiveWindow(int displayId, IBinder session) = 15;
    Bundle recentApplications() = 16;
    oneway void liveKeyEvent(int displayId, in KeyEvent event, IBinder session) = 17;
    Bundle openLiveInstance(String windowId, String component, in Surface surface, int width, int height, int density, int hostTask, IBinder session) = 18;
    Bundle rebindInstanceSurface(String windowId, in Surface surface, IBinder session) = 19;
    Bundle setLiveWindowsActive(in int[] displayIds, boolean active, IBinder session) = 20;
    Bundle openLiveInstanceWithBuffer(String windowId, String component, in Surface surface, int width, int height, int density, int hostTask, int bufferEdge, IBinder session) = 24;
    Bundle liveActivityLayout(int displayId, IBinder session) = 23;
    Bundle resizeLiveWindowForFullscreen(int displayId, int width, int height, int density, IBinder session) = 21;
    Bundle setLiveStagePresented(boolean presented, IBinder session) = 25;
    boolean recoverLiveWindowFrame(int displayId, IBinder session) = 26;
    Bundle reconcileLiveStage(boolean snapshotOnly, IBinder session) = 27;
    Bundle cloneApplications() = 28;
    Bundle openLiveInstanceForUser(String windowId, String component, int userId, in Surface surface, int width, int height, int density, int hostTask, int bufferEdge, IBinder session) = 29;
    Bundle openLiveInstanceConfigured(String windowId, String component, int userId, in Surface surface, int width, int height, int density, int hostTask, int bufferEdge, boolean ignoreSizeRestrictions, IBinder session) = 30;
    Bundle reconfigureLiveWindow(int displayId, int width, int height, int density, boolean fullscreen, boolean ignoreSizeRestrictions, IBinder session) = 31;
    Bundle liveInputStatus(IBinder session) = 32;
    Bundle runningBackgroundApps() = 33;
    oneway void registerExitCallback(IBinder session, IWindowExitCallback cb) = 34;
    oneway void unregisterExitCallback(IBinder session, IWindowExitCallback cb) = 35;
    void destroy() = 16777114;
}
