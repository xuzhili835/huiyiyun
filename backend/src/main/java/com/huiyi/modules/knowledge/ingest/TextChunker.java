package com.huiyi.modules.knowledge.ingest;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 文本切块（子父两级）：
 * <ul>
 *   <li><b>父块</b>：{@code huiyi.kb.chunk.parent-size}（默认 1200 字符），在句末标点/分号处就近切，尽量不拦腰断句；</li>
 *   <li><b>子块</b>：父块内按 {@code chunk.size}（默认 500）+ {@code chunk.overlap}（默认 60）窗口切——重叠防边界丢句。</li>
 * </ul>
 * 检索只对<b>子块</b>建向量（小而聚焦，语义不被长文稀释），命中子块后返回<b>父块</b>文本给 LLM（上下文完整）——
 * 即"召回子块、返回父块"。旧平铺 {@link #chunk(String)} 保留（兼容/旧测试/不想要父块的场景）。
 *
 * 这里按"字符"近似(中文一字≈一字)，够用于课设。生产可换按 token 切(需分词器)，接口不变。
 * 空白合并成单空格，避免换行/缩进污染。
 */
@Component
public class TextChunker {

    private final int chunkSize;
    private final int overlap;
    private final int parentSize;

    public TextChunker(@Value("${huiyi.kb.chunk.size:500}") int chunkSize,
                       @Value("${huiyi.kb.chunk.overlap:60}") int overlap,
                       @Value("${huiyi.kb.chunk.parent-size:1200}") int parentSize) {
        this.chunkSize = Math.max(1, chunkSize);
        // overlap 必须 < chunkSize,否则步长 ≤ 0 会死循环;这里夹紧
        this.overlap = Math.max(0, Math.min(overlap, this.chunkSize - 1));
        this.parentSize = Math.max(this.chunkSize, parentSize);   // 父块不能比子块还小
    }

    /** 父子切块结果：父块序号 + 父块文本 + 其下的子块（子块只用于向量召回，父块用于作答上下文/来源）。 */
    public static class ParentChunk {
        private final int index;
        private final String text;
        private final List<String> children;

        public ParentChunk(int index, String text, List<String> children) {
            this.index = index;
            this.text = text;
            this.children = children;
        }

        public int getIndex() { return index; }
        public String getText() { return text; }
        public List<String> getChildren() { return children; }
    }

    /** 父子两级切块：先切父块，再在父块内切子块。 */
    public List<ParentChunk> split(String text) {
        List<ParentChunk> out = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        String norm = text.replaceAll("\\s+", " ").trim();
        int idx = 0;
        for (String parent : splitParents(norm)) {
            List<String> children = chunk(parent);
            if (children.isEmpty()) {
                continue;
            }
            out.add(new ParentChunk(idx++, parent, children));
        }
        return out;
    }

    /** 平铺切块（固定窗口 + 相邻重叠），保留兼容。 */
    public List<String> chunk(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        String norm = text.replaceAll("\\s+", " ").trim();
        int len = norm.length();
        int step = chunkSize - overlap;
        for (int start = 0; start < len; start += step) {
            int end = Math.min(start + chunkSize, len);
            String piece = norm.substring(start, end).strip();
            if (!piece.isEmpty()) {
                out.add(piece);
            }
            if (end == len) {
                break;
            }
        }
        return out;
    }

    /** 按 parentSize 切父块：在后半段找句末标点/分号作为切点（找不到才硬切），保证父块句子尽量完整。 */
    private List<String> splitParents(String norm) {
        List<String> out = new ArrayList<>();
        int len = norm.length();
        int start = 0;
        while (start < len) {
            int hardEnd = Math.min(start + parentSize, len);
            int end = hardEnd;
            if (hardEnd < len) {
                int floor = start + Math.max(1, parentSize / 2);
                for (int i = hardEnd - 1; i >= floor; i--) {
                    char c = norm.charAt(i);
                    if (c == '。' || c == '！' || c == '？' || c == '；' || c == ';') {
                        end = i + 1;
                        break;
                    }
                }
            }
            String piece = norm.substring(start, end).strip();
            if (!piece.isEmpty()) {
                out.add(piece);
            }
            if (end <= start) {
                end = start + 1;   // 防御:保证每轮至少前进 1 字符,不死循环
            }
            start = end;
            while (start < len && norm.charAt(start) == ' ') {
                start++;
            }
        }
        return out;
    }
}
