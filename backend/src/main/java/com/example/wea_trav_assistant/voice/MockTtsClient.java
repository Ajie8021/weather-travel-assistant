package com.example.wea_trav_assistant.voice;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Mock TTS：生成一段有效的 16k/16bit/单声道 WAV 静音音频（PCM 全零采样），
 * 确保硬件能正确解码播放。仅用于无 Key 环境和单元测试。
 */
@Component
@ConditionalOnProperty(name = "voice.provider", havingValue = "mock", matchIfMissing = true)
public class MockTtsClient implements TtsClient {

    private static final int SAMPLE_RATE = 16000;
    private static final int DURATION_MS = 500;

    @Override
    public byte[] synthesize(String text) {
        if (text == null || text.isBlank()) {
            throw new TtsException("待合成文本为空");
        }
        int samples = SAMPLE_RATE * DURATION_MS / 1000;
        // 16bit PCM = 2 bytes per sample, 静音即全零
        byte[] pcm = new byte[samples * 2];
        return WavUtils.wrapPcmAsWav(pcm);
    }
}