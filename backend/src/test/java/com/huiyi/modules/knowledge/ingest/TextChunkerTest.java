package com.huiyi.modules.knowledge.ingest;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 子父两级切块测试:父块按句末标点切(≤parentSize),子块在父块内按 size/overlap 重叠窗口切。 */
class TextChunkerTest {

    @Test
    void splitEmptyReturnsEmpty() {
        TextChunker c = new TextChunker(50, 10, 100);
        assertTrue(c.split(null).isEmpty());
        assertTrue(c.split("   ").isEmpty());
    }

    @Test
    void childrenSplitWithinParentWithOverlap() {
        // 无标点长串:父块按 parentSize=100 硬切,子块 50/10 重叠
        String text = "a".repeat(230);
        TextChunker c = new TextChunker(50, 10, 100);
        List<TextChunker.ParentChunk> parents = c.split(text);
        assertEquals(3, parents.size());
        assertEquals(100, parents.get(0).getText().length());
        assertEquals(100, parents.get(1).getText().length());
        assertEquals(30, parents.get(2).getText().length());
        assertTrue(parents.get(0).getText().length() <= 100);
        // 子块 size≤50,相邻子块有 10 字符重叠
        List<String> ch = new TextChunker(50, 10, 100).chunk("x".repeat(100));
        assertEquals(3, ch.size());
        assertEquals(50, ch.get(0).length());
        assertEquals(50, ch.get(1).length());
        // 第二块起点 = 第一块起点 + (50-10) = 40 → 与第一块后 10 字符重合
        assertEquals(ch.get(0).substring(40), ch.get(1).substring(0, 10));
    }

    @Test
    void parentSplitsAtSentenceBoundary() {
        // 首句 46 字 + 句号,parentSize=60 的后半段(30..60)里找到句号 → 应在句号处切,而不是拦腰砍
        String s1 = "这是第一句话的内容".repeat(5) + "。";
        String s2 = "这是第二句话的内容而且它非常非常长需要被切到下一个父块里面去继续写一些文字凑长度。";
        TextChunker c = new TextChunker(50, 10, 60);
        List<TextChunker.ParentChunk> parents = c.split(s1 + s2);
        assertTrue(parents.size() >= 2);
        assertTrue(parents.get(0).getText().endsWith("。"));
        assertEquals(s1, parents.get(0).getText());
        // 每块子块长度≤chunkSize
        for (TextChunker.ParentChunk pc : parents) {
            assertFalse(pc.getChildren().isEmpty());
            assertTrue(pc.getChildren().get(0).length() <= 50);
        }
    }

    @Test
    void parentSizeClampedToAtLeastChunkSize() {
        // parentSize < chunkSize 时夹紧到 chunkSize,避免父块装不下子块
        TextChunker c = new TextChunker(50, 10, 20);
        List<TextChunker.ParentChunk> parents = c.split("y".repeat(120));
        assertTrue(parents.get(0).getText().length() <= 50);
    }
}
