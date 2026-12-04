package qingzhou.ai.memory.impl;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 会话管理：列表、完整消息、重命名、删除。查询视图只承载对外字段，不参与持久化
 */
final class ConversationAdmin {
    private static final String SUMMARY_MESSAGE_ID = "summary";
    /** 片段在命中词前后保留的字符数 */
    private static final int SNIPPET_RADIUS = 30;
    /** 同一会话最多返回的正文命中条数，避免单个长会话刷屏 */
    private static final int MAX_HITS_PER_CONVERSATION = 3;

    private final ConversationRepository repository;
    private final MemoryLimits limits;

    ConversationAdmin(ConversationRepository repository, MemoryLimits limits) {
        this.repository = repository;
        this.limits = limits;
    }

    int titleMaxChars() {
        return limits.titleMaxChars;
    }

    /**
     * 某用户的全部会话摘要（按 updatedAt 倒序：活跃会话靠前），走内存索引
     */
    List<ConversationSummary> list(String userId) {
        List<ConversationSummary> conversations = new ArrayList<>();
        synchronized (repository) {
            for (CatalogEntry entry : repository.catalog().byUser(userId)) {
                conversations.add(new ConversationSummary(entry.id, entry.title, entry.updatedAt));
            }
        }
        conversations.sort((a, b) -> Long.compare(b.updatedAt, a.updatedAt));
        return conversations;
    }

    /**
     * 完整消息列表（时间正序）：空内容条目跳过；会话不存在或归属不符返回空列表；
     * 已归档会话返回一条摘要消息，避免旧会话在前端凭空消失
     */
    List<HistoryMessage> messages(String userId, String conversationId) {
        List<HistoryMessage> messages = new ArrayList<>();
        synchronized (repository) {
            ConversationRecord record = repository.ownedRecord(userId, conversationId);
            if (record == null) return messages;
            if (record.archived) {
                String summary = record.summary == null || record.summary.isEmpty()
                        ? "（历史内容已归档）" : "（历史摘要）" + record.summary;
                messages.add(new HistoryMessage(SUMMARY_MESSAGE_ID, "assistant", summary));
                return messages;
            }
            if (record.messages == null) return messages;
            for (StoredMessage message : record.messages) {
                if (message.content == null || message.content.isEmpty()) continue;
                messages.add(new HistoryMessage(message.id, message.role, message.content));
            }
        }
        return messages;
    }

    /**
     * 搜索本人会话：标题命中优先，其余按会话 updatedAt 倒序（list 已排序）；
     * 同一会话正文最多 {@link #MAX_HITS_PER_CONVERSATION} 条，按消息时间倒序。
     * 归档会话只保留摘要，仅参与标题匹配。
     */
    SearchResult search(String userId, String keyword, int limit, int offset) {
        String kw = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        if (kw.isEmpty()) return new SearchResult(new ArrayList<>(), 0);

        List<SearchHit> titleHits = new ArrayList<>();
        List<SearchHit> messageHits = new ArrayList<>();
        synchronized (repository) {
            for (ConversationSummary summary : list(userId)) {
                ConversationRecord record = repository.ownedRecord(userId, summary.conversationId);
                if (record == null) continue;

                if (record.title != null && record.title.toLowerCase(Locale.ROOT).contains(kw)) {
                    titleHits.add(new SearchHit(summary.conversationId, summary.title, "title",
                            null, null, null, null, null, summary.updatedAt));
                }
                if (record.archived || record.messages == null) continue;

                int count = 0;
                for (int i = record.messages.size() - 1; i >= 0 && count < MAX_HITS_PER_CONVERSATION; i--) {
                    StoredMessage message = record.messages.get(i);
                    if (message == null || message.content == null || message.content.isEmpty()) continue;
                    SearchHit hit = hitOf(summary, message, kw);
                    if (hit == null) continue;
                    messageHits.add(hit);
                    count++;
                }
            }
        }

        List<SearchHit> all = new ArrayList<>(titleHits.size() + messageHits.size());
        all.addAll(titleHits);
        all.addAll(messageHits);
        int from = Math.min(Math.max(offset, 0), all.size());
        int to = Math.min(from + Math.max(limit, 0), all.size());
        return new SearchResult(new ArrayList<>(all.subList(from, to)), all.size());
    }

    private SearchHit hitOf(ConversationSummary summary, StoredMessage message, String kw) {
        // 换行/制表符等长替换为空格，保证片段偏移与原文一致；不做连续空白压缩
        String text = message.content.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ');
        int index = text.toLowerCase(Locale.ROOT).indexOf(kw);
        if (index < 0) return null;

        int start = Math.max(0, index - SNIPPET_RADIUS);
        int end = Math.min(text.length(), index + kw.length() + SNIPPET_RADIUS);
        String snippet = (start > 0 ? "…" : "") + text.substring(start, end) + (end < text.length() ? "…" : "");
        int matchStart = (index - start) + (start > 0 ? 1 : 0);
        return new SearchHit(summary.conversationId, summary.title, "message", message.id, message.role,
                snippet, matchStart, matchStart + kw.length(), summary.updatedAt);
    }

    /**
     * 重命名（title null 表示未命名）：归属不符或不存在且无标题返回 false；
     * 不存在且带标题时创建（首条消息在回答完成后才落库，rename 先到属正常时序）
     */
    boolean rename(String userId, String conversationId, String title) {
        synchronized (repository) {
            ConversationRecord record = repository.load(conversationId);
            if (record == null) {
                if (title == null) return false; // 不凭空产生未命名会话
                record = new ConversationRecord();
                record.userId = userId;
            } else if (!userId.equals(record.userId)) {
                return false;
            }
            record.title = title;
            record.updatedAt = System.currentTimeMillis();
            if (record.createdAt == 0) record.createdAt = record.updatedAt;
            repository.persist(conversationId, record);
            return true;
        }
    }

    /**
     * 删除本人会话：命中返回 true；会话不存在或归属不符返回 false（调用方 404），数据保留
     */
    boolean remove(String userId, String conversationId) {
        synchronized (repository) {
            ConversationRecord record = repository.load(conversationId);
            if (record == null || !userId.equals(record.userId)) return false;
            repository.delete(conversationId);
            return true;
        }
    }

    /**
     * 删除本人会话内的单条消息：命中返回 true；会话不存在、归属不符、已归档或消息不存在返回 false（调用方 404）。
     * 删除不更新 updatedAt（删除不该把会话顶到列表最前）；消息删空后连会话一起删，避免零消息空壳
     */
    boolean removeMessage(String userId, String conversationId, String messageId) {
        synchronized (repository) {
            ConversationRecord record = repository.load(conversationId);
            if (record == null || record.archived || !userId.equals(record.userId) || record.messages == null) {
                return false;
            }
            boolean removed = record.messages.removeIf(message -> message.id != null && message.id.equals(messageId));
            if (!removed) return false;
            if (record.messages.isEmpty()) {
                repository.delete(conversationId);
            } else {
                repository.persist(conversationId, record);
            }
            return true;
        }
    }
}
