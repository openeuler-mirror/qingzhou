package qingzhou.ai.memory.impl;

/**
 * 搜索命中视图：只承载对外字段，不参与持久化。
 * 标题命中时 messageId/role/snippet/偏移均为 null。
 */
final class SearchHit {
    public final String conversationId;
    public final String title;
    /** title | message */
    public final String matchField;
    public final String messageId;
    public final String role;
    public final String snippet;
    public final Integer matchStart;
    public final Integer matchEnd;
    public final long updatedAt;

    SearchHit(String conversationId, String title, String matchField, String messageId, String role,
              String snippet, Integer matchStart, Integer matchEnd, long updatedAt) {
        this.conversationId = conversationId;
        this.title = title;
        this.matchField = matchField;
        this.messageId = messageId;
        this.role = role;
        this.snippet = snippet;
        this.matchStart = matchStart;
        this.matchEnd = matchEnd;
        this.updatedAt = updatedAt;
    }
}
