package qingzhou.ai.chat.impl;

import java.util.Map;

import qingzhou.common.Configs;

/**
 * 附件受理限额：同一份数值既下发给前端（{@link ChatConfig}），也用于服务端校验（{@link ChatRequest}），
 * 两侧分离会导致宣称与实际受理额度不一致
 */
final class AttachmentLimits {
    final int maxFiles;
    final int maxFileSizeMb;

    AttachmentLimits(Map<String, String> config) {
        Configs configs = new Configs(config);
        maxFiles = configs.atLeast("max_attachment_files", 1, 10);
        maxFileSizeMb = configs.atLeast("max_attachment_mb", 1, 10);
    }

    // 与前端 maxFileSize 的 MB 口径对齐：1MB 折算 100 万字符
    int maxFileChars() {
        return maxFileSizeMb * 1_000_000;
    }
}
