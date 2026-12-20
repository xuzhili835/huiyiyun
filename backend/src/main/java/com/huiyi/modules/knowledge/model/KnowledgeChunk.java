package com.huiyi.modules.knowledge.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 知识块:文档切块后的最小检索单元。
 * 向量本身存在 VectorStore(外部),MySQL 只存文本 + 元信息(可回显、可重建索引)。
 * (docId, ordinal) 唯一定位一块,与向量库 id "{docId}:{ordinal}" 对齐。
 */
@Data
@TableName("kb_chunk")
public class KnowledgeChunk {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long docId;
    private Integer ordinal;      // 子块序号,从 0
    private Integer parentIndex;  // 父块序号(子块所属);null=父子切块前的旧数据
    private String text;          // 子块文本(嵌入/检索用)
    private String parentText;    // 父块文本(命中子块时返回给 LLM 的上下文)
    private Integer tokenCount;   // 近似长度(字符数)
    private String metadata;      // JSON 文本:回显用 {title, sourceType, ...}
    private LocalDateTime createdAt;
}
