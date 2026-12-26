#include "llama.h"
#include <cstdint>
#include <memory>
#include <mutex>

// Only adapt llama.cpp's ABI here. Rust decides prompts, batching, cancellation and routing.
namespace {
struct Engine {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    llama_sampler *sampler = nullptr;
    const llama_vocab *vocab = nullptr;
    ~Engine() {
        if (sampler) llama_sampler_free(sampler);
        if (ctx) llama_free(ctx);
        if (model) llama_model_free(model);
    }
};
std::once_flag initialized;
void discard_log(enum ggml_log_level, const char *, void *) {}
}

extern "C" void *plamo_open(const char *path) noexcept {
    try {
        std::call_once(initialized, [] { llama_log_set(discard_log, nullptr); llama_backend_init(); });
        auto e = std::make_unique<Engine>();
        auto model_params = llama_model_default_params();
        model_params.n_gpu_layers = 0;
        e->model = llama_model_load_from_file(path, model_params);
        if (!e->model) return nullptr;
        e->vocab = llama_model_get_vocab(e->model);
        auto p = llama_context_default_params();
        p.n_ctx = 512;
        p.n_batch = 256;
        p.n_ubatch = 128;
        p.n_threads = 2;
        p.n_threads_batch = 2;
        p.no_perf = true;
        e->ctx = llama_init_from_model(e->model, p);
        e->sampler = llama_sampler_init_greedy();
        if (!e->ctx || !e->vocab || !e->sampler) return nullptr;
        return e.release();
    } catch (...) { return nullptr; }
}

extern "C" void plamo_close(void *ptr) noexcept { delete static_cast<Engine *>(ptr); }

// 真实模板化 prompt 的 token 数（含指令/语言标记）；Rust 在调用 plamo_begin 之前据此分块。
// 返回 >=0 为计数；负值（取绝对值）为所需容量大于本地缓冲区时的 token 总数；-1 表示失败。
extern "C" int32_t plamo_prompt_tokens(void *ptr, const char *prompt, int32_t size) noexcept {
    try {
        auto &e = *static_cast<Engine *>(ptr);
        if (!e.vocab || !prompt || size <= 0) return -1;
        llama_token tokens[512];
        const int32_t count = llama_tokenize(e.vocab, prompt, size, tokens, 512, true, true);
        if (count < 0) return -count;
        return count;
    } catch (...) { return -1; }
}

extern "C" bool plamo_begin(void *ptr, const char *prompt, int32_t size) noexcept {
    try {
        auto &e = *static_cast<Engine *>(ptr);
        llama_token tokens[256];
        const int32_t count = llama_tokenize(e.vocab, prompt, size, tokens, 256, true, true);
        if (count <= 0 || count > 256) return false;
        llama_memory_clear(llama_get_memory(e.ctx), true);
        llama_sampler_reset(e.sampler);
        return llama_decode(e.ctx, llama_batch_get_one(tokens, count)) == 0;
    } catch (...) { return false; }
}

extern "C" int32_t plamo_next(void *ptr, char *piece, int32_t capacity) noexcept {
    try {
        auto &e = *static_cast<Engine *>(ptr);
        auto token = llama_sampler_sample(e.sampler, e.ctx, -1);
        if (token < 0) return -1;
        if (llama_vocab_is_eog(e.vocab, token)) return 0;
        const int32_t n = llama_token_to_piece(e.vocab, token, piece, capacity, 0, true);
        if (n <= 0 || n > capacity) return -1;
        if (llama_decode(e.ctx, llama_batch_get_one(&token, 1)) != 0) return -1;
        return n;
    } catch (...) { return -1; }
}
