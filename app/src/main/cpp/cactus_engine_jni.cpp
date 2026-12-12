#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "cactus/cactus.h"
#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"

#define LOG_TAG "CactusEngineJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr uint32_t MAGIC_LLM = 0x4C4C4D34u;
constexpr uint32_t MAGIC_MIRAGE = 0x4D495241u;
constexpr int kMaxMirageImageEdge = 1536;
constexpr size_t kMirageOutputCapacity = 1024 * 1024;

std::once_flag g_llama_init_once;
std::mutex g_mirage_mutex;

struct EngineHandle {
    uint32_t magic;
    explicit EngineHandle(uint32_t m) : magic(m) {}
    virtual ~EngineHandle() = default;
};

struct LlmHandle : EngineHandle {
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    mtmd_context* mtmd = nullptr;
    int n_ctx = 2048;
    std::atomic<bool> cancel_requested{false};

    LlmHandle() : EngineHandle(MAGIC_LLM) {}

    ~LlmHandle() override {
        if (mtmd) {
            mtmd_free(mtmd);
            mtmd = nullptr;
        }
        if (ctx) {
            llama_free(ctx);
            ctx = nullptr;
        }
        if (model) {
            llama_model_free(model);
            model = nullptr;
        }
    }
};

struct MirageHandle : EngineHandle {
    int fd = -1;
    void* mapped_ptr = MAP_FAILED;
    size_t mapped_size = 0;
    std::vector<uint8_t> heap_weights;

    MirageHandle() : EngineHandle(MAGIC_MIRAGE) {}

    ~MirageHandle() override {
        if (mapped_ptr != MAP_FAILED && mapped_size > 0) {
            munmap(mapped_ptr, mapped_size);
            mapped_ptr = MAP_FAILED;
            mapped_size = 0;
        }
        if (fd >= 0) {
            close(fd);
            fd = -1;
        }
        heap_weights.clear();
    }
};

std::string jstring_to_std(JNIEnv* env, jstring value) {
    if (!value) return "";
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return "";
    std::string out(chars);
    env->ReleaseStringUTFChars(value, chars);
    return out;
}

bool decode_image_to_rgb(
    JNIEnv* env,
    const std::string& image_path,
    std::vector<uint8_t>& out_rgb,
    int& out_width,
    int& out_height
) {
    jclass bitmap_factory_cls = env->FindClass("android/graphics/BitmapFactory");
    jclass bitmap_cls = env->FindClass("android/graphics/Bitmap");
    jclass config_cls = env->FindClass("android/graphics/Bitmap$Config");
    if (!bitmap_factory_cls || !bitmap_cls || !config_cls) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }

    jmethodID decode_file_mid = env->GetStaticMethodID(
        bitmap_factory_cls,
        "decodeFile",
        "(Ljava/lang/String;)Landroid/graphics/Bitmap;"
    );
    jmethodID get_width_mid = env->GetMethodID(bitmap_cls, "getWidth", "()I");
    jmethodID get_height_mid = env->GetMethodID(bitmap_cls, "getHeight", "()I");
    jmethodID copy_mid = env->GetMethodID(
        bitmap_cls,
        "copy",
        "(Landroid/graphics/Bitmap$Config;Z)Landroid/graphics/Bitmap;"
    );
    jmethodID create_scaled_mid = env->GetStaticMethodID(
        bitmap_cls,
        "createScaledBitmap",
        "(Landroid/graphics/Bitmap;IIZ)Landroid/graphics/Bitmap;"
    );
    jmethodID recycle_mid = env->GetMethodID(bitmap_cls, "recycle", "()V");
    jfieldID argb8888_fid = env->GetStaticFieldID(
        config_cls,
        "ARGB_8888",
        "Landroid/graphics/Bitmap$Config;"
    );

    if (!decode_file_mid || !get_width_mid || !get_height_mid || !copy_mid ||
        !create_scaled_mid || !recycle_mid || !argb8888_fid) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(bitmap_factory_cls);
        env->DeleteLocalRef(bitmap_cls);
        env->DeleteLocalRef(config_cls);
        return false;
    }

    jstring jpath = env->NewStringUTF(image_path.c_str());
    jobject decoded_bmp = env->CallStaticObjectMethod(bitmap_factory_cls, decode_file_mid, jpath);
    env->DeleteLocalRef(jpath);
    if (env->ExceptionCheck() || !decoded_bmp) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(bitmap_factory_cls);
        env->DeleteLocalRef(bitmap_cls);
        env->DeleteLocalRef(config_cls);
        return false;
    }

    jobject working_bmp = decoded_bmp;
    int width = env->CallIntMethod(working_bmp, get_width_mid);
    int height = env->CallIntMethod(working_bmp, get_height_mid);

    if (width <= 0 || height <= 0) {
        env->CallVoidMethod(working_bmp, recycle_mid);
        env->DeleteLocalRef(working_bmp);
        env->DeleteLocalRef(bitmap_factory_cls);
        env->DeleteLocalRef(bitmap_cls);
        env->DeleteLocalRef(config_cls);
        return false;
    }

    int max_dim = std::max(width, height);
    if (max_dim > kMaxMirageImageEdge) {
        float scale = static_cast<float>(kMaxMirageImageEdge) / static_cast<float>(max_dim);
        int target_w = std::max(1, static_cast<int>(width * scale));
        int target_h = std::max(1, static_cast<int>(height * scale));
        jobject scaled = env->CallStaticObjectMethod(
            bitmap_cls,
            create_scaled_mid,
            working_bmp,
            target_w,
            target_h,
            JNI_TRUE
        );
        if (!env->ExceptionCheck() && scaled) {
            if (scaled != working_bmp) {
                env->CallVoidMethod(working_bmp, recycle_mid);
                env->DeleteLocalRef(working_bmp);
                working_bmp = scaled;
            }
        } else if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
    }

    jobject argb_cfg = env->GetStaticObjectField(config_cls, argb8888_fid);
    jobject argb_bmp = env->CallObjectMethod(working_bmp, copy_mid, argb_cfg, JNI_FALSE);
    env->DeleteLocalRef(argb_cfg);

    if (env->ExceptionCheck() || !argb_bmp) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->CallVoidMethod(working_bmp, recycle_mid);
        env->DeleteLocalRef(working_bmp);
        env->DeleteLocalRef(bitmap_factory_cls);
        env->DeleteLocalRef(bitmap_cls);
        env->DeleteLocalRef(config_cls);
        return false;
    }

    if (argb_bmp != working_bmp) {
        env->CallVoidMethod(working_bmp, recycle_mid);
        env->DeleteLocalRef(working_bmp);
    }

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, argb_bmp, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        env->CallVoidMethod(argb_bmp, recycle_mid);
        env->DeleteLocalRef(argb_bmp);
        env->DeleteLocalRef(bitmap_factory_cls);
        env->DeleteLocalRef(bitmap_cls);
        env->DeleteLocalRef(config_cls);
        return false;
    }

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, argb_bmp, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        env->CallVoidMethod(argb_bmp, recycle_mid);
        env->DeleteLocalRef(argb_bmp);
        env->DeleteLocalRef(bitmap_factory_cls);
        env->DeleteLocalRef(bitmap_cls);
        env->DeleteLocalRef(config_cls);
        return false;
    }

    out_width = static_cast<int>(info.width);
    out_height = static_cast<int>(info.height);
    out_rgb.resize(static_cast<size_t>(out_width) * static_cast<size_t>(out_height) * 3u);

    const auto* base = static_cast<const uint8_t*>(pixels);
    for (int y = 0; y < out_height; ++y) {
        const uint8_t* row = base + static_cast<size_t>(y) * info.stride;
        uint8_t* dst = out_rgb.data() + static_cast<size_t>(y) * static_cast<size_t>(out_width) * 3u;
        for (int x = 0; x < out_width; ++x) {
            dst[x * 3 + 0] = row[x * 4 + 0];
            dst[x * 3 + 1] = row[x * 4 + 1];
            dst[x * 3 + 2] = row[x * 4 + 2];
        }
    }

    AndroidBitmap_unlockPixels(env, argb_bmp);
    env->CallVoidMethod(argb_bmp, recycle_mid);
    env->DeleteLocalRef(argb_bmp);
    env->DeleteLocalRef(bitmap_factory_cls);
    env->DeleteLocalRef(bitmap_cls);
    env->DeleteLocalRef(config_cls);
    return true;
}

bool emit_token(JNIEnv* env, jobject callback, jmethodID on_token_mid, const std::string& piece) {
    if (!callback || !on_token_mid || piece.empty()) return true;
    jstring jtok = env->NewStringUTF(piece.c_str());
    if (!jtok) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    jboolean cont = env->CallBooleanMethod(callback, on_token_mid, jtok);
    env->DeleteLocalRef(jtok);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return false;
    }
    return cont == JNI_TRUE;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_cactus_localchat_jni_CactusJNI_nativeInit(
    JNIEnv* env,
    jclass /*clazz*/,
    jstring model_path,
    jint n_ctx,
    jint threads,
    jboolean mmap,
    jstring mmproj_path
) {
    std::call_once(g_llama_init_once, []() {
        llama_backend_init();
    });

    const std::string model_file = jstring_to_std(env, model_path);
    const std::string mmproj_file = jstring_to_std(env, mmproj_path);
    if (model_file.empty()) {
        LOGE("nativeInit: empty modelPath");
        return -1L;
    }

    int bounded_threads = std::max(1, std::min(8, static_cast<int>(threads)));
    int bounded_ctx = std::max(512, static_cast<int>(n_ctx));

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    mparams.load_mode = (mmap == JNI_TRUE) ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_NONE;

    llama_model* model = llama_model_load_from_file(model_file.c_str(), mparams);
    if (!model) {
        LOGE("nativeInit: llama_model_load_from_file failed for %s", model_file.c_str());
        return -1L;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(bounded_ctx);
    cparams.n_batch = 512;
    cparams.n_threads = bounded_threads;
    cparams.n_threads_batch = bounded_threads;
    cparams.no_perf = true;

    llama_context* ctx = llama_init_from_model(model, cparams);
    if (!ctx) {
        LOGE("nativeInit: llama_init_from_model failed");
        llama_model_free(model);
        return -1L;
    }

    mtmd_context* mtmd_ctx = nullptr;
    if (!mmproj_file.empty()) {
        mtmd_context_params mtmd_params = mtmd_context_params_default();
        mtmd_params.use_gpu = false;
        mtmd_params.n_threads = bounded_threads;
        mtmd_params.print_timings = false;
        mtmd_params.warmup = false;
        mtmd_ctx = mtmd_init_from_file(mmproj_file.c_str(), model, mtmd_params);
        if (!mtmd_ctx) {
            LOGE("nativeInit: mtmd_init_from_file failed for %s (continuing text-only)", mmproj_file.c_str());
        }
    }

    auto* handle = new LlmHandle();
    handle->model = model;
    handle->ctx = ctx;
    handle->mtmd = mtmd_ctx;
    handle->n_ctx = bounded_ctx;

    LOGI("nativeInit: loaded %s (n_ctx=%d, threads=%d, mmap=%d, mtmd=%d)",
         model_file.c_str(), bounded_ctx, bounded_threads, mmap == JNI_TRUE ? 1 : 0, mtmd_ctx != nullptr ? 1 : 0);
    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT jint JNICALL
Java_com_cactus_localchat_jni_CactusJNI_nativeGenerate(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong raw_handle,
    jstring jprompt,
    jstring jimage_path,
    jfloat temperature,
    jint max_tokens,
    jint threads,
    jobject callback
) {
    if (raw_handle <= 0L) return -1;
    auto* base_handle = reinterpret_cast<EngineHandle*>(raw_handle);
    if (base_handle->magic != MAGIC_LLM) return -1;
    auto* handle = static_cast<LlmHandle*>(base_handle);

    if (!handle->model || !handle->ctx) return -1;
    handle->cancel_requested.store(false);

    const std::string prompt = jstring_to_std(env, jprompt);
    const std::string image_path = jstring_to_std(env, jimage_path);
    int bounded_threads = std::max(1, std::min(8, static_cast<int>(threads)));
    int bounded_max_tokens = std::max(1, static_cast<int>(max_tokens));

    llama_set_n_threads(handle->ctx, bounded_threads, bounded_threads);
    llama_memory_clear(llama_get_memory(handle->ctx), true);

    jclass cb_cls = callback ? env->GetObjectClass(callback) : nullptr;
    jmethodID on_token_mid = cb_cls
        ? env->GetMethodID(cb_cls, "onToken", "(Ljava/lang/String;)Z")
        : nullptr;
    if (cb_cls) env->DeleteLocalRef(cb_cls);

    const llama_vocab* vocab = llama_model_get_vocab(handle->model);
    if (!vocab) return -1;

    llama_pos n_past = 0;

    if (!image_path.empty() && handle->mtmd && mtmd_support_vision(handle->mtmd)) {
        mtmd_helper_init_opt opt = mtmd_helper_init_opt_default();
        mtmd_helper_bitmap_wrapper wrapper = mtmd_helper_bitmap_init_from_file(
            handle->mtmd,
            image_path.c_str(),
            false,
            opt
        );
        if (!wrapper.bitmap) {
            LOGE("nativeGenerate: failed to decode image %s for mtmd", image_path.c_str());
            return -2;
        }

        std::string full_prompt = prompt;
        const char* marker = mtmd_default_marker();
        if (full_prompt.find(marker) == std::string::npos) {
            full_prompt = std::string(marker) + "\n" + full_prompt;
        }

        mtmd_input_chunks* chunks = mtmd_input_chunks_init();
        mtmd_input_text text_inp{full_prompt.c_str(), full_prompt.size(), true, true};
        const mtmd_bitmap* bitmaps[1] = {wrapper.bitmap};
        int32_t tok_rc = mtmd_tokenize(handle->mtmd, chunks, &text_inp, bitmaps, 1);
        mtmd_bitmap_free(wrapper.bitmap);

        if (tok_rc != 0) {
            LOGE("nativeGenerate: mtmd_tokenize failed with %d", tok_rc);
            mtmd_input_chunks_free(chunks);
            return -3;
        }

        int32_t eval_rc = mtmd_helper_eval_chunks(
            handle->mtmd,
            handle->ctx,
            chunks,
            0,
            0,
            512,
            true,
            &n_past
        );
        mtmd_input_chunks_free(chunks);
        if (eval_rc != 0) {
            LOGE("nativeGenerate: mtmd_helper_eval_chunks failed with %d", eval_rc);
            return -4;
        }
    } else {
        int32_t n_prompt = -llama_tokenize(
            vocab,
            prompt.c_str(),
            static_cast<int32_t>(prompt.size()),
            nullptr,
            0,
            true,
            true
        );
        if (n_prompt <= 0) {
            LOGE("nativeGenerate: failed to size prompt tokens");
            return -2;
        }
        std::vector<llama_token> tokens(static_cast<size_t>(n_prompt));
        if (llama_tokenize(
                vocab,
                prompt.c_str(),
                static_cast<int32_t>(prompt.size()),
                tokens.data(),
                static_cast<int32_t>(tokens.size()),
                true,
                true) < 0) {
            LOGE("nativeGenerate: llama_tokenize failed");
            return -2;
        }

        const int32_t max_prompt_tokens = std::max(64, handle->n_ctx - 64);
        if (static_cast<int32_t>(tokens.size()) > max_prompt_tokens) {
            size_t drop = tokens.size() - static_cast<size_t>(max_prompt_tokens);
            tokens.erase(tokens.begin(), tokens.begin() + static_cast<std::ptrdiff_t>(drop));
        }

        const int32_t batch_cap = 512;
        for (size_t offset = 0; offset < tokens.size(); offset += static_cast<size_t>(batch_cap)) {
            if (handle->cancel_requested.load()) return 0;
            int32_t n_eval = static_cast<int32_t>(
                std::min<size_t>(static_cast<size_t>(batch_cap), tokens.size() - offset)
            );
            llama_batch batch = llama_batch_get_one(tokens.data() + offset, n_eval);
            if (llama_decode(handle->ctx, batch) != 0) {
                LOGE("nativeGenerate: llama_decode prompt failed");
                return -3;
            }
            n_past += n_eval;
        }
    }

    auto sparams = llama_sampler_chain_default_params();
    llama_sampler* smpl = llama_sampler_chain_init(sparams);
    if (temperature <= 0.0f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.95f, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    }

    int32_t n_decoded = 0;
    while (n_decoded < bounded_max_tokens && n_past < handle->n_ctx) {
        if (handle->cancel_requested.load()) {
            break;
        }
        llama_token new_token = llama_sampler_sample(smpl, handle->ctx, -1);
        if (llama_vocab_is_eog(vocab, new_token)) {
            break;
        }

        char buf[256];
        int32_t n_bytes = llama_token_to_piece(vocab, new_token, buf, sizeof(buf), 0, false);
        if (n_bytes > 0) {
            std::string piece(buf, static_cast<size_t>(n_bytes));
            if (!emit_token(env, callback, on_token_mid, piece)) {
                break;
            }
        }

        if (handle->cancel_requested.load()) {
            break;
        }

        llama_batch next_batch = llama_batch_get_one(&new_token, 1);
        if (llama_decode(handle->ctx, next_batch) != 0) {
            break;
        }
        n_past += 1;
        n_decoded += 1;
    }

    llama_sampler_free(smpl);
    return 0;
}

JNIEXPORT void JNICALL
Java_com_cactus_localchat_jni_CactusJNI_nativeCancelGeneration(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jlong raw_handle
) {
    if (raw_handle <= 0L) return;
    auto* base_handle = reinterpret_cast<EngineHandle*>(raw_handle);
    if (base_handle->magic == MAGIC_LLM) {
        static_cast<LlmHandle*>(base_handle)->cancel_requested.store(true);
    }
}

JNIEXPORT jlong JNICALL
Java_com_cactus_localchat_jni_CactusJNI_nativeInitMirage(
    JNIEnv* env,
    jclass /*clazz*/,
    jstring model_path,
    jint threads,
    jboolean mmap
) {
    const std::string path = jstring_to_std(env, model_path);
    if (path.empty()) {
        LOGE("nativeInitMirage: empty path");
        return -1L;
    }

    int fd = open(path.c_str(), O_RDONLY);
    if (fd < 0) {
        LOGE("nativeInitMirage: failed to open %s", path.c_str());
        return -1L;
    }

    struct stat st{};
    if (fstat(fd, &st) != 0 || st.st_size <= 0) {
        LOGE("nativeInitMirage: invalid file size for %s", path.c_str());
        close(fd);
        return -1L;
    }

    auto* handle = new MirageHandle();
    const size_t file_size = static_cast<size_t>(st.st_size);
    const unsigned char* cact_bytes = nullptr;

    if (mmap == JNI_TRUE) {
        void* ptr = ::mmap(nullptr, file_size, PROT_READ, MAP_PRIVATE, fd, 0);
        if (ptr != MAP_FAILED) {
            handle->fd = fd;
            handle->mapped_ptr = ptr;
            handle->mapped_size = file_size;
            cact_bytes = static_cast<const unsigned char*>(ptr);
        }
    }

    if (!cact_bytes) {
        handle->heap_weights.resize(file_size);
        size_t total = 0;
        while (total < file_size) {
            ssize_t r = read(fd, handle->heap_weights.data() + total, file_size - total);
            if (r <= 0) break;
            total += static_cast<size_t>(r);
        }
        close(fd);
        if (total != file_size) {
            LOGE("nativeInitMirage: failed reading weights for %s", path.c_str());
            delete handle;
            return -1L;
        }
        cact_bytes = handle->heap_weights.data();
    }

    int bounded_threads = std::max(1, std::min(8, static_cast<int>(threads)));
    std::lock_guard<std::mutex> lock(g_mirage_mutex);
    cactus_set_threads(bounded_threads);
    if (cactus_load(cact_bytes, static_cast<unsigned long long>(file_size)) < 0) {
        LOGE("nativeInitMirage: cactus_load failed: %s", cactus_last_error() ? cactus_last_error() : "unknown");
        delete handle;
        return -1L;
    }

    int models_mask = cactus_models();
    if ((models_mask & CACTUS_VISION) == 0) {
        LOGE("nativeInitMirage: loaded archive does not expose CACTUS_VISION (mask=%d)", models_mask);
        delete handle;
        return -1L;
    }

    LOGI("nativeInitMirage: loaded Mirage (%zu bytes, mmap=%d)", file_size, handle->mapped_ptr != MAP_FAILED ? 1 : 0);
    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT jstring JNICALL
Java_com_cactus_localchat_jni_CactusJNI_nativeRunMirageOcr(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong raw_handle,
    jstring jimage_path,
    jint threads
) {
    if (raw_handle <= 0L) return env->NewStringUTF("");
    auto* base_handle = reinterpret_cast<EngineHandle*>(raw_handle);
    if (base_handle->magic != MAGIC_MIRAGE) return env->NewStringUTF("");

    const std::string image_path = jstring_to_std(env, jimage_path);
    if (image_path.empty()) return env->NewStringUTF("");

    std::vector<uint8_t> rgb;
    int width = 0;
    int height = 0;
    if (!decode_image_to_rgb(env, image_path, rgb, width, height)) {
        LOGE("nativeRunMirageOcr: failed to decode image %s", image_path.c_str());
        return env->NewStringUTF("");
    }

    std::vector<char> output(kMirageOutputCapacity, '\0');
    int bounded_threads = std::max(1, std::min(8, static_cast<int>(threads)));

    std::lock_guard<std::mutex> lock(g_mirage_mutex);
    cactus_set_threads(bounded_threads);

    const char* primary_opts = R"({"sections":["objects","text"],"fields":["bbox","conf"]})";
    int rc = cactus_describe(
        rgb.data(),
        width,
        height,
        primary_opts,
        nullptr,
        nullptr,
        output.data(),
        static_cast<int>(output.size())
    );
    if (rc < 0) {
        std::memset(output.data(), 0, output.size());
        rc = cactus_describe(
            rgb.data(),
            width,
            height,
            "{}",
            nullptr,
            nullptr,
            output.data(),
            static_cast<int>(output.size())
        );
    }

    if (rc < 0) {
        LOGE("nativeRunMirageOcr: cactus_describe failed: %s", cactus_last_error() ? cactus_last_error() : "unknown");
        return env->NewStringUTF("");
    }

    return env->NewStringUTF(output.data());
}

JNIEXPORT void JNICALL
Java_com_cactus_localchat_jni_CactusJNI_nativeDestroy(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jlong raw_handle
) {
    if (raw_handle <= 0L) return;
    auto* handle = reinterpret_cast<EngineHandle*>(raw_handle);
    delete handle;
}

} // extern "C"
