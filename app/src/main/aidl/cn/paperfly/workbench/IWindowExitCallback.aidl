package cn.paperfly.workbench;

/** Fork addition: service-to-UI notification that an app exited its virtual display. */
interface IWindowExitCallback {
    oneway void onWindowExited(int displayId);
}
