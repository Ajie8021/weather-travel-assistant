package com.example.wea_trav_assistant.voice;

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
        List<byte[]> frames = chunkPcm(pcm, FRAME_BYTES);
        String taskId = UUID.randomUUID().toString();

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
        return text.trim();
    }

    private void handleMessage(WebSocket webSocket, String message, List<byte[]> frames, String taskId,
                               AtomicReference<String> resultText, AtomicReference<String> failure,
                               CountDownLatch done) throws Exception {
        JsonNode root = mapper.readTree(message);
        String event = root.path("header").path("event").asText("");
        JsonNode output = root.path("payload").path("output");

        switch (event) {
            case "task-started" -> {
                for (byte[] frame : frames) {
                    webSocket.sendBinary(ByteBuffer.wrap(frame), true);
                }
                webSocket.sendText(finishTaskJson(taskId), true);
            }
            case "result-generated", "task-finished" -> {
                String text = extractText(output);
                if (text != null && !text.isBlank()) {
                    resultText.set(text);
                }
                if ("task-finished".equals(event)) {
                    done.countDown();
                }
            }
            case "task-failed" -> {
                String code = root.path("payload").path("code").asText("");
                String msg = root.path("payload").path("message").asText("");
                failure.set("识别任务失败" + (code.isBlank() ? "" : "（" + code + "）")
                        + (msg.isBlank() ? "" : "：" + msg));
                done.countDown();
            }
            default -> {
                // 其它事件（如 task-started 的重复通知）忽略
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
                "parameters", Map.of("format", "pcm", "sample_rate", 16000),
                "input", Map.of());
        return mapper.writeValueAsString(Map.of("header", header, "payload", payload));
    }

    private String finishTaskJson(String taskId) throws Exception {
        return mapper.writeValueAsString(Map.of(
                "header", Map.of("action", "finish-task", "task_id", taskId, "streaming", "duplex"),
                "payload", Map.of()));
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
