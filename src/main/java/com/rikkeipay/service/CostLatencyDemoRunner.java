package com.rikkeipay.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Demo chạy thử CostTrackingService và RagLatencyService.
 * Kết quả xuất hiện trực tiếp trên Langfuse Dashboard.
 *
 * SAU KHI CHẠY:
 *   1. Vào Langfuse → Traces → tìm trace "cost-comparison"
 *      → Tab "Cost" thấy Gemini vs DeepSeek khác nhau bao nhiêu $
 *
 *   2. Vào Langfuse → Traces → tìm trace "rag-transfer-query"
 *      → Tab "Timeline" thấy bar chart:
 *        [embed 50ms][vector-search 350ms] | [llm-generation Xms]
 *        → Bottleneck field trong metadata: "RETRIEVAL" hoặc "GENERATION"
 */
@Component
public class CostLatencyDemoRunner implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(CostLatencyDemoRunner.class);

    private final CostTrackingService costTrackingService;
    private final RagLatencyService   ragLatencyService;

    public CostLatencyDemoRunner(CostTrackingService costTrackingService,
                                  RagLatencyService ragLatencyService) {
        this.costTrackingService = costTrackingService;
        this.ragLatencyService   = ragLatencyService;
    }

    @Override
    public void run(String... args) {
        String userId    = "user-demo-001";
        String sessionId = UUID.randomUUID().toString();

        log.info("══════════════════════════════════════════════");
        log.info("  DEMO: Cost Tracking & Latency Analysis");
        log.info("══════════════════════════════════════════════");

        // ── Demo 1: So sánh chi phí 2 model ──────────────────────────────────
        log.info("\n[DEMO-1] So sánh chi phí Gemini-2.5-Flash vs DeepSeek-V3");
        costTrackingService.compareCostBetweenModels(
            userId,
            "Phí chuyển khoản liên ngân hàng tại RikkeiPay là bao nhiêu?"
        );

        // ── Demo 2: RAG pipeline với latency tracking ─────────────────────────
        log.info("\n[DEMO-2] RAG Query với Latency Tracking");
        String answer = ragLatencyService.ragQuery(
            userId, sessionId,
            "Hạn mức chuyển khoản tối đa trong ngày là bao nhiêu?"
        );
        log.info("[DEMO-2] Answer: {}", answer);

        log.info("\n✅ Demo hoàn tất! Kiểm tra Langfuse Dashboard để xem:");
        log.info("   → Cost comparison: Traces → filter tag=cost-analysis");
        log.info("   → RAG latency:     Traces → filter tag=latency-analysis");
        log.info("══════════════════════════════════════════════");
    }
}
