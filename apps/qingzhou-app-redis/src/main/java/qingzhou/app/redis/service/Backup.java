package qingzhou.app.redis.service;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.*;

import qingzhou.api.InputType;
import qingzhou.api.Request;
import qingzhou.api.action.Add;
import qingzhou.api.action.Delete;
import qingzhou.api.action.Download;
import qingzhou.api.action.Page;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelAction;
import qingzhou.api.annotations.ModelField;
import qingzhou.app.redis.RedisModelBase;
import qingzhou.app.redis.util.CapabilityUtil;
import qingzhou.app.redis.util.RedisUtil;

@Model(code = "backup", icon = "FolderOpened", menu = "redis-ops", order = 5, roles = "admin",
        name = {"备份管理", "en:Backup"},
        info = {"管理 RDB/AOF 持久化文件：支持触发后台快照与清理备份文件；从节点与哨兵节点不支持。",
                "en:Manage RDB/AOF persistence files; trigger snapshots and clean up files. Replicas and sentinels are not supported."})
@ModelAction(code = "add", name = {"恢复", "en:Restore"},
        confirm = {"确认上传并放置该恢复文件？Redis 不会自动重启", "en:Confirm placing the uploaded file? Redis will NOT restart automatically."},
        info = {"上传 RDB/AOF 文件到数据目录，需手动重启 Redis 加载", "en:Place uploaded RDB/AOF into data dir"})
public class Backup extends RedisModelBase implements Page, Delete, Add, Download {

    @ModelField(add = true, show = false, list = false, update = false,
            input_type = InputType.file,
            name = {"恢复文件", "en:Restore File"},
            info = {"上传 RDB 或 AOF 文件", "en:Upload RDB or AOF file"})
    public String restoreFile;

    @ModelField(id = true, list = false, show = false, readonly = true, name = {"文件", "en:File"},
            info = {"备份文件名", "en:Backup file name"})
    public String id;

    @ModelField(list = true, show = true, readonly = true, search = true, name = {"文件名", "en:File Name"},
            info = {"备份文件名", "en:Backup file name"})
    public String fileName;

    @ModelField(list = true, show = true, readonly = true,
            options = {"RDB", "AOF"}, color = {"RDB:#409EFF", "AOF:#E6A23C"},
            name = {"类型", "en:Type"}, info = {"持久化类型", "en:Persistence type"})
    public String fileType;

    @ModelField(list = true, show = true, readonly = true, name = {"大小", "en:Size"},
            info = {"文件大小", "en:File size"})
    public String fileSize;

    @ModelField(list = true, show = true, readonly = true, name = {"修改时间", "en:Modified"},
            info = {"最后修改时间", "en:Last modified time"})
    public String lastModified;

    @ModelAction(name = {"立即备份", "en:Backup Now"}, list_head = true, roles = "admin",
            confirm = {"确认对当前实例执行后台快照（BGSAVE）？", "en:Confirm to run BGSAVE on the active instance?"},
            info = {"触发 Redis 后台生成 RDB 快照", "en:Trigger Redis background snapshot (BGSAVE)"})
    public void backupNow(Request request) throws Exception {
        CapabilityUtil.requireMaster("备份");
        if (getRedisUtil().isCluster()) {
            throw new Exception("集群模式暂不支持聚合备份，请切换到具体主节点分别备份");
        }
        String reply = getRedisUtil().execute(jedis -> jedis.bgsave());
        if (reply == null || reply.isEmpty()) {
            throw new Exception("BGSAVE 触发失败");
        }
    }

    @ModelAction(code = "aofStatus", icon = "InfoFilled", list_head = true, popup = true, roles = "admin",
            name = {"AOF 状态", "en:AOF Status"},
            info = {"查看 AOF 是否开启及最近写入/重写状态", "en:View AOF persistence status"})
    public void aofStatus(Request request) throws Exception {
        CapabilityUtil.requireMaster("AOF 状态");
        if (getRedisUtil().isCluster()) {
            throw new Exception("集群模式暂不支持聚合持久化状态，请切换到具体节点查看");
        }
        Map<String, String> persistence = getRedisUtil().infoSection("persistence");
        String aofEnabled = persistence.getOrDefault("aof_enabled", "0");
        StringBuilder sb = new StringBuilder();
        sb.append("AOF 持久化：").append("1".equals(aofEnabled) ? "已开启" : "未开启（仅 RDB）").append('\n');
        sb.append("AOF 当前大小：").append(RedisUtil.formatBytes(parseLong(persistence.get("aof_current_size")))).append('\n');
        sb.append("AOF 基础大小：").append(RedisUtil.formatBytes(parseLong(persistence.get("aof_base_size")))).append('\n');
        sb.append("AOF 重写进行中：").append("1".equals(persistence.get("aof_rewrite_in_progress")) ? "是" : "否").append('\n');
        sb.append("最近 AOF 重写：").append(persistence.getOrDefault("aof_last_bgrewrite_status", "-")).append('\n');
        sb.append("最近 AOF 写入：").append(persistence.getOrDefault("aof_last_write_status", "-")).append('\n');
        sb.append("最近 RDB 快照：").append(persistence.getOrDefault("rdb_last_bgsave_status", "-")).append('\n');
        sb.append("载入状态：").append("1".equals(persistence.get("loading")) ? "正在从磁盘载入" : "已完成").append('\n');
        request.getResponse().contentType("text/plain").data(sb.toString());
    }

    private static long parseLong(String value) {
        try {
            return value == null ? 0 : Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    @Override
    public List<String[]> page(int pageNum, int pageSize, Map<String, String> query, String[] listFields) throws Exception {
        CapabilityUtil.requireMaster("备份文件列表");
        if (getRedisUtil().isCluster()) {
            throw new Exception("集群模式暂不支持聚合备份列表，请切换到具体节点查看");
        }
        List<Map<String, String>> rows = listBackupFiles();
        String searchName = query != null ? query.get("fileName") : null;
        if (searchName != null && !searchName.isEmpty()) {
            rows.removeIf(row -> !row.get("fileName").toLowerCase().contains(searchName.toLowerCase()));
        }
        return paginate(rows, pageNum, pageSize, listFields);
    }

    @Override
    public int total(Map<String, String> query) {
        String searchName = query != null ? query.get("fileName") : null;
        List<Map<String, String>> rows = listBackupFiles();
        if (searchName == null || searchName.isEmpty()) return rows.size();
        return (int) rows.stream().filter(row -> row.get("fileName").toLowerCase().contains(searchName.toLowerCase())).count();
    }

    @Override
    public boolean contains(String id) {
        for (Map<String, String> row : listBackupFiles()) {
            if (id.equals(row.get("id"))) return true;
        }
        return false;
    }

    @Override
    public void delete(String id) throws Exception {
        CapabilityUtil.requireMaster("删除备份文件");
        File file = new File(dataDir(), id);
        if (!id.equals(file.getName()) || !file.isFile()) {
            throw new Exception("文件不存在: " + id);
        }
        if (!file.delete()) {
            throw new Exception("删除失败: " + id);
        }
    }

    @Override
    public void add(Map<String, String> data) throws Exception {
        CapabilityUtil.requireMaster("恢复");
        if (getRedisUtil().isCluster()) {
            throw new Exception("集群模式暂不支持恢复，请切换到具体主节点操作");
        }
        String path = data.get("restoreFile");
        if (path == null || path.isEmpty()) {
            throw new Exception("请先上传恢复文件");
        }
        File uploaded = new File(path);
        if (!uploaded.isFile()) {
            throw new Exception("上传文件不存在: " + path);
        }
        validateBackupFile(uploaded);
        String ext = uploaded.getName().toLowerCase().endsWith(".aof") ? ".aof" : ".rdb";
        File target = new File(dataDir(), "restore-" + System.currentTimeMillis() + ext);
        Files.move(uploaded.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    @Override
    public File file(String id) throws Exception {
        // 返回基准目录：框架据此列出可下载文件并按文件名拼接下载目标；
        // 下载目标由框架做 canonical 归属校验，避免符号链接越权。
        return dataDir();
    }

    private void validateBackupFile(File file) throws Exception {
        if (file.length() == 0) {
            throw new Exception("上传文件为空");
        }
        String name = file.getName().toLowerCase();
        if (name.endsWith(".rdb")) {
            byte[] head = new byte[5];
            try (FileInputStream in = new FileInputStream(file)) {
                int read = in.read(head);
                if (read < 5 || !"REDIS".equals(new String(head, 0, 5, StandardCharsets.US_ASCII))) {
                    throw new Exception("不是有效的 RDB 文件（魔数校验失败）");
                }
            }
        }
        // AOF 为 RESP 协议文本，仅要求非空，不做魔数校验
    }

    private File dataDir() {
        String dir = getRedisUtil().configGetValue("dir");
        if (dir == null || dir.isEmpty()) dir = ".";
        File file = new File(dir);
        try {
            return file.getCanonicalFile();
        } catch (Exception e) {
            return file.getAbsoluteFile();
        }
    }

    private List<Map<String, String>> listBackupFiles() {
        File dir = dataDir();
        File[] files = dir.listFiles();
        List<Map<String, String>> rows = new ArrayList<>();
        if (files != null) {
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            for (File file : files) {
                if (!file.isFile()) continue;
                String lower = file.getName().toLowerCase();
                if (!lower.endsWith(".rdb") && !lower.endsWith(".aof")) continue;
                Map<String, String> row = new LinkedHashMap<>();
                row.put("id", file.getName());
                row.put("fileName", file.getName());
                row.put("fileType", lower.endsWith(".rdb") ? "RDB" : "AOF");
                row.put("fileSize", RedisUtil.formatBytes(file.length()));
                row.put("lastModified", fmt.format(new Date(file.lastModified())));
                rows.add(row);
            }
        }
        rows.sort((a, b) -> b.get("lastModified").compareTo(a.get("lastModified")));
        return rows;
    }

    private List<String[]> paginate(List<Map<String, String>> rows, int pageNum, int pageSize, String[] listFields) {
        int start = (pageNum - 1) * pageSize;
        if (start >= rows.size()) return new ArrayList<>();
        int end = Math.min(start + pageSize, rows.size());
        List<String[]> result = new ArrayList<>();
        for (Map<String, String> row : rows.subList(start, end)) {
            String[] values = new String[listFields.length];
            for (int i = 0; i < listFields.length; i++) {
                values[i] = row.getOrDefault(listFields[i], "");
            }
            result.add(values);
        }
        return result;
    }
}
