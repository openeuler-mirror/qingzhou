package qingzhou.ai.memory.impl;

import java.util.List;

import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

public class ConversationAdminTest {
    @AfterMethod
    public void tearDown() {
        MemoryTestSupport.shutdownAll();
    }

    @Test
    public void listConversations_mostRecentlyUpdatedFirst() throws Exception {
        ConversationStoreImpl store = MemoryTestSupport.newStore(MemoryTestSupport.config(100));
        store.rename("admin", "c1", "第一");
        Thread.sleep(10); // updatedAt 只有毫秒精度
        store.rename("admin", "c2", "第二");

        List<ConversationSummary> conversations = store.listConversations("admin");

        Assert.assertEquals(conversations.size(), 2);
        Assert.assertEquals(conversations.get(0).conversationId, "c2");
        Assert.assertEquals(conversations.get(0).title, "第二");
    }

    @Test
    public void renameRemoveAndDeleteMessage_lifecycle() throws Exception {
        ConversationStoreImpl store = MemoryTestSupport.newStore(MemoryTestSupport.config(100));
        String userMessageId = "u-1";
        store.storeUserMessage("admin", "conv-1", "问题", userMessageId);
        store.storeAssistantMessage("admin", "conv-1", "回答", "a-1");

        Assert.assertTrue(store.rename("admin", "conv-1", "标题"));
        Assert.assertEquals(store.listConversations("admin").get(0).title, "标题");

        Assert.assertTrue(store.removeMessage("admin", "conv-1", userMessageId));
        Assert.assertEquals(store.listMessages("admin", "conv-1").size(), 1);

        Assert.assertTrue(store.remove("admin", "conv-1"));
        Assert.assertTrue(store.listConversations("admin").isEmpty());
    }

    @Test
    public void renameWithoutTitle_createsNothing() throws Exception {
        ConversationStoreImpl store = MemoryTestSupport.newStore(MemoryTestSupport.config(100));

        Assert.assertFalse(store.rename("admin", "ghost", null));
        Assert.assertTrue(store.listConversations("admin").isEmpty());
    }

    @Test
    public void removeLastMessage_removesConversation() throws Exception {
        ConversationStoreImpl store = MemoryTestSupport.newStore(MemoryTestSupport.config(100));
        String messageId = "u-single";
        store.storeUserMessage("admin", "conv-single", "问题", messageId);

        Assert.assertTrue(store.removeMessage("admin", "conv-single", messageId));
        Assert.assertTrue(store.listConversations("admin").isEmpty());
        Assert.assertTrue(store.listMessages("admin", "conv-single").isEmpty());
    }

    @Test
    public void search_titleHitsRankedBeforeMessageHits() throws Exception {
        ConversationStoreImpl store = MemoryTestSupport.newStore(MemoryTestSupport.config(100));
        store.storeUserMessage("admin", "old", "请导出报表", "u-old");
        Assert.assertTrue(store.rename("admin", "old", "报表导出"));
        Thread.sleep(10); // updatedAt 只有毫秒精度
        store.storeUserMessage("admin", "new", "报表导出又失败了", "u-new");

        SearchResult result = store.search("admin", "报表", 20, 0);

        Assert.assertEquals(result.total, 3);
        Assert.assertEquals(result.hits.get(0).matchField, "title");
        Assert.assertEquals(result.hits.get(0).conversationId, "old");
        Assert.assertEquals(result.hits.get(1).conversationId, "new");
        Assert.assertEquals(result.hits.get(1).messageId, "u-new");
        Assert.assertEquals(result.hits.get(2).conversationId, "old");
    }

    @Test
    public void search_limitsPerConversationAndIgnoresOtherUsers() throws Exception {
        ConversationStoreImpl store = MemoryTestSupport.newStore(MemoryTestSupport.config(100));
        for (int i = 0; i < 5; i++) {
            store.storeUserMessage("admin", "conv", "命中" + i, "m" + i);
        }
        store.storeUserMessage("bob", "conv-bob", "命中", "m-bob");

        SearchResult result = store.search("admin", "命中", 20, 0);

        Assert.assertEquals(result.total, 3);
        // 同一会话按消息时间倒序取最新 3 条
        Assert.assertEquals(result.hits.get(0).messageId, "m4");
        Assert.assertEquals(result.hits.get(2).messageId, "m2");
        // 分页：total 与偏移口径一致
        Assert.assertEquals(store.search("admin", "命中", 2, 2).hits.size(), 1);
    }

    @Test
    public void search_snippetOffsetsPointAtMatch() throws Exception {
        ConversationStoreImpl store = MemoryTestSupport.newStore(MemoryTestSupport.config(100));
        store.storeUserMessage("admin", "conv", "前缀内容\n报表后缀内容", "m1");

        SearchHit hit = store.search("admin", "报表", 20, 0).hits.get(0);

        // 换行被替换为空格，偏移仍与片段一致（前端据此切片高亮）
        Assert.assertEquals(hit.snippet.substring(hit.matchStart, hit.matchEnd), "报表");
        Assert.assertFalse(hit.snippet.contains("\n"));
    }
}
