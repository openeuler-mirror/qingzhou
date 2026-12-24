package qingzhou.app.driver;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.function.Predicate;

import qingzhou.api.AppContext;
import qingzhou.api.FieldType;
import qingzhou.api.ModelBase;
import qingzhou.api.Request;
import qingzhou.api.action.*;
import qingzhou.api.annotations.ModelAction;
import qingzhou.common.FileUtil;
import qingzhou.crypto.Base64Coder;
import qingzhou.crypto.Crypto;
import qingzhou.dto.RequestImpl;
import qingzhou.dto.ResponseImpl;
import qingzhou.dto.meta.Model;
import qingzhou.dto.meta.ModelField;
import qingzhou.logger.Logger;
import qingzhou.registry.Constants;

/**
 * 被 AppStubLocalImpl#invokeAction 方法反射调用
 */
public class DefaultAction {
    private static final String REQUEST_PARAMETER_SERIAL_KEY = "download_serial_key";
    private static final String REQUEST_PARAMETER_FILE_NAMES = "download_file_names";
    private static final String REQUEST_PARAMETER_OFFSET = "download_offset";
    private static final String REQUEST_PARAMETER_BYTES = "download_bytes";

    // 与 Page#page 契约保持一致：缺省 10，上限 100
    private static final int DEFAULT_PAGE_SIZE = 10;
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_DELETE_BATCH = 1000;
    private static final int DOWNLOAD_BLOCK_SIZE = 512 * 1024;
    private static final long DOWNLOAD_TEMP_RETENTION_MILLIS = 7L * 24 * 60 * 60 * 1000;
    private static final String DOWNLOAD_TEMP_DIR = "download";
    private static final String DOWNLOAD_TEMP_KEY_SEPARATOR = "-";

    private static final String ERROR_ILLEGAL_FILE_NAME = "illegal file name";
    private static final String ERROR_EMPTY_FILE_NAME = "empty file name";
    private static final String ERROR_FILE_NOT_FOUND = "file not found or download expired";
    private static final String ERROR_ILLEGAL_OFFSET = "illegal download offset";
    private static final String ERROR_FILE_CHANGED = "file content changed";
    private static final String ERROR_TOO_MANY_IDS = "too many ids, limit is " + MAX_DELETE_BATCH;
    private static final String ERROR_MISSING_ID = "missing id";
    private static final String ERROR_ID_AND_IDS = "id and ids cannot be used together";
    private static final String ERROR_EMPTY_NAMESPACE = "empty namespace";

    private DefaultAction() {
    }

    @ModelAction(
            code = Constants.ACTION_CODE_ADD, icon = "Check", order = 1,
            name = {"保存", "en:Add"}, add = true,
            info = {"保存新建的记录。", "en:Save the newly created record."})
    public static void defaultAdd(Add add, Request request) throws Exception {
        Map<String, String> saveData = toSaveData(request, modelField -> modelField.add);
        add.add(saveData);
    }

    @ModelAction(
            code = Constants.ACTION_CODE_UPDATE, icon = "Check", order = 1,
            name = {"更新", "en:Update"}, update = true,
            info = {"更新这个模型的配置信息。", "en:Update the configuration information for this model."})
    public static void defaultUpdate(Update update, Request request) throws Exception {
        Map<String, String> saveData = toSaveData(request, modelField -> modelField.update);

        for (String idField : filterFields(request, FieldType.form, field -> field.id)) {
            saveData.remove(idField);
        }
        update.update(request.getId(), saveData);
    }

    @ModelAction(
            code = Constants.ACTION_CODE_SHOW, icon = "Document",
            name = {"查看", "en:Show"}, list = true, show = true,
            info = {"查看该组件的相关信息。", "en:View the information of this model."})
    public static void defaultShow(Show show, Request request) throws Exception {
        writeFilteredResponse(request, show.show(request.getId()), FieldType.form, field -> field.show);
    }

    @ModelAction(
            code = Constants.ACTION_CODE_MONITOR, icon = "TrendCharts",
            name = {"监视", "en:Monitor"},
            info = {"查看该模型的实时监视数据。", "en:View the real-time monitoring data of this model."})
    public static void defaultMonitor(Monitor monitor, Request request) throws Exception {
        writeFilteredResponse(request, monitor.monitor(request.getId()), FieldType.monitor, field -> true);
    }

    @ModelAction(
            code = Constants.ACTION_CODE_OVERVIEW, icon = "Monitor",
            name = {"概览", "en:Overview"},
            info = {"一次返回进入这个概览的全部监视数据。", "en:Return all monitoring data of this overview in one response."})
    public static void defaultOverview(Overview overview, Request request) {
        // 概览数据由注册中心组合：它逐个模型校验当前用户的角色后再取数。
        // 绕过注册中心直接调用时拿不到各模型的权限判定，不得把无权访问的模型数据一并返回
        request.getResponse().error("overview must be invoked through registry");
    }

    @ModelAction(
            code = Constants.ACTION_CODE_PAGE, icon = "List",
            name = {"列表", "en:List"},
            info = {"展示该类型的所有组件数据或界面。", "en:Show all component data or interfaces of this type."})
    public static void defaultPage(Page page, Request request) throws Exception {
        Map<String, String> query = new HashMap<>();
        for (String search : filterFields(request, FieldType.form, field -> field.search)) {
            String parameter = request.getParameter(search);
            if (parameter != null && !parameter.isEmpty()) {
                query.put(search, parameter);
            }
        }

        String[] showFields = filterFields(request, FieldType.form, field -> field.list);
        int pageNum = parsePageParam(request.getParameter(Constants.WEB_REQUEST_PARAMETER_PAGE_NUM), 1);
        int pageSize = Math.min(parsePageParam(request.getParameter(Constants.WEB_REQUEST_PARAMETER_PAGE_SIZE), DEFAULT_PAGE_SIZE), MAX_PAGE_SIZE);
        List<String[]> listData = page.page(pageNum, pageSize, query, showFields);
        ResponseImpl response = (ResponseImpl) request.getResponse();
        if (response.getData() != null || listData == null) return;

        Map<String, Object> finalResult = new HashMap<>();
        List<Map<String, String>> listResult = new ArrayList<>();
        listData.forEach(data -> {
            Map<String, String> dataMap = new HashMap<>(); // 远程 json 序列化会丢掉顺序
            for (int i = 0; i < showFields.length; i++) {
                dataMap.put(showFields[i], data[i]);
            }
            listResult.add(dataMap);
        });
        finalResult.put("data", listResult);
        finalResult.put(Constants.WEB_RESPONSE_PARAMETER_PAGE_NUM, pageNum);
        finalResult.put(Constants.WEB_RESPONSE_PARAMETER_PAGE_SIZE, pageSize);
        // response 已有数据时结果会被丢弃，放在此处可跳过非必要的 totalSize 后端查询
        finalResult.put(Constants.WEB_RESPONSE_PARAMETER_TOTAL_SIZE, page.total(query));
        response.data(finalResult);
    }

    @ModelAction(
            code = Constants.ACTION_CODE_DELETE, icon = "Delete", order = 99,
            name = {"删除", "en:Delete"}, list = true, batch = true,
            confirm = {"确认删除该记录？此操作不可恢复。", "en:Confirm delete this record? This action cannot be undone."},
            info = {"删除该模型。", "en:Delete this model."})
    public static void defaultDelete(Delete delete, Request request) throws Exception {
        String id = request.getId();
        String ids = request.getParameter(Constants.REQUEST_PARAMETER_IDS);
        boolean hasSingle = id != null && !id.isEmpty();
        boolean hasBatch = ids != null && !ids.isEmpty();
        if (hasSingle && hasBatch) {
            request.getResponse().error(ERROR_ID_AND_IDS);
            return;
        }
        if (hasSingle) {
            delete.delete(id);
            return;
        }
        if (!hasBatch) {
            request.getResponse().error(ERROR_MISSING_ID);
            return;
        }

        List<String> batch = new ArrayList<>();
        for (String itemId : ids.split(",")) {
            String trimmed = itemId.trim();
            if (!trimmed.isEmpty()) batch.add(trimmed);
        }
        if (batch.size() > MAX_DELETE_BATCH) {
            request.getResponse().error(ERROR_TOO_MANY_IDS);
            return;
        }
        // 整批一次性交给应用：默认实现仍逐条删除，覆写后可单条语句/事务完成
        if (!batch.isEmpty()) delete.delete(batch);
    }

    @ModelAction(
            code = Constants.ACTION_CODE_NAMESPACE, icon = "Switch",
            name = {"命名空间", "en:Namespace"},
            info = {"切换至此命名空间。", "en:Switch to this namespace."})
    public static void defaultNamespace(Namespace namespace, Request request) throws Exception {
        String id = request.getId();
        if (id == null || id.isEmpty()) {
            request.getResponse().error(ERROR_EMPTY_NAMESPACE);
            return;
        }
        namespace.namespace(id);
    }

    @ModelAction(
            code = Constants.ACTION_CODE_CURRENT,
            name = {"当前空间", "en:Current Space"},
            info = {"显示已切换至的空间。", "en:Displays the currently active space."})
    public static void defaultCurrent(Namespace namespace, Request request) {
        String currentSpace = namespace.current();
        ResponseImpl response = (ResponseImpl) request.getResponse();
        Map<String, String> data = new HashMap<>();
        data.put("current", currentSpace != null ? currentSpace : "");
        response.data(data);
    }

    @ModelAction(
            code = Constants.ACTION_CODE_FILE, icon = "Download", order = 3,
            name = {"文件列表", "en:File List"}, list_head = true, show = true, update = true,
            info = {"获取可下载的文件列表。", "en:Get the list of downloadable files."})
    public static void defaultFile(Download download, Request request) throws Exception {
        ResponseImpl response = (ResponseImpl) request.getResponse();
        if (response.getData() != null) return;

        // id 来自 URL path 段且由应用自行拼接目录，框架统一拦截穿越字符（与 download 的 file_names 同一防线）
        String id = request.getId();
        if (hasIllegalName(request, id)) return;

        File fileBase = download.file(id);
        Map<String, String> map = new TreeMap<>();
        if (fileBase.isDirectory()) {
            File[] files = fileBase.listFiles();
            if (files != null) {
                for (File file : files) {
                    if (file.isFile() &&
                            !file.getName().startsWith(".")) // 跳过隐藏文件
                    {
                        map.put(file.getName(), String.valueOf(FileUtil.getFileLength(file)));
                    }
                }
            }
        } else if (fileBase.isFile()) {
            map.put(fileBase.getName(), String.valueOf(FileUtil.getFileLength(fileBase)));
        }
        response.data(map);
    }

    @ModelAction(
            code = Constants.ACTION_CODE_DOWNLOAD, icon = "Download",
            name = {"下载", "en:Download"},
            info = {"下载选择的文件。", "en:Download the selected files."})
    public static void defaultDownload(Download download, Request request) throws Exception {
        AppContext appContext = ((ModelBase) download).getAppContext();
        ResponseImpl response = (ResponseImpl) request.getResponse();

        // id 会直接拼进基准目录，穿越字符在此拦截（与 file 动作同一防线）：
        // 否则 fileBase 自身可被 ../ 移动，后面对目标文件的基准目录兜底校验随之失效
        String id = request.getId();
        if (hasIllegalName(request, id)) return;

        File fileBase = download.file(id);
        File tempBase = new File(appContext.getTempDir(), DOWNLOAD_TEMP_DIR);
        cleanupExpiredTempDownloads(tempBase, appContext.getService(Logger.class));

        String downloadKey = resolveDownloadKey(fileBase, tempBase, request, response);
        if (downloadKey == null) return;

        Long offset = parseDownloadOffset(request, response);
        if (offset == null) return;

        DownloadTarget target = resolveDownloadTarget(fileBase, tempBase, downloadKey, response);
        if (target == null) return;

        long currentOffset = offset;
        boolean isFinished = false;
        byte[] byteRead;
        try (RandomAccessFile raf = new RandomAccessFile(target.file, "r")) {
            if (currentOffset >= raf.length()) {
                response.error(ERROR_ILLEGAL_OFFSET);
                return;
            }
            raf.seek(currentOffset);

            byte[] block = new byte[DOWNLOAD_BLOCK_SIZE];
            int read = raf.read(block);
            if (read <= 0) { // 长度检查与读取之间文件被并发截断
                response.error(ERROR_FILE_CHANGED);
                return;
            }
            byteRead = read == block.length ? block : Arrays.copyOf(block, read);

            currentOffset = raf.getFilePointer();
            if (currentOffset == raf.length()) {
                currentOffset = -1L; // 结束
                isFinished = true;
            }
        }
        // 须在 RandomAccessFile 关闭后删除：Windows 下打开中的文件删除会失败，并触发 forceDelete 的 2 秒重试
        if (isFinished && target.isTemp) {
            FileUtil.forceDeleteQuietly(target.file);
        }
        Crypto crypto = appContext.getService(Crypto.class);
        Base64Coder base64Coder = crypto.getBase64Coder();
        String byteEncoded = base64Coder.encode(byteRead);

        Map<String, String> data = new HashMap<>();
        data.put(REQUEST_PARAMETER_SERIAL_KEY, downloadKey);
        data.put(REQUEST_PARAMETER_OFFSET, String.valueOf(currentOffset));
        data.put(REQUEST_PARAMETER_BYTES, byteEncoded);
        response.data(data);
    }

    // 非法格式与负数统一回 400，避免同类输入两种处理策略
    private static Long parseDownloadOffset(Request request, ResponseImpl response) {
        String parameter = request.getParameter(REQUEST_PARAMETER_OFFSET);
        if (parameter == null || parameter.isEmpty()) return 0L;

        long offset;
        try {
            offset = Long.parseLong(parameter);
        } catch (NumberFormatException e) {
            response.error(ERROR_ILLEGAL_OFFSET);
            return null;
        }
        if (offset < 0) {
            response.error(ERROR_ILLEGAL_OFFSET);
            return null;
        }
        return offset;
    }

    private static DownloadTarget resolveDownloadTarget(File fileBase, File tempBase, String downloadKey,
                                                        ResponseImpl response) {
        File target = new File(fileBase, downloadKey); // 单文件直接下载
        File allowedBase = fileBase;
        boolean isTemp = false;
        if (!target.exists()) {
            target = new File(tempBase, downloadKey); // 多文件压缩下载
            allowedBase = tempBase;
            isTemp = true;
        }
        // 兜底校验：解析后的文件必须位于允许的基准目录内，防止符号链接等方式绕过上述检查
        if (!isInAllowedBase(target, allowedBase)) {
            response.error(ERROR_ILLEGAL_FILE_NAME);
            return null;
        }
        if (!target.isFile()) { // 临时文件可能已被清理，明确回错而非抛 FileNotFoundException 变成 500
            response.error(ERROR_FILE_NOT_FOUND);
            return null;
        }
        return new DownloadTarget(target, isTemp);
    }

    private static final class DownloadTarget {
        final File file;
        final boolean isTemp;

        DownloadTarget(File file, boolean isTemp) {
            this.file = file;
            this.isTemp = isTemp;
        }
    }

    // 校验文件名/路径参数中不含目录穿越（..）或路径分隔符；非法时立即回错，返回 true 表示已拒绝
    private static boolean hasIllegalName(Request request, String name) {
        if (name == null || !hasIllegalPath(name)) return false;
        request.getResponse().error(ERROR_ILLEGAL_FILE_NAME);
        return true;
    }

    private static boolean hasIllegalPath(String name) {
        return name.contains("..") || name.contains("/") || name.contains("\\");
    }

    // 校验目标文件解析（含符号链接）后仍位于允许的基准目录内
    private static boolean isInAllowedBase(File file, File base) {
        try {
            String basePath = base.getCanonicalPath();
            String filePath = file.getCanonicalPath();
            return filePath.equals(basePath) || filePath.startsWith(basePath + File.separator);
        } catch (IOException e) {
            return false;
        }
    }

    private static void writeFilteredResponse(Request request, Map<String, String> data,
                                              FieldType fieldType, Predicate<ModelField> predicate) {
        ResponseImpl response = (ResponseImpl) request.getResponse();
        if (response.getData() == null && data != null) {
            response.data(filterMapData(data, filterFields(request, fieldType, predicate)));
        }
    }

    private static Map<String, String> filterMapData(Map<String, String> data, String[] useFields) {
        Map<String, String> filteredMap = new HashMap<>();
        for (String useField : useFields) {
            String val = data.get(useField);
            if (val != null) {
                filteredMap.put(useField, val);
            }
        }
        return filteredMap;
    }

    private static Map<String, String> toSaveData(Request request, Predicate<ModelField> predicate) {
        Map<String, String> data = new HashMap<>();
        for (String field : filterFields(request, FieldType.form, predicate)) {
            String parameter = request.getParameter(field);
            if (parameter != null) {
                data.put(field, parameter);
            }
        }
        return data;
    }

    private static int parsePageParam(String value, int defaultValue) {
        if (value == null || value.isEmpty()) {
            return defaultValue;
        }
        try {
            int result = Integer.parseInt(value);
            return result > 0 ? result : defaultValue;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    // RequestImpl/ResponseImpl 由 AppStubLocalImpl 构造并传入，此处按框架事实强转，不对外暴露实现类
    private static String[] filterFields(Request request, FieldType fieldType, Predicate<ModelField> predicate) {
        Model currentModel = ((RequestImpl) request).getCurrentModel();
        return currentModel.fields.stream()
                .filter(modelField -> modelField.field_type == fieldType)
                .filter(predicate)
                .map(modelField -> modelField.code)
                .toArray(String[]::new);
    }

    // 下载临时文件按时间前缀清理；单文件下载同样触发，避免只在多文件打包时才清理
    private static void cleanupExpiredTempDownloads(File keyDir, Logger logger) {
        String[] historicalKeys = keyDir.list();
        if (historicalKeys == null) return;

        SimpleDateFormat format = new SimpleDateFormat("yyyyMMddHHmmss");
        long now = System.currentTimeMillis();
        for (String historicalKey : historicalKeys) {
            int separator = historicalKey.indexOf(DOWNLOAD_TEMP_KEY_SEPARATOR);
            if (separator < 0) continue; // 无时间前缀：打包用的 UUID 临时目录等，由各自 finally 自行删除
            long time;
            try {
                time = format.parse(historicalKey.substring(0, separator)).getTime();
            } catch (Exception e) {
                logWarn(logger, "failed to parse download temp file name: " + historicalKey);
                continue;
            }
            if (now - time <= DOWNLOAD_TEMP_RETENTION_MILLIS) continue;
            if (!new File(keyDir, historicalKey).delete()) {
                logWarn(logger, "failed to delete expired download temp file: " + historicalKey);
            }
        }
    }

    // Logger 服务未注册时降级 stderr，与 AppDriver 的降级方式保持一致
    private static void logWarn(Logger logger, String message) {
        if (logger != null) logger.warn(message);
        else System.err.println(message);
    }

    private static String resolveDownloadKey(File fileBase, File tempBase, Request request,
                                             ResponseImpl response) throws IOException {
        String downloadKey = request.getParameter(REQUEST_PARAMETER_SERIAL_KEY);
        if (downloadKey != null && !downloadKey.isEmpty()) {
            // 防止通过 download_serial_key 参数进行目录穿越
            if (hasIllegalName(request, downloadKey)) return null;
            return downloadKey;
        }

        String downloadFileNames = request.getParameter(REQUEST_PARAMETER_FILE_NAMES);
        if (downloadFileNames == null) {
            response.error(ERROR_EMPTY_FILE_NAME);
            return null;
        }

        List<File> downloadFiles = new ArrayList<>();
        for (String name : downloadFileNames.split(",")) {
            String trimmed = name.trim();
            if (hasIllegalName(request, trimmed)) return null;
            File file = new File(fileBase, trimmed);
            if (file.isFile()) {
                downloadFiles.add(file);
            }
        }
        if (downloadFiles.isEmpty()) {
            response.error(ERROR_FILE_NOT_FOUND);
            return null;
        }
        return downloadFiles.size() == 1
                ? downloadFiles.get(0).getName()
                : buildDownloadKey(downloadFiles, tempBase);
    }

    // 为支持大文件续传，下载必需有 key
    private static String buildDownloadKey(List<File> downloadFiles, File keyDir) throws IOException {
        SimpleDateFormat format = new SimpleDateFormat("yyyyMMddHHmmss");
        String key = format.format(new Date()) + DOWNLOAD_TEMP_KEY_SEPARATOR + UUID.randomUUID().toString().replace("-", "");
        File zipTo = new File(keyDir, key);
        // 打包临时目录不带分隔符，清理逻辑据此跳过
        File tempDir = new File(keyDir, UUID.randomUUID().toString().replace("-", ""));
        try {
            for (File file : downloadFiles) {
                FileUtil.copyFileOrDirectory(file, new File(tempDir, file.getName()));
            }
            FileUtil.zipFiles(tempDir, zipTo, false);
        } finally {
            FileUtil.forceDelete(tempDir);
        }
        return key;
    }
}
