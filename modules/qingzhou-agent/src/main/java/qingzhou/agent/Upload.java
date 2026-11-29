package qingzhou.agent;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Reference;
import qingzhou.common.ExpiredFileCleaner;
import qingzhou.common.FileUtil;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.logger.Logger;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;
import qingzhou.registry.AgentDomainService;
import qingzhou.registry.Constants;

@Component(configurationPid = "qingzhou-agent", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = {
                HttpHandler.HANDLE_PATH + "=" + Constants.REMOTE_UPLOAD_URI,
                HttpHandler.HANDLE_NO_AUTH + "=true",
                HttpHandler.HANDLE_METHODS + "=POST",
                MetricProvider.PROVIDER_ID + "=agent"},
        service = {Upload.class, HttpHandler.class, MetricProvider.class})
public class Upload extends AbstractAgentHandler implements MetricProvider {
    private File uploadBase;
    private String uploadBasePath; // 上传键边界校验的基准：canonical 绝对路径，避免每次请求重复解析

    // 聚合配额增量计数：写入路径 O(1) 判超限，无需逐片扫描目录；增删目录时同步增减
    private final AtomicInteger pendingDirs = new AtomicInteger();
    private final AtomicLong pendingBytes = new AtomicLong();
    // 每个上传目录累计预留的字节数：release 按此扣减而非 sizeOf——文件被业务 move 走后 sizeOf 为 0，会导致配额虚高
    private final Map<String, Long> reservedBytes = new ConcurrentHashMap<>();

    // 拒绝原因取值域为固定枚举，基数受控
    private final Map<String, AtomicLong> rejections = new ConcurrentHashMap<>();

    @Reference
    public void setAgentDomainKeys(AgentDomainService agentDomainService) {
        this.agentDomainService = agentDomainService;
    }

    @Reference
    public void setLogger(Logger logger) {
        this.logger = logger;
    }

    @Reference
    public void setAgentCipherManager(AgentCipherManager agentCipherManager) {
        this.agentCipherManager = agentCipherManager;
    }

    @Reference
    public void setAgentInstanceManager(AgentInstanceManager agentInstanceManager) {
        this.agentInstanceManager = agentInstanceManager;
    }

    @Activate
    public void init(Map<String, String> config) throws IOException {
        uploadBase = Paths.get(config.get("qingzhou.instance"), "temp", "agent-upload").toFile();
        FileUtil.mkdirs(uploadBase);
        uploadBasePath = uploadBase.getCanonicalPath();

        // 只清过期残留：配置刷新重激活不得删除在途上传
        cleanExpired(null);

        // 激活时全量重算计数，避免重启后配额计数虚低；重启后按磁盘现状初始化预留字节，运行期再恢复累计语义
        reservedBytes.clear();
        long total = 0;
        int dirs = 0;
        for (File dir : FileUtil.childrenOf(uploadBase)) {
            long bytes = FileUtil.sizeOf(dir);
            dirs++;
            total += bytes;
            reservedBytes.put(dir.getName(), bytes);
        }
        pendingDirs.set(dirs);
        pendingBytes.set(total);
    }

    /**
     * 上传额度与拒绝原因：临时目录占用是磁盘风险的直接表征，拒绝原因反映配额水位与非法请求。
     */
    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("upload_pending_dirs", pendingDirs.get(), Metric.Type.GAUGE,
                "Upload directories currently holding temp files"));
        metrics.add(Metric.of("upload_pending_bytes", pendingBytes.get(), Metric.Type.GAUGE,
                "Bytes currently reserved by pending uploads"));
        // 键级预留表与聚合值分开暴露：聚合值正常而键数只增，即个别上传目录的配额未被归还
        metrics.add(Metric.of("upload_reserved_keys", reservedBytes.size(), Metric.Type.GAUGE,
                "Upload directories currently holding a reserved byte quota"));
        metrics.add(Metric.of("upload_released_total", AgentMetrics.uploadReleases(), Metric.Type.COUNTER,
                "Upload directories released after business use"));
        metrics.add(Metric.of("upload_expired_cleaned_total", AgentMetrics.expiredUploads(), Metric.Type.COUNTER,
                "Expired upload directories removed by the TTL cleaner"));
        for (Map.Entry<String, AtomicLong> rejection : rejections.entrySet()) {
            metrics.add(Metric.of("upload_rejected_total", rejection.getValue().get(), Metric.Type.COUNTER,
                    Collections.singletonMap("reason", rejection.getKey()), "Upload chunks rejected, by reason"));
        }
        return metrics;
    }

    @Override
    protected String uriName() {
        return Constants.REMOTE_UPLOAD_URI;
    }

    @Override
    protected String[] aadContext(HttpRequest httpRequest) {
        // 文件键与偏移量是明文控制参数，纳入 AAD（与端点、实例一并认证）：改道分片或改写偏移即解密失败
        return new String[]{fileKey(httpRequest), fileOffset(httpRequest)};
    }

    @Override
    protected String doProcess(byte[] requestData, HttpRequest httpRequest) throws Throwable {
        long offset = Long.parseLong(fileOffset(httpRequest));
        String uploadId = fileKey(httpRequest);
        File dir = uploadId.isEmpty() ? null : uploadDir(uploadId);
        File data = dir == null ? null : dataFile(dir);
        // 参数合法性：偏移量受 AAD 保护，须与落盘长度一致，否则丢片或乱序；空键等价于长度 0
        if ((data == null ? 0 : data.length()) != offset) {
            reject("out_of_order");
            throw new IllegalArgumentException("upload chunk out of order");
        }

        boolean newUpload = dir == null;
        if (newUpload) {
            cleanExpired(this::deductQuota);

            uploadId = UUID.randomUUID().toString();
            dir = FileUtil.createOwnerOnlyDir(new File(uploadBase, uploadId)); // 上传内容可能含敏感数据：目录收紧为 0700
            data = dataFile(dir);
        }

        // 配额预留：目录数/单文件/聚合总量原子判超限，失败即回退并删目录；句柄在写入失败时经 try-with-resources 自动回退
        try (QuotaReservation reservation = reserveQuota(requestData.length, offset, newUpload, dir)) {
            // 分片追加：O_APPEND 下每次写入对文件偏移原子，同键并发分片不会互相覆盖；创建即收紧为 0600
            try (OutputStream out = FileUtil.newOwnerOnlyFile(data.toPath(), StandardOpenOption.APPEND)) {
                out.write(requestData);
            } catch (IOException e) { // 部分写成功后抛错会令该键永久 out_of_order：整键作废，客户端重传。
                // 既有上传须连同先前分片一并释放，先 commit 阻断自动回退，再由 release 完整扣减，避免只回退本次增量导致配额虚高
                reservation.commit();
                release(dir);
                throw e;
            }
            reservation.commit();
        }
        return uploadId;
    }

    /**
     * 上传键即目录名：以 canonical 包含关系界定边界，".."、"/"、"."、盘符等路径形态一并拒外，
     * 优于逐字符黑名单。只定位已有上传，不创建目录。
     */
    File uploadDir(String uploadId) {
        if (uploadId.isEmpty()) throw new IllegalArgumentException("illegal upload id");

        File dir = new File(uploadBase, uploadId);

        try {
            if (!dir.getCanonicalPath().startsWith(uploadBasePath + File.separator)) {
                reject("illegal_id"); // 路径穿越尝试：安全信号，须可聚合
                throw new IllegalArgumentException("illegal upload id");
            }
        } catch (IOException e) {
            reject("illegal_id");
            throw new IllegalArgumentException("illegal upload id", e);
        }

        if (!dir.isDirectory()) {
            reject("unknown_id");
            throw new IllegalArgumentException("unknown upload id");
        }

        return dir;
    }

    File dataFile(File uploadDir) {
        // 一次上传独占一个目录：分片落在 data，业务落位时改名，同名文件不会互相覆盖
        final String DATA_FILE = "data";
        return new File(uploadDir, DATA_FILE);
    }

    // 释放上传目录：扣减配额计数并删除（业务处理完调用）
    void release(File dir) {
        deductQuota(dir);
        FileUtil.forceDeleteQuietly(dir);
        AgentMetrics.uploadReleased();
    }

    // 目录配额计数扣减：删除前调用，按预留字节扣减（文件可能已被业务 move 走，sizeOf 会少算）
    private void deductQuota(File dir) {
        Long reserved = reservedBytes.remove(dir.getName());
        if (reserved == null) return; // 未在预留表中的目录不计入配额
        pendingBytes.addAndGet(-reserved);
        pendingDirs.decrementAndGet();
    }

    // 配额预留：目录数、单文件、聚合总量三项原子判超限，失败即按本次增量回退（本次新建的目录一并删除）
    private QuotaReservation reserveQuota(long len, long offset, boolean newUpload, File dir) {
        if (newUpload && pendingDirs.incrementAndGet() > 1000) {
            releaseQuota(true, 0, dir);
            reject("too_many_uploads");
            throw new IllegalArgumentException("too many pending uploads");
        }

        // 单上传总量上限：分片追加若无总量约束，攻击者可持续上传写满磁盘（DoS）
        long MAX_UPLOAD_BYTES = 1024L * 1024 * 1024;
        if (offset + len > MAX_UPLOAD_BYTES) {
            releaseQuota(newUpload, 0, dir);
            reject("file_too_large");
            throw new IllegalArgumentException("upload exceeds size limit");
        }

        reservedBytes.merge(dir.getName(), len, Long::sum); // 三项超限判断均通过后记录，回退路径按同一口径扣减
        long MAX_UPLOAD_TOTAL_BYTES = 4L * 1024 * 1024 * 1024;
        if (pendingBytes.addAndGet(len) > MAX_UPLOAD_TOTAL_BYTES) {
            releaseQuota(newUpload, len, dir); // addAndGet 已计入 len，回退量即本次增量
            reject("total_too_large");
            throw new IllegalArgumentException("upload dir exceeds size limit");
        }
        return new QuotaReservation(newUpload, len, dir);
    }

    /**
     * 回退本次预留：只扣本次实际累加的字节，且仅对本次新建的目录减目录数、删目录。
     * 既有上传的目录须保留（内含先前成功的分片），offset 不是本次累加量，扣减会导致计数变负、配额被绕过。
     */
    private void releaseQuota(boolean newUpload, long bytes, File dir) {
        pendingBytes.addAndGet(-bytes);

        if (newUpload) {
            pendingDirs.decrementAndGet();
            reservedBytes.remove(dir.getName());
            FileUtil.forceDeleteQuietly(dir);
        } else {
            Long reserved = reservedBytes.merge(dir.getName(), -bytes, Long::sum);
            if (reserved <= 0) reservedBytes.remove(dir.getName());
        }
    }

    // 配额预留句柄：未 commit 即回退预留（try-with-resources 自动调用 close）
    private final class QuotaReservation implements AutoCloseable {
        private final boolean newUpload;
        private final long bytes;
        private final File dir;

        private boolean committed;

        QuotaReservation(boolean newUpload, long bytes, File dir) {
            this.newUpload = newUpload;
            this.bytes = bytes;
            this.dir = dir;
        }

        void commit() {
            committed = true;
        }

        @Override
        public void close() {
            if (!committed) releaseQuota(newUpload, bytes, dir);
        }
    }

    // 新建上传低频清理过期目录：ExpiredFileCleaner 内置节流，删除前经回调扣减配额计数
    private void cleanExpired(Consumer<File> beforeDelete) {
        // 上传目录整体兜底：单键上限挡不住"多个键各自合规"的累积占用
        long TEMP_FILE_TTL_MILLIS = 24L * 60 * 60 * 1000;
        ExpiredFileCleaner.cleanExpired(uploadBase, TEMP_FILE_TTL_MILLIS, dir -> {
            AgentMetrics.uploadExpired();
            if (beforeDelete != null) beforeDelete.accept(dir);
        });
    }

    private String fileKey(HttpRequest httpRequest) {
        String key = httpRequest.getParameter(Constants.REMOTE_PARAMETER_FILE_KEY);
        return key == null ? "" : key;
    }

    private String fileOffset(HttpRequest httpRequest) {
        String offset = httpRequest.getParameter(Constants.REMOTE_PARAMETER_FILE_OFFSET);
        if (offset == null) {
            throw new IllegalArgumentException("missing upload offset");
        }
        return offset;
    }

    // 拒绝计数只在拒绝分支累加：分片正常路径无额外开销
    private void reject(String reason) {
        rejections.computeIfAbsent(reason, key -> new AtomicLong()).incrementAndGet();
    }
}
