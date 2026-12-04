package qingzhou.ai.memory.impl;

import java.util.List;

/** 一次搜索的结果：当前页命中 + 总命中数（用于游标与空态判断） */
final class SearchResult {
    public final List<SearchHit> hits;
    public final int total;

    SearchResult(List<SearchHit> hits, int total) {
        this.hits = hits;
        this.total = total;
    }
}
