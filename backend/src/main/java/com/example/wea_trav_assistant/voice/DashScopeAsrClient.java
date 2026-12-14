package com.example.wea_trav_assistant.voice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;

/**
 * DashScope Paraformer ASR 适配。
 * 调用 DashScope 语音识别 API（同步，适合 < 60s 短音频），识别 WAV 并返回文本。
 */
@Component
@ConditionalOnProperty(name = "voice.provider", havingValue = "dashscope")
public class DashScopeAsrClient implements AsrClient {

    private static final Logger log = LoggerFactory.getLogger(DashScopeAsrClient.class);
    private static final String ASR_URL = "https://dashscope.aliyuncs.com/api/v1/services/audio/asr/recognition";

    private final VoiceProperties props;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    public DashScopeAsrClient(VoiceProperties props) {
        this.props = props;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        this.objectMapper = new ObjectMapper();
    }

    @Override
    public String transcribe(byte[] wav) {
        if (wav == null || wav.length == 0) {
            throw new AsrException("音频为空");
        }
        String apiKey = resolveApiKey();
        try {
            String audioBase64 = Base64.getEncoder().encodeToString(wav);

            Map<String, Object> body = Map.of(
                    "model", "paraformer-realtime-v2",
                    "input", Map.of("audio", audioBase64),
                    "parameters", Map.of("format", "wav", "sample_rate", 16000)
            );
            String json = objectMapper.writeValueAsString(body);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(ASR_URL))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(30))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 200) {
                JsonNode root = objectMapper.readTree(response.body());
                JsonNode sentence = root.path("output").path("sentence");
                if (sentence.isMissingNode()) {
                    throw new AsrException("DashScope ASR 返回格式异常：" + response.body());
                }
                String text = sentence.path("text").asText();
                if (text == null || text.isBlank()) {
                    throw new AsrException("DashScope ASR 未识别到文本");
                }
                return text;
            }

            log.error("DashScope ASR failed: HTTP {} body={}", response.statusCode(), response.body());
            throw new AsrException("DashScope ASR 返回错误 HTTP " + response.statusCode());
        } catch (AsrException e) {
            throw e;
        } catch (Exception e) {
            throw new AsrException("DashScope ASR 调用失败：" + e.getMessage(), e);
        }
    }

    private String resolveApiKey() {
        if (props.getApiKey() != null && !props.getApiKey().isBlank()) {
            return props.getApiKey();
        }
        String envKey = System.getenv("DASHSCOPE_API_KEY");
        if (envKey != null && !envKey.isBlank()) {
            return envKey;
        }
        throw new AsrException("未配置 DashScope API Key（请设置 voice.api-key 或环境变量 DASHSCOPE_API_KEY）");
    }
}