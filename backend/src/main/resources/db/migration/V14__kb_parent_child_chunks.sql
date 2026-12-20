-- 慧医云知识库切块升级为"子父两级"(Flyway V14):
-- 嵌入/检索只针对子块(kb_chunk.text 本身);命中子块时把 parent_text(父块上下文)返回给 LLM(召回子块、返回父块)。
-- 旧数据 parent_index/parent_text 为 NULL 时按原样返回子块,保证灰度/重启期间不坏。
ALTER TABLE `kb_chunk`
  ADD COLUMN `parent_index` INT DEFAULT NULL COMMENT '父块序号(子块所属);NULL=父子切块前的旧数据' AFTER `ordinal`,
  ADD COLUMN `parent_text` MEDIUMTEXT DEFAULT NULL COMMENT '父块文本(命中子块时返回的上下文)' AFTER `text`;
