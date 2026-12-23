/* Only adapt sherpa-onnx v1.13.8 structs; Rust owns all handles and audio. */
#include <stddef.h>
#include "c-api.h"

const SherpaOnnxOfflineRecognizer *subtitle_sherpa_final_recognizer(
        const char *model, const char *tokens) {
    SherpaOnnxOfflineRecognizerConfig c = {0};
    c.feat_config.sample_rate = 16000;
    c.feat_config.feature_dim = 80;
    c.model_config.sense_voice.model = model;
    c.model_config.sense_voice.language = "auto";
    c.model_config.sense_voice.use_itn = 1;
    c.model_config.tokens = tokens;
    c.model_config.provider = "cpu";
    c.model_config.num_threads = 2;
    c.decoding_method = "greedy_search";
    return SherpaOnnxCreateOfflineRecognizer(&c);
}

const char *subtitle_sherpa_final_text(const SherpaOnnxOfflineRecognizerResult *result) {
    return result ? result->text : NULL;
}
