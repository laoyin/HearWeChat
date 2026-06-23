#include <jni.h>
#include <android/log.h>
#include <sys/stat.h>
#include <sys/types.h>

#include <cerrno>
#include <memory>
#include <sstream>
#include <string>

#ifdef HAS_MNN
#include <llm/llm.hpp>
#endif

#define LOG_TAG "MNN_JNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

std::string JStringToStdString(JNIEnv* env, jstring value) {
    if (value == nullptr) {
        return "";
    }
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) {
        return "";
    }
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

std::string JsonEscape(const std::string& input) {
    std::string escaped;
    escaped.reserve(input.size() + 16);
    for (char ch : input) {
        switch (ch) {
            case '\\':
                escaped += "\\\\";
                break;
            case '"':
                escaped += "\\\"";
                break;
            case '\n':
                escaped += "\\n";
                break;
            case '\r':
                escaped += "\\r";
                break;
            case '\t':
                escaped += "\\t";
                break;
            default:
                escaped += ch;
                break;
        }
    }
    return escaped;
}

std::string GetParentDir(const std::string& path) {
    const auto pos = path.find_last_of('/');
    if (pos == std::string::npos) {
        return "";
    }
    return path.substr(0, pos);
}

bool EnsureDirectory(const std::string& path) {
    if (path.empty()) {
        return false;
    }

    std::string current;
    current.reserve(path.size());

    for (size_t i = 0; i < path.size(); ++i) {
        current.push_back(path[i]);
        if (path[i] != '/' || current.size() == 1) {
            continue;
        }
        if (::mkdir(current.c_str(), 0755) != 0 && errno != EEXIST) {
            LOGE("Failed to create directory step: %s errno=%d", current.c_str(), errno);
            return false;
        }
    }

    if (::mkdir(path.c_str(), 0755) != 0 && errno != EEXIST) {
        LOGE("Failed to create directory: %s errno=%d", path.c_str(), errno);
        return false;
    }
    return true;
}

std::string BuildErrorJson(const std::string& error) {
    return std::string("{\"messages\":[],\"screen_state\":\"unknown\",\"confidence\":0.0,\"error\":\"") +
           JsonEscape(error) + "\"}";
}

#ifdef HAS_MNN
std::string BuildRuntimeConfigJson(const std::string& tmpPath) {
    std::ostringstream oss;
    oss << "{"
        << "\"tmp_path\":\"" << JsonEscape(tmpPath) << "\","
        << "\"async\":false,"
        << "\"use_mmap\":false,"
        << "\"backend\":\"cpu\","
        << "\"precision\":\"low\""
        << "}";
    return oss.str();
}

std::string BuildImagePrompt(const std::string& imagePath, const std::string& prompt) {
    std::ostringstream oss;
    oss << "<img>" << imagePath << "</img>\n" << prompt;
    return oss.str();
}

void LogPerf(const MNN::Transformer::Llm* llm, const char* stage) {
    if (llm == nullptr || llm->getContext() == nullptr) {
        return;
    }
    const auto* ctx = llm->getContext();
    LOGI(
        "%s finished status=%d prompt_len=%d gen_len=%d vision_us=%lld prefill_us=%lld decode_us=%lld",
        stage,
        static_cast<int>(ctx->status),
        ctx->prompt_len,
        ctx->gen_seq_len,
        static_cast<long long>(ctx->vision_us),
        static_cast<long long>(ctx->prefill_us),
        static_cast<long long>(ctx->decode_us)
    );
}
#endif

}  // namespace

#ifdef HAS_MNN
struct MnnContext {
    std::unique_ptr<MNN::Transformer::Llm> llm;
    std::string configPath;
    std::string modelDir;
    std::string tmpDir;
    int maxNewTokens = 512;
};
#else
struct MnnContext {
    bool initialized = false;
};
#endif

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_hearwechat_engine_MnnEngine_nativeInit(JNIEnv* env, jobject /* thiz */, jstring modelPath) {
    const std::string configPath = JStringToStdString(env, modelPath);
    LOGI("nativeInit configPath=%s", configPath.c_str());

#ifdef HAS_MNN
    if (configPath.empty()) {
        LOGE("nativeInit failed: empty config path");
        return 0;
    }

    auto* rawLlm = MNN::Transformer::Llm::createLLM(configPath);
    if (rawLlm == nullptr) {
        LOGE("createLLM failed for config: %s", configPath.c_str());
        return 0;
    }

    auto ctx = std::make_unique<MnnContext>();
    ctx->llm.reset(rawLlm);
    ctx->configPath = configPath;
    ctx->modelDir = GetParentDir(configPath);
    ctx->tmpDir = ctx->modelDir + "/tmp";

    if (!EnsureDirectory(ctx->tmpDir)) {
        LOGW("tmp directory creation failed, continuing without guaranteed tmp path: %s", ctx->tmpDir.c_str());
    }

    const std::string runtimeConfig = BuildRuntimeConfigJson(ctx->tmpDir);
    LOGI("Applying runtime config: %s", runtimeConfig.c_str());
    ctx->llm->set_config(runtimeConfig);
    LOGI("Dumped config after set_config: %s", ctx->llm->dump_config().c_str());

    if (!ctx->llm->load()) {
        LOGE("llm->load() failed for config: %s", configPath.c_str());
        return 0;
    }

    LOGI("LLM loaded successfully. modelDir=%s tmpDir=%s", ctx->modelDir.c_str(), ctx->tmpDir.c_str());
    return reinterpret_cast<jlong>(ctx.release());
#else
    LOGW("MNN not available. Refusing native init for config: %s", configPath.c_str());
    return 0;
#endif
}

JNIEXPORT jstring JNICALL
Java_com_hearwechat_engine_MnnEngine_nativeRunInference(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jstring imagePath,
    jstring prompt
) {
    auto* ctx = reinterpret_cast<MnnContext*>(handle);
    if (ctx == nullptr) {
        const std::string error = "invalid native handle";
        LOGE("%s", error.c_str());
        return env->NewStringUTF(BuildErrorJson(error).c_str());
    }

    const std::string image = JStringToStdString(env, imagePath);
    const std::string promptText = JStringToStdString(env, prompt);

#ifdef HAS_MNN
    if (ctx->llm == nullptr) {
        const std::string error = "llm context not initialized";
        LOGE("%s", error.c_str());
        return env->NewStringUTF(BuildErrorJson(error).c_str());
    }
    if (image.empty()) {
        const std::string error = "image path is empty";
        LOGE("%s", error.c_str());
        return env->NewStringUTF(BuildErrorJson(error).c_str());
    }

    const std::string fullPrompt = BuildImagePrompt(image, promptText);
    LOGI("nativeRunInference image=%s prompt_size=%zu", image.c_str(), promptText.size());

    try {
        ctx->llm->reset();
        std::ostringstream output;
        ctx->llm->response(fullPrompt, &output, nullptr, ctx->maxNewTokens);
        const std::string result = output.str();
        LogPerf(ctx->llm.get(), "nativeRunInference");

        if (result.empty()) {
            const std::string error = "empty llm response";
            LOGW("%s", error.c_str());
            return env->NewStringUTF(BuildErrorJson(error).c_str());
        }

        LOGI("nativeRunInference produced %zu bytes", result.size());
        return env->NewStringUTF(result.c_str());
    } catch (const std::exception& e) {
        LOGE("nativeRunInference exception: %s", e.what());
        return env->NewStringUTF(BuildErrorJson(e.what()).c_str());
    } catch (...) {
        const std::string error = "unknown native exception during image inference";
        LOGE("%s", error.c_str());
        return env->NewStringUTF(BuildErrorJson(error).c_str());
    }
#else
    LOGW("Stub nativeRunInference image=%s", image.c_str());
    return env->NewStringUTF("{\"messages\":[],\"screen_state\":\"unknown\",\"confidence\":0.0}");
#endif
}

JNIEXPORT jstring JNICALL
Java_com_hearwechat_engine_MnnEngine_nativeRunTextInference(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jstring inputText
) {
    auto* ctx = reinterpret_cast<MnnContext*>(handle);
    if (ctx == nullptr) {
        LOGE("nativeRunTextInference failed: invalid native handle");
        return env->NewStringUTF("");
    }

    const std::string text = JStringToStdString(env, inputText);

#ifdef HAS_MNN
    if (ctx->llm == nullptr) {
        LOGE("nativeRunTextInference failed: llm context not initialized");
        return env->NewStringUTF("");
    }

    LOGI("nativeRunTextInference size=%zu", text.size());

    try {
        ctx->llm->reset();
        std::ostringstream output;
        ctx->llm->response(text, &output, nullptr, ctx->maxNewTokens);
        const std::string result = output.str();
        LogPerf(ctx->llm.get(), "nativeRunTextInference");
        return env->NewStringUTF(result.c_str());
    } catch (const std::exception& e) {
        LOGE("nativeRunTextInference exception: %s", e.what());
        return env->NewStringUTF("");
    } catch (...) {
        LOGE("nativeRunTextInference unknown native exception");
        return env->NewStringUTF("");
    }
#else
    LOGW("Stub nativeRunTextInference size=%zu", text.size());
    return env->NewStringUTF("stub text inference result");
#endif
}

JNIEXPORT void JNICALL
Java_com_hearwechat_engine_MnnEngine_nativeRelease(JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto* ctx = reinterpret_cast<MnnContext*>(handle);
    if (ctx == nullptr) {
        return;
    }

    delete ctx;
    LOGI("MNN context released");
}

}  // extern "C"
