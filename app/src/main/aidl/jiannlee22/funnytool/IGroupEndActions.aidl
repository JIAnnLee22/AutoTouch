package jiannlee22.funnytool;

interface IGroupEndActions {
    String forceStop(String packageName, boolean allUsers) = 1;
    String reboot() = 2;
    void destroy() = 16777114;
}
