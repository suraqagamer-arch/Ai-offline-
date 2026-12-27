#include <jni.h>
#include <string>
#include <vector>
#include <mutex>
#include <algorithm>
#include <cstddef>
#include "llama.h"

namespace {
llama_model * model = nullptr;
llama_context * context = nullptr;
llama_sampler * sampler = nullptr;
std::mutex engine_mutex;
std::once_flag backend_init_flag;

void free_engine() {
    if (sampler != nullptr) {
        llama_sampler_free(sampler);
        sampler = nullptr;
    }
    if (context != nullptr) {
        llama_free(context);
        context = nullptr;
    }
    if (model != nullptr) {
        llama_model_free(model);
        model = nullptr;
    }
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_offlinechat_LlamaNative_nativeLoadModel(
    JNIEnv * env, jobject, jstring path_value, jint context_length, jint threads) {
    std::lock_guard<std::mutex> lock(engine_mutex);
    free_engine();
    std::call_once(backend_init_flag, llama_backend_init);
    const char * path_chars = env->GetStringUTFChars(path_value, nullptr);
    if (path_chars == nullptr) return JNI_FALSE;
    const std::string path(path_chars);
    env->ReleaseStringUTFChars(path_value, path_chars);

    llama_model_params model_params = llama_model_default_params();
    model_params.n_gpu_layers = 0;
    model = llama_model_load_from_file(path.c_str(), model_params);
    if (model == nullptr) return JNI_FALSE;

    llama_context_params context_params = llama_context_default_params();
    context_params.n_ctx = static_cast<uint32_t>(context_length);
    context_params.n_threads = static_cast<uint32_t>(threads);
    context_params.n_threads_batch = static_cast<uint32_t>(threads);
    context_params.offload_kqv = false;
    context_params.op_offload = false;
    context = llama_init_from_model(model, context_params);
    if (context == nullptr) {
        free_engine();
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_offlinechat_LlamaNative_nativeGenerate(
    JNIEnv * env, jobject, jstring prompt_value, jint max_tokens, jint top_k,
    jfloat top_p, jfloat temperature, jfloat repeat_penalty, jobject callback) {
    std::lock_guard<std::mutex> lock(engine_mutex);
    if (model == nullptr || context == nullptr) return JNI_FALSE;

    const char * prompt_chars = env->GetStringUTFChars(prompt_value, nullptr);
    if (prompt_chars == nullptr) return JNI_FALSE;
    const std::string prompt(prompt_chars);
    env->ReleaseStringUTFChars(prompt_value, prompt_chars);

    llama_memory_clear(llama_get_memory(context), true);
    const llama_vocab * vocab = llama_model_get_vocab(model);
    const int32_t required = -llama_tokenize(
        vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()), nullptr, 0, true, false);
    if (required <= 0) return JNI_FALSE;
    std::vector<llama_token> tokens(static_cast<size_t>(required));
    const int32_t token_count = llama_tokenize(
        vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
        tokens.data(), required, true, false);
    if (token_count <= 0) return JNI_FALSE;
    tokens.resize(static_cast<size_t>(token_count));
    const size_t context_capacity = llama_n_ctx(context);
    if (tokens.size() >= context_capacity) {
        const size_t keep = context_capacity > 256 ? context_capacity - 256 : context_capacity - 1;
        tokens.erase(tokens.begin(), tokens.end() - static_cast<ptrdiff_t>(keep));
    }

    llama_batch batch = llama_batch_init(static_cast<int32_t>(tokens.size()), 0, 1);
    for (size_t i = 0; i < tokens.size(); ++i) {
        batch.token[i] = tokens[i];
        batch.pos[i] = static_cast<llama_pos>(i);
        batch.n_seq_id[i] = 1;
        batch.seq_id[i][0] = 0;
        batch.logits[i] = i == tokens.size() - 1;
    }
    batch.n_tokens = static_cast<int32_t>(tokens.size());
    if (llama_decode(context, batch) != 0) {
        llama_batch_free(batch);
        return JNI_FALSE;
    }

    sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(
        sampler, llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, repeat_penalty, 0.0f, 0.0f));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_k(top_k));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_p(top_p, 1));
    llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature));
    llama_sampler_chain_add(sampler, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    jclass callback_class = env->GetObjectClass(callback);
    jmethodID invoke = env->GetMethodID(
        callback_class, "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;");
    std::vector<char> piece(256);
    const int generation_limit = std::min(max_tokens, static_cast<int>(context_capacity - tokens.size()));
    bool generation_succeeded = true;
    for (int i = 0; i < generation_limit; ++i) {
        const llama_token token = llama_sampler_sample(sampler, context, -1);
        if (llama_vocab_is_eog(vocab, token)) break;
        const int piece_size = llama_token_to_piece(
            vocab, token, piece.data(), static_cast<int32_t>(piece.size()), 0, true);
        if (piece_size > 0) {
            jstring text = env->NewStringUTF(std::string(piece.data(), piece_size).c_str());
            jobject ignored = env->CallObjectMethod(callback, invoke, text);
            env->DeleteLocalRef(text);
            if (ignored != nullptr) env->DeleteLocalRef(ignored);
        }
        batch.token[0] = token;
        batch.pos[0] = static_cast<llama_pos>(tokens.size() + i);
        batch.n_seq_id[0] = 1;
        batch.seq_id[0][0] = 0;
        batch.logits[0] = true;
        batch.n_tokens = 1;
        if (llama_decode(context, batch) != 0) {
            generation_succeeded = false;
            break;
        }
    }
    llama_batch_free(batch);
    llama_sampler_free(sampler);
    sampler = nullptr;
    return generation_succeeded ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_offlinechat_LlamaNative_nativeUnloadModel(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(engine_mutex);
    free_engine();
}

extern "C" JNIEXPORT void JNICALL
Java_com_offlinechat_LlamaNative_nativeFreeResources(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(engine_mutex);
    free_engine();
    llama_backend_free();
}
