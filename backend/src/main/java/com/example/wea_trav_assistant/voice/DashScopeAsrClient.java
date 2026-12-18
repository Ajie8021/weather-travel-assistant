package com.example.wea_trav_assistant.voice;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * DashScope Paraformer 实时语音识别适配。
 *
 * 通过 WebSocket 调用 DashScope 的 paraformer-realtime-v2，把硬件上传的 WAV
 * 转为文本。真实 ASR 能识别用户说出的任意城市（如“明天杭州天气怎么样”），
 * 识别文本交给 {@link com.example.wea_trav_assistant.service.AgentService}，
 * 由其查询该城市的真实天气，从而支持“查询各地真实数据”，不再固定广州。
 */
@Component
@ConditionalOnProperty(name = "voice.provider", havingValue = "dashscope")
public class DashScopeAsrClient implements AsrClient {

    private static final Logger log = LoggerFactory.getLogger(DashScopeAsrClient.class);

    /** DashScope 实时语音识别 WebSocket 网关（通用旧域名，无需 WorkspaceId） */
    private static final String ASR_WS_URL = "wss://dashscope.aliyuncs.com/api-ws/v1/inference";
    /** 每帧约 100ms：16kHz × 2 字节 × 0.1s */
    private static final int FRAME_BYTES = 3200;

    private final VoiceProperties props;
    private final ObjectMapper mapper;

    public DashScopeAsrClient(VoiceProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    @Override
    public String transcribe(byte[] wav) {
        if (wav == null || wav.length == 0) {
            throw new AsrException("音频为空");
        }
        String apiKey = resolveApiKey();
        byte[] pcm = WavUtils.readPcm(wav);
        if (pcm.length == 0) {
            throw new AsrException("音频无有效 PCM 数据（WAV 的 data 块为空），请检查录音内容");
        }
        if (isSilent(pcm)) {
            log.warn("DashScope ASR 警告：音频疑似静音（峰值幅度极低），服务器可能返回 Empty audio / 无有效语音");
        }
        List<byte[]> frames = chunkPcm(pcm, FRAME_BYTES);
        String taskId = UUID.randomUUID().toString();
        log.info("DashScope ASR 开始：wav={} 字节, pcm={} 字节, 帧数={}", wav.length, pcm.length, frames.size());

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> resultText = new AtomicReference<>();
        AtomicReference<String> failure = new AtomicReference<>();

        WebSocket.Listener listener = new WebSocket.Listener() {
            private final StringBuilder buffer = new StringBuilder();

            @Override
            public void onOpen(WebSocket webSocket) {
                try {
                    webSocket.sendText(runTaskJson(taskId), true);
                } catch (Exception e) {
                    failure.compareAndSet(null, "发送 run-task 失败：" + e.getMessage());
                    done.countDown();
                    return;
                }
                webSocket.request(1);
            }

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                buffer.append(data);
                if (last) {
                    String message = buffer.toString();
                    buffer.setLength(0);
                    log.debug("DashScope ASR 收到消息：{}", message);
                    try {
                        handleMessage(webSocket, message, frames, taskId, resultText, failure, done);
                    } catch (Exception e) {
                        failure.compareAndSet(null, "处理识别结果失败：" + e.getMessage());
                        done.countDown();
                    }
                }
                webSocket.request(1);
                return null;
            }

            @Override
            public void onError(WebSocket webSocket, Throwable throwable) {
                failure.compareAndSet(null, throwable == null ? "连接错误" : throwable.getMessage());
                done.countDown();
            }

            @Override
            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                done.countDown();
                return null;
            }
        };

        WebSocket webSocket;
        try {
            webSocket = httpClient.newWebSocketBuilder()
                    .header("Authorization", "Bearer " + apiKey)
                    .connectTimeout(Duration.ofSeconds(10))
                    .buildAsync(URI.create(ASR_WS_URL), listener)
                    .get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AsrException("DashScope ASR 连接失败：" + rootMessage(e), e);
        }

        try {
            if (!done.await(60, TimeUnit.SECONDS)) {
                throw new AsrException("DashScope ASR 识别超时");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AsrException("DashScope ASR 被中断", e);
        } finally {
            try {
                webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
            } catch (Exception ignored) {
                // 连接可能已关闭，忽略
            }
        }

        if (failure.get() != null) {
            throw new AsrException("DashScope ASR 调用失败：" + failure.get());
        }
        String text = resultText.get();
        if (text == null || text.isBlank()) {
            throw new AsrException("DashScope ASR 未识别到文本");
        }
        log.info("DashScope ASR 识别完成：{}", text);
        return text.trim();
    }

    private void handleMessage(WebSocket webSocket, String message, List<byte[]> frames, String taskId,
                               AtomicReference<String> resultText, AtomicReference<String> failure,
                               CountDownLatch done) throws Exception {
        JsonNode root = mapper.readTree(message);
        JsonNode header = root.path("header");
        String event = header.path("event").asText("");
        JsonNode output = root.path("payload").path("output");

        switch (event) {
            case "task-started" -> {
                log.info("DashScope ASR 收到 task-started，开始发送 {} 帧音频", frames.size());
                // 在独立线程里按 ~100ms/帧 的节奏发送，模拟实时流：
                // 瞬间灌入整段音频会让实时识别引擎处理异常（表现为一直不返回结果）。
                Thread sender = new Thread(() -> {
                    try {
                        for (int i = 0; i < frames.size(); i++) {
                            webSocket.sendBinary(ByteBuffer.wrap(frames.get(i)), true);
                            if (i < frames.size() - 1) {
                                Thread.sleep(100);
                            }
                        }
                        webSocket.sendText(finishTaskJson(taskId), true);
                        log.info("DashScope ASR 已发送全部音频并发出 finish-task");
                    } catch (Exception e) {
                        failure.compareAndSet(null, "发送音频失败：" + e.getMessage());
                        done.countDown();
                    }
                });
                sender.setDaemon(true);
                sender.start();
            }
            case "result-generated", "task-finished" -> {
                String text = extractText(output);
                if (text != null && !text.isBlank()) {
                    resultText.set(text);
                    log.info("DashScope ASR 识别到文本：{}", text);
                }
                if ("task-finished".equals(event)) {
                    log.info("DashScope ASR 收到 task-finished");
                    done.countDown();
                }
            }
            case "task-failed" -> {
                // 官方协议：任务失败的错误码/原因在 header.error_code 与 header.error_message
                String code = textOrEmpty(header.path("error_code"));
                String msg = textOrEmpty(header.path("error_message"));
                if (msg.isBlank()) {
                    msg = textOrEmpty(header.path("message"));
                }
                if (msg.isBlank()) {
                    msg = textOrEmpty(root.path("payload").path("message"));
                }
                if (msg.isBlank() && code.isBlank()) {
                    msg = message;
                }
                log.warn("DashScope ASR task-failed: code={}, message={}, raw={}", code, msg, message);
                failure.set("识别任务失败" + (code.isBlank() ? "" : "（" + code + "）")
                        + (msg.isBlank() ? "" : "：" + msg));
                done.countDown();
            }
            default -> {
                // 其它事件（如中间结果、心跳等）忽略，但记录下来便于排查
                log.info("DashScope ASR 收到未处理事件：event={}", event);
            }
        }
    }

    private String extractText(JsonNode output) {
        String text = textOrNull(output.path("sentence").path("text"));
        return text != null ? text : textOrNull(output.path("text"));
    }

    private String runTaskJson(String taskId) throws Exception {
        Map<String, Object> header = Map.of(
                "action", "run-task",
                "task_id", taskId,
                "streaming", "duplex");
        Map<String, Object> payload = Map.of(
                "task_group", "audio",
                "task", "asr",
                "function", "recognition",
                "model", props.getAsrModel(),
                "parameters", Map.of(
                        "format", "pcm",
                        "sample_rate", 16000,
                        "language_hints", List.of("zh")),
                "input", Map.of());
        return mapper.writeValueAsString(Map.of("header", header, "payload", payload));
    }

    private String finishTaskJson(String taskId) throws Exception {
        // 官方协议：finish-task 的 payload 必须是 {"input": {}}，缺少 input 会导致服务端不结束任务而一直等待
        return mapper.writeValueAsString(Map.of(
                "header", Map.of("action", "finish-task", "task_id", taskId, "streaming", "duplex"),
                "payload", Map.of("input", Map.of())));
    }

    /** 粗略判断 PCM 是否静音：取前 2 秒样本，峰值低于 100/32768 视为静音。 */
    private boolean isSilent(byte[] pcm) {
        int max = 0;
        int limit = Math.min(pcm.length, 64000); // 前 2 秒
        for (int i = 0; i + 1 < limit; i += 2) {
            int sample = (pcm[i] & 0xFF) | ((pcm[i + 1] & 0xFF) << 8);
            if (sample > 32767) sample -= 65536; // 符号扩展
            int abs = Math.abs(sample);
            if (abs > max) max = abs;
        }
        return max < 100;
    }

    private List<byte[]> chunkPcm(byte[] pcm, int frameBytes) {
        List<byte[]> frames = new ArrayList<>();
        for (int i = 0; i < pcm.length; i += frameBytes) {
            int len = Math.min(frameBytes, pcm.length - i);
            byte[] frame = new byte[len];
            System.arraycopy(pcm, i, frame, 0, len);
            frames.add(frame);
        }
        return frames;
    }

    private String textOrNull(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        return node.asText();
    }

    private String textOrEmpty(JsonNode node) {
        String text = textOrNull(node);
        return text == null ? "" : text;
    }

    private String rootMessage(Exception e) {
        Throwable current = e;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }

    private String resolveApiKey() {
        if (props.getApiKey() != null && !props.getApiKey().isBlank()) {
            return props.getApiKey().trim();
        }
        String env = System.getenv("DASHSCOPE_VOICE_API_KEY");
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        throw new AsrException("未配置百炼语音 Key（请设置 voice.api-key 或环境变量 DASHSCOPE_VOICE_API_KEY，勿使用 LLM 的 DASHSCOPE_API_KEY）");
    }
}
