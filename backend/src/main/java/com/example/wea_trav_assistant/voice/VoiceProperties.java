package com.example.wea_trav_assistant.voice;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 语音模块配置。
 * provider=mock 时使用本地桩，便于无 Key 环境跑通链路和测试；
 * provider=dashscope 时使用真实 ASR/TTS（需要 DashScope API Key）。
 */
@Component
@ConfigurationProperties(prefix = "voice")
public class VoiceProperties {

    /** mock | dashscope */
    private String provider = "mock";
    /** 百炼 DashScope 语音 Key（provider=dashscope 时必填），默认读取环境变量 DASHSCOPE_VOICE_API_KEY，与 LLM 的 DASHSCOPE_API_KEY 相互独立 */
    private String apiKey = "";
    /** DashScope 实时语音识别模型 */
    private String asrModel = "paraformer-realtime-v2";
    /** DashScope 语音合成模型（注意：音色需与模型配套，cosyvoice-v2 用 *_v2 音色） */
    private String ttsModel = "cosyvoice-v2";
    /** CosyVoice 音色 ID */
    private String ttsVoice = "longxiaochun_v2";
    /** 上传大小上限（字节），默认 5MB */
    private long maxAudioBytes = 5 * 1024 * 1024L;
    /** 是否强制校验 WAV 头，测试可关 */
    private boolean strictWavCheck = true;
    /** TTS 失败时是否仍返回文本成功 */
    private boolean ttsFailureTolerant = true;

    public String getProvider() { return provider; }
    public void setProvider(String provider) { this.provider = provider; }
    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    public String getAsrModel() { return asrModel; }
    public void setAsrModel(String asrModel) { this.asrModel = asrModel; }
    public String getTtsModel() { return ttsModel; }
    public void setTtsModel(String ttsModel) { this.ttsModel = ttsModel; }
    public String getTtsVoice() { return ttsVoice; }
    public void setTtsVoice(String ttsVoice) { this.ttsVoice = ttsVoice; }
    public long getMaxAudioBytes() { return maxAudioBytes; }
    public void setMaxAudioBytes(long maxAudioBytes) { this.maxAudioBytes = maxAudioBytes; }
    public boolean isStrictWavCheck() { return strictWavCheck; }
    public void setStrictWavCheck(boolean strictWavCheck) { this.strictWavCheck = strictWavCheck; }
    public boolean isTtsFailureTolerant() { return ttsFailureTolerant; }
    public void setTtsFailureTolerant(boolean ttsFailureTolerant) { this.ttsFailureTolerant = ttsFailureTolerant; }
}
