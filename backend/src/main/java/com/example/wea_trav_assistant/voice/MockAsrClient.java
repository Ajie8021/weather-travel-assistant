package com.example.wea_trav_assistant.voice;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Mock ASR：从 WAV 文件名/请求头无法拿到文本，这里返回固定文本做确定性桩。
 * 仅用于无 Key 环境和单元测试，不用于生产。
 *
 * 注意：桩文本不再固定为某个城市。生产环境请使用 voice.provider=dashscope，
 * 真实 ASR 才能识别用户说出的任意城市并查询对应天气。
 */
@Component
@ConditionalOnProperty(name = "voice.provider", havingValue = "mock", matchIfMissing = true)
public class MockAsrClient implements AsrClient {

    @Override
    public String transcribe(byte[] wav) {
        if (wav == null || wav.length == 0) {
            throw new AsrException("音频为空");
        }
        // 确定性桩：便于测试断言，不依赖真实识别，也不锁定某个城市
        return "今天天气怎么样";
    }
}
