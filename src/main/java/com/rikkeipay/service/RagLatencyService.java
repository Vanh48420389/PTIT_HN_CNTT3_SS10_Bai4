package com.rikkeipay.service;

import io.langfuse.client.LangfuseClient;
import io.langfuse.client.model.CreateGenerationRequest;
import io.langfuse.client.model.CreateSpanRequest;
import io.langfuse.client.model.ModelUsage;
import io.langfuse.client.model.Trace;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Service đo latency chi tiết cho pipeline RAG (Retrieval-Augmented Generation).
 *
 * MỤC ĐÍCH:
 *   Tạo các span lồng nhau (nested spans) để Langfuse vẽ timeline bar,
 *   giúp nhìn rõ bottleneck là ở RETRIEVAL hay GENERATION.
 *
 * CẤU TRÚC SPAN:
 *
 *   TRACE: rag-transfer-query
 *   ├── SPAN: retrieval              ← Đo bước truy vấn Vector DB
 *   │   ├── embed-query span        ← Đo bước embed câu hỏi
 *   │   └── vector-search span      ← Đo bước tìm kiếm vector
 *   └── GENERATION: llm-generation  ← Đo bước LLM sinh câu trả lời
 *
 * Sau khi chạy: vào Langfuse → Traces → Timeline → thấy ngay bottleneck.
 */
@Service
public class RagLatencyService {

    private static final Logger log = LoggerFactory.getLogger(RagLatencyService.class);

    private final LangfuseClient langfuseClient;
    private final ChatClient chatClient;

    public RagLatencyService(LangfuseClient langfuseClient, ChatClient chatClient) {
        this.langfuseClient = langfuseClient;
        this.chatClient     = chatClient;
    }

    /**
     * Pipeline RAG đầy đủ có đo latency từng bước.
     *
     * @param userId    ID khách hàng
     * @param sessionId ID phiên giao dịch
     * @param question  Câu hỏi của người dùng
     * @return Câu trả lời cuối cùng từ LLM
     */
    public String ragQuery(String userId, String sessionId, String question) {

        // ── TẠO TRACE CHA ──────────────────────────────────────────────────────
        Instant traceStart = Instant.now();
        String traceId = UUID.randomUUID().toString();

        Trace trace = langfuseClient.trace(new Trace()
            .id(traceId)
            .name("rag-transfer-query")
            .userId(userId)
            .sessionId(sessionId)
            .input(question)
            .tags(List.of("rag", "banking", "latency-analysis"))
        );

        String answer = "";

        try {
            // ── BƯỚC 1: RETRIEVAL SPAN ──────────────────────────────────────────
            // Đo toàn bộ thời gian truy vấn Vector DB (embed + search)
            Instant retrievalStart = Instant.now();
            List<String> contexts = performRetrieval(traceId, question);
            Instant retrievalEnd = Instant.now();
            long retrievalMs = retrievalEnd.toEpochMilli() - retrievalStart.toEpochMilli();

            // Ghi Retrieval span lên Langfuse
            langfuseClient.span(new CreateSpanRequest()
                .traceId(traceId)
                .id(UUID.randomUUID().toString())
                .name("retrieval")
                .startTime(retrievalStart)
                .endTime(retrievalEnd)
                .input(question)
                .output(String.join(" | ", contexts))
                .metadata(Map.of(
                    "chunks_retrieved", contexts.size(),
                    "latency_ms",       retrievalMs,
                    "vector_db",        "Weaviate"    // hoặc Pinecone, Chroma,...
                ))
            );

            log.info("[RAG] Retrieval done | chunks={} | latency={}ms",
                contexts.size(), retrievalMs);

            // ── BƯỚC 2: GENERATION – Gọi LLM với context đã retrieve ───────────
            Instant genStart = Instant.now();

            String augmentedPrompt = buildAugmentedPrompt(question, contexts);

            ChatResponse chatResponse = chatClient
                .prompt()
                .user(augmentedPrompt)
                .call()
                .chatResponse();

            answer = chatResponse.getResult().getOutput().getContent();
            Instant genEnd = Instant.now();
            long genMs = genEnd.toEpochMilli() - genStart.toEpochMilli();

            // Đọc token usage từ response
            int inputTokens  = 0;
            int outputTokens = 0;
            if (chatResponse.getMetadata().getUsage() != null) {
                inputTokens  = chatResponse.getMetadata().getUsage().getPromptTokens().intValue();
                outputTokens = chatResponse.getMetadata().getUsage().getGenerationTokens().intValue();
            }

            // Ghi Generation span lên Langfuse (loại GENERATION để hiển thị cost)
            langfuseClient.generation(new CreateGenerationRequest()
                .traceId(traceId)
                .id(UUID.randomUUID().toString())
                .name("llm-generation")
                .model("gemini-2.5-flash")
                .input(augmentedPrompt)
                .output(answer)
                .startTime(genStart)
                .endTime(genEnd)
                .usage(new ModelUsage()
                    .input(inputTokens)
                    .output(outputTokens)
                    .total(inputTokens + outputTokens)
                )
                .metadata(Map.of(
                    "latency_ms",        genMs,
                    "retrieval_ms",      retrievalMs,
                    // Tỷ lệ: retrieval chiếm bao nhiêu % tổng thời gian?
                    // > 40% → bottleneck ở Retrieval; < 20% → bottleneck ở Generation
                    "retrieval_pct",     String.format("%.1f%%",
                        100.0 * retrievalMs / (retrievalMs + genMs))
                ))
            );

            log.info("[RAG] Generation done | in={} out={} tokens | latency={}ms | retrieval_pct={}%",
                inputTokens, outputTokens, genMs,
                String.format("%.1f", 100.0 * retrievalMs / (retrievalMs + genMs)));

            // Ghi output tổng hợp vào trace cha
            long totalMs = Instant.now().toEpochMilli() - traceStart.toEpochMilli();
            trace.output(answer);
            trace.metadata(Map.of(
                "total_latency_ms",    totalMs,
                "retrieval_ms",        retrievalMs,
                "generation_ms",       genMs,
                "bottleneck",          retrievalMs > genMs ? "RETRIEVAL" : "GENERATION"
            ));

        } catch (Exception e) {
            log.error("[RAG] Pipeline error: {}", e.getMessage(), e);
            trace.output("ERROR: " + e.getMessage());
        }

        return answer;
    }

    // ══════════════════════════════════════════════════════════════════════
    // HELPER: Mô Phỏng Retrieval (Embed + Vector Search)
    // ══════════════════════════════════════════════════════════════════════

    /**
     * Thực hiện retrieval: embed câu hỏi → tìm kiếm vector DB → trả về context chunks.
     * Trong thực tế, đây sẽ gọi VectorStore (Weaviate, Pinecone, Chroma...).
     *
     * Cũng tạo sub-span lồng nhau để đo riêng embed và search.
     */
    private List<String> performRetrieval(String parentTraceId, String question) throws Exception {

        // Sub-span: Embed query
        Instant embedStart = Instant.now();
        // embedModel.embed(question); ← gọi embedding model thực tế
        Thread.sleep(50); // Mô phỏng 50ms embed time
        Instant embedEnd = Instant.now();

        langfuseClient.span(new CreateSpanRequest()
            .traceId(parentTraceId)
            .name("embed-query")
            .startTime(embedStart)
            .endTime(embedEnd)
            .input(question)
            .output("vector[1536]")
            .metadata(Map.of("model", "text-embedding-3-small", "dims", 1536))
        );

        // Sub-span: Vector search
        Instant searchStart = Instant.now();
        // vectorStore.similaritySearch(question, topK=3); ← gọi thực tế
        Thread.sleep(350); // Mô phỏng 350ms vector search
        Instant searchEnd = Instant.now();

        List<String> mockContexts = List.of(
            "Phí chuyển khoản liên ngân hàng: 0.01% tối thiểu 1.000đ tối đa 200.000đ",
            "Hạn mức chuyển khoản online: tối đa 500 triệu/ngày",
            "Thời gian xử lý: T+0 trong giờ hành chính, T+1 ngoài giờ"
        );

        langfuseClient.span(new CreateSpanRequest()
            .traceId(parentTraceId)
            .name("vector-search")
            .startTime(searchStart)
            .endTime(searchEnd)
            .input("vector[1536]")
            .output(String.join("; ", mockContexts))
            .metadata(Map.of(
                "top_k",   3,
                "db",      "Weaviate",
                "latency", searchEnd.toEpochMilli() - searchStart.toEpochMilli()
            ))
        );

        return mockContexts;
    }

    /**
     * Kết hợp câu hỏi + context chunks thành augmented prompt cho LLM.
     */
    private String buildAugmentedPrompt(String question, List<String> contexts) {
        StringBuilder sb = new StringBuilder();
        sb.append("Dựa vào thông tin sau:\n\n");
        for (int i = 0; i < contexts.size(); i++) {
            sb.append((i + 1)).append(". ").append(contexts.get(i)).append("\n");
        }
        sb.append("\nTrả lời ngắn gọn cho câu hỏi: ").append(question);
        return sb.toString();
    }
}
