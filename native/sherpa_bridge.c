/* Narrow ABI bridge: model configs use the exact upstream C header. */
#include <stddef.h>
#include "c-api.h"

const SherpaOnnxOnlineRecognizer *subtitle_sherpa_recognizer(
        const char *encoder, const char *decoder, const char *joiner, const char *tokens) {
    SherpaOnnxOnlineRecognizerConfig c = {0};
    c.feat_config.sample_rate = 16000;
    c.feat_config.feature_dim = 80;
    c.model_config.transducer.encoder = encoder;
    c.model_config.transducer.decoder = decoder;
    c.model_config.transducer.joiner = joiner;
    c.model_config.tokens = tokens;
    c.model_config.provider = "cpu";
    c.model_config.num_threads = 2;
    c.decoding_method = "greedy_search";
    c.enable_endpoint = 1;
    c.rule1_min_trailing_silence = 2.4f;
    c.rule2_min_trailing_silence = 1.2f;
    c.rule3_min_utterance_length = 25.0f;
    return SherpaOnnxCreateOnlineRecognizer(&c);
}

const SherpaOnnxVoiceActivityDetector *subtitle_sherpa_vad(const char *model, float min_silence_seconds) {
    SherpaOnnxVadModelConfig c = {0};
    c.silero_vad.model = model;
    c.silero_vad.threshold = 0.50f;
    /* 句界档位由 Rust 的 BoundaryPolicy 决定并校验范围；无效输入回退 Alpha1 的 0.50 s。 */
    c.silero_vad.min_silence_duration = (min_silence_seconds >= 0.20f && min_silence_seconds <= 2.0f)
        ? min_silence_seconds : 0.5f;
    c.silero_vad.min_speech_duration = 0.25f;
    c.silero_vad.window_size = 512;
    c.silero_vad.max_speech_duration = 30.0f;
    c.sample_rate = 16000;
    c.num_threads = 1;
    c.provider = "cpu";
    return SherpaOnnxCreateVoiceActivityDetector(&c, 32.0f);
}

const char *subtitle_sherpa_result_text(const SherpaOnnxOnlineRecognizerResult *result) {
    return result ? result->text : NULL;
}
