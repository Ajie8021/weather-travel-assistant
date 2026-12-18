package com.example.wea_trav_assistant.voice;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;

/**
 * DashScope CosyVoice 语音合成适配。
 *
 * 调用 DashScope 非实时语音合成接口，返回 WAV 字节。与真实 ASR 配合，
 * 让硬件语音助手既能听懂任意城市、又能把回答合成语音播报。
 */
@Component
@ConditionalOnProperty(name = "voice.provider", havingValue = "dashscope")
public class DashScopeTtsClient implements TtsClient {

    /** DashScope CosyVoice 非实时合成接口（通用旧域名，无需 WorkspaceId） */
    private static final String TTS_URL = "https://dashscope.aliyuncs.com/api/v1/services/audio/tts/SpeechSynthesizer";

    private final VoiceProperties props;
    private final ObjectMapper mapper;

    public DashScopeTtsClient(VoiceProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    @Override
    public byte[] synthesize(String text) {
        if (text == null || text.isBlank()) {
            throw new TtsException("待合成文本为空");
        }
        String apiKey = resolveApiKey();
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        try {
            Map<String, Object> body = Map.of(
                    "model", props.getTtsModel(),
                    "input", Map.of(
                            "text", text,
                            "voice", props.getTtsVoice(),
                            "format", "wav",
                            "sample_rate", 16000));
            String json = mapper.writeValueAsString(body);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(TTS_URL))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                throw new TtsException("DashScope TTS 返回 HTTP " + response.statusCode()
                        + "：" + truncate(response.body()));
            }

            JsonNode root = mapper.readTree(response.body());
            JsonNode audio = root.path("output").path("audio");

            // 1) 直接返回 Base64（部分配置或流式聚合场景）
            String data = textOrEmpty(audio.path("data")).replaceAll("\\s", "");
            if (!data.isEmpty()) {
                byte[] wav = Base64.getDecoder().decode(data);
                if (wav.length == 0) {
                    throw new TtsException("DashScope TTS 返回空音频");
                }
                return wav;
            }

            // 2) 非流式：返回下载地址，需再 GET 一次
            String url = textOrEmpty(audio.path("url"));
            if (!url.isBlank()) {
                return download(httpClient, url);
            }

            throw new TtsException("DashScope TTS 响应缺少音频数据");
        } catch (TtsException e) {
            throw e;
        } catch (Exception e) {
            throw new TtsException("DashScope TTS 调用失败：" + e.getMessage(), e);
        }
    }

    private byte[] download(HttpClient httpClient, String url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .GET()
                .build();
        HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) {
            throw new TtsException("下载 TTS 音频失败 HTTP " + response.statusCode());
        }
        byte[] wav = response.body();
        if (wav == null || wav.length == 0) {
            throw new TtsException("DashScope TTS 返回空音频");
        }
        return wav;
    }

    private String textOrEmpty(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        return node.asText();
    }

    private String truncate(String body) {
        if (body == null) {
            return "";
        }
        return body.length() > 300 ? body.substring(0, 300) : body;
    }

    private String resolveApiKey() {
        if (props.getApiKey() != null && !props.getApiKey().isBlank()) {
            return props.getApiKey().trim();
        }
        String env = System.getenv("DASHSCOPE_VOICE_API_KEY");
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        throw new TtsException("未配置百炼语音 Key（请设置 voice.api-key 或环境变量 DASHSCOPE_VOICE_API_KEY，勿使用 LLM 的 DASHSCOPE_API_KEY）");
    }
}
