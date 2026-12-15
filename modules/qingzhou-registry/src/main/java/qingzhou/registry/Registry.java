package qingzhou.registry;

import java.util.List;

import qingzhou.dto.meta.InstanceInfo;

public interface Registry {
    long getRegistryDataVersion(); // 可用于前端缓存元数据

    AppStub getAppStub(String instanceId, String appCode);

    AppStubLocal getLocalApp(String appCode);

    List<String> getAllLocalApps();

    AppStubRemote getRemoteApp(String instanceId, String appCode);

    List<String> getAllRemoteApps(String instanceId);

    InstanceInfo getLocalInstance();

    InstanceInfo getRemoteInstance(String instanceId);

    List<String> getAllRemoteInstances();

    void addRemoteInstance(InstanceInfo instanceInfo);

    void removeRemoteInstance(String instanceId);

    /**
     * 最近因心跳超时被移除的实例（离线），最新的在最后，最多保留 100 个
     */
    List<InstanceInfo> getOfflineInstances();

    /**
     * 清空离线实例记录：只删离线记录本身，在线实例不受影响
     *
     * @return 清除的条数
     */
    int clearOfflineInstances();
}
