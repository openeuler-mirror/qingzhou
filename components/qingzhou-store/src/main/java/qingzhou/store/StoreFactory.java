package qingzhou.store;

import java.io.File;

public interface StoreFactory {
    Store getStore(String storeName);

    Store buildMemoryStore();

    Store buildFileStore(File baseDir);
}
