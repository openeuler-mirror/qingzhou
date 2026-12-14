package qingzhou.app.redis.store;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

import qingzhou.api.AppContext;
import qingzhou.app.redis.store.model.MetricPoint;

/**
 * 指标时序存储：原始点 1m 档保留 24h，超出部分按 5m 桶降采样保留 7d。
 * 快照每 5 分钟落盘一次；查询时合并原始与降采样两层并按时间排序。
 */
public class MetricsStore {

    /** 原始点保留时长（1m×24h）。 */
    private static final long RAW_RETENTION_MS = 24 * 60 * 60 * 1000L;
    /** 降采样桶宽度（5m）。 */
    private static final long DOWNSAMPLE_BUCKET_MS = 5 * 60 * 1000L;
    /** 降采样保留时长（5m×7d）。 */
    private static final long DOWNSAMPLE_RETENTION_MS = 7L * 24 * 60 * 60 * 1000L;
    /** 降采样点上限 = 7d / 5m。 */
    private static final int MAX_DOWNSAMPLED_POINTS = (int) (DOWNSAMPLE_RETENTION_MS / DOWNSAMPLE_BUCKET_MS);
    /** 原始点数量兜底上限，防止单指标高频写入无限增长。 */
    private static final int MAX_RAW_POINTS = 4096;

    private final Map<String, Deque<MetricPoint>> raw = new ConcurrentHashMap<>();
    private final Map<String, Deque<MetricPoint>> downsampled = new ConcurrentHashMap<>();
    /** 未闭合的降采样桶聚合值（key=指标名）。 */
    private final Map<String, BucketAgg> pendingBuckets = new ConcurrentHashMap<>();

    private final SnapshotFile snapshotFile;
    private volatile long lastSnapshotTime = 0;
    private static final long SNAPSHOT_INTERVAL_MS = 5 * 60 * 1000;

    public MetricsStore(AppContext appContext) {
        this.snapshotFile = new SnapshotFile(appContext, StoreConstants.METRICS_FILE);
        loadSnapshot();
    }

    public void record(String metric, double value) {
        record(metric, value, System.currentTimeMillis());
    }

    public void record(String metric, double value, long timestamp) {
        if (metric == null || metric.isEmpty()) {
            return;
        }
        Deque<MetricPoint> deque = raw.computeIfAbsent(metric, k -> new ConcurrentLinkedDeque<>());
        deque.offerLast(new MetricPoint(timestamp, value));
        compact(metric);
        maybeSnapshot();
    }

    public List<MetricPoint> query(String metric, long start, long end) {
        flushPending(metric);
        List<MetricPoint> result = new ArrayList<>();
        Deque<MetricPoint> sampled = downsampled.get(metric);
        if (sampled != null) {
            for (MetricPoint point : sampled) {
                if (point.getTimestamp() >= start && point.getTimestamp() <= end) {
                    result.add(point);
                }
            }
        }
        Deque<MetricPoint> recent = raw.get(metric);
        if (recent != null) {
            for (MetricPoint point : recent) {
                if (point.getTimestamp() >= start && point.getTimestamp() <= end) {
                    result.add(point);
                }
            }
        }
        result.sort(Comparator.comparingLong(MetricPoint::getTimestamp));
        return result;
    }

    public Double getLatest(String metric) {
        Deque<MetricPoint> recent = raw.get(metric);
        if (recent != null && !recent.isEmpty()) {
            return recent.peekLast().getValue();
        }
        flushPending(metric);
        Deque<MetricPoint> sampled = downsampled.get(metric);
        if (sampled != null && !sampled.isEmpty()) {
            return sampled.peekLast().getValue();
        }
        return null;
    }

    public Map<String, List<MetricPoint>> queryLatest(int points) {
        Map<String, List<MetricPoint>> result = new LinkedHashMap<>();
        Set<String> names = getMetricNames();
        for (String metric : names) {
            Deque<MetricPoint> recent = raw.get(metric);
            if (recent == null || recent.isEmpty()) {
                continue;
            }
            List<MetricPoint> list = new ArrayList<>(recent);
            if (list.size() > points) {
                list = list.subList(list.size() - points, list.size());
            }
            result.put(metric, list);
        }
        return result;
    }

    public Set<String> getMetricNames() {
        Set<String> names = new LinkedHashSet<>(raw.keySet());
        names.addAll(downsampled.keySet());
        return names;
    }

    /** 把超出原始保留窗口的旧点聚合进 5m 桶，并淘汰超限数据。 */
    private void compact(String metric) {
        Deque<MetricPoint> deque = raw.get(metric);
        if (deque == null) return;
        long cutoff = System.currentTimeMillis() - RAW_RETENTION_MS;
        while (!deque.isEmpty()) {
            MetricPoint head = deque.peekFirst();
            if (head == null) break;
            if (head.getTimestamp() >= cutoff && deque.size() <= MAX_RAW_POINTS) {
                break;
            }
            deque.pollFirst();
            addToBucket(metric, head);
        }
    }

    private void addToBucket(String metric, MetricPoint point) {
        long bucketStart = (point.getTimestamp() / DOWNSAMPLE_BUCKET_MS) * DOWNSAMPLE_BUCKET_MS;
        // 超过 7d 的旧点直接丢弃
        if (System.currentTimeMillis() - bucketStart > DOWNSAMPLE_RETENTION_MS) {
            return;
        }
        BucketAgg current = pendingBuckets.get(metric);
        if (current == null || current.start != bucketStart) {
            flushPending(metric);
            current = new BucketAgg(bucketStart);
            pendingBuckets.put(metric, current);
        }
        current.sum += point.getValue();
        current.count++;
    }

    private void flushPending(String metric) {
        BucketAgg bucket = pendingBuckets.remove(metric);
        if (bucket == null || bucket.count == 0) return;
        Deque<MetricPoint> sampled = downsampled.computeIfAbsent(metric, k -> new ConcurrentLinkedDeque<>());
        sampled.offerLast(new MetricPoint(bucket.start, bucket.sum / bucket.count));
        while (sampled.size() > MAX_DOWNSAMPLED_POINTS) {
            sampled.pollFirst();
        }
    }

    private void maybeSnapshot() {
        long now = System.currentTimeMillis();
        if (now - lastSnapshotTime < SNAPSHOT_INTERVAL_MS) {
            return;
        }
        synchronized (this) {
            if (now - lastSnapshotTime < SNAPSHOT_INTERVAL_MS) {
                return;
            }
            saveSnapshot();
            lastSnapshotTime = now;
        }
    }

    public synchronized void saveSnapshot() {
        // 落盘前把未闭合桶也物化，避免长期未写入的指标丢最后一段
        for (String metric : new ArrayList<>(pendingBuckets.keySet())) {
            flushPending(metric);
        }
        Snapshot snapshot = new Snapshot();
        snapshot.setRaw(copyTiers(raw));
        snapshot.setDownsampled(copyTiers(downsampled));
        snapshot.setLastSnapshotTime(System.currentTimeMillis());
        snapshotFile.save(snapshot);
    }

    private static Map<String, Deque<MetricPoint>> copyTiers(Map<String, Deque<MetricPoint>> source) {
        Map<String, Deque<MetricPoint>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Deque<MetricPoint>> entry : source.entrySet()) {
            copy.put(entry.getKey(), new ConcurrentLinkedDeque<>(entry.getValue()));
        }
        return copy;
    }

    private synchronized void loadSnapshot() {
        Snapshot snapshot = snapshotFile.load(Snapshot.class);
        if (snapshot == null) return;
        raw.clear();
        downsampled.clear();
        restoreTier(snapshot.getRaw(), raw, MAX_RAW_POINTS);
        restoreTier(snapshot.getDownsampled(), downsampled, MAX_DOWNSAMPLED_POINTS);
        lastSnapshotTime = snapshot.getLastSnapshotTime();
    }

    private static void restoreTier(Map<String, Deque<MetricPoint>> source,
                                    Map<String, Deque<MetricPoint>> target, int max) {
        if (source == null) return;
        for (Map.Entry<String, Deque<MetricPoint>> entry : source.entrySet()) {
            Deque<MetricPoint> deque = new ConcurrentLinkedDeque<>();
            for (MetricPoint point : entry.getValue()) {
                deque.offerLast(point);
            }
            while (deque.size() > max) {
                deque.pollFirst();
            }
            target.put(entry.getKey(), deque);
        }
    }

    private static final class BucketAgg {
        final long start;
        double sum;
        int count;

        BucketAgg(long start) {
            this.start = start;
        }
    }

    public static class Snapshot {
        private Map<String, Deque<MetricPoint>> raw = new LinkedHashMap<>();
        private Map<String, Deque<MetricPoint>> downsampled = new LinkedHashMap<>();
        private long lastSnapshotTime;

        public Map<String, Deque<MetricPoint>> getRaw() {
            return raw;
        }

        public void setRaw(Map<String, Deque<MetricPoint>> raw) {
            this.raw = raw;
        }

        public Map<String, Deque<MetricPoint>> getDownsampled() {
            return downsampled;
        }

        public void setDownsampled(Map<String, Deque<MetricPoint>> downsampled) {
            this.downsampled = downsampled;
        }

        public long getLastSnapshotTime() {
            return lastSnapshotTime;
        }

        public void setLastSnapshotTime(long lastSnapshotTime) {
            this.lastSnapshotTime = lastSnapshotTime;
        }
    }
}
