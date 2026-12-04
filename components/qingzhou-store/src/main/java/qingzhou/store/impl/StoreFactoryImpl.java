package qingzhou.store.impl;

import java.io.File;
import java.nio.file.Paths;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import qingzhou.common.Configs;
import qingzhou.store.Store;
import qingzhou.store.StoreFactory;

@Component(configurationPid = "qingzhou-store")
public class StoreFactoryImpl implements StoreFactory {
    private static final String[] BACKENDS = {"file", "memory"};
    private final Map<String, Store> stores = new ConcurrentHashMap<>();
    private boolean isTempStore;
    private String instanceDir;

    @Activate
    public void init(Map<String, String> config) {
        Configs configs = new Configs(config);
        // 只认 file/memory：非法值若静默按内存处理，重启后数据全部丢失且无从察觉
        isTempStore = "memory".equals(configs.enumValue("store", BACKENDS, "memory"));
        instanceDir = config.get("qingzhou.instance");
    }

    @Override
    public Store getStore(String storeName) {
        // 名字来自其它 bundle 且要拼进文件路径：含分隔符或 .. 可逃出 storeDir，改写实例内任意文件
        if (storeName == null || storeName.isEmpty() || storeName.contains("..")
                || storeName.contains("/") || storeName.contains("\\") || storeName.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("illegal store name: " + storeName);
        }
        // 同名 store 是同一份数据：file 后端靠同一目录，memory 后端靠同一实例
        return stores.computeIfAbsent(storeName, name ->
                isTempStore ? buildMemoryStore()
                        : buildFileStore(Paths.get(instanceDir, "data/store", name).toFile()));
    }

    @Override
    public Store buildMemoryStore() {
        return new MemoryStore();
    }

    @Override
    public Store buildFileStore(File baseDir) {
        return new FileStore(baseDir);
    }
}
