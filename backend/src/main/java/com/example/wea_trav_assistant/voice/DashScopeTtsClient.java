package com.example.wea_trav_assistant.voice;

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
import java.util.Map;

/**
 * DashScope CosyVoice TTS 适配。
 * 调用 DashScope 语音合成 API，返回 16k WAV 音频。
 */
@Component
@ConditionalOnProperty(name = "voice.provider", havingValue = "dashscope")
public class DashScopeTtsClient implements TtsClient {

    private static final Logger log = LoggerFactory.getLogger(DashScopeTtsClient.class);
    private static final String TTS_URL = "https://dashscope.aliyuncs.com/api/v1/services/audio/tts/speech";

    private final VoiceProperties props;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    public DashScopeTtsClient(VoiceProperties props) {
        this.props = props;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        this.objectMapper = new ObjectMapper();
    }

    @Override
    public byte[] synthesize(String text) {
        if (text == null || text.isBlank()) {
            throw new TtsException("待合成文本为空");
        }
        String apiKey = resolveApiKey();
        try {
            Map<String, Object> body = Map.of(
                    "model", "cosyvoice-v1",
                    "input", Map.of("text", text),
                    "parameters", Map.of("format", "wav", "sample_rate", 16000)
            );
            String json = objectMapper.writeValueAsString(body);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(TTS_URL))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(30))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();

            HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());

            if (response.statusCode() == 200) {
                byte[] audio = response.body();
                if (audio == null || audio.length == 0) {
                    throw new TtsException("DashScope TTS 返回空音频");
                }
                return audio;
            }

            String errorBody = response.body() != null ? new String(response.body()) : "";
            log.error("DashScope TTS failed: HTTP {} body={}", response.statusCode(), errorBody);
            throw new TtsException("DashScope TTS 返回错误 HTTP " + response.statusCode());
        } catch (TtsException e) {
            throw e;
        } catch (Exception e) {
            throw new TtsException("DashScope TTS 调用失败：" + e.getMessage(), e);
        }
    }

    private String resolveApiKey() {
        // 优先使用 voice.api-key 配置，其次从环境变量 DASHSCOPE_API_KEY 读取
        if (props.getApiKey() != null && !props.getApiKey().isBlank()) {
            return props.getApiKey();
        }
        String envKey = System.getenv("DASHSCOPE_API_KEY");
        if (envKey != null && !envKey.isBlank()) {
            return envKey;
        }
        throw new TtsException("未配置 DashScope API Key（请设置 voice.api-key 或环境变量 DASHSCOPE_API_KEY）");
    }
}