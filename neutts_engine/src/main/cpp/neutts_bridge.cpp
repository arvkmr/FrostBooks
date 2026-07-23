#include <jni.h>

#include <android/log.h>
#include <dlfcn.h>
#include <ggml-backend.h>
#include <ggml-cpu.h>
#include <onnxruntime_cxx_api.h>
#include <onnxruntime_session_options_config_keys.h>
#include <llama.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdarg>
#include <cctype>
#include <cstdint>
#include <cstring>
#include <future>
#include <fstream>
#include <limits>
#include <memory>
#include <mutex>
#include <optional>
#include <random>
#include <sched.h>
#include <stdexcept>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>
#include <unistd.h>

namespace {

constexpr const char * kTag = "NeuTtsNative";
constexpr int32_t kContextSize = 2048;
constexpr int32_t kBatchSize = 512;
constexpr int32_t kHopLength = 480;
constexpr int32_t kLookForward = 5;
constexpr int32_t kLookBack = 50;
constexpr int32_t kOverlapFrames = 1;
constexpr int32_t kCodecXnnpackThreads = 2;

using Clock = std::chrono::steady_clock;
using ThreadpoolNewFunction = ggml_threadpool_t (*)(ggml_threadpool_params *);
using ThreadpoolFreeFunction = void (*)(ggml_threadpool_t);

ThreadpoolNewFunction threadpool_new_function = nullptr;
ThreadpoolFreeFunction threadpool_free_function = nullptr;
void * cpu_backend_library_handle = nullptr;

void log_error(const std::string & message) {
    __android_log_write(ANDROID_LOG_ERROR, kTag, message.c_str());
}

void log_info(const char * format, ...) {
    va_list args;
    va_start(args, format);
    __android_log_vprint(ANDROID_LOG_INFO, kTag, format, args);
    va_end(args);
}

void llama_android_log(enum ggml_log_level level, const char * text, void *) {
    if (level == GGML_LOG_LEVEL_ERROR) {
        __android_log_write(ANDROID_LOG_ERROR, "NeuTtsLlama", text);
    } else if (level == GGML_LOG_LEVEL_WARN) {
        __android_log_write(ANDROID_LOG_WARN, "NeuTtsLlama", text);
    }
}

void load_android_cpu_backend(const std::string & native_library_dir) {
    // Android may permit dlopen() from nativeLibraryDir while denying directory enumeration.
    // Score the same packaged variants as llama.cpp's Android example using explicit paths.
    constexpr std::array<const char *, 7> variants{
        "android_armv8.0_1",
        "android_armv8.2_1",
        "android_armv8.2_2",
        "android_armv8.6_1",
        "android_armv9.0_1",
        "android_armv9.2_1",
        "android_armv9.2_2",
    };
    int best_score = 0;
    std::string best_path;
    std::string best_variant;
    for (const char * variant : variants) {
        const std::string file_name = "libggml-cpu-" + std::string(variant) + ".so";
        const std::string path = native_library_dir + "/" + file_name;
        void * handle = dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL);
        std::string load_path = path;
        if (handle == nullptr) {
            // With modern APK native-lib packaging, libraries can be available through the
            // class-loader namespace by soname even when nativeLibraryDir has no real file.
            handle = dlopen(file_name.c_str(), RTLD_NOW | RTLD_LOCAL);
            load_path = file_name;
        }
        if (handle == nullptr) {
            log_info("CPU backend %s unavailable: %s", variant, dlerror());
            continue;
        }
        using ScoreFunction = int (*)();
        auto score = reinterpret_cast<ScoreFunction>(dlsym(handle, "ggml_backend_score"));
        const int value = score == nullptr ? 0 : score();
        dlclose(handle);
        log_info("CPU backend candidate %s score=%d", variant, value);
        if (value > best_score) {
            best_score = value;
            best_path = load_path;
            best_variant = variant;
        }
    }
    if (best_path.empty() || ggml_backend_load(best_path.c_str()) == nullptr) {
        throw std::runtime_error("Could not load a compatible llama.cpp CPU backend");
    }
    cpu_backend_library_handle = dlopen(best_path.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (cpu_backend_library_handle != nullptr) {
        threadpool_new_function = reinterpret_cast<ThreadpoolNewFunction>(
            dlsym(cpu_backend_library_handle, "ggml_threadpool_new")
        );
        threadpool_free_function = reinterpret_cast<ThreadpoolFreeFunction>(
            dlsym(cpu_backend_library_handle, "ggml_threadpool_free")
        );
    }
    log_info("Selected llama.cpp CPU backend %s (score=%d)", best_variant.c_str(), best_score);
}

std::vector<int> ranked_cpu_cores() {
    const long configured = sysconf(_SC_NPROCESSORS_CONF);
    if (configured <= 0) return {};
    std::vector<std::pair<int, int>> capacities;
    capacities.reserve(static_cast<size_t>(configured));
    for (int cpu = 0; cpu < configured && cpu < GGML_MAX_N_THREADS; ++cpu) {
        std::ifstream input("/sys/devices/system/cpu/cpu" + std::to_string(cpu) + "/cpu_capacity");
        int capacity = 0;
        input >> capacity;
        capacities.emplace_back(capacity, cpu);
    }
    std::stable_sort(capacities.begin(), capacities.end(), [](const auto & left, const auto & right) {
        if (left.first != right.first) return left.first > right.first;
        return left.second > right.second;
    });
    if (capacities.empty() || capacities.front().first <= 0) return {};
    std::vector<int> result;
    result.reserve(capacities.size());
    for (const auto & [capacity, cpu] : capacities) {
        (void) capacity;
        result.push_back(cpu);
    }
    return result;
}

enum class SynthesisStage : jint {
    TOKENIZING = 0,
    PREFILLING = 1,
    GENERATING = 2,
    DECODING = 3,
    STREAMING = 4,
};

class ProgressReporter {
public:
    ProgressReporter(JNIEnv * env, jobject callback, Clock::time_point started)
        : env_(env), callback_(callback), started_(started) {
        if (callback_ == nullptr) throw std::runtime_error("Progress callback is unavailable");
        jclass callback_class = env_->GetObjectClass(callback_);
        if (callback_class == nullptr) throw std::runtime_error("Progress callback class is unavailable");
        method_ = env_->GetMethodID(callback_class, "onProgress", "(IIJ)V");
        env_->DeleteLocalRef(callback_class);
        if (method_ == nullptr) throw std::runtime_error("Progress callback method is unavailable");
    }

    int64_t elapsed_ms() const {
        return std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - started_).count();
    }

    void report(SynthesisStage stage, int32_t generated_tokens) const {
        env_->CallVoidMethod(
            callback_, method_, static_cast<jint>(stage), static_cast<jint>(generated_tokens),
            static_cast<jlong>(elapsed_ms())
        );
        if (env_->ExceptionCheck()) throw std::runtime_error("Progress callback failed");
    }

private:
    JNIEnv * env_;
    jobject callback_;
    jmethodID method_ = nullptr;
    Clock::time_point started_;
};

void throw_java(JNIEnv * env, const char * class_name, const std::string & message) {
    if (env->ExceptionCheck()) return;
    jclass clazz = env->FindClass(class_name);
    if (clazz != nullptr) env->ThrowNew(clazz, message.c_str());
}

std::string jstring_utf8(JNIEnv * env, jstring value) {
    if (value == nullptr) return {};
    const char * chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) throw std::runtime_error("Could not read Java string");
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

std::vector<uint8_t> byte_array(JNIEnv * env, jbyteArray value) {
    if (value == nullptr) return {};
    const jsize length = env->GetArrayLength(value);
    std::vector<uint8_t> bytes(static_cast<size_t>(length));
    if (length > 0) {
        env->GetByteArrayRegion(value, 0, length, reinterpret_cast<jbyte *>(bytes.data()));
    }
    return bytes;
}

std::vector<int32_t> int_array(JNIEnv * env, jintArray value) {
    if (value == nullptr) return {};
    const jsize length = env->GetArrayLength(value);
    std::vector<int32_t> values(static_cast<size_t>(length));
    if (length > 0) env->GetIntArrayRegion(value, 0, length, values.data());
    return values;
}

std::vector<llama_token> tokenize(
    const llama_vocab * vocab,
    const std::string & text,
    bool add_special,
    bool parse_special
) {
    int32_t count = llama_tokenize(
        vocab, text.data(), static_cast<int32_t>(text.size()), nullptr, 0, add_special, parse_special
    );
    if (count == std::numeric_limits<int32_t>::min()) {
        throw std::runtime_error("Prompt is too large to tokenize");
    }
    if (count < 0) count = -count;
    std::vector<llama_token> tokens(static_cast<size_t>(count));
    const int32_t actual = llama_tokenize(
        vocab,
        text.data(),
        static_cast<int32_t>(text.size()),
        tokens.data(),
        count,
        add_special,
        parse_special
    );
    if (actual < 0) throw std::runtime_error("Could not tokenize NeuTTS prompt");
    tokens.resize(static_cast<size_t>(actual));
    return tokens;
}

std::string token_piece(const llama_vocab * vocab, llama_token token) {
    std::vector<char> buffer(64);
    int32_t size = llama_token_to_piece(
        vocab, token, buffer.data(), static_cast<int32_t>(buffer.size()), 0, true
    );
    if (size < 0) {
        buffer.resize(static_cast<size_t>(-size));
        size = llama_token_to_piece(
            vocab, token, buffer.data(), static_cast<int32_t>(buffer.size()), 0, true
        );
    }
    if (size < 0) throw std::runtime_error("Could not decode generated token");
    return std::string(buffer.data(), static_cast<size_t>(size));
}

int32_t speech_index(const std::string & piece) {
    constexpr const char * prefix = "<|speech_";
    constexpr size_t prefix_size = 9;
    if (piece.size() <= prefix_size + 2 || piece.compare(0, prefix_size, prefix) != 0 ||
        piece.compare(piece.size() - 2, 2, "|>") != 0) {
        return -1;
    }
    const std::string number = piece.substr(prefix_size, piece.size() - prefix_size - 2);
    if (number.empty() || !std::all_of(number.begin(), number.end(), [](unsigned char c) {
            return std::isdigit(c) != 0;
        })) {
        return -1;
    }
    try {
        const long parsed = std::stol(number);
        if (parsed < 0 || parsed > std::numeric_limits<int32_t>::max()) return -1;
        return static_cast<int32_t>(parsed);
    } catch (...) {
        return -1;
    }
}

float overlap_weight(size_t index, size_t frame_size) {
    const float t = static_cast<float>(index + 1) / static_cast<float>(frame_size + 1);
    return 0.5f - std::abs(t - 0.5f);
}

class StreamingOverlapAdd {
public:
    explicit StreamingOverlapAdd(size_t stride) : stride_(stride) {}

    std::vector<float> push(const std::vector<float> & frame, bool final) {
        if (frame.empty()) return {};
        if (!has_previous_) {
            has_previous_ = true;
            previous_size_ = frame.size();
            const size_t output_size = final ? frame.size() : std::min(stride_, frame.size());
            std::vector<float> output(output_size);
            for (size_t i = 0; i < output_size; ++i) {
                const float weight = overlap_weight(i, frame.size());
                output[i] = frame[i] * weight / weight;
            }
            if (!final && frame.size() > stride_) {
                tail_.assign(frame.begin() + static_cast<std::ptrdiff_t>(stride_), frame.end());
            }
            if (final) reset();
            return output;
        }

        if (!final && frame.size() < stride_) {
            throw std::runtime_error("NeuCodec streaming frame is shorter than its stride");
        }
        const size_t output_size = final ? std::max(tail_.size(), frame.size()) : stride_;
        std::vector<float> output(output_size);
        for (size_t i = 0; i < output_size; ++i) {
            const bool has_previous = i < tail_.size();
            const bool has_current = i < frame.size();
            float weighted = 0.0f;
            float weights = 0.0f;
            if (has_previous) {
                const size_t previous_index = previous_size_ - tail_.size() + i;
                const float weight = overlap_weight(previous_index, previous_size_);
                weighted += tail_[i] * weight;
                weights += weight;
            }
            if (has_current) {
                const float weight = overlap_weight(i, frame.size());
                weighted += frame[i] * weight;
                weights += weight;
            }
            if (weights <= 0.0f) throw std::runtime_error("Invalid overlap-add weights");
            output[i] = weighted / weights;
        }

        previous_size_ = frame.size();
        tail_.clear();
        if (!final && frame.size() > stride_) {
            tail_.assign(frame.begin() + static_cast<std::ptrdiff_t>(stride_), frame.end());
        }
        if (final) reset();
        return output;
    }

private:
    void reset() {
        tail_.clear();
        previous_size_ = 0;
        has_previous_ = false;
    }

    size_t stride_;
    std::vector<float> tail_;
    size_t previous_size_ = 0;
    bool has_previous_ = false;
};

struct CodecWindowResult {
    std::vector<float> samples;
    size_t sample_start;
    size_t sample_count;
    bool final;
    int64_t codec_ms;
};

int64_t elapsed_millis(Clock::time_point started) {
    return std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - started).count();
}

class ScopedThreadAffinity {
public:
    explicit ScopedThreadAffinity(const std::vector<int> & cores) {
        if (cores.empty() || sched_getaffinity(0, sizeof(original_), &original_) != 0) return;
        cpu_set_t requested;
        CPU_ZERO(&requested);
        for (int cpu : cores) CPU_SET(cpu, &requested);
        restore_ = sched_setaffinity(0, sizeof(requested), &requested) == 0;
    }

    ~ScopedThreadAffinity() {
        if (restore_) sched_setaffinity(0, sizeof(original_), &original_);
    }

    ScopedThreadAffinity(const ScopedThreadAffinity &) = delete;
    ScopedThreadAffinity & operator=(const ScopedThreadAffinity &) = delete;

private:
    cpu_set_t original_{};
    bool restore_ = false;
};

class Engine {
public:
    Engine(
        const std::string & gguf_path,
        const std::string & codec_path,
        const std::string & native_library_dir
    ) {
        static std::once_flag backend_once;
        std::call_once(backend_once, [&native_library_dir] {
            llama_log_set(llama_android_log, nullptr);
            log_info("Loading llama.cpp CPU backends from %s", native_library_dir.c_str());
            load_android_cpu_backend(native_library_dir);
            llama_backend_init();
        });

        try {
            log_info("Loading NeuTTS model and NeuCodec session");
            const auto load_started = Clock::now();
            llama_model_params model_params = llama_model_default_params();
            model_params.n_gpu_layers = 0;
            model_ = llama_model_load_from_file(gguf_path.c_str(), model_params);
            if (model_ == nullptr) throw std::runtime_error("Could not load the NeuTTS GGUF model");

            llama_context_params context_params = llama_context_default_params();
            context_params.n_ctx = kContextSize;
            context_params.n_batch = kBatchSize;
            context_params.n_ubatch = kBatchSize;
            context_params.n_seq_max = 1;
            context_params.n_threads = 4;
            context_params.n_threads_batch = 4;
            context_params.embeddings = false;
            context_params.offload_kqv = false;
            context_params.abort_callback = [](void * data) -> bool {
                return static_cast<Engine *>(data)->cancelled_.load(std::memory_order_relaxed);
            };
            context_params.abort_callback_data = this;
            context_ = llama_init_from_model(model_, context_params);
            if (context_ == nullptr) throw std::runtime_error("Could not create the NeuTTS llama context");
            ranked_cores_ = ranked_cpu_cores();
            if (ranked_cores_.size() >= 6) {
                codec_cores_.assign(ranked_cores_.begin() + 4, ranked_cores_.begin() + 6);
            }

            Ort::SessionOptions options;
            options.SetExecutionMode(ExecutionMode::ORT_SEQUENTIAL);
            options.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_ENABLE_ALL);
            options.AddConfigEntry(kOrtSessionOptionsConfigAllowIntraOpSpinning, "0");
            // XNNPACK owns its thread pool. Keep ORT's pool single-threaded so the
            // two pools do not compete with llama.cpp's generation workers.
            options.SetIntraOpNumThreads(1);
            options.SetInterOpNumThreads(1);
            options.AppendExecutionProvider(
                "XNNPACK",
                {{"intra_op_num_threads", std::to_string(kCodecXnnpackThreads)}}
            );
            log_info("NeuCodec XNNPACK enabled with %d threads", kCodecXnnpackThreads);
            {
                // XNNPACK creates its workers with the calling thread's affinity mask.
                ScopedThreadAffinity codec_affinity(codec_cores_);
                codec_ = std::make_unique<Ort::Session>(ort_env(), codec_path.c_str(), options);
            }
            validate_codec();

            vocab_ = llama_model_get_vocab(model_);
            const auto stop_tokens = tokenize(vocab_, "<|SPEECH_GENERATION_END|>", false, true);
            if (stop_tokens.size() != 1) {
                throw std::runtime_error("NeuTTS end token is missing from the GGUF vocabulary");
            }
            stop_token_ = stop_tokens.front();
            const auto load_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                Clock::now() - load_started
            ).count();
            log_info("NeuTTS engine ready in %lld ms", static_cast<long long>(load_ms));
        } catch (...) {
            cleanup();
            throw;
        }
    }

    ~Engine() { cleanup(); }

    Engine(const Engine &) = delete;
    Engine & operator=(const Engine &) = delete;

    void cancel() { cancelled_.store(true, std::memory_order_relaxed); }

    std::vector<int64_t> synthesize(
        JNIEnv * env,
        const std::string & prompt,
        const std::vector<int32_t> & reference_codes,
        float temperature,
        int32_t top_k,
        int64_t seed,
        int32_t threads,
        int32_t codec_frames_per_chunk,
        jobject sink,
        jobject progress_callback
    ) {
        std::lock_guard<std::mutex> lock(synthesis_mutex_);
        const auto started = Clock::now();
        ProgressReporter progress(env, progress_callback, started);
        cancelled_.store(false, std::memory_order_relaxed);
        if (reference_codes.empty()) throw std::invalid_argument("Speaker reference is empty");
        if (threads < 1 || threads > 6) {
            throw std::invalid_argument("Thread count must be between 1 and 6");
        }
        if (codec_frames_per_chunk != 25 && codec_frames_per_chunk != 50) {
            throw std::invalid_argument("Codec frames per chunk must be 25 or 50");
        }
        configure_threadpool(threads);
        llama_memory_clear(llama_get_memory(context_), true);

        progress.report(SynthesisStage::TOKENIZING, 0);
        const auto prompt_tokens = tokenize(vocab_, prompt, true, true);
        const int32_t context_capacity = static_cast<int32_t>(llama_n_ctx(context_));
        if (prompt_tokens.empty() || static_cast<int32_t>(prompt_tokens.size()) > context_capacity - 50) {
            throw std::invalid_argument("Text and speaker prompt leave fewer than 50 generation tokens");
        }
        log_info(
            "Synthesis started: prompt_tokens=%zu reference_codes=%zu threads=%d "
            "codec_frames=%d temperature=%.2f top_k=%d seed=%lld",
            prompt_tokens.size(), reference_codes.size(), threads, codec_frames_per_chunk,
            temperature, top_k,
            static_cast<long long>(seed)
        );

        for (size_t offset = 0; offset < prompt_tokens.size(); offset += kBatchSize) {
            check_cancelled();
            progress.report(SynthesisStage::PREFILLING, 0);
            const int32_t count = static_cast<int32_t>(
                std::min(prompt_tokens.size() - offset, static_cast<size_t>(kBatchSize))
            );
            llama_batch batch = llama_batch_get_one(
                const_cast<llama_token *>(prompt_tokens.data() + offset), count
            );
            const int32_t status = llama_decode(context_, batch);
            if (status == 2 && cancelled_.load()) throw_cancelled();
            if (status != 0) throw std::runtime_error("llama.cpp failed while decoding the NeuTTS prompt");
            log_info(
                "Prompt prefill: %zu/%zu tokens in %lld ms",
                std::min(offset + static_cast<size_t>(count), prompt_tokens.size()),
                prompt_tokens.size(), static_cast<long long>(progress.elapsed_ms())
            );
        }
        const int64_t prefill_ms = elapsed_millis(started);

        const uint32_t sampler_seed = seed < 0 ? std::random_device{}() : static_cast<uint32_t>(seed);
        llama_sampler * sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
        if (sampler == nullptr) throw std::runtime_error("Could not create the NeuTTS sampler");
        struct SamplerGuard {
            llama_sampler * value;
            ~SamplerGuard() { llama_sampler_free(value); }
        } sampler_guard{sampler};
        llama_sampler_chain_add(sampler, llama_sampler_init_top_k(top_k));
        llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(sampler, llama_sampler_init_dist(sampler_seed));

        jclass sink_class = env->GetObjectClass(sink);
        if (sink_class == nullptr) throw std::runtime_error("PCM sink is unavailable");
        jmethodID on_chunk = env->GetMethodID(sink_class, "onChunk", "([B)Z");
        env->DeleteLocalRef(sink_class);
        if (on_chunk == nullptr) throw std::runtime_error("PCM sink callback is unavailable");

        int64_t first_audio_ms = -1;
        int64_t first_chunk_bytes = 0;
        int64_t audio_bytes = 0;
        int64_t generation_us = 0;
        int64_t codec_ms = 0;
        int64_t postprocess_us = 0;
        int64_t sink_wait_us = 0;
        int32_t generated_count = 0;
        std::vector<int32_t> all_codes = reference_codes;
        size_t decoded_token_index = reference_codes.size();
        const size_t stride_samples = static_cast<size_t>(codec_frames_per_chunk) * kHopLength;
        StreamingOverlapAdd overlap(stride_samples);
        std::optional<std::future<CodecWindowResult>> pending_codec;
        std::vector<uint8_t> pcm;
        const int32_t max_generated = context_capacity - static_cast<int32_t>(prompt_tokens.size());
        progress.report(SynthesisStage::GENERATING, 0);

        auto emit = [&](const std::vector<float> & samples) {
            if (samples.empty()) return;
            check_cancelled();
            const auto postprocess_started = Clock::now();
            pcm.resize(samples.size() * 2);
            for (size_t i = 0; i < samples.size(); ++i) {
                const float clamped = std::max(-1.0f, std::min(1.0f, samples[i]));
                const int16_t value = static_cast<int16_t>(std::lrint(clamped * 32767.0f));
                pcm[i * 2] = static_cast<uint8_t>(value & 0xff);
                pcm[i * 2 + 1] = static_cast<uint8_t>((static_cast<uint16_t>(value) >> 8) & 0xff);
            }
            jbyteArray chunk = env->NewByteArray(static_cast<jsize>(pcm.size()));
            if (chunk == nullptr) throw std::bad_alloc();
            env->SetByteArrayRegion(
                chunk, 0, static_cast<jsize>(pcm.size()), reinterpret_cast<const jbyte *>(pcm.data())
            );
            postprocess_us += std::chrono::duration_cast<std::chrono::microseconds>(
                Clock::now() - postprocess_started
            ).count();
            if (first_audio_ms < 0) {
                first_audio_ms = elapsed_millis(started);
                first_chunk_bytes = static_cast<int64_t>(pcm.size());
                log_info("First PCM ready in %lld ms", static_cast<long long>(first_audio_ms));
            }
            progress.report(SynthesisStage::STREAMING, generated_count);
            const auto sink_started = Clock::now();
            const jboolean keep_going = env->CallBooleanMethod(sink, on_chunk, chunk);
            sink_wait_us += std::chrono::duration_cast<std::chrono::microseconds>(
                Clock::now() - sink_started
            ).count();
            env->DeleteLocalRef(chunk);
            if (env->ExceptionCheck()) throw std::runtime_error("PCM sink callback failed");
            audio_bytes += static_cast<int64_t>(pcm.size());
            if (keep_going != JNI_TRUE) {
                cancelled_.store(true, std::memory_order_relaxed);
                throw_cancelled();
            }
        };

        auto submit_codec = [&](std::vector<int32_t> window,
                                size_t sample_start,
                                size_t sample_count,
                                bool final) {
            if (pending_codec.has_value()) {
                throw std::runtime_error("NeuCodec already has a pending streaming window");
            }
            pending_codec.emplace(std::async(
                std::launch::async,
                [this, window = std::move(window), sample_start, sample_count, final]() mutable {
                    ScopedThreadAffinity codec_affinity(codec_cores_);
                    const auto decode_started = Clock::now();
                    std::vector<float> decoded = decode(window);
                    return CodecWindowResult{
                        std::move(decoded),
                        sample_start,
                        sample_count,
                        final,
                        elapsed_millis(decode_started),
                    };
                }
            ));
        };

        auto collect_codec = [&](bool wait) -> bool {
            if (!pending_codec.has_value()) return false;
            if (!wait && pending_codec->wait_for(std::chrono::milliseconds(0)) !=
                std::future_status::ready) {
                return false;
            }
            CodecWindowResult result = pending_codec->get();
            pending_codec.reset();
            codec_ms += result.codec_ms;
            log_info(
                result.final ? "Final NeuCodec window: %zu samples in %lld ms"
                             : "NeuCodec window: %zu samples in %lld ms",
                result.samples.size(), static_cast<long long>(result.codec_ms)
            );
            const auto process_started = Clock::now();
            if (result.sample_start >= result.samples.size()) {
                throw std::runtime_error("NeuCodec returned too few samples for the streaming window");
            }
            const size_t available = result.samples.size() - result.sample_start;
            const size_t count = result.final ? available : std::min(available, result.sample_count);
            std::vector<float> frame(
                result.samples.begin() + static_cast<std::ptrdiff_t>(result.sample_start),
                result.samples.begin() + static_cast<std::ptrdiff_t>(result.sample_start + count)
            );
            std::vector<float> output = overlap.push(frame, result.final);
            postprocess_us += std::chrono::duration_cast<std::chrono::microseconds>(
                Clock::now() - process_started
            ).count();
            emit(output);
            return true;
        };

        for (int32_t step = 0; step < max_generated; ++step) {
            check_cancelled();
            const auto sample_started = Clock::now();
            const llama_token token = llama_sampler_sample(sampler, context_, -1);
            if (token == stop_token_ || llama_vocab_is_eog(vocab_, token)) break;
            const std::string piece = token_piece(vocab_, token);
            const int32_t code = speech_index(piece);
            if (code < 0) throw std::runtime_error("NeuTTS generated a non-speech token: " + piece);
            all_codes.push_back(code);
            ++generated_count;
            generation_us += std::chrono::duration_cast<std::chrono::microseconds>(
                Clock::now() - sample_started
            ).count();
            if (generated_count == 1 || generated_count % 25 == 0) {
                progress.report(SynthesisStage::GENERATING, generated_count);
            }
            if (generated_count == 1 || generated_count % 100 == 0) {
                log_info(
                    "Generated %d acoustic tokens in %lld ms",
                    generated_count, static_cast<long long>(progress.elapsed_ms())
                );
            }

            if (all_codes.size() - decoded_token_index >=
                static_cast<size_t>(codec_frames_per_chunk + kLookForward)) {
                progress.report(SynthesisStage::DECODING, generated_count);
                // Keep only one codec job in flight. Usually it has already completed
                // while llama.cpp generated the next 25 acoustic tokens.
                collect_codec(true);
                const size_t tokens_start = decoded_token_index >
                    static_cast<size_t>(kLookBack + kOverlapFrames)
                    ? decoded_token_index - kLookBack - kOverlapFrames
                    : 0;
                const size_t tokens_end = std::min(
                    all_codes.size(),
                    decoded_token_index + codec_frames_per_chunk + kLookForward + kOverlapFrames
                );
                const size_t sample_start = (decoded_token_index - tokens_start) * kHopLength;
                const size_t sample_end = sample_start +
                    static_cast<size_t>(codec_frames_per_chunk + 2 * kOverlapFrames) * kHopLength;
                std::vector<int32_t> window(all_codes.begin() + tokens_start, all_codes.begin() + tokens_end);
                submit_codec(std::move(window), sample_start, sample_end - sample_start, false);
                decoded_token_index += codec_frames_per_chunk;
            }

            llama_token next = token;
            llama_batch batch = llama_batch_get_one(&next, 1);
            const auto token_decode_started = Clock::now();
            const int32_t status = llama_decode(context_, batch);
            generation_us += std::chrono::duration_cast<std::chrono::microseconds>(
                Clock::now() - token_decode_started
            ).count();
            if (status == 2 && cancelled_.load()) throw_cancelled();
            if (status != 0) throw std::runtime_error("llama.cpp failed while generating speech tokens");
            collect_codec(false);
        }

        collect_codec(true);
        const size_t remaining = all_codes.size() - decoded_token_index;
        if (remaining > 0) {
            progress.report(SynthesisStage::DECODING, generated_count);
            const size_t desired = static_cast<size_t>(kLookBack + kOverlapFrames) + remaining;
            const size_t tokens_start = all_codes.size() > desired ? all_codes.size() - desired : 0;
            const int64_t raw_sample_start = static_cast<int64_t>(
                all_codes.size() - tokens_start - remaining
            ) - kOverlapFrames;
            const size_t sample_start = static_cast<size_t>(std::max<int64_t>(0, raw_sample_start)) * kHopLength;
            std::vector<int32_t> window(all_codes.begin() + tokens_start, all_codes.end());
            submit_codec(std::move(window), sample_start, 0, true);
            collect_codec(true);
        }

        if (generated_count == 0 || audio_bytes == 0) {
            throw std::runtime_error("NeuTTS produced no playable speech");
        }
        const int64_t synthesis_ms = elapsed_millis(started);
        const int64_t generation_ms = generation_us / 1'000;
        const int64_t postprocess_ms = postprocess_us / 1'000;
        const int64_t sink_wait_ms = sink_wait_us / 1'000;
        const int64_t compute_ms = std::max<int64_t>(0, synthesis_ms - sink_wait_ms);
        log_info(
            "Synthesis complete: tokens=%d pcm_bytes=%lld total_ms=%lld compute_ms=%lld "
            "prefill_ms=%lld generation_ms=%lld codec_ms=%lld postprocess_ms=%lld sink_wait_ms=%lld",
            generated_count, static_cast<long long>(audio_bytes), static_cast<long long>(synthesis_ms)
            , static_cast<long long>(compute_ms), static_cast<long long>(prefill_ms)
            , static_cast<long long>(generation_ms), static_cast<long long>(codec_ms)
            , static_cast<long long>(postprocess_ms), static_cast<long long>(sink_wait_ms)
        );
        return {
            generated_count,
            first_audio_ms,
            synthesis_ms,
            audio_bytes,
            compute_ms,
            prefill_ms,
            generation_ms,
            codec_ms,
            postprocess_ms,
            sink_wait_ms,
            first_chunk_bytes,
        };
    }

private:
    void configure_threadpool(int32_t threads) {
        llama_set_n_threads(context_, threads, threads);
        if (threadpool_new_function == nullptr || threadpool_free_function == nullptr) {
            log_info("llama.cpp explicit threadpool unavailable; using %d scheduler-managed threads", threads);
            return;
        }
        if (llama_threadpool_ != nullptr && llama_threadpool_threads_ == threads) return;
        if (llama_threadpool_ != nullptr) {
            llama_detach_threadpool(context_);
            threadpool_free_function(llama_threadpool_);
            llama_threadpool_ = nullptr;
        }

        ggml_threadpool_params params = ggml_threadpool_params_default(threads);
        // Autoregressive decode launches a tiny graph for every 20 ms acoustic token.
        // Aggressive polling avoids repeated worker sleep/wake latency during synthesis.
        params.poll = 100;
        std::vector<int> selected;
        if (ranked_cores_.size() >= static_cast<size_t>(threads)) {
            selected.assign(ranked_cores_.begin(), ranked_cores_.begin() + threads);
            std::sort(selected.begin(), selected.end());
            for (int cpu : selected) params.cpumask[cpu] = true;
            params.strict_cpu = true;
        }
        llama_threadpool_ = threadpool_new_function(&params);
        if (llama_threadpool_ == nullptr) {
            throw std::runtime_error("Could not create the optimized llama.cpp threadpool");
        }
        llama_threadpool_threads_ = threads;
        llama_attach_threadpool(context_, llama_threadpool_, nullptr);
        std::string core_list;
        for (int cpu : selected) {
            if (!core_list.empty()) core_list += ',';
            core_list += std::to_string(cpu);
        }
        log_info(
            "llama.cpp threadpool configured: threads=%d cores=%s",
            threads,
            core_list.empty() ? "scheduler" : core_list.c_str()
        );
    }

    void cleanup() noexcept {
        codec_.reset();
        if (context_ != nullptr) {
            if (llama_threadpool_ != nullptr) llama_detach_threadpool(context_);
            llama_free(context_);
            context_ = nullptr;
        }
        if (llama_threadpool_ != nullptr && threadpool_free_function != nullptr) {
            threadpool_free_function(llama_threadpool_);
            llama_threadpool_ = nullptr;
        }
        if (model_ != nullptr) {
            llama_model_free(model_);
            model_ = nullptr;
        }
    }

    static Ort::Env & ort_env() {
        static Ort::Env env(ORT_LOGGING_LEVEL_WARNING, "neutts");
        return env;
    }

    void validate_codec() {
        if (codec_->GetInputCount() != 1 || codec_->GetOutputCount() != 1) {
            throw std::runtime_error("NeuCodec must have exactly one input and one output");
        }
        Ort::AllocatorWithDefaultOptions allocator;
        auto input_name = codec_->GetInputNameAllocated(0, allocator);
        if (std::strcmp(input_name.get(), "codes") != 0) {
            throw std::runtime_error("NeuCodec input must be named 'codes'");
        }
        input_name_ = input_name.get();
        auto output_name = codec_->GetOutputNameAllocated(0, allocator);
        output_name_ = output_name.get();
        const auto input_info = codec_->GetInputTypeInfo(0).GetTensorTypeAndShapeInfo();
        if (input_info.GetElementType() != ONNX_TENSOR_ELEMENT_DATA_TYPE_INT32) {
            throw std::runtime_error("NeuCodec input must be int32");
        }
        if (input_info.GetShape().size() != 3) {
            throw std::runtime_error("NeuCodec input must have rank 3");
        }
        const auto output_info = codec_->GetOutputTypeInfo(0).GetTensorTypeAndShapeInfo();
        if (output_info.GetElementType() != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT) {
            throw std::runtime_error("NeuCodec output must be float32");
        }
    }

    std::vector<float> decode(const std::vector<int32_t> & codes) {
        check_cancelled();
        if (codes.empty()) return {};
        std::array<int64_t, 3> shape{1, 1, static_cast<int64_t>(codes.size())};
        Ort::MemoryInfo memory = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
        Ort::Value input = Ort::Value::CreateTensor<int32_t>(
            memory,
            const_cast<int32_t *>(codes.data()),
            codes.size(),
            shape.data(),
            shape.size()
        );
        const char * input_names[] = {input_name_.c_str()};
        const char * output_names[] = {output_name_.c_str()};
        auto outputs = codec_->Run(Ort::RunOptions{nullptr}, input_names, &input, 1, output_names, 1);
        check_cancelled();
        if (outputs.size() != 1 || !outputs[0].IsTensor()) {
            throw std::runtime_error("NeuCodec returned no audio tensor");
        }
        const auto info = outputs[0].GetTensorTypeAndShapeInfo();
        if (info.GetElementType() != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT) {
            throw std::runtime_error("NeuCodec returned non-float audio");
        }
        const size_t count = info.GetElementCount();
        const float * data = outputs[0].GetTensorData<float>();
        return std::vector<float>(data, data + count);
    }

    [[noreturn]] static void throw_cancelled() {
        throw std::runtime_error("__NEUTTS_CANCELLED__");
    }

    void check_cancelled() const {
        if (cancelled_.load(std::memory_order_relaxed)) throw_cancelled();
    }

    llama_model * model_ = nullptr;
    llama_context * context_ = nullptr;
    const llama_vocab * vocab_ = nullptr;
    llama_token stop_token_ = -1;
    ggml_threadpool_t llama_threadpool_ = nullptr;
    int32_t llama_threadpool_threads_ = 0;
    std::vector<int> ranked_cores_;
    std::vector<int> codec_cores_;
    std::unique_ptr<Ort::Session> codec_;
    std::string input_name_;
    std::string output_name_;
    std::atomic<bool> cancelled_{false};
    std::mutex synthesis_mutex_;
};

Engine * from_handle(jlong handle) {
    if (handle == 0) throw std::invalid_argument("NeuTTS engine is not loaded");
    return reinterpret_cast<Engine *>(handle);
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_neuphonic_neutts_NeuTtsManager_nativeCreate(
    JNIEnv * env,
    jobject,
    jstring gguf_path,
    jstring codec_path,
    jstring native_library_dir
) {
    try {
        auto engine = std::make_unique<Engine>(
            jstring_utf8(env, gguf_path),
            jstring_utf8(env, codec_path),
            jstring_utf8(env, native_library_dir)
        );
        return reinterpret_cast<jlong>(engine.release());
    } catch (const Ort::Exception & error) {
        log_error(error.what());
        throw_java(env, "java/lang/IllegalStateException", std::string("NeuCodec load failed: ") + error.what());
    } catch (const std::bad_alloc &) {
        throw_java(env, "java/lang/OutOfMemoryError", "NeuTTS native model allocation failed");
    } catch (const std::exception & error) {
        log_error(error.what());
        throw_java(env, "java/lang/IllegalStateException", error.what());
    }
    return 0;
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_neuphonic_neutts_NeuTtsManager_nativeSynthesize(
    JNIEnv * env,
    jobject,
    jlong handle,
    jbyteArray prompt,
    jintArray reference_codes,
    jfloat temperature,
    jint top_k,
    jlong seed,
    jint threads,
    jint codec_frames_per_chunk,
    jobject sink,
    jobject progress
) {
    try {
        const auto prompt_bytes = byte_array(env, prompt);
        const std::string prompt_text(
            reinterpret_cast<const char *>(prompt_bytes.data()), prompt_bytes.size()
        );
        const auto metrics = from_handle(handle)->synthesize(
            env,
            prompt_text,
            int_array(env, reference_codes),
            temperature,
            top_k,
            seed,
            threads,
            codec_frames_per_chunk,
            sink,
            progress
        );
        jlongArray result = env->NewLongArray(static_cast<jsize>(metrics.size()));
        if (result == nullptr) throw std::bad_alloc();
        env->SetLongArrayRegion(result, 0, static_cast<jsize>(metrics.size()), metrics.data());
        return result;
    } catch (const std::bad_alloc &) {
        throw_java(env, "java/lang/OutOfMemoryError", "NeuTTS native synthesis allocation failed");
    } catch (const std::invalid_argument & error) {
        throw_java(env, "java/lang/IllegalArgumentException", error.what());
    } catch (const Ort::Exception & error) {
        log_error(error.what());
        throw_java(env, "java/lang/IllegalStateException", std::string("NeuCodec inference failed: ") + error.what());
    } catch (const std::exception & error) {
        if (std::strcmp(error.what(), "__NEUTTS_CANCELLED__") == 0) {
            throw_java(env, "java/util/concurrent/CancellationException", "NeuTTS synthesis cancelled");
        } else {
            log_error(error.what());
            throw_java(env, "java/lang/IllegalStateException", error.what());
        }
    }
    return nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_com_neuphonic_neutts_NeuTtsManager_nativeCancel(JNIEnv * env, jobject, jlong handle) {
    try {
        from_handle(handle)->cancel();
    } catch (const std::exception & error) {
        throw_java(env, "java/lang/IllegalStateException", error.what());
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_neuphonic_neutts_NeuTtsManager_nativeDestroy(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<Engine *>(handle);
}
