package com.huiyi.modules.knowledge;

import com.huiyi.modules.knowledge.model.KnowledgeChunk;
import com.huiyi.modules.knowledge.model.Retrieval;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 二阶段精排测试:精确层置顶不变、语义候选按 rerank 分数重排、失败安全退回粗召回顺序。 */
class RerankerTest {

    private static Retrieval hit(String text, double score) {
        KnowledgeChunk ck = new KnowledgeChunk();
        ck.setText(text);
        return new Retrieval(ck, score);
    }

    private static HttpServer server(int status, String body, AtomicReference<String> captured) throws Exception {
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/v1/rerank", ex -> {
            String req = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (captured != null) captured.set(req);
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, out.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(out);
            }
        });
        srv.start();
        return srv;
    }

    @Test
    void disabledReturnsCoarseTruncated() {
        Reranker r = new Reranker("http://127.0.0.1:1", "", true, "m");
        assertFalse(r.isActive());
        List<Retrieval> out = r.rerank("q", List.of(hit("a", 0.8), hit("b", 0.7), hit("c", 0.6)), 2);
        assertEquals(2, out.size());
        assertEquals("a", out.get(0).getChunk().getText());
        assertEquals("b", out.get(1).getChunk().getText());
    }

    @Test
    void rerankReordersSemanticAndPinsExact() throws Exception {
        // 服务端把 index 1 排最高、index 0 次之
        String resp = "{\"results\":[{\"index\":1,\"relevance_score\":0.91},{\"index\":0,\"relevance_score\":0.42}]}";
        HttpServer srv = server(200, resp, null);
        try {
            Reranker r = new Reranker("http://127.0.0.1:" + srv.getAddress().getPort(), "k", true, "BAAI/bge-reranker-v2-m3");
            assertTrue(r.isActive());
            List<Retrieval> out = r.rerank("阿莫西林", List.of(
                    hit("exact-hit", 0.99),
                    hit("sem-a", 0.70),
                    hit("sem-b", 0.65)), 3);
            assertEquals(3, out.size());
            // 精确层 0.99 始终第一;语义层按 rerank 分数:sem-b(0.91) 在 sem-a(0.42) 前
            assertEquals("exact-hit", out.get(0).getChunk().getText());
            assertEquals("sem-b", out.get(1).getChunk().getText());
            assertEquals(0.91, out.get(1).getScore(), 1e-6);
            assertEquals("sem-a", out.get(2).getChunk().getText());
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void exactHitsRespectTopK() throws Exception {
        String resp = "{\"results\":[{\"index\":0,\"relevance_score\":0.9}]}";
        HttpServer srv = server(200, resp, null);
        try {
            Reranker r = new Reranker("http://127.0.0.1:" + srv.getAddress().getPort(), "k", true, "m");
            // topK=1 且已有 1 个精确命中 → 不再调用 rerank,只保留精确项
            List<Retrieval> out = r.rerank("q", List.of(hit("exact", 0.99), hit("sem", 0.7)), 1);
            assertEquals(1, out.size());
            assertEquals("exact", out.get(0).getChunk().getText());
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void failureFallsBackToCoarseOrder() throws Exception {
        HttpServer srv = server(500, "{\"error\":\"boom\"}", null);
        try {
            Reranker r = new Reranker("http://127.0.0.1:" + srv.getAddress().getPort(), "k", true, "m");
            List<Retrieval> out = r.rerank("q", List.of(hit("a", 0.8), hit("b", 0.7)), 1);
            assertEquals(1, out.size());
            assertEquals("a", out.get(0).getChunk().getText());
        } finally {
            srv.stop(0);
        }
    }
}
