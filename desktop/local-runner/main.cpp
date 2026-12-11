#include "llama.h"

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <iostream>
#include <memory>
#include <string>
#include <thread>
#include <vector>

#ifdef _WIN32
#include <fcntl.h>
#include <io.h>
#endif

static int fail(const char * message) {
    std::fprintf(stderr, "MIMO_ERROR:%s\n", message);
    return 1;
}

static std::string read_message() {
    size_t bytes = 0;
    if (!(std::cin >> bytes) || bytes > 100000 || std::cin.get() != '\n') {
        throw std::runtime_error("input");
    }
    std::string value(bytes, '\0');
    if (!std::cin.read(value.data(), bytes)) {
        throw std::runtime_error("input");
    }
    return value;
}

int main() try {
#ifdef _WIN32
    _setmode(_fileno(stdin), _O_BINARY);
    _setmode(_fileno(stdout), _O_BINARY);
#endif
    int max_tokens = 0;
    size_t count = 0;
    if (!(std::cin >> max_tokens >> count) || max_tokens < 1 || max_tokens > 2048
        || count == 0 || count > 8 || std::cin.get() != '\n') {
        return fail("input");
    }
    std::vector<std::string> bodies;
    for (size_t i = 0; i < count; ++i) {
        bodies.push_back(read_message());
    }
    std::vector<llama_chat_message> chat;
    for (size_t i = 0; i < count; ++i) {
        const char * role = i == 0 ? "system" : (count - i) % 2 ? "user" : "assistant";
        chat.push_back({role, bodies[i].c_str()});
    }
    llama_backend_init();
    auto params = llama_model_default_params();
    params.n_gpu_layers = 0;
    params.check_tensors = true;
    std::unique_ptr<llama_model, decltype(&llama_model_free)> model(
        llama_model_load_from_file("model.gguf", params), llama_model_free);
    if (!model) {
        return fail("load");
    }
    const auto * tmpl = llama_model_chat_template(model.get(), nullptr);
    auto format = [&](const char * name, char * out, int32_t size) {
        return llama_chat_apply_template(name, chat.data(), chat.size(), true, out, size);
    };
    int32_t length = tmpl ? format(tmpl, nullptr, 0) : -1;
    if (length <= 0) {
        tmpl = "chatml";
        length = format(tmpl, nullptr, 0);
    }
    if (length <= 0 || length > 200000) {
        return fail("context");
    }
    std::vector<char> prompt(length + 1);
    if (format(tmpl, prompt.data(), prompt.size()) != length) {
        return fail("context");
    }
    const auto * vocab = llama_model_get_vocab(model.get());
    const int32_t input_count = -llama_tokenize(vocab, prompt.data(), length, nullptr, 0, true, true);
    const int32_t window = std::min(4096, llama_model_n_ctx_train(model.get()));
    if (input_count <= 0 || input_count >= window) {
        return fail("context");
    }
    std::vector<llama_token> tokens(input_count);
    if (llama_tokenize(vocab, prompt.data(), length, tokens.data(), tokens.size(), true, true) != input_count) {
        return fail("context");
    }
    auto config = llama_context_default_params();
    config.n_ctx = std::min(window, input_count + max_tokens);
    config.n_batch = input_count;
    config.n_threads = std::clamp(std::thread::hardware_concurrency(), 1u, 8u);
    config.n_threads_batch = config.n_threads;
    std::unique_ptr<llama_context, decltype(&llama_free)> context(llama_init_from_model(model.get(), config), llama_free);
    if (!context) {
        return fail("memory");
    }
    std::unique_ptr<llama_batch_ext, decltype(&llama_batch_ext_free)> batch(llama_batch_ext_init(context.get()), llama_batch_ext_free);
    for (int32_t i = 0; i < input_count; ++i) {
        const int32_t index = llama_batch_ext_add_token(batch.get(), 0, tokens[i]);
        llama_batch_ext_set_pos(batch.get(), index, &i);
    }
    llama_batch_ext_set_output_logits(batch.get(), input_count - 1, true);
    std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)> sampler(llama_sampler_init_greedy(), llama_sampler_free);
    const int32_t output_limit = std::min(max_tokens, window - input_count);
    for (int32_t pos = input_count; pos < input_count + output_limit; ++pos) {
        if (llama_process(context.get(), LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) {
            return fail("decode");
        }
        const auto token = llama_sampler_sample(sampler.get(), context.get(), -1);
        if (llama_vocab_is_eog(vocab, token)) {
            break;
        }
        char piece[256];
        const int32_t size = llama_token_to_piece(vocab, token, piece, sizeof(piece), 0, false);
        if (size < 0) {
            return fail("decode");
        }
        std::cout.write(piece, size).flush();
        llama_batch_ext_clear(batch.get());
        llama_batch_ext_add_token(batch.get(), 0, token);
        llama_batch_ext_set_pos(batch.get(), 0, &pos);
        llama_batch_ext_set_output_logits(batch.get(), 0, true);
    }
    return 0;
} catch (const std::bad_alloc &) {
    return fail("memory");
} catch (const std::exception &) {
    return fail("input");
}
