#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cerrno>
#include <cstdio>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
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
constexpr uint32_t MAGIC_CACT_LLM = 0x43414354u;
constexpr uint32_t MAGIC_MIRAGE = 0x4D495241u;
constexpr int kMaxMirageImageEdge = 1536;
constexpr size_t kMirageOutputCapacity = 1024 * 1024;
constexpr size_t kCactCompleteCapacity = 256 * 1024;

std::once_flag g_llama_init_once;
std::mutex g_cactus_mutex;
std::mutex g_error_mutex;
std::string g_last_error;
const void* g_active_cactus_ptr = nullptr;

void clear_last_error() {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    g_last_error.clear();
}

void set_last_error(const std::string& msg) {
    size_t start = msg.find_first_not_of(" \t\r\n");
    if (start == std::string::npos) return;
    size_t end = msg.find_last_not_of(" \t\r\n");
    std::string trimmed = msg.substr(start, end - start + 1);
    if (trimmed.empty()) return;
    std::lock_guard<std::mutex> lock(g_error_mutex);
    if (g_last_error.empty()) {
        g_last_error = trimmed;
    } else if (g_last_error.find(trimmed) == std::string::npos && g_last_error.size() < 512) {
        g_last_error += " | " + trimmed;
    }
}

std::string get_last_error_copy() {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    return g_last_error;
}

void android_llama_log_callback(enum ggml_log_level level, const char* text, void* /*user_data*/) {
    if (!text) return;
    std::string msg(text);
    while (!msg.empty() && (msg.back() == '\n' || msg.back() == '\r' || msg.back() == ' ' || msg.back() == '\t')) {
        msg.pop_back();
    }
    if (msg.empty()) return;

    int prio = ANDROID_LOG_INFO;
    if (level == GGML_LOG_LEVEL_ERROR) {
        prio = ANDROID_LOG_ERROR;
        set_last_error(msg);
    } else if (level == GGML_LOG_LEVEL_WARN) {
        prio = ANDROID_LOG_WARN;
    } else if (level == GGML_LOG_LEVEL_DEBUG) {
        prio = ANDROID_LOG_DEBUG;
    }
    __android_log_print(prio, LOG_TAG, "%s", msg.c_str());
}

bool ends_with_ignore_case(const std::string& value, const std::string& suffix) {
    if (value.size() < suffix.size()) return false;
    size_t offset = value.size() - suffix.size();
    for (size_t i = 0; i < suffix.size(); ++i) {
        if (std::tolower(static_cast<unsigned char>(value[offset + i])) !=
            std::tolower(static_cast<unsigned char>(suffix[i]))) {
            return false;
        }
    }
    return true;
}

std::string basename_of(const std::string& path) {
    size_t pos = path.find_last_of('/');
    return pos == std::string::npos ? path : path.substr(pos + 1);
}

std::string format_size_human(size_t bytes) {
    char buf[64];
    double mb = static_cast<double>(bytes) / (1024.0 * 1024.0);
    if (mb >= 1024.0) {
        std::snprintf(buf, sizeof(buf), "%.2f GB", mb / 1024.0);
    } else if (mb >= 1.0) {
        std::snprintf(buf, sizeof(buf), "%.1f MB", mb);
    } else {
        std::snprintf(buf, sizeof(buf), "%zu B", bytes);
    }
    return std::string(buf);
}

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
    int n_batch = 512;
    bool uses_gemma4_turns = false;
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
        std::lock_guard<std::mutex> lock(g_cactus_mutex);
        if (g_active_cactus_ptr == mapped_ptr ||
            (!heap_weights.empty() && g_active_cactus_ptr == heap_weights.data())) {
            g_active_cactus_ptr = nullptr;
        }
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

struct CactLlmHandle : EngineHandle {
    int fd = -1;
    void* mapped_ptr = MAP_FAILED;
    size_t mapped_size = 0;
    std::vector<uint8_t> heap_weights;
    const unsigned char* cact_bytes = nullptr;
    std::atomic<bool> cancel_requested{false};

    CactLlmHandle() : EngineHandle(MAGIC_CACT_LLM) {}

    ~CactLlmHandle() override {
        std::lock_guard<std::mutex> lock(g_cactus_mutex);
        if (g_active_cactus_ptr == cact_bytes) {
            g_active_cactus_ptr = nullptr;
        }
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
        cact_bytes = nullptr;
    }
};

std::mutex g_handles_mutex;
std::unordered_map<jlong, std::shared_ptr<EngineHandle>> g_handles;
std::atomic<jlong> g_next_handle_id{1L};

jlong register_handle(std::shared_ptr<EngineHandle> handle) {
    if (!handle) return -1L;
    jlong id = g_next_handle_id.fetch_add(1L);
    if (id <= 0L) {
        g_next_handle_id.store(2L);
        id = 1L;
    }
    std::lock_guard<std::mutex> lock(g_handles_mutex);
    g_handles.emplace(id, std::move(handle));
    return id;
}

std::shared_ptr<EngineHandle> lookup_handle(jlong id) {
    if (id <= 0L) return nullptr;
    std::lock_guard<std::mutex> lock(g_handles_mutex);
    auto it = g_handles.find(id);
    return it != g_handles.end() ? it->second : nullptr;
}

void destroy_handle(jlong id) {
    if (id <= 0L) return;
    std::shared_ptr<EngineHandle> removed;
    {
        std::lock_guard<std::mutex> lock(g_handles_mutex);
        auto it = g_handles.find(id);
        if (it != g_handles.end()) {
            removed = std::move(it->second);
            g_handles.erase(it);
        }
    }
}

bool map_or_read_cact_file(
    const std::string& path,
    jboolean mmap,
    int& out_fd,
    void*& out_mapped_ptr,
    size_t& out_mapped_size,
    std::vector<uint8_t>& out_heap_weights,
    const unsigned char*& out_bytes,
    size_t& out_file_size
) {
    int fd = open(path.c_str(), O_RDONLY);
    if (fd < 0) {
        set_last_error("Cannot open " + basename_of(path) + ": " + std::strerror(errno));
        return false;
    }
    struct stat st{};
    if (fstat(fd, &st) != 0 || st.st_size <= 0) {
        set_last_error("Invalid file size for " + basename_of(path));
        close(fd);
        return false;
    }
    size_t file_size = static_cast<size_t>(st.st_size);
    const unsigned char* bytes = nullptr;

    if (mmap == JNI_TRUE) {
        void* ptr = ::mmap(nullptr, file_size, PROT_READ, MAP_PRIVATE, fd, 0);
        if (ptr != MAP_FAILED) {
            out_fd = fd;
            out_mapped_ptr = ptr;
            out_mapped_size = file_size;
            bytes = static_cast<const unsigned char*>(ptr);
        }
    }

    if (!bytes) {
        out_heap_weights.resize(file_size);
        size_t total = 0;
        while (total < file_size) {
            ssize_t r = read(fd, out_heap_weights.data() + total, file_size - total);
            if (r <= 0) break;
            total += static_cast<size_t>(r);
        }
        close(fd);
        if (total != file_size) {
            set_last_error("Failed reading weights for " + basename_of(path));
            out_heap_weights.clear();
            return false;
        }
        bytes = out_heap_weights.data();
    }

    out_bytes = bytes;
    out_file_size = file_size;
    return true;
}

bool ensure_cactus_loaded_locked(const unsigned char* bytes, size_t size, int threads) {
    cactus_set_threads(threads);
    if (g_active_cactus_ptr == bytes) {
        return true;
    }
    if (cactus_load(bytes, static_cast<unsigned long long>(size)) < 0) {
        const char* err = cactus_last_error();
        set_last_error(std::string("cactus_load failed: ") + (err ? err : "unknown error"));
        return false;
    }
    g_active_cactus_ptr = bytes;
    return true;
}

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
    if (env->ExceptionCheck() || !decoded_bmp) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(jpath);
        env->DeleteLocalRef(bitmap_factory_cls);
        env->DeleteLocalRef(bitmap_cls);
        env->DeleteLocalRef(config_cls);
        return false;
    }

    // Respect JPEG EXIF orientation so portrait captures stay upright for OCR & YOLO boxes.
    int exif_orientation = 1;
    jclass exif_cls = env->FindClass("android/media/ExifInterface");
    if (exif_cls) {
        jmethodID exif_ctor = env->GetMethodID(exif_cls, "<init>", "(Ljava/lang/String;)V");
        jmethodID get_attr_int = env->GetMethodID(exif_cls, "getAttributeInt", "(Ljava/lang/String;I)I");
        if (exif_ctor && get_attr_int) {
            jobject exif_obj = env->NewObject(exif_cls, exif_ctor, jpath);
            if (!env->ExceptionCheck() && exif_obj) {
                jstring tag_orient = env->NewStringUTF("Orientation");
                exif_orientation = env->CallIntMethod(exif_obj, get_attr_int, tag_orient, 1);
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    exif_orientation = 1;
                }
                env->DeleteLocalRef(tag_orient);
                env->DeleteLocalRef(exif_obj);
            } else if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
        }
        env->DeleteLocalRef(exif_cls);
    } else if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    env->DeleteLocalRef(jpath);

    jobject working_bmp = decoded_bmp;
    int raw_w = env->CallIntMethod(working_bmp, get_width_mid);
    int raw_h = env->CallIntMethod(working_bmp, get_height_mid);

    if (raw_w > 0 && raw_h > 0 && exif_orientation >= 2 && exif_orientation <= 8) {
        jclass matrix_cls = env->FindClass("android/graphics/Matrix");
        if (matrix_cls) {
            jmethodID matrix_ctor = env->GetMethodID(matrix_cls, "<init>", "()V");
            jmethodID post_rotate = env->GetMethodID(matrix_cls, "postRotate", "(F)Z");
            jmethodID post_scale = env->GetMethodID(matrix_cls, "postScale", "(FF)Z");
            jmethodID create_transformed = env->GetStaticMethodID(
                bitmap_cls,
                "createBitmap",
                "(Landroid/graphics/Bitmap;IIIILandroid/graphics/Matrix;Z)Landroid/graphics/Bitmap;"
            );
            if (matrix_ctor && post_rotate && post_scale && create_transformed) {
                jobject matrix_obj = env->NewObject(matrix_cls, matrix_ctor);
                if (matrix_obj && !env->ExceptionCheck()) {
                    bool apply_transform = true;
                    switch (exif_orientation) {
                        case 2: env->CallBooleanMethod(matrix_obj, post_scale, -1.0f, 1.0f); break;
                        case 3: env->CallBooleanMethod(matrix_obj, post_rotate, 180.0f); break;
                        case 4: env->CallBooleanMethod(matrix_obj, post_scale, 1.0f, -1.0f); break;
                        case 5:
                            env->CallBooleanMethod(matrix_obj, post_rotate, 90.0f);
                            env->CallBooleanMethod(matrix_obj, post_scale, -1.0f, 1.0f);
                            break;
                        case 6: env->CallBooleanMethod(matrix_obj, post_rotate, 90.0f); break;
                        case 7:
                            env->CallBooleanMethod(matrix_obj, post_rotate, -90.0f);
                            env->CallBooleanMethod(matrix_obj, post_scale, -1.0f, 1.0f);
                            break;
                        case 8: env->CallBooleanMethod(matrix_obj, post_rotate, -90.0f); break;
                        default: apply_transform = false; break;
                    }
                    if (apply_transform && !env->ExceptionCheck()) {
                        jobject rotated = env->CallStaticObjectMethod(
                            bitmap_cls,
                            create_transformed,
                            working_bmp,
                            0,
                            0,
                            raw_w,
                            raw_h,
                            matrix_obj,
                            JNI_TRUE
                        );
                        if (!env->ExceptionCheck() && rotated) {
                            if (rotated != working_bmp) {
                                env->CallVoidMethod(working_bmp, recycle_mid);
                                env->DeleteLocalRef(working_bmp);
                                working_bmp = rotated;
                            }
                        } else if (env->ExceptionCheck()) {
                            env->ExceptionClear();
                        }
                    } else if (env->ExceptionCheck()) {
                        env->ExceptionClear();
                    }
                    env->DeleteLocalRef(matrix_obj);
                } else if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                }
            }
            env->DeleteLocalRef(matrix_cls);
        } else if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
    }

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

// Converts complete leading UTF-8 codepoints to UTF-16 and leaves any incomplete
// trailing sequence in `pending` for the next BPE token piece.
std::u16string pop_complete_utf8_to_utf16(std::string& pending) {
    std::u16string out;
    size_t i = 0;
    const size_t n = pending.size();
    while (i < n) {
        uint8_t b0 = static_cast<uint8_t>(pending[i]);
        uint32_t cp = 0;
        size_t len = 1;
        if (b0 < 0x80) {
            cp = b0;
            len = 1;
        } else if ((b0 & 0xE0) == 0xC0) {
            len = 2;
            if (i + len > n) break;
            uint8_t b1 = static_cast<uint8_t>(pending[i + 1]);
            if ((b1 & 0xC0) != 0x80) { ++i; continue; }
            cp = ((b0 & 0x1Fu) << 6) | (b1 & 0x3Fu);
        } else if ((b0 & 0xF0) == 0xE0) {
            len = 3;
            if (i + len > n) break;
            uint8_t b1 = static_cast<uint8_t>(pending[i + 1]);
            uint8_t b2 = static_cast<uint8_t>(pending[i + 2]);
            if ((b1 & 0xC0) != 0x80 || (b2 & 0xC0) != 0x80) { ++i; continue; }
            cp = ((b0 & 0x0Fu) << 12) | ((b1 & 0x3Fu) << 6) | (b2 & 0x3Fu);
        } else if ((b0 & 0xF8) == 0xF0) {
            len = 4;
            if (i + len > n) break;
            uint8_t b1 = static_cast<uint8_t>(pending[i + 1]);
            uint8_t b2 = static_cast<uint8_t>(pending[i + 2]);
            uint8_t b3 = static_cast<uint8_t>(pending[i + 3]);
            if ((b1 & 0xC0) != 0x80 || (b2 & 0xC0) != 0x80 || (b3 & 0xC0) != 0x80) { ++i; continue; }
            cp = ((b0 & 0x07u) << 18) | ((b1 & 0x3Fu) << 12) | ((b2 & 0x3Fu) << 6) | (b3 & 0x3Fu);
        } else {
            ++i;
            continue;
        }

        if (cp <= 0xFFFFu) {
            out.push_back(static_cast<char16_t>(cp));
        } else if (cp <= 0x10FFFFu) {
            cp -= 0x10000u;
            out.push_back(static_cast<char16_t>(0xD800u + (cp >> 10)));
            out.push_back(static_cast<char16_t>(0xDC00u + (cp & 0x3FFu)));
        }
        i += len;
    }
    pending.erase(0, i);
    return out;
}

bool emit_token(JNIEnv* env, jobject callback, jmethodID on_token_mid, const std::string& piece) {
    if (!callback || !on_token_mid || piece.empty()) return true;
    std::string copy = piece;
    std::u16string utf16 = pop_complete_utf8_to_utf16(copy);
    if (utf16.empty()) return true;
    jstring jtok = env->NewString(reinterpret_cast<const jchar*>(utf16.data()), static_cast<jsize>(utf16.size()));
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

std::string format_gemma4_turn_prompt(const std::string& raw_prompt) {
    if (raw_prompt.find("<|turn>") != std::string::npos) {
        return raw_prompt;
    }
    std::string formatted = "<|turn>system\nYou are a helpful offline assistant. When <ocr_context> is present, read the Cactus Mirage scene description, objects, and OCR text and explain clearly what is shown in the image.<turn|>\n";
    std::string current_role;
    std::string current_body;
    bool in_ocr_context = false;

    auto flush_turn = [&]() {
        if (current_role.empty()) return;
        while (!current_body.empty() && current_body.back() == '\n') {
            current_body.pop_back();
        }
        if (current_role == "model" && current_body.empty()) {
            return;
        }
        formatted += "<|turn>" + current_role + "\n" + current_body + "<turn|>\n";
        current_role.clear();
        current_body.clear();
    };

    size_t pos = 0;
    while (pos <= raw_prompt.size()) {
        size_t next_nl = raw_prompt.find('\n', pos);
        std::string line = (next_nl == std::string::npos)
            ? raw_prompt.substr(pos)
            : raw_prompt.substr(pos, next_nl - pos);

        if (line == "<ocr_context>") {
            in_ocr_context = true;
        }

        if (!in_ocr_context && line.rfind("User:", 0) == 0) {
            flush_turn();
            current_role = "user";
            current_body = line.size() > 5 && line[5] == ' ' ? line.substr(6) : line.substr(5);
        } else if (!in_ocr_context && line.rfind("Assistant:", 0) == 0) {
            flush_turn();
            current_role = "model";
            current_body = line.size() > 10 && line[10] == ' ' ? line.substr(11) : line.substr(10);
        } else if (!in_ocr_context && line.rfind("System:", 0) == 0) {
            flush_turn();
            current_role = "system";
            current_body = line.size() > 7 && line[7] == ' ' ? line.substr(8) : line.substr(7);
        } else if (!current_role.empty()) {
            if (!current_body.empty()) current_body += "\n";
            current_body += line;
        } else {
            if (!current_body.empty()) current_body += "\n";
            current_body += line;
        }

        if (line == "</ocr_context>") {
            in_ocr_context = false;
        }

        if (next_nl == std::string::npos) break;
        pos = next_nl + 1;
    }
    flush_turn();
    if (formatted.find("<|turn>user\n") == std::string::npos) {
        formatted += "<|turn>user\n" + raw_prompt + "<turn|>\n";
    }
    formatted += "<|turn>model\n";
    return formatted;
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_cactus_localchat_jni_CactusJNI_nativeGetLastError(
    JNIEnv* env,
    jclass /*clazz*/
) {
    return env->NewStringUTF(get_last_error_copy().c_str());
}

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
    clear_last_error();
    std::call_once(g_llama_init_once, []() {
        llama_log_set(android_llama_log_callback, nullptr);
        llama_backend_init();
    });

    const std::string model_file = jstring_to_std(env, model_path);
    const std::string mmproj_file = jstring_to_std(env, mmproj_path);
    if (model_file.empty()) {
        set_last_error("Empty model file path");
        LOGE("nativeInit: empty modelPath");
        return -1L;
    }

    int inspect_fd = open(model_file.c_str(), O_RDONLY);
    if (inspect_fd < 0) {
        set_last_error("Cannot open " + basename_of(model_file) + ": " + std::strerror(errno));
        LOGE("nativeInit: open failed for %s: %s", model_file.c_str(), std::strerror(errno));
        return -1L;
    }
    struct stat st{};
    if (fstat(inspect_fd, &st) != 0 || st.st_size <= 1024) {
        size_t sz = st.st_size > 0 ? static_cast<size_t>(st.st_size) : 0u;
        set_last_error("Model file " + basename_of(model_file) + " is too small (" + format_size_human(sz) + ") or corrupt");
        close(inspect_fd);
        return -1L;
    }
    uint8_t header[16] = {0};
    ssize_t hdr_read = read(inspect_fd, header, sizeof(header));
    close(inspect_fd);

    const size_t file_size = static_cast<size_t>(st.st_size);
    const bool is_gguf = hdr_read >= 4 &&
        header[0] == 'G' && header[1] == 'G' && header[2] == 'U' && header[3] == 'F';
    int bounded_threads = std::max(1, std::min(8, static_cast<int>(threads)));

    if (!is_gguf) {
        if (ends_with_ignore_case(model_file, ".cact")) {
            auto cact_handle = std::make_shared<CactLlmHandle>();
            size_t cact_size = 0;
            if (!map_or_read_cact_file(
                    model_file,
                    mmap,
                    cact_handle->fd,
                    cact_handle->mapped_ptr,
                    cact_handle->mapped_size,
                    cact_handle->heap_weights,
                    cact_handle->cact_bytes,
                    cact_size
                )) {
                return -1L;
            }
            std::lock_guard<std::mutex> lock(g_cactus_mutex);
            g_active_cactus_ptr = nullptr;
            if (!ensure_cactus_loaded_locked(cact_handle->cact_bytes, cact_size, bounded_threads)) {
                return -1L;
            }
            int models_mask = cactus_models();
            if ((models_mask & CACTUS_TEXT) == 0) {
                set_last_error("Archive " + basename_of(model_file) + " does not contain a text chat model (mask=" + std::to_string(models_mask) + ")");
                return -1L;
            }
            if (cactus_init("", nullptr, nullptr) < 0) {
                const char* err = cactus_last_error();
                set_last_error(std::string("cactus_init failed: ") + (err ? err : "unknown error"));
                return -1L;
            }
            LOGI("nativeInit: loaded .cact LLM %s (%zu bytes)", model_file.c_str(), cact_size);
            return register_handle(cact_handle);
        }

        bool looks_like_text = hdr_read >= 5 && (header[0] == '<' || header[0] == '{');
        std::string reason = looks_like_text
            ? "Downloaded file appears to be an HTML/JSON error page instead of model weights"
            : "Unsupported model format for " + basename_of(model_file) + " (" + format_size_human(file_size) + ")";
        set_last_error(reason + ". Delete this model in Model Manager and download or import a valid .gguf or .cact file.");
        LOGE("nativeInit: %s", reason.c_str());
        return -1L;
    }

    int bounded_ctx = std::max(512, static_cast<int>(n_ctx));

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    mparams.load_mode = (mmap == JNI_TRUE) ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_NONE;
    // Keep weights directly memory-mapped on Android when mmap=true instead of repacking gigabytes into RAM.
    mparams.use_extra_bufts = (mmap != JNI_TRUE);

    llama_model* model = llama_model_load_from_file(model_file.c_str(), mparams);
    if (!model) {
        if (get_last_error_copy().empty()) {
            set_last_error("llama_model_load_from_file failed for " + basename_of(model_file) + " (" + format_size_human(file_size) + ")");
        }
        LOGE("nativeInit: llama_model_load_from_file failed for %s: %s",
             model_file.c_str(), get_last_error_copy().c_str());
        return -1L;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(bounded_ctx);
    cparams.n_batch = 512;
    cparams.n_ubatch = 256;
    cparams.n_threads = bounded_threads;
    cparams.n_threads_batch = bounded_threads;
    cparams.no_perf = true;

    llama_context* ctx = llama_init_from_model(model, cparams);
    if (!ctx) {
        LOGE("nativeInit: llama_init_from_model failed at n_ctx=%d; retrying with conservative batch/ctx", bounded_ctx);
        cparams.n_batch = 256;
        cparams.n_ubatch = 128;
        if (bounded_ctx > 2048) {
            cparams.n_ctx = 2048;
            bounded_ctx = 2048;
        }
        ctx = llama_init_from_model(model, cparams);
    }
    if (!ctx) {
        if (get_last_error_copy().empty()) {
            set_last_error("Failed to allocate inference context (n_ctx=" + std::to_string(bounded_ctx) + ") for " + basename_of(model_file));
        }
        LOGE("nativeInit: llama_init_from_model failed: %s", get_last_error_copy().c_str());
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

    auto handle = std::make_shared<LlmHandle>();
    handle->model = model;
    handle->ctx = ctx;
    handle->mtmd = mtmd_ctx;
    handle->n_ctx = bounded_ctx;
    handle->n_batch = static_cast<int>(cparams.n_batch);
    const char* chat_tmpl = llama_model_chat_template(model, nullptr);
    handle->uses_gemma4_turns = (chat_tmpl != nullptr && std::strstr(chat_tmpl, "<|turn>") != nullptr);

    clear_last_error();
    LOGI("nativeInit: loaded %s (n_ctx=%d, n_batch=%d, threads=%d, mmap=%d, mtmd=%d, gemma4_turns=%d)",
         model_file.c_str(), bounded_ctx, handle->n_batch, bounded_threads,
         mmap == JNI_TRUE ? 1 : 0, mtmd_ctx != nullptr ? 1 : 0, handle->uses_gemma4_turns ? 1 : 0);
    return register_handle(handle);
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
    auto base_handle = lookup_handle(raw_handle);
    if (!base_handle) return -1;

    const std::string prompt = jstring_to_std(env, jprompt);
    const std::string image_path = jstring_to_std(env, jimage_path);
    int bounded_threads = std::max(1, std::min(8, static_cast<int>(threads)));
    int bounded_max_tokens = std::max(1, static_cast<int>(max_tokens));

    jclass cb_cls = callback ? env->GetObjectClass(callback) : nullptr;
    jmethodID on_token_mid = cb_cls
        ? env->GetMethodID(cb_cls, "onToken", "(Ljava/lang/String;)Z")
        : nullptr;
    if (cb_cls) env->DeleteLocalRef(cb_cls);

    if (base_handle->magic == MAGIC_CACT_LLM) {
        auto* cact_handle = static_cast<CactLlmHandle*>(base_handle.get());
        cact_handle->cancel_requested.store(false);
        std::lock_guard<std::mutex> lock(g_cactus_mutex);
        size_t size = cact_handle->mapped_size > 0
            ? cact_handle->mapped_size
            : cact_handle->heap_weights.size();
        if (!ensure_cactus_loaded_locked(cact_handle->cact_bytes, size, bounded_threads)) {
            return -1;
        }
        cactus_reset();
        if (cactus_init("", nullptr, nullptr) < 0) {
            return -2;
        }
        std::vector<char> out_buf(kCactCompleteCapacity, '\0');
        int rc = cactus_complete(
            prompt.c_str(),
            nullptr,
            0,
            bounded_max_tokens,
            out_buf.data(),
            static_cast<int>(out_buf.size())
        );
        if (rc < 0) {
            const char* err = cactus_last_error();
            set_last_error(std::string("cactus_complete failed: ") + (err ? err : "unknown error"));
            return -3;
        }
        std::string reply(out_buf.data());
        if (!reply.empty() && !cact_handle->cancel_requested.load()) {
            emit_token(env, callback, on_token_mid, reply);
        }
        return 0;
    }

    if (base_handle->magic != MAGIC_LLM) return -1;
    auto* handle = static_cast<LlmHandle*>(base_handle.get());

    if (!handle->model || !handle->ctx) return -1;
    handle->cancel_requested.store(false);

    const std::string effective_prompt = handle->uses_gemma4_turns
        ? format_gemma4_turn_prompt(prompt)
        : prompt;

    llama_set_n_threads(handle->ctx, bounded_threads, bounded_threads);
    llama_memory_clear(llama_get_memory(handle->ctx), true);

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

        std::string full_prompt = effective_prompt;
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
            handle->n_batch,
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
            effective_prompt.c_str(),
            static_cast<int32_t>(effective_prompt.size()),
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
                effective_prompt.c_str(),
                static_cast<int32_t>(effective_prompt.size()),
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

        const int32_t batch_cap = std::max(1, handle->n_batch);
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
    int32_t n_channel_tokens = 0;
    const int32_t max_channel_tokens = 512;
    bool in_channel = false;
    std::string pending_utf8;
    while ((n_decoded < bounded_max_tokens + n_channel_tokens) && n_past < handle->n_ctx) {
        if (handle->cancel_requested.load()) {
            break;
        }
        llama_token new_token = llama_sampler_sample(smpl, handle->ctx, -1);
        if (llama_vocab_is_eog(vocab, new_token)) {
            break;
        }

        char sp_buf[256];
        int32_t sp_bytes = llama_token_to_piece(vocab, new_token, sp_buf, sizeof(sp_buf), 0, true);
        if (sp_bytes > 0) {
            std::string sp_piece(sp_buf, static_cast<size_t>(sp_bytes));
            if (sp_piece == "<turn|>" || sp_piece == "<|turn>" ||
                sp_piece == "<end_of_turn>" || sp_piece == "<eos>") {
                break;
            }
            if (sp_piece == "<|channel>") {
                in_channel = true;
                pending_utf8.clear();
            } else if (sp_piece == "<channel|>") {
                in_channel = false;
                pending_utf8.clear();
            }
        }

        if (in_channel && n_channel_tokens < max_channel_tokens) {
            n_channel_tokens += 1;
        } else if (!in_channel) {
            char buf[256];
            int32_t n_bytes = llama_token_to_piece(vocab, new_token, buf, sizeof(buf), 0, false);
            if (n_bytes > 0) {
                pending_utf8.append(buf, static_cast<size_t>(n_bytes));
                std::u16string utf16 = pop_complete_utf8_to_utf16(pending_utf8);
                if (!utf16.empty() && callback && on_token_mid) {
                    jstring jtok = env->NewString(reinterpret_cast<const jchar*>(utf16.data()), static_cast<jsize>(utf16.size()));
                    if (!jtok) {
                        if (env->ExceptionCheck()) env->ExceptionClear();
                        break;
                    }
                    jboolean cont = env->CallBooleanMethod(callback, on_token_mid, jtok);
                    env->DeleteLocalRef(jtok);
                    if (env->ExceptionCheck()) {
                        env->ExceptionClear();
                        break;
                    }
                    if (cont != JNI_TRUE) {
                        break;
                    }
                }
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
    auto base_handle = lookup_handle(raw_handle);
    if (!base_handle) return;
    if (base_handle->magic == MAGIC_LLM) {
        static_cast<LlmHandle*>(base_handle.get())->cancel_requested.store(true);
    } else if (base_handle->magic == MAGIC_CACT_LLM) {
        static_cast<CactLlmHandle*>(base_handle.get())->cancel_requested.store(true);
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
    clear_last_error();
    const std::string path = jstring_to_std(env, model_path);
    if (path.empty()) {
        set_last_error("Empty Mirage model path");
        LOGE("nativeInitMirage: empty path");
        return -1L;
    }

    auto handle = std::make_shared<MirageHandle>();
    const unsigned char* cact_bytes = nullptr;
    size_t file_size = 0;
    if (!map_or_read_cact_file(
            path,
            mmap,
            handle->fd,
            handle->mapped_ptr,
            handle->mapped_size,
            handle->heap_weights,
            cact_bytes,
            file_size
        )) {
        return -1L;
    }

    int bounded_threads = std::max(1, std::min(8, static_cast<int>(threads)));
    std::lock_guard<std::mutex> lock(g_cactus_mutex);
    g_active_cactus_ptr = nullptr;
    if (!ensure_cactus_loaded_locked(cact_bytes, file_size, bounded_threads)) {
        LOGE("nativeInitMirage: cactus_load failed: %s", get_last_error_copy().c_str());
        return -1L;
    }

    int models_mask = cactus_models();
    if ((models_mask & CACTUS_VISION) == 0) {
        set_last_error("Loaded Mirage archive does not expose vision capability");
        LOGE("nativeInitMirage: loaded archive does not expose CACTUS_VISION (mask=%d)", models_mask);
        return -1L;
    }

    clear_last_error();
    LOGI("nativeInitMirage: loaded Mirage (%zu bytes, mmap=%d)", file_size, handle->mapped_ptr != MAP_FAILED ? 1 : 0);
    return register_handle(handle);
}

namespace {

jstring run_mirage_rgb_to_jstring(
    JNIEnv* env,
    jlong raw_handle,
    const uint8_t* rgb_ptr,
    size_t rgb_len,
    int width,
    int height,
    const std::string& options_json,
    const std::string& language,
    const std::string& keywords,
    jint threads
) {
    clear_last_error();
    auto base_handle = lookup_handle(raw_handle);
    if (!base_handle || base_handle->magic != MAGIC_MIRAGE) {
        set_last_error("Invalid Mirage handle");
        return env->NewStringUTF("");
    }
    auto* mirage_handle = static_cast<MirageHandle*>(base_handle.get());
    if (!rgb_ptr || width <= 0 || height <= 0 ||
        rgb_len < static_cast<size_t>(width) * static_cast<size_t>(height) * 3u) {
        set_last_error("Invalid RGB frame buffer for Mirage");
        return env->NewStringUTF("");
    }

    std::vector<char> output(kMirageOutputCapacity, '\0');
    int bounded_threads = std::max(1, std::min(8, static_cast<int>(threads)));

    std::string best_json;
    int rc = 0;
    {
        std::lock_guard<std::mutex> lock(g_cactus_mutex);
        const unsigned char* bytes = mirage_handle->mapped_ptr != MAP_FAILED
            ? static_cast<const unsigned char*>(mirage_handle->mapped_ptr)
            : mirage_handle->heap_weights.data();
        size_t size = mirage_handle->mapped_size > 0
            ? mirage_handle->mapped_size
            : mirage_handle->heap_weights.size();
        if (!ensure_cactus_loaded_locked(bytes, size, bounded_threads)) {
            return env->NewStringUTF("");
        }

        const char* default_opts = R"({"sections":["scene","objects","regions"],"fields":["bbox","score","position"],"dense_text":true,"text_conf":0.2,"max_text_lines":64})";
        const char* effective_opts = options_json.empty() ? default_opts : options_json.c_str();
        const char* lang_ptr = language.empty() ? nullptr : language.c_str();
        const char* kw_ptr = keywords.empty() ? nullptr : keywords.c_str();

        rc = cactus_describe(
            rgb_ptr,
            width,
            height,
            effective_opts,
            lang_ptr,
            kw_ptr,
            output.data(),
            static_cast<int>(output.size())
        );

        if (rc >= 0 && output[0] != '\0') {
            best_json.assign(output.data());
        } else if (rc < 0) {
            const char* err = cactus_last_error();
            if (err && err[0] != '\0') {
                set_last_error(err);
            }
            if (options_json.empty()) {
                std::memset(output.data(), 0, output.size());
                int rc_fallback = cactus_describe(
                    rgb_ptr,
                    width,
                    height,
                    "{}",
                    lang_ptr,
                    kw_ptr,
                    output.data(),
                    static_cast<int>(output.size())
                );
                if (rc_fallback >= 0 && output[0] != '\0') {
                    best_json.assign(output.data());
                    clear_last_error();
                    rc = rc_fallback;
                }
            }
        }
    }

    if (best_json.empty() && rc < 0) {
        LOGE("run_mirage_rgb_to_jstring: cactus_describe failed: %s", cactus_last_error() ? cactus_last_error() : "unknown");
        return env->NewStringUTF("");
    }
    if (best_json.empty()) return env->NewStringUTF("");
    std::u16string utf16 = pop_complete_utf8_to_utf16(best_json);
    return env->NewString(reinterpret_cast<const jchar*>(utf16.data()), static_cast<jsize>(utf16.size()));
}

jstring run_mirage_describe_to_jstring(
    JNIEnv* env,
    jlong raw_handle,
    const std::string& image_path,
    const std::string& options_json,
    const std::string& language,
    const std::string& keywords,
    jint threads
) {
    if (image_path.empty()) {
        set_last_error("Empty image path for Mirage");
        return env->NewStringUTF("");
    }

    std::vector<uint8_t> rgb;
    int width = 0;
    int height = 0;
    if (!decode_image_to_rgb(env, image_path, rgb, width, height)) {
        LOGE("run_mirage_describe_to_jstring: failed to decode image %s", image_path.c_str());
        set_last_error("Failed to decode image");
        return env->NewStringUTF("");
    }

    return run_mirage_rgb_to_jstring(
        env,
        raw_handle,
        rgb.data(),
        rgb.size(),
        width,
        height,
        options_json,
        language,
        keywords,
        threads
    );
}

} // namespace

JNIEXPORT jstring JNICALL
Java_com_cactus_localchat_jni_CactusJNI_nativeRunMirageOcr(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong raw_handle,
    jstring jimage_path,
    jint threads
) {
    const std::string image_path = jstring_to_std(env, jimage_path);
    return run_mirage_describe_to_jstring(
        env, raw_handle, image_path, "", "", "", threads
    );
}

JNIEXPORT jstring JNICALL
Java_com_cactus_localchat_jni_CactusJNI_nativeRunMirageTask(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong raw_handle,
    jstring jimage_path,
    jstring joptions_json,
    jstring jlanguage,
    jstring jkeywords,
    jint threads
) {
    const std::string image_path = jstring_to_std(env, jimage_path);
    const std::string options_json = jstring_to_std(env, joptions_json);
    const std::string language = jstring_to_std(env, jlanguage);
    const std::string keywords = jstring_to_std(env, jkeywords);
    return run_mirage_describe_to_jstring(
        env, raw_handle, image_path, options_json, language, keywords, threads
    );
}

JNIEXPORT jstring JNICALL
Java_com_cactus_localchat_jni_CactusJNI_nativeRunMirageRgb(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong raw_handle,
    jbyteArray jrgb,
    jint width,
    jint height,
    jstring joptions_json,
    jstring jlanguage,
    jstring jkeywords,
    jint threads
) {
    if (!jrgb || width <= 0 || height <= 0) {
        return env->NewStringUTF("");
    }
    const jsize arr_len = env->GetArrayLength(jrgb);
    const size_t required = static_cast<size_t>(width) * static_cast<size_t>(height) * 3u;
    if (arr_len < static_cast<jsize>(required)) {
        return env->NewStringUTF("");
    }
    jbyte* raw_bytes = env->GetByteArrayElements(jrgb, nullptr);
    if (!raw_bytes) {
        return env->NewStringUTF("");
    }
    const std::string options_json = jstring_to_std(env, joptions_json);
    const std::string language = jstring_to_std(env, jlanguage);
    const std::string keywords = jstring_to_std(env, jkeywords);
    jstring result = run_mirage_rgb_to_jstring(
        env,
        raw_handle,
        reinterpret_cast<const uint8_t*>(raw_bytes),
        static_cast<size_t>(arr_len),
        static_cast<int>(width),
        static_cast<int>(height),
        options_json,
        language,
        keywords,
        threads
    );
    env->ReleaseByteArrayElements(jrgb, raw_bytes, JNI_ABORT);
    return result;
}

JNIEXPORT void JNICALL
Java_com_cactus_localchat_jni_CactusJNI_nativeDestroy(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jlong raw_handle
) {
    destroy_handle(raw_handle);
}

} // extern "C"
