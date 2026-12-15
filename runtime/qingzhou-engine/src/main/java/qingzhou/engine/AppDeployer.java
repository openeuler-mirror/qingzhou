package qingzhou.engine;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

class AppDeployer {
    private final String instanceDir;
    private final String libDir;

    private URLClassLoader tempClassLoader;
    private Method bundleConverterMethod;
    private Object bundleConverterInstance;

    AppDeployer(String instanceDir, String libDir) {
        this.instanceDir = instanceDir;
        this.libDir = libDir;
    }

    void deployApps() throws Exception {
        File appCacheDir = Paths.get(instanceDir, "temp", "app-bundle-cache").toFile();
        deleteFile(appCacheDir);
        if (!appCacheDir.mkdirs() && !appCacheDir.isDirectory()) {
            throw new IllegalStateException("cannot create app bundle cache dir: " + appCacheDir);
        }

        File[] appFiles = new File(instanceDir, "apps").listFiles();
        if (appFiles != null) {
            for (File appFile : appFiles) {
                if (appFile.getName().endsWith(".jar")) {
                    File appCache = new File(appCacheDir, appFile.getName());
                    try {
                        convertBundleJar(appFile, appCache, libDir);
                    } catch (Exception e) {
                        Log.warn("skip invalid app [" + appFile.getName() + "]");
                        e.printStackTrace();
                    }
                }
            }
        }

        try {
            QingzhouMain.startBundles(QingzhouMain.installDirAndJars(appCacheDir));
        } finally {
            if (tempClassLoader != null) tempClassLoader.close();
        }
    }

    private void convertBundleJar(File sourceJar, File targetJar, String libDir) throws Exception {
        if (bundleConverterMethod == null || bundleConverterInstance == null) {
            File appCacheDir = Paths.get(instanceDir, "temp", "bundle-converter-classpath-cache").toFile();
            if (appCacheDir.exists()) {
                deleteFile(appCacheDir);
            }
            if (!appCacheDir.mkdirs()) throw new IllegalStateException(appCacheDir.getPath());

            List<URL> urls = new ArrayList<>();
            addFiles(urls, "runtime", "bundle-converter");
            addFiles(urls, "runtime", "app-driver");

            urls.add(Paths.get(libDir, "modules", "qingzhou-api.jar").toUri().toURL());
            urls.add(Paths.get(libDir, "modules", "qingzhou-dto.jar").toUri().toURL());
            // bundle-converter 经 FileUtil 引用 qingzhou.common，须纳入类加载路径
            urls.add(Paths.get(libDir, "common", "qingzhou-common.jar").toUri().toURL());

            Path jsonBundlePath = Paths.get(libDir, "components", "qingzhou-json.jar");
            urls.add(jsonBundlePath.toUri().toURL());
            unZipToDir(jsonBundlePath.toFile(), appCacheDir); // 添加 bundle-converter 依赖的三方库
            File[] cacheFiles = appCacheDir.listFiles();
            if (cacheFiles == null) throw new IOException("Failed to list: " + appCacheDir);

            for (File temp : cacheFiles) {
                if (temp.getName().equals("OSGI-INF")) {
                    File[] embeddedJars = Paths.get(appCacheDir.getAbsolutePath(), "OSGI-INF", "lib").toFile().listFiles();
                    if (embeddedJars == null) throw new IOException("Failed to list OSGI-INF/lib of: " + appCacheDir);

                    for (File embeddedJar : embeddedJars) {
                        urls.add(embeddedJar.toURI().toURL());
                    }
                } else {
                    deleteFile(temp);
                }
            }

            tempClassLoader = new URLClassLoader(urls.toArray(new URL[0]), this.getClass().getClassLoader());
            Class<?> loadedClass = tempClassLoader.loadClass("qingzhou.bundle.converter.BundleConverter");
            bundleConverterMethod = loadedClass.getMethod("build", File.class, File.class, String.class);
            bundleConverterInstance = loadedClass.getDeclaredConstructor().newInstance();
        }
        bundleConverterMethod.invoke(bundleConverterInstance, sourceJar, targetJar, libDir);
    }

    private void addFiles(List<URL> urls, String... dirs) throws Exception {
        File[] libFiles = Paths.get(libDir, dirs).toFile().listFiles();
        if (libFiles != null) {
            for (File file : libFiles) {
                urls.add(file.toURI().toURL());
            }
        }
    }

    // 引导模块保持零依赖（不能引用 app-driver 的 FileUtil），故本地保留解压实现
    private void unZipToDir(File srcFile, File unZipDir) throws IOException {
        try (ZipFile zip = new ZipFile(srcFile, ZipFile.OPEN_READ)) {
            String baseDir = unZipDir.getCanonicalPath() + File.separator;
            for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                ZipEntry entry = e.nextElement();
                File targetFile = new File(unZipDir, entry.getName());
                if (!targetFile.getCanonicalPath().startsWith(baseDir)) {
                    throw new IOException("Entry is outside of target dir: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    if (!targetFile.mkdirs() && !targetFile.isDirectory()) {
                        throw new IOException("cannot create dir: " + targetFile);
                    }
                } else {
                    File parent = targetFile.getParentFile();
                    if (parent != null && !parent.mkdirs() && !parent.isDirectory()) {
                        throw new IOException("cannot create parent dir: " + parent);
                    }
                    try (OutputStream out = Files.newOutputStream(targetFile.toPath());
                         InputStream in = zip.getInputStream(entry)) {
                        byte[] buffer = new byte[1024 * 4];
                        int n;
                        while (-1 != (n = in.read(buffer))) {
                            out.write(buffer, 0, n);
                        }
                    }
                }
            }
        }
    }

    private void deleteFile(File file) {
        if (!file.exists()) return;

        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteFile(child);
                }
            }
        }
        if (!file.delete()) {
            System.err.println("failed to delete: " + file.getPath());
        }
    }
}
