package jiannlee22.funnytool;

import android.os.ParcelFileDescriptor;

interface IGroupEndActions {
    String forceStop(String packageName, boolean allUsers) = 1;
    String reboot() = 2;
    String captureScreen(in ParcelFileDescriptor writeEnd, boolean raw) = 3;
    void destroy() = 16777114;
}
