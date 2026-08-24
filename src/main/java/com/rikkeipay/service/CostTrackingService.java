package com.rikkeipay.service;

import io.langfuse.client.LangfuseClient;
import io.langfuse.client.model.CreateGenerationRequest;
import io.langfuse.client.model.ModelUsage;
import io.langfuse.client.model.Trace;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Service minh họa gửi Token Usage thủ công lên Langfuse.
 *
 * MỤC ĐÍCH:
 *   Các model tùy chỉnh (DeepSeek, Gemini self-hosted, internal model...)
 *   không tự động đẩy usage metadata → phải tạo Generation span thủ công
 *   với đầy đủ: inputTokens, outputTokens, cost model reference.
 *
 * CÁC BƯỚC:
 *   1. Ghi thời điểm bắt đầu (startTime)
 *   2. Gọi LLM qua ChatClient, bắt ChatResponse
 *   3. Đọc Usage từ ChatResponse.getMetadata()
 *   4. Tạo Generation span trên Langfuse với đầy đủ usage + duration
 */
@Service
public class CostTrackingService {

    private static final Logger log = LoggerFactory.getLogger(CostTrackingService.class);

    // Tên model phải khớp với "Match Pattern" đã thiết lập trên Langfuse Model Price List
    private static final String MODEL_GEMINI  = "gemini-2.5-flash";
    private static final String MODEL_DEEPSEEK = "deepseek-chat";

    private final LangfuseClient langfuseClient;
    private final ChatClient chatClient;

    public CostTrackingService(LangfuseClient langfuseClient, ChatClient chatClient) {
        this.langfuseClient = langfuseClient;
        this.chatClient     = chatClient;
    }

    // ══════════════════════════════════════════════════════════════════════
    // METHOD CHÍNH: Gọi LLM + Gửi Token Usage Thủ Công Lên Langfuse
    // ══════════════════════════════════════════════════════════════════════

    /**
     * Thực hiện một cuộc gọi LLM và gửi toàn bộ usage (token + latency) lên Langfuse.
     *
     * @param traceId   ID trace cha (để liên kết generation với trace)
     * @param modelName Tên model ("gemini-2.5-flash" hoặc "deepseek-chat")
     * @param prompt    Nội dung prompt đã binding
     * @param userId    ID khách hàng (để phân tích chi phí theo user)
     * @return Nội dung phản hồi từ LLM
     */
    public String callWithManualTracking(String traceId, String modelName,
                                          String prompt, String userId) {
        // ── BƯỚC 1: Ghi thời điểm bắt đầu ──────────────────────────────────
        Instant startTime = Instant.now();

        String responseContent = null;
        int inputTokens  = 0;
        int outputTokens = 0;

        try {
            // ── BƯỚC 2: Gọi LLM và bắt ChatResponse đầy đủ ─────────────────
            ChatResponse chatResponse = chatClient
                .prompt()
                .user(prompt)
                .call()
                .chatResponse();   // ← Lấy toàn bộ response, không chỉ .content()

            responseContent = chatResponse.getResult().getOutput().getContent();

            // ── BƯỚC 3: Đọc Token Usage từ metadata phản hồi ────────────────
            // ChatResponse.getMetadata().getUsage() chứa: promptTokens, generationTokens
            Usage usage = chatResponse.getMetadata().getUsage();

            if (usage != null) {
                inputTokens  = usage.getPromptTokens().intValue();
                outputTokens = usage.getGenerationTokens().intValue();
            } else {
                // Fallback: ước tính thủ công nếu model không trả về usage
                inputTokens  = estimateTokens(prompt);
                outputTokens = estimateTokens(responseContent);
                log.warn("[CostTracking] Model '{}' không trả về usage metadata – dùng ước tính", modelName);
            }

        } catch (Exception e) {
            log.error("[CostTracking] LLM call failed: {}", e.getMessage());
            responseContent = "";
        }

        // ── BƯỚC 4: Ghi Generation span thủ công lên Langfuse ────────────────
        Instant endTime = Instant.now();
        recordGeneration(traceId, modelName, userId, prompt, responseContent,
                         inputTokens, outputTokens, startTime, endTime);

        return responseContent;
    }

    // ══════════════════════════════════════════════════════════════════════
    // HELPER: Tạo Langfuse Generation Span Với Đầy Đủ Usage
    // ══════════════════════════════════════════════════════════════════════

    private void recordGeneration(String traceId, String modelName, String userId,
                                   String input, String output,
                                   int inputTokens, int outputTokens,
                                   Instant startTime, Instant endTime) {
        try {
            long latencyMs = endTime.toEpochMilli() - startTime.toEpochMilli();

            // ModelUsage: đối tượng chứa token count → Langfuse dùng để tính cost
            // dựa theo bảng giá đã cấu hình trong Settings → Models
            ModelUsage modelUsage = new ModelUsage()
                .input(inputTokens)            // Số token prompt (input)
                .output(outputTokens)          // Số token completion (output)
                .total(inputTokens + outputTokens);  // Tổng token

            // CreateGenerationRequest: span loại "generation" gắn vào trace cha
            CreateGenerationRequest generationRequest = new CreateGenerationRequest()
                .traceId(traceId)                    // Liên kết với trace cha
                .id(UUID.randomUUID().toString())    // ID duy nhất của generation này
                .name("llm-generation")
                .model(modelName)                    // Phải khớp với Match Pattern trong Settings
                .modelParameters(Map.of(
                    "temperature", 0.0,
                    "maxTokens",   1024
                ))
                .input(input)
                .output(output)
                .usage(modelUsage)                   // ← Gắn token usage thủ công
                .startTime(startTime)
                .endTime(endTime)
                .metadata(Map.of(
                    "latency_ms", latencyMs,
                    "userId",     userId,
                    "service",    "CostTrackingService"
                ));

            langfuseClient.generation(generationRequest);

            log.info("[CostTracking] Generation recorded | model={} | in={} out={} tokens | latency={}ms",
                modelName, inputTokens, outputTokens, latencyMs);

        } catch (Exception e) {
            log.error("[CostTracking] Failed to record generation: {}", e.getMessage());
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // DEMO: So Sánh Chi Phí Gemini-2.5-Flash vs DeepSeek-V3
    // ══════════════════════════════════════════════════════════════════════

    /**
     * Tạo trace cha và gọi 2 model để so sánh chi phí trực tiếp trên Langfuse Dashboard.
     *
     * Sau khi chạy, vào Langfuse → Traces → tìm trace "cost-comparison"
     * → Xem tab "Cost" để thấy sự chênh lệch giữa 2 model.
     */
    public void compareCostBetweenModels(String userId, String prompt) {
        // Tạo trace cha chung cho cả 2 lần gọi
        Trace parentTrace = langfuseClient.trace(new Trace()
            .name("cost-comparison")
            .userId(userId)
            .sessionId(UUID.randomUUID().toString())
            .tags(java.util.List.of("cost-analysis", "model-comparison"))
            .input(prompt)
        );

        String traceId = parentTrace.getId();

        log.info("[CostComparison] Starting comparison for traceId={}", traceId);

        // Gọi Gemini-2.5-Flash
        long t1 = System.currentTimeMillis();
        String geminiResult = callWithManualTracking(traceId, MODEL_GEMINI, prompt, userId);
        long geminiLatency = System.currentTimeMillis() - t1;

        // Gọi DeepSeek-V3
        long t2 = System.currentTimeMillis();
        String deepseekResult = callWithManualTracking(traceId, MODEL_DEEPSEEK, prompt, userId);
        long deepseekLatency = System.currentTimeMillis() - t2;

        log.info("[CostComparison] Gemini latency={}ms | DeepSeek latency={}ms",
            geminiLatency, deepseekLatency);

        // Ghi output tổng hợp vào trace cha
        parentTrace.output(String.format(
            "Gemini(%dms) vs DeepSeek(%dms) – See Langfuse Dashboard for cost breakdown",
            geminiLatency, deepseekLatency
        ));
    }

    /**
     * Ước tính số token theo quy tắc đơn giản: ~4 ký tự = 1 token (cl100k_base).
     * Dùng khi model không trả về usage metadata.
     */
    private int estimateTokens(String text) {
        if (text == null || text.isBlank()) return 0;
        return Math.max(1, text.length() / 4);
    }
}
