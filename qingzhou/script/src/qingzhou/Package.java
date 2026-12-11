package qingzhou;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 主类，用于打包指定目录并生成zip文件。
 * <p>
 * 应用收集、版本目录与开发模式不由命令行参数传入：调用方（构建脚本）通过系统属性
 * {@code qz.apps}、{@code BuildVersion} 与 {@code DevMode} 控制。
 */
public class Package {

    private static final String APP_PREFIX = "qingzhou-app-";

    /**
     * 主方法，程序的入口点。
     *
     * @param args 未使用；配置经系统属性 BuildVersion / DevMode / qz.apps 传入
     * @throws Exception 抛出可能发生的异常。
     */
    public static void main(String[] args) throws Exception {
        // 配置参数
        File mvnTarget = new File("target");
        File buildHome = new File(mvnTarget, "qingzhou");
        boolean devMode = Boolean.getBoolean("DevMode");
        String buildVersion = System.getProperty("BuildVersion"); // maven 插件自动解析，不会为空
        collectApps(buildHome); // 按目录约定收集应用

        // 构建版本
        File versionDir = new File(buildHome, "lib" + File.separator + "version");
        addBuildTime(versionDir);// 添加构建时间到版本说明文件

        // 发布版本
        File releaseVersionDir = new File(versionDir.getParentFile(), "version" + buildVersion);
        try {
            Files.move(versionDir.toPath(), releaseVersionDir.toPath(), StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) { // 原子移动不支持时回退到普通移动
            Files.move(versionDir.toPath(), releaseVersionDir.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        generateLibZip(releaseVersionDir, devMode); //生成lib的zip文件

        System.out.println("打包完毕！");
    }

    /**
     * 按目录约定收集应用：apps 下以 qingzhou-app- 为前缀的模块目录，其 target 中的应用 jar 拷贝为
     * instances/default/apps 下以模块名命名的 jar，文件名不带版本号，与 qingzhou.features.disabled 按 jar 名匹配的约定一致。
     * 系统属性 {@code qz.apps} 缺省或 {@code *} 收集全部，{@code none} 不收集，其余按应用短名（如 oauth）
     * 或 artifactId 逗号分隔保留；显式指定的应用不存在或未参与本次构建视为构建配置错误。
     *
     * @param buildHome 产品包根目录（target/qingzhou）。
     * @throws IOException 创建应用目录或拷贝 jar 失败时抛出。
     */
    private static void collectApps(File buildHome) throws IOException {
        String spec = System.getProperty("qz.apps", "*").replace(" ", "");
        boolean isAll = "*".equals(spec);
        Set<String> keptNames = new HashSet<>();
        if (!isAll && !"none".equals(spec)) {
            for (String name : spec.split(",")) {
                keptNames.add(name.startsWith(APP_PREFIX) ? name : APP_PREFIX + name);
            }
        }

        File appsSourceDir = new File("..", "apps");
        File[] appModules = appsSourceDir.listFiles((dir, name) -> name.startsWith(APP_PREFIX));
        if (appModules == null) {
            throw new IllegalStateException("failed to list apps dir: " + appsSourceDir.getAbsolutePath());
        }
        File appsDir = new File(buildHome, "instances" + File.separator + "default" + File.separator + "apps");
        mkdirs(appsDir);
        Set<String> moduleNames = new TreeSet<>();
        Set<String> collectedNames = new TreeSet<>();
        for (File appModule : appModules) {
            String moduleName = appModule.getName();
            moduleNames.add(moduleName);
            if (!isAll && !keptNames.contains(moduleName)) {
                continue;
            }
            File targetDir = new File(appModule, "target");
            File[] appJars = targetDir.listFiles((dir, name) ->
                    name.startsWith(moduleName) && name.endsWith(".jar")
                            && !name.startsWith("original-") && !name.endsWith("-sources.jar"));
            if (appJars == null || appJars.length != 1) {
                // 模块未参与本次构建（如 -pl 排除）时，全量模式下不收集；显式指定则报错
                if (isAll && (appJars == null || appJars.length == 0)) {
                    moduleNames.remove(moduleName);
                    continue;
                }
                throw new IllegalStateException("expected one app jar under " + targetDir
                        + " but found " + (appJars == null ? 0 : appJars.length));
            }
            Files.copy(appJars[0].toPath(), new File(appsDir, moduleName + ".jar").toPath(),
                    StandardCopyOption.REPLACE_EXISTING);
            collectedNames.add(moduleName);
            keptNames.remove(moduleName);
        }
        if (!keptNames.isEmpty()) {
            throw new IllegalArgumentException(
                    "unknown apps in qz.apps: " + keptNames + ", apps: " + moduleNames);
        }
        System.out.println("已收集应用：" + collectedNames);
    }

    /**
     * 生成lib的zip文件，并在生成后删除原始目录。
     *
     * @param versionDir 版本目录。
     * @param devMode    开发模式标志。
     * @throws Exception 抛出可能发生的异常。
     */
    private static void generateLibZip(File versionDir, boolean devMode) throws Exception {
        File[] versionFiles = versionDir.listFiles();
        if (versionFiles == null) {
            throw new IllegalStateException("failed to list version dir: " + versionDir);
        }
        zipFiles(versionFiles,
                new File(versionDir.getParent(),
                        versionDir.getName()
                                + (devMode ? ("-" + new SimpleDateFormat("MM.dd'T'HH.mm.ss").format(new Date())) : "")
                                + ".zip"));
        boolean delete = delete(versionDir);
        if (!delete) {
            throw new IllegalStateException("failed to delete version dir: " + versionDir);
        }
    }

    /**
     * 在版本说明文件中添加构建时间。
     *
     * @param libDir 版本目录。
     * @throws IOException 抛出可能发生的IO异常。
     */
    private static void addBuildTime(File libDir) throws IOException {
        String buildTime = "Build_Time: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());

        File releaseNotesFile = new File(libDir, "docs/version-notes.md");
        List<String> fileContent = fileToString(releaseNotesFile);
        fileContent.add("");
        fileContent.add(buildTime);
        writeFile(releaseNotesFile, fileContent);
    }

    /**
     * 将文件内容读取为字符串列表。
     *
     * @param file 要读取的文件。
     * @return 文件内容的字符串列表。
     * @throws IOException 抛出可能发生的IO异常。
     */
    private static List<String> fileToString(File file) throws IOException {
        return Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
    }

    /**
     * 将字符串列表写入文件。
     *
     * @param file      要写入的文件。
     * @param fileLines 要写入的字符串列表。
     * @throws IOException 抛出可能发生的IO异常。
     */
    private static void writeFile(File file, List<String> fileLines) throws IOException {
        mkdirs(file.getParentFile());
        try (BufferedWriter bw = Files.newBufferedWriter(file.toPath(), StandardCharsets.UTF_8)) {
            for (String line : fileLines) {
                bw.write(line);
                bw.write(System.lineSeparator());
            }
        }
    }

    /**
     * 确保目录存在，如果不存在则创建。
     *
     * @param directory 要确保存在的目录。
     * @throws IOException 抛出可能发生的IO异常。
     */
    private static void mkdirs(File directory) throws IOException {
        if (directory.exists()) {
            if (!directory.isDirectory()) {
                String message = "File " + directory + " exists and is not a directory. Unable to create directory.";
                throw new IOException(message);
            }
        } else {
            if (!directory.mkdirs()) {
                // 检查是否由其他线程或进程创建了目录
                if (!directory.isDirectory()) {
                    String message = "Unable to create directory " + directory;
                    throw new IOException(message);
                }
            }
        }
    }

    /**
     * 删除文件或目录（递归删除）。
     *
     * @param file 要删除的文件或目录。
     * @return 如果删除成功返回true，否则返回false。
     */
    private static boolean delete(File file) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    delete(child);
                }
            }
        }
        return file.delete();
    }

    /**
     * 将指定的多个文件压缩到一个zip文件中。
     *
     * @param srcFiles 要压缩的文件数组。
     * @param zipFile  目标zip文件。
     * @throws IOException 抛出可能发生的IO异常。
     */
    private static void zipFiles(File[] srcFiles, File zipFile) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipFile.toPath()))) {
            for (File srcFile : srcFiles) {
                zipFile(srcFile, zos, srcFile.getName());
            }
        }
    }

    /**
     * 将文件或目录添加到zip输出流中。
     *
     * @param srcFile   要添加的文件或目录。
     * @param zos       zip输出流。
     * @param toZipName 在zip文件中的名称。
     * @throws IOException 抛出可能发生的IO异常。
     */
    private static void zipFile(File srcFile, ZipOutputStream zos, String toZipName) throws IOException {
        if (srcFile.isDirectory()) {
            zos.putNextEntry(new ZipEntry(toZipName + "/"));
            File[] listFiles = srcFile.listFiles();
            if (listFiles != null) {
                for (File file : listFiles) {
                    zipFile(file, zos, toZipName + "/" + file.getName());
                }
            }
        } else {
            zos.putNextEntry(new ZipEntry(toZipName));
            try (InputStream in = Files.newInputStream(srcFile.toPath())) {
                copyStream(in, zos);
            }
        }
    }

    /**
     * 从输入流复制数据到输出流。
     *
     * @param input  输入流。
     * @param output 输出流。
     * @throws IOException 抛出可能发生的IO异常。
     */
    private static void copyStream(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[1024 * 4];
        int n;
        while (-1 != (n = input.read(buffer))) {
            output.write(buffer, 0, n);
        }
        output.flush();
    }
}
