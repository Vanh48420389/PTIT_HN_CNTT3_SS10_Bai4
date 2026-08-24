# Bài 4: Giám Sát Chi Phí & Phân Tích Latency

> **Hệ thống:** RikkeiPay Assistant – LLMOps Cost & Latency Monitoring  
> **Vai trò:** AI Integration Engineer @ Rikkei Group

---

## 1. Cơ Chế Token & Cost Tracking Trong Langfuse

### 1.1 Langfuse Tự Động Đếm Token Như Thế Nào?

Khi Spring AI tích hợp với Langfuse qua OpenTelemetry/SDK, mỗi cuộc gọi LLM tạo ra một **Generation span** chứa metadata phản hồi từ model:

```
LLM API Response
      │
      ├── usage.prompt_tokens      → Langfuse: input_tokens
      ├── usage.completion_tokens  → Langfuse: output_tokens
      └── usage.total_tokens       → Langfuse: total_tokens
```

**Luồng tự động (với model hỗ trợ):**
```
Spring AI ChatClient.call()
        │
        ▼
LLM trả về ChatResponse + Usage metadata
        │
        ▼
Langfuse SDK/OTEL Exporter bắt sự kiện
        │
        ▼
Ghi vào Generation: {inputTokens, outputTokens, model, duration}
        │
        ▼
Langfuse tính cost = inputTokens × priceIn + outputTokens × priceOut
```

---

### 1.2 Thiết Lập Bảng Giá Custom (Model Price List)

Với các model không có sẵn trong danh sách Langfuse (DeepSeek, Gemini tùy chỉnh,...),
phải cấu hình thủ công trên **Langfuse Dashboard**:

**Đường dẫn:** `Settings → Models → + Add Model`

| Trường | Ví dụ Gemini-2.5-Flash | Ví dụ DeepSeek-V3 |
|---|---|---|
| **Model Name** | `gemini-2.5-flash` | `deepseek-chat` |
| **Match Pattern** | `gemini-2.5-flash*` | `deepseek*` |
| **Input Price** | `0.000000075` ($/token) | `0.00000014` ($/token) |
| **Output Price** | `0.0000003` ($/token) | `0.00000028` ($/token) |
| **Tokenizer** | `cl100k_base` | `cl100k_base` |
| **Unit** | `TOKENS` | `TOKENS` |

> **Lưu ý:** Giá theo USD/token. Ví dụ `0.075$/1M input tokens` → `0.000000075$/token`

**So sánh chi phí thực tế (ước tính 1M tokens):**

| Model | Input Price/1M | Output Price/1M | Ghi chú |
|---|---|---|---|
| `gemini-2.5-flash` | $0.075 | $0.30 | Nhanh, rẻ, đa năng |
| `deepseek-v3` | $0.14 | $0.28 | Mạnh về code/reasoning |
| `gpt-4o` | $2.50 | $10.00 | Đắt nhất nhóm |

→ Với khối lượng hàng ngàn lượt/ngày của RikkeiPay: **Gemini-2.5-Flash tiết kiệm hơn ~2x so với DeepSeek-V3**

---

## 2. Phân Tích Biểu Đồ Latency – Xác Định Bottleneck RAG

### 2.1 Cấu Trúc Span Trong Một Cuộc Gọi RAG

Langfuse hiển thị mỗi trace theo dạng **timeline span lồng nhau**:

```
TRACE: rag-transfer-query                          [Tổng: 2800ms]
│
├── SPAN: retrieval                                [400ms]  ← Vector DB query
│   ├── embed-query          50ms   (OpenAI embed)
│   └── vector-search       350ms   (Weaviate/Pinecone)
│
└── SPAN: generation                              [2400ms]  ← LLM sinh văn bản
    ├── prompt-compile        5ms
    └── llm-call           2395ms   (gpt-4o / gemini)
```

### 2.2 Đọc Biểu Đồ Latency Trên Langfuse UI

**Truy cập:** `Traces → [chọn trace] → Timeline view`

```
Timeline Bar (trực quan):

|---[embed 50ms]---[vector-search 350ms]---|---[llm-call 2395ms]---------------------------|
0ms                                      400ms                                           2800ms
    ^                                         ^
    RETRIEVAL zone                            GENERATION zone (chiếm 85% tổng thời gian)
```

**Quy tắc xác định bottleneck:**

| Kịch bản | Triệu chứng | Nguyên nhân | Giải pháp |
|---|---|---|---|
| **Bottleneck ở Retrieval** | `vector-search` > 500ms, LLM < 1s | Index chưa tối ưu, DB quá tải | Tối ưu index, tăng replicas |
| **Bottleneck ở Generation** | LLM > 2s, Retrieval < 200ms | Model lớn, output dài | Dùng Flash model, giảm max_tokens |
| **Cả hai đều chậm** | Tổng > 4s | Thiếu cache, network lag | Thêm semantic cache, gần region |
| **Latency tăng dần** | P99 tăng theo thời gian | Memory leak, connection pool | Restart pod, review code |

### 2.3 Metrics Cần Theo Dõi Trên Dashboard

| Metric | Ngưỡng lý tưởng | Cảnh báo khi |
|---|---|---|
| **P50 Latency** (trung vị) | < 1.5s | > 2s |
| **P95 Latency** | < 3s | > 5s |
| **P99 Latency** | < 5s | > 8s |
| **Retrieval / Total ratio** | < 20% | > 40% |
| **Error rate** | < 0.5% | > 2% |

---

## 3. Mã Nguồn Java – Gửi Token Usage Thủ Công

*(Xem chi tiết trong các file .java)*

```
CostTrackingService
    ├── callWithManualTracking()   ← Gọi LLM + ghi token thủ công
    ├── buildUsage()               ← Tạo Usage object từ ChatResponse
    └── createGeneration()         ← Tạo Langfuse Generation span đầy đủ

RagLatencyService
    ├── ragQuery()                 ← RAG pipeline với span lồng nhau
    ├── retrievalSpan()            ← Span đo thời gian Retrieval
    └── generationSpan()           ← Span đo thời gian Generation
```

---

## 4. Tóm Tắt So Sánh Gemini-2.5-Flash vs DeepSeek-V3

| Tiêu chí | Gemini-2.5-Flash | DeepSeek-V3 |
|---|---|---|
| **Chi phí input** | $0.075/1M | $0.14/1M (~1.9x đắt hơn) |
| **Chi phí output** | $0.30/1M | $0.28/1M (~tương đương) |
| **Latency** | ~800ms | ~1200ms |
| **Tự động count token** | Có (Google SDK) | Cần thủ công |
| **Phù hợp RikkeiPay** | ✅ Giao dịch nhanh | Phân tích phức tạp |

> **Kết luận:** Với volume lớn của RikkeiPay, dùng **Gemini-2.5-Flash** cho các tác vụ
> giao dịch thông thường giúp tiết kiệm ~$1,300/tháng so với DeepSeek-V3 tại 100M token/tháng.

---

*Lession 10 – Bài 4 | RikkeiPay Cost & Latency Monitoring | IT-213*
