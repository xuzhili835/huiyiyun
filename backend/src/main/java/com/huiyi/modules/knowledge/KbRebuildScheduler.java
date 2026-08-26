package com.huiyi.modules.knowledge;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 知识库定时重建:每天凌晨 3:00 从业务表重灌(与 LogCleanupService 的 3:30 错峰)。
 *
 * 为什么需要:rebuild 是管理员手动动作,业务数据变化后(新店/新药/新政策)知识库会陈旧——
 * "有多少个网点"有实时注入兜底,但"XX市有哪些店""新进的药怎么吃"仍依赖文档新鲜度。
 * 定时重灌幂等(清业务文档→重灌,manual 手导保留),每次约几十次嵌入调用,成本可忽略。
 *
 * 开关:huiyi.kb.rebuild.enabled(默认 true;需 @EnableScheduling,见 HuiyiApplication)。
 * cron 可调:huiyi.kb.rebuild.cron,默认 "0 0 3 * * ?"。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "huiyi.kb.rebuild", name = "enabled", havingValue = "true", matchIfMissing = true)
public class KbRebuildScheduler {

    private final KnowledgeSeeder knowledgeSeeder;

    @Scheduled(cron = "${huiyi.kb.rebuild.cron:0 0 3 * * ?}")
    public void rebuild() {
        long t = System.currentTimeMillis();
        try {
            var stat = knowledgeSeeder.rebuild();
            log.info("kb scheduled rebuild done in {}ms: {}", System.currentTimeMillis() - t, stat);
        } catch (Exception e) {
            // 重建失败不影响服务:旧知识库仍在(向量库/文档未被动过的部分照常可查),次日自动重试
            log.warn("kb scheduled rebuild failed (will retry next cycle): {}", e.getMessage());
        }
    }
}
