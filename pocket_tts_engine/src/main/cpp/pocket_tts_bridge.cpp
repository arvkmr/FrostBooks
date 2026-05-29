#include <jni.h>
#include <string>
#include <vector>
#include <android/log.h>
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <cmath>
#include <fstream>
#include <iostream>
#include <memory>
#include <sstream>
#include <algorithm>
#include <array>
#include <random>
#include <thread>
#include <mutex>
#include <map>
#include <unordered_map>
#include <cctype>
#include <cstring>
#include <limits>
#include <stdexcept>
#include <chrono>

// ONNX Runtime
#include "onnxruntime_cxx_api.h"

// SentencePiece
#include "sentencepiece_processor.h"

// Sonic
#include "sonic.h"

#define TAG "PocketTtsBridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// ============================================================================
//  Minimal JSON parser
// ============================================================================
struct Json {
    enum Type { Null_, Bool_, Number_, String_, Array_, Object_ };
    Type type = Null_;
    bool b = false;
    double n = 0;
    std::string s;
    std::vector<Json> a;
    std::map<std::string, Json> o;

    bool has(const std::string& key) const { return o.count(key) > 0; }
    const Json& at(const std::string& key) const {
        static Json nothing;
        auto it = o.find(key);
        return it == o.end() ? nothing : it->second;
    }
    int64_t asInt() const { return (int64_t) n; }
    double  asNum() const { return n; }
    bool    asBool() const { return b; }
    const std::string& asStr() const { return s; }
    bool isNull() const { return type == Null_; }
};

class JsonParser {
    const char* p_;
    const char* end_;
    void skipWs() {
        while (p_ < end_ && (*p_ == ' ' || *p_ == '\t' || *p_ == '\n' || *p_ == '\r')) ++p_;
    }
    Json parseValue() {
        skipWs();
        if (p_ >= end_) throw std::runtime_error("JSON: unexpected end");
        char c = *p_;
        if (c == '{') return parseObject();
        if (c == '[') return parseArray();
        if (c == '"') return parseString();
        if (c == 't' || c == 'f') return parseBool();
        if (c == 'n') return parseNull();
        if (c == '-' || (c >= '0' && c <= '9')) return parseNumber();
        throw std::runtime_error(std::string("JSON: invalid char '") + c + "'");
    }
    Json parseObject() {
        Json v; v.type = Json::Object_;
        ++p_;
        skipWs();
        if (p_ < end_ && *p_ == '}') { ++p_; return v; }
        while (true) {
            skipWs();
            if (p_ >= end_ || *p_ != '"') throw std::runtime_error("JSON: expected key");
            Json key = parseString();
            skipWs();
            if (p_ >= end_ || *p_ != ':') throw std::runtime_error("JSON: expected :");
            ++p_;
            Json val = parseValue();
            v.o[key.s] = std::move(val);
            skipWs();
            if (p_ < end_ && *p_ == ',') { ++p_; continue; }
            if (p_ < end_ && *p_ == '}') { ++p_; break; }
            throw std::runtime_error("JSON: expected , or }");
        }
        return v;
    }
    Json parseArray() {
        Json v; v.type = Json::Array_;
        ++p_;
        skipWs();
        if (p_ < end_ && *p_ == ']') { ++p_; return v; }
        while (true) {
            v.a.push_back(parseValue());
            skipWs();
            if (p_ < end_ && *p_ == ',') { ++p_; continue; }
            if (p_ < end_ && *p_ == ']') { ++p_; break; }
            throw std::runtime_error("JSON: expected , or ]");
        }
        return v;
    }
    Json parseString() {
        Json v; v.type = Json::String_;
        ++p_;
        while (p_ < end_ && *p_ != '"') {
            if (*p_ == '\\') {
                ++p_;
                if (p_ >= end_) throw std::runtime_error("JSON: bad escape");
                switch (*p_) {
                    case '"':  v.s.push_back('"');  break;
                    case '\\': v.s.push_back('\\'); break;
                    case '/':  v.s.push_back('/');  break;
                    case 'n':  v.s.push_back('\n'); break;
                    case 't':  v.s.push_back('\t'); break;
                    case 'r':  v.s.push_back('\r'); break;
                    case 'b':  v.s.push_back('\b'); break;
                    case 'f':  v.s.push_back('\f'); break;
                    case 'u':  p_ += 4; break;
                    default:   v.s.push_back(*p_);
                }
                ++p_;
            } else {
                v.s.push_back(*p_++);
            }
        }
        if (p_ < end_ && *p_ == '"') ++p_;
        return v;
    }
    Json parseBool() {
        Json v; v.type = Json::Bool_;
        if (p_ + 4 <= end_ && std::memcmp(p_, "true", 4) == 0)  { v.b = true;  p_ += 4; return v; }
        if (p_ + 5 <= end_ && std::memcmp(p_, "false", 5) == 0) { v.b = false; p_ += 5; return v; }
        throw std::runtime_error("JSON: bad bool");
    }
    Json parseNull() {
        Json v; v.type = Json::Null_;
        if (p_ + 4 <= end_ && std::memcmp(p_, "null", 4) == 0) { p_ += 4; return v; }
        throw std::runtime_error("JSON: bad null");
    }
    Json parseNumber() {
        Json v; v.type = Json::Number_;
        const char* start = p_;
        if (*p_ == '-') ++p_;
        while (p_ < end_ && ((*p_ >= '0' && *p_ <= '9') || *p_ == '.' ||
                             *p_ == 'e' || *p_ == 'E' || *p_ == '+' || *p_ == '-')) ++p_;
        v.n = std::stod(std::string(start, p_ - start));
        return v;
    }
public:
    static Json parse(const std::string& text) {
        JsonParser jp;
        jp.p_ = text.data();
        jp.end_ = text.data() + text.size();
        return jp.parseValue();
    }
};

// ============================================================================
//  Safetensors reader
// ============================================================================
struct SafetensorsTensor {
    std::vector<uint8_t>  data;
    std::vector<int64_t>  shape;
    std::string           dtype;
};

class SafetensorsFile {
public:
    bool open(const std::string& path) {
        file_.open(path, std::ios::binary);
        if (!file_) { LOGE("safetensors: cannot open %s", path.c_str()); return false; }
        uint64_t hlen = 0;
        file_.read(reinterpret_cast<char*>(&hlen), 8);
        if (hlen == 0 || hlen > 64ULL * 1024 * 1024) {
            LOGE("safetensors: implausible header length %llu", (unsigned long long) hlen);
            return false;
        }
        std::vector<char> hbuf(hlen);
        file_.read(hbuf.data(), hlen);
        header_ = std::string(hbuf.data(), hlen);
        try {
            header_json_ = JsonParser::parse(header_);
        } catch (const std::exception& e) {
            LOGE("safetensors: header parse failed: %s", e.what());
            return false;
        }
        data_start_ = 8 + hlen;
        return true;
    }
    std::vector<std::string> keys() const {
        std::vector<std::string> out;
        for (const auto& kv : header_json_.o) {
            if (kv.first == "__metadata__") continue;
            out.push_back(kv.first);
        }
        return out;
    }
    bool hasTensor(const std::string& name) const {
        return header_json_.has(name) && name != "__metadata__";
    }
    SafetensorsTensor load(const std::string& name) {
        if (!header_json_.has(name))
            throw std::runtime_error("safetensors: tensor not found: " + name);
        const Json& t = header_json_.at(name);
        SafetensorsTensor out;
        out.dtype = t.at("dtype").asStr();
        for (const auto& d : t.at("shape").a) out.shape.push_back(d.asInt());
        int64_t start = t.at("data_offsets").a[0].asInt();
        int64_t end   = t.at("data_offsets").a[1].asInt();
        out.data.resize((size_t)(end - start));
        file_.seekg((std::streamoff)(data_start_ + start));
        file_.read(reinterpret_cast<char*>(out.data.data()), end - start);
        return out;
    }
private:
    std::ifstream file_;
    std::string   header_;
    Json          header_json_;
    uint64_t      data_start_ = 0;
};

// ============================================================================
//  Bundle configuration
// ============================================================================
struct StateEntry {
    int                   index = 0;
    std::string           input_name;
    std::string           output_name;
    std::string           module;
    std::string           key;
    std::string           path;
    std::string           dtype;
    std::string           fill;
    std::vector<int64_t>  shape;
};

struct BundleConfig {
    int         sample_rate = 24000;
    double      frame_rate  = 12.5;
    int         samples_per_frame = 1920;
    int         latent_dim = 32;
    int         conditioning_dim = 1024;
    int         max_token_per_chunk = 50;
    bool        pad_with_spaces_for_short_inputs = false;
    bool        remove_semicolons = false;
    bool        insert_bos_before_voice = false;
    int         model_recommended_frames_after_eos = -1;
    std::string tokenizer_file = "tokenizer.model";
    std::string bos_before_voice_file;
    std::vector<std::string>  predefined_voices;
    std::vector<StateEntry>   flow_manifest;
    std::vector<StateEntry>   mimi_manifest;

    static std::vector<StateEntry> parseManifest(const Json& arr) {
        std::vector<StateEntry> out;
        if (arr.type != Json::Array_) return out;
        out.reserve(arr.a.size());
        for (const auto& e : arr.a) {
            StateEntry s;
            s.index       = (int) e.at("index").asInt();
            s.input_name  = e.at("input_name").asStr();
            s.output_name = e.at("output_name").asStr();
            s.module      = e.at("module").asStr();
            s.key         = e.at("key").asStr();
            s.path        = e.has("path") ? e.at("path").asStr() : (s.module + "/" + s.key);
            s.dtype       = e.at("dtype").asStr();
            s.fill        = e.at("fill").asStr();
            for (const auto& d : e.at("shape").a) s.shape.push_back(d.asInt());
            out.push_back(std::move(s));
        }
        std::sort(out.begin(), out.end(),
                  [](const StateEntry& x, const StateEntry& y) { return x.index < y.index; });
        return out;
    }

    bool loadFromFile(const std::string& path) {
        std::ifstream f(path);
        if (!f) { LOGE("bundle.json not found: %s", path.c_str()); return false; }
        std::stringstream ss;
        ss << f.rdbuf();
        try {
            Json j = JsonParser::parse(ss.str());
            sample_rate              = (int)    j.at("sample_rate").asInt();
            frame_rate               =          j.at("frame_rate").asNum();
            samples_per_frame        = (int)    j.at("samples_per_frame").asInt();
            latent_dim               = (int)    j.at("latent_dim").asInt();
            conditioning_dim         = (int)    j.at("conditioning_dim").asInt();
            max_token_per_chunk      = (int)    j.at("max_token_per_chunk").asInt();
            pad_with_spaces_for_short_inputs = j.at("pad_with_spaces_for_short_inputs").asBool();
            remove_semicolons        =          j.at("remove_semicolons").asBool();
            insert_bos_before_voice  =          j.has("insert_bos_before_voice")
                                                ? j.at("insert_bos_before_voice").asBool() : false;
            if (j.has("model_recommended_frames_after_eos") &&
                !j.at("model_recommended_frames_after_eos").isNull()) {
                model_recommended_frames_after_eos =
                        (int) j.at("model_recommended_frames_after_eos").asInt();
            }
            if (j.has("tokenizer_file"))      tokenizer_file        = j.at("tokenizer_file").asStr();
            if (j.has("bos_before_voice_file")) bos_before_voice_file = j.at("bos_before_voice_file").asStr();
            if (j.has("predefined_voices")) {
                for (const auto& v : j.at("predefined_voices").a) predefined_voices.push_back(v.asStr());
            }
            flow_manifest = parseManifest(j.at("flow_lm_state_manifest"));
            mimi_manifest = parseManifest(j.at("mimi_state_manifest"));
        } catch (const std::exception& e) {
            LOGE("bundle.json parse failed: %s", e.what());
            return false;
        }
        LOGI("Bundle loaded: sr=%d frame_rate=%.2f samples_per_frame=%d latent=%d cond=%d "
             "pad_short=%d remove_semi=%d ins_bos=%d rec_frames_after_eos=%d  flow_states=%zu mimi_states=%zu",
             sample_rate, frame_rate, samples_per_frame, latent_dim, conditioning_dim,
             (int)pad_with_spaces_for_short_inputs, (int)remove_semicolons,
             (int)insert_bos_before_voice, model_recommended_frames_after_eos,
             flow_manifest.size(), mimi_manifest.size());
        return true;
    }
};

// ============================================================================
//  StateBuffer helpers
// ============================================================================
static ONNXTensorElementDataType dtypeFromString(const std::string& dt) {
    if (dt == "float32") return ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT;
    if (dt == "int64")   return ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64;
    if (dt == "bool")    return ONNX_TENSOR_ELEMENT_DATA_TYPE_BOOL;
    if (dt == "float16") return ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT16;
    return ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT;
}
static size_t elemSize(ONNXTensorElementDataType t) {
    switch (t) {
        case ONNX_TENSOR_ELEMENT_DATA_TYPE_BOOL:    return 1;
        case ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64:   return 8;
        case ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT16: return 2;
        default:                                    return 4;
    }
}

struct StateBuffer {
    std::vector<int64_t>        shape;
    ONNXTensorElementDataType   type = ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT;
    std::vector<uint8_t>        data;
    int64_t numel() const {
        int64_t n = 1;
        for (int64_t d : shape) n *= d;
        return n;
    }
    size_t byteSize() const { return (size_t) numel() * elemSize(type); }
    void allocate() {
        data.assign(std::max((size_t) 1, byteSize()), 0);
    }
};

static void applyFill(StateBuffer& buf, const std::string& fill) {
    int64_t n = buf.numel();
    if (n == 0) return;
    if (fill == "zeros" || fill == "empty") return;
    if (fill == "nan") {
        if (buf.type == ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT) {
            float v = std::numeric_limits<float>::quiet_NaN();
            auto* p = reinterpret_cast<float*>(buf.data.data());
            for (int64_t i = 0; i < n; ++i) p[i] = v;
        }
        return;
    }
    if (fill == "ones") {
        switch (buf.type) {
            case ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT: {
                auto* p = reinterpret_cast<float*>(buf.data.data());
                for (int64_t i = 0; i < n; ++i) p[i] = 1.0f;
            } break;
            case ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64: {
                auto* p = reinterpret_cast<int64_t*>(buf.data.data());
                for (int64_t i = 0; i < n; ++i) p[i] = 1;
            } break;
            case ONNX_TENSOR_ELEMENT_DATA_TYPE_BOOL: {
                auto* p = buf.data.data();
                for (int64_t i = 0; i < n; ++i) p[i] = 1;
            } break;
            default: break;
        }
    }
}

static StateBuffer makeInitBuffer(const StateEntry& e) {
    StateBuffer b;
    b.shape = e.shape;
    b.type  = dtypeFromString(e.dtype);
    b.allocate();
    applyFill(b, e.fill);
    return b;
}

// Reset an existing StateBuffer to manifest-fresh values WITHOUT freeing or
// reallocating its backing store. Used to recycle Mimi decoder state across
// sentences (~16 MB of buffers that were previously reallocated every call).
static void resetBufferInPlace(StateBuffer& b, const StateEntry& e) {
    b.shape = e.shape;
    b.type  = dtypeFromString(e.dtype);
    size_t need = b.byteSize();
    if (b.data.size() < std::max((size_t) 1, need)) {
        b.data.resize(std::max((size_t) 1, need));
    }
    if (need > 0) std::memset(b.data.data(), 0, need);
    applyFill(b, e.fill);
}

static Ort::Value createTensorView(Ort::MemoryInfo& mi, StateBuffer& buf) {
    int64_t n = buf.numel();
    switch (buf.type) {
        case ONNX_TENSOR_ELEMENT_DATA_TYPE_BOOL:
            return Ort::Value::CreateTensor<bool>(
                    mi, reinterpret_cast<bool*>(buf.data.data()),
                    (size_t) n, buf.shape.data(), buf.shape.size());
        case ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64:
            return Ort::Value::CreateTensor<int64_t>(
                    mi, reinterpret_cast<int64_t*>(buf.data.data()),
                    (size_t) n, buf.shape.data(), buf.shape.size());
        default:
            return Ort::Value::CreateTensor<float>(
                    mi, reinterpret_cast<float*>(buf.data.data()),
                    (size_t) n, buf.shape.data(), buf.shape.size());
    }
}

static void absorbOutputIntoBuffer(StateBuffer& buf, Ort::Value& out) {
    auto info = out.GetTensorTypeAndShapeInfo();
    auto new_shape = info.GetShape();
    auto new_type  = info.GetElementType();
    int64_t n = info.GetElementCount();
    size_t need = (size_t) n * elemSize(new_type);
    buf.shape = new_shape;
    buf.type  = new_type;
    if (buf.data.size() < std::max((size_t) 1, need)) {
        buf.data.resize(std::max((size_t) 1, need));
    }
    if (need > 0) {
        void* src = out.GetTensorMutableData<void>();
        if (src) std::memcpy(buf.data.data(), src, need);
    }
}

static std::vector<int64_t> rowMajorStrides(const std::vector<int64_t>& shape) {
    std::vector<int64_t> str(shape.size(), 1);
    if (shape.empty()) return str;
    for (int i = (int) shape.size() - 2; i >= 0; --i) str[i] = str[i + 1] * shape[i + 1];
    return str;
}

static void copyLeadingRegion(const uint8_t* src, const std::vector<int64_t>& src_shape,
                              uint8_t* dst, const std::vector<int64_t>& dst_shape,
                              size_t bytes_per_elem) {
    if (src_shape.size() != dst_shape.size()) return;
    int ndim = (int) src_shape.size();
    std::vector<int64_t> copy_shape(ndim);
    for (int i = 0; i < ndim; ++i) copy_shape[i] = std::min(src_shape[i], dst_shape[i]);
    for (int64_t d : copy_shape) if (d == 0) return;

    auto ss = rowMajorStrides(src_shape);
    auto ds = rowMajorStrides(dst_shape);

    int contig_from = ndim;
    int64_t contig_elems = 1;
    for (int i = ndim - 1; i >= 0; --i) {
        if (src_shape[i] == dst_shape[i] && copy_shape[i] == src_shape[i]) {
            contig_from = i;
            contig_elems *= src_shape[i];
        } else break;
    }
    if (contig_from == 0) {
        std::memcpy(dst, src, (size_t)(contig_elems * bytes_per_elem));
        return;
    }
    std::vector<int64_t> idx(contig_from, 0);
    while (true) {
        int64_t so = 0, dof = 0;
        for (int i = 0; i < contig_from; ++i) { so += idx[i] * ss[i]; dof += idx[i] * ds[i]; }
        std::memcpy(dst + dof * bytes_per_elem, src + so * bytes_per_elem,
                    (size_t)(contig_elems * bytes_per_elem));
        int i = contig_from - 1;
        while (i >= 0) {
            ++idx[i];
            if (idx[i] < copy_shape[i]) break;
            idx[i] = 0;
            --i;
        }
        if (i < 0) break;
    }
}

static void adaptIntoBuffer(StateBuffer& target, const SafetensorsTensor& src) {
    size_t tgt_elem = elemSize(target.type);
    int64_t src_numel = 1;
    for (int64_t d : src.shape) src_numel *= d;
    int64_t tgt_numel = target.numel();

    if (src.shape == target.shape) {
        if (src.data.size() == (size_t)(src_numel * (int64_t)tgt_elem)) {
            std::memcpy(target.data.data(), src.data.data(), src.data.size());
        }
        return;
    }
    if (src_numel == tgt_numel &&
        src.data.size() == (size_t)(tgt_numel * (int64_t)tgt_elem)) {
        std::memcpy(target.data.data(), src.data.data(), src.data.size());
        return;
    }
    if (src.shape.size() == target.shape.size()) {
        copyLeadingRegion(src.data.data(), src.shape,
                          target.data.data(), target.shape, tgt_elem);
    }
}

// ============================================================================
//  Execution provider helpers
// ============================================================================
//
// Apply EPs to a SessionOptions in priority order. ORT delegates each operator
// to the first EP that can run it; ops no EP claims fall through to the
// default CPU EP. So the order of `providers` is the priority order.
//
// Each EP is wrapped in try/catch independently. A QNN failure (e.g. backend
// lib missing or graph has dynamic shapes the HTP can't compile) doesn't kill
// the session — we just log and skip, leaving NNAPI/XNNPACK/CPU to handle it.
//
// XNNPACK note: when XNNPACK is enabled, the session's IntraOpNumThreads must
// be 1 — XNNPACK runs its own thread pool sized via the `intra_op_num_threads`
// provider option. The caller is responsible for setting IntraOpNumThreads
// correctly before invoking this helper; we just hand XNNPACK its thread
// budget here.
// ============================================================================

#if __has_include("nnapi_provider_factory.h")
#  include "nnapi_provider_factory.h"
#  define POCKET_TTS_HAVE_NNAPI 1
#else
#  define POCKET_TTS_HAVE_NNAPI 0
#endif

static void applyExecutionProviders(Ort::SessionOptions& so,
                                    const std::vector<std::string>& providers,
                                    int xnnpackThreads,
                                    const char* sessionTag) {
    const bool isLmMain = std::string(sessionTag) == "lm_main";

    for (const auto& ep : providers) {
        try {

            if (ep == "xnnpack" || ep == "XNNPACK") {
                std::unordered_map<std::string, std::string> opts = {
                        {"intra_op_num_threads", std::to_string(xnnpackThreads)}
                };
                so.AppendExecutionProvider("XNNPACK", opts);
                LOGI("[%s] XNNPACK EP enabled (threads=%d)", sessionTag, xnnpackThreads);
            }

            else if (ep == "cpu" || ep == "CPU") {
                // Default EP — always present, no-op to register explicitly.
            }
            else {
                LOGI("[%s] Unknown EP '%s' — skipping", sessionTag, ep.c_str());
            }
        } catch (const Ort::Exception& e) {
            LOGE("[%s] EP '%s' failed: %s — falling through", sessionTag, ep.c_str(), e.what());
        } catch (const std::exception& e) {
            LOGE("[%s] EP '%s' failed: %s — falling through", sessionTag, ep.c_str(), e.what());
        }
    }
}

// ============================================================================
//  Engine
// ============================================================================
class PocketTtsEngine {
public:
    PocketTtsEngine() : env_(Ort::Env(ORT_LOGGING_LEVEL_WARNING, "PocketTTS")),
                        rng_(std::random_device{}()) {}

    bool initialize(const std::string& modelDir, bool useInt8,
                    const std::vector<std::string>& providers) {
        std::lock_guard<std::mutex> lock(engine_mutex_);
        try {
            model_dir_ = modelDir;
            if (!bundle_.loadFromFile(modelDir + "/bundle.json")) return false;

            // Adaptive thread budget. Most mid-range Android devices have
            // 4-8 cores in big.LITTLE configurations, but only the perf
            // cores are useful for ONNX matmul. A fixed thread count of 4
            // either oversubscribes (4-core devices) or wastes silicon
            // (8-core devices). Heuristic chosen to match the common
            // 4P+4E topology and avoid scheduling onto the little cores.
            unsigned hw = std::thread::hardware_concurrency();
            int threads;

                if      (hw <= 4) threads = 2;
                else if (hw <= 6) threads = 3;
                else if (hw <= 8) threads = 4;
                else              threads = std::min(6u, hw / 2);
                LOGI("Thread budget: %d (hw_concurrency=%u)", threads, hw);


            // XNNPACK manages its own intra-op thread pool. If we're using
            // it, the session's IntraOpNumThreads must be 1 or ORT and
            // XNNPACK fight over threads.
            const bool useXnnpack = std::find(providers.begin(), providers.end(),
                                              std::string("xnnpack")) != providers.end();
            const int sessionIntraOp = useXnnpack ? 1 : threads;

            Ort::SessionOptions so;
            so.SetIntraOpNumThreads(sessionIntraOp);
            so.SetInterOpNumThreads(1);
            so.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_ENABLE_ALL);
            applyExecutionProviders(so, providers, threads, "static");

            // The memory-pattern planner caches tensor shapes between Run()
            // calls. The LM has dynamic state shapes (current_end grows),
            // which causes the planner to repeatedly invalidate and rebuild
            // — net cost. Encoder/decoder don't have this problem so they
            // keep mem-pattern enabled.
            //
            // Same dynamic-shape property is what causes QNN HTP and NNAPI
            // to refuse lm_main outright; ORT logs a warning at session
            // construction and falls back to CPU/XNNPACK for those nodes.
            // That's expected and acceptable — XNNPACK on lm_main is still
            // the fastest CPU path we have.
            Ort::SessionOptions so_lm;
            so_lm.SetIntraOpNumThreads(sessionIntraOp);
            so_lm.SetInterOpNumThreads(1);
            so_lm.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_ENABLE_ALL);
            so_lm.DisableMemPattern();
            applyExecutionProviders(so_lm, providers, threads, "lm_main");

            std::string suffix = useInt8 ? "_int8.onnx" : ".onnx";
            std::string cond_path = modelDir + "/text_conditioner" + suffix;
            std::ifstream f_cond(cond_path);
            if (!f_cond.good()) cond_path = modelDir + "/text_conditioner.onnx";

            LOGI("Loading models from: %s (Quality: %s)",
                 modelDir.c_str(), useInt8 ? "int8" : "full");

            encoder_     = std::make_unique<Ort::Session>(env_,(modelDir+"/mimi_encoder"+suffix).c_str(),    so);    LOGI("encoder ok");
            decoder_     = std::make_unique<Ort::Session>(env_,(modelDir+"/mimi_decoder"+suffix).c_str(),    so);    LOGI("decoder ok");
            conditioner_ = std::make_unique<Ort::Session>(env_, cond_path.c_str(),                          so);    LOGI("conditioner ok");
            lm_main_     = std::make_unique<Ort::Session>(env_,(modelDir+"/flow_lm_main"+suffix).c_str(),    so_lm); LOGI("lm_main ok");
            lm_flow_     = std::make_unique<Ort::Session>(env_,(modelDir+"/flow_lm_flow"+suffix).c_str(),    so);    LOGI("lm_flow ok");



            Ort::AllocatorWithDefaultOptions allocator;

            auto name_ptr = lm_flow_->GetOutputNameAllocated(0, allocator);
            flow_output_name_ = name_ptr.get();   // copy into std::string

            LOGI("flow_lm_flow output name: %s", flow_output_name_.c_str());

            memory_info_ = Ort::MemoryInfo::CreateCpu(OrtDeviceAllocator, OrtMemTypeCPU);

            if (!sp_processor_.Load(modelDir + "/" + bundle_.tokenizer_file).ok()) {
                LOGE("Failed to load tokenizer: %s", bundle_.tokenizer_file.c_str());
                return false;
            }

            cacheSessionIO();
            sanityCheckManifestAgainstSession(bundle_.flow_manifest, *lm_main_, 2);
            sanityCheckManifestAgainstSession(bundle_.mimi_manifest, *decoder_,  1);

            loadBosBeforeVoiceIfRequested();

            lm_state_    = initState(bundle_.flow_manifest);
            voice_base_  = cloneState(lm_state_);
            voice_loaded_ = false;

            // Pre-allocate Mimi decoder state buffers ONCE. These total ~16 MB
            // (four 4 MB caches at [2,1,8,1000,64]). The original code did
            //     std::vector<StateBuffer> dec_state = initState(...)
            // inside runDecoder, which reallocated all 56 buffers per
            // sentence. We now keep them as a member and reset in place.
            dec_state_ = initState(bundle_.mimi_manifest);

            LOGI("Tokenizer loaded. BOS=%d EOS=%d", sp_processor_.bos_id(), sp_processor_.eos_id());
            return true;
        } catch (const std::exception& e) {
            LOGE("Init failed: %s", e.what());
            return false;
        }
    }

    // ========================================================================
    //  Voice cloning from a WAV file
    // ========================================================================
    //
    // Mirrors the Python reference's `encode_voice` + `_condition_with_voice_embeddings`:
    //
    //   1. Load WAV: read PCM samples, convert to float32 in [-1, 1], downmix
    //      to mono, resample to bundle.sample_rate (24000) if needed.
    //   2. Run mimi_encoder: audio tensor [1, 1, num_samples] -> embeddings
    //      tensor [1, num_frames, conditioning_dim].
    //   3. Prepend bos_before_voice embedding if the bundle requests it.
    //   4. Run flow_lm_main with sequence=empty and text_embeddings=voice_embeddings
    //      to populate the LM state with voice K/V.
    //   5. Snapshot that state as voice_base_ for use by future synthesize() calls.

    // ---- WAV reader ----
    // Supports uncompressed PCM WAVE files only: 16-bit int, 24-bit int, 32-bit int,
    // and 32-bit float, mono or stereo. Rejects compressed formats (MP3, FLAC, ADPCM).
    // Returns mono samples in [-1, 1] and the source sample rate.
    static bool readWavFile(const std::string& path,
                            std::vector<float>& out_samples,
                            int& out_sample_rate) {
        std::ifstream f(path, std::ios::binary);
        if (!f) { LOGE("readWavFile: cannot open %s", path.c_str()); return false; }

        // RIFF header
        char riff[4]; f.read(riff, 4);
        if (std::memcmp(riff, "RIFF", 4) != 0) { LOGE("readWavFile: not a RIFF file"); return false; }
        uint32_t riff_size; f.read(reinterpret_cast<char*>(&riff_size), 4);
        char wave[4]; f.read(wave, 4);
        if (std::memcmp(wave, "WAVE", 4) != 0) { LOGE("readWavFile: not a WAVE file"); return false; }

        uint16_t audio_format = 0;  // 1 = PCM, 3 = IEEE float
        uint16_t num_channels = 0;
        uint32_t sample_rate  = 0;
        uint16_t bits_per_sample = 0;
        std::vector<uint8_t> data_bytes;

        // Walk chunks
        while (f) {
            char chunk_id[4];
            f.read(chunk_id, 4);
            if (f.gcount() < 4) break;
            uint32_t chunk_size = 0;
            f.read(reinterpret_cast<char*>(&chunk_size), 4);
            if (!f) break;

            if (std::memcmp(chunk_id, "fmt ", 4) == 0) {
                std::vector<char> fmt_buf(chunk_size);
                f.read(fmt_buf.data(), chunk_size);
                if (chunk_size < 16) { LOGE("readWavFile: short fmt chunk"); return false; }
                audio_format    = *reinterpret_cast<uint16_t*>(fmt_buf.data() + 0);
                num_channels    = *reinterpret_cast<uint16_t*>(fmt_buf.data() + 2);
                sample_rate     = *reinterpret_cast<uint32_t*>(fmt_buf.data() + 4);
                bits_per_sample = *reinterpret_cast<uint16_t*>(fmt_buf.data() + 14);
            } else if (std::memcmp(chunk_id, "data", 4) == 0) {
                data_bytes.resize(chunk_size);
                f.read(reinterpret_cast<char*>(data_bytes.data()), chunk_size);
                break;
            } else {
                // Skip unknown chunk (LIST, INFO, etc.)
                f.seekg(chunk_size, std::ios::cur);
                if (chunk_size & 1) f.seekg(1, std::ios::cur);  // pad byte
            }
        }

        if (num_channels == 0 || sample_rate == 0 || bits_per_sample == 0 || data_bytes.empty()) {
            LOGE("readWavFile: incomplete WAV (ch=%d sr=%u bps=%d data=%zu)",
                 (int) num_channels, sample_rate, (int) bits_per_sample, data_bytes.size());
            return false;
        }
        if (audio_format != 1 && audio_format != 3) {
            LOGE("readWavFile: unsupported audio_format=%d (need 1=PCM or 3=float)",
                 (int) audio_format);
            return false;
        }

        const int bytes_per_sample = bits_per_sample / 8;
        const size_t total_samples = data_bytes.size() / bytes_per_sample;  // incl. channels
        const size_t frames        = total_samples / num_channels;

        // Per-sample decoder -> float in [-1, 1].
        auto decode = [&](const uint8_t* p) -> float {
            if (audio_format == 3 && bits_per_sample == 32) {
                float v; std::memcpy(&v, p, 4); return v;
            } else if (audio_format == 1) {
                if (bits_per_sample == 16) {
                    int16_t v; std::memcpy(&v, p, 2);
                    return (float) v / 32768.0f;
                } else if (bits_per_sample == 24) {
                    int32_t v = ((int32_t) p[0])
                                | (((int32_t) p[1]) << 8)
                                | (((int32_t) p[2]) << 16);
                    if (v & 0x00800000) v |= 0xFF000000;   // sign extend
                    return (float) v / 8388608.0f;
                } else if (bits_per_sample == 32) {
                    int32_t v; std::memcpy(&v, p, 4);
                    return (float) v / 2147483648.0f;
                } else if (bits_per_sample == 8) {
                    uint8_t v = *p;
                    return ((float) v - 128.0f) / 128.0f;
                }
            }
            return 0.0f;
        };

        // Downmix to mono (average of channels).
        out_samples.resize(frames);
        for (size_t i = 0; i < frames; ++i) {
            float sum = 0.0f;
            for (uint16_t c = 0; c < num_channels; ++c) {
                const uint8_t* p = data_bytes.data()
                                   + (i * num_channels + c) * bytes_per_sample;
                sum += decode(p);
            }
            out_samples[i] = sum / (float) num_channels;
        }
        out_sample_rate = (int) sample_rate;
        LOGI("readWavFile: %s  sr=%d ch=%d bps=%d frames=%zu duration=%.2fs",
             path.c_str(), (int) sample_rate, (int) num_channels,
             (int) bits_per_sample, frames, (float) frames / (float) sample_rate);
        return true;
    }

    // ---- Lanczos resampler ----
    // Good enough for voice-cloning input: quality is well above what the
    // encoder is sensitive to, and it avoids pulling in a big DSP dep.
    // Matches the approach in the PocketTTS.cpp reference.
    static std::vector<float> resampleLanczos(const std::vector<float>& in,
                                              int src_sr, int dst_sr) {
        if (src_sr == dst_sr || in.empty()) return in;
        constexpr int   K  = 16;
        constexpr float PI = 3.14159265358979323846f;
        const double ratio = (double) dst_sr / (double) src_sr;
        std::vector<float> out((size_t)((double) in.size() * ratio));

        auto sinc = [&](float x) -> float {
            return std::abs(x) < 1e-6f ? 1.0f : std::sin(PI * x) / (PI * x);
        };
        auto lanczos_w = [&](float x) -> float {
            if (std::abs(x) >= K) return 0.0f;
            return sinc(x) * sinc(x / (float) K);
        };
        for (size_t i = 0; i < out.size(); ++i) {
            double sp = (double) i / ratio;
            int64_t c = (int64_t) sp;
            float  f  = (float) (sp - (double) c);
            float  sample = 0.0f, wsum = 0.0f;
            for (int k = -K + 1; k <= K; ++k) {
                int64_t idx = c + k;
                if (idx >= 0 && idx < (int64_t) in.size()) {
                    float w = lanczos_w((float) k - f);
                    sample += in[(size_t) idx] * w;
                    wsum   += w;
                }
            }
            out[i] = wsum > 0.0f ? sample / wsum : 0.0f;
        }
        return out;
    }

    // ---- Audio Gate ----
    // Removes breathing noises and silence by attenuating low-power blocks.
    // IMPORTANT: Samples MUST be normalized (peaks near 1.0f) before calling this!
    static void applyAudioGate(std::vector<float>& samples, int sampleRate = 24000) {
        // --- GATE TUNING PARAMETERS ---
        const float THRESH_OPEN_DB = -28.0f;
        const float THRESH_CLOSE_DB = -36.0f;
        const float ATTENUATION_TARGET = 0.05f;

        const float thresh_open_sq = std::pow(10.0f, THRESH_OPEN_DB / 10.0f);
        const float thresh_close_sq = std::pow(10.0f, THRESH_CLOSE_DB / 10.0f);

        const int windowSize = (sampleRate * 10) / 1000;   // 10ms analysis blocks
        const int holdSamples = (sampleRate * 200) / 1000; // 200ms hold

        const float attackCoef = 0.95f;
        const float releaseCoef = 0.999f;

        int keepOpenCountdown = 0;
        bool isOpen = true;

        float currentGain = 1.0f;
        float targetGain = 1.0f;

        for (size_t i = 0; i < samples.size(); i += windowSize) {
            size_t currentWindowSize = std::min((size_t)windowSize, samples.size() - i);

            float powerSum = 0.0f;
            for (size_t j = 0; j < currentWindowSize; ++j) {
                powerSum += samples[i + j] * samples[i + j];
            }
            float blockPower = powerSum / currentWindowSize;

            if (blockPower > thresh_open_sq) {
                isOpen = true;
                keepOpenCountdown = holdSamples;
            } else if (blockPower < thresh_close_sq) {
                keepOpenCountdown -= currentWindowSize;
                if (keepOpenCountdown <= 0) {
                    isOpen = false;
                    keepOpenCountdown = 0;
                }
            } else {
                if (isOpen) {
                    keepOpenCountdown -= currentWindowSize;
                    if (keepOpenCountdown <= 0) {
                        isOpen = false;
                        keepOpenCountdown = 0;
                    }
                }
            }

            targetGain = isOpen ? 1.0f : ATTENUATION_TARGET;

            for (size_t j = 0; j < currentWindowSize; ++j) {
                float smoothingCoef = (targetGain > currentGain) ? attackCoef : releaseCoef;
                currentGain = (smoothingCoef * currentGain) + ((1.0f - smoothingCoef) * targetGain);
                samples[i + j] *= currentGain;
            }
        }
    }

    // ---- Run mimi_encoder on a loaded+resampled audio buffer ----
    // Returns embeddings as flat float32 with shape [1, num_frames, conditioning_dim].
    bool runMimiEncoder(const std::vector<float>& mono_samples_24k,
                        std::vector<float>& out_embeddings,
                        std::vector<int64_t>& out_shape) {
        if (enc_in_c_.empty() || enc_out_c_.empty()) {
            LOGE("runMimiEncoder: encoder IO not cached");
            return false;
        }
        std::vector<int64_t> audio_shape = {1, 1, (int64_t) mono_samples_24k.size()};
        Ort::Value audio_tensor = Ort::Value::CreateTensor<float>(
                memory_info_,
                const_cast<float*>(mono_samples_24k.data()),
                mono_samples_24k.size(),
                audio_shape.data(), audio_shape.size());

        auto outs = encoder_->Run(
                Ort::RunOptions{nullptr},
                enc_in_c_.data(), &audio_tensor, 1,
                enc_out_c_.data(), enc_out_c_.size());

        auto& o = outs[0];
        auto info = o.GetTensorTypeAndShapeInfo();
        std::vector<int64_t> shape = info.GetShape();
        int64_t numel = info.GetElementCount();
        float* data = o.GetTensorMutableData<float>();

        // Squeeze/expand to 3D [1, num_frames, conditioning_dim] like the Python does.
        while (shape.size() > 3 && shape.front() == 1) shape.erase(shape.begin());
        if (shape.size() == 2) shape.insert(shape.begin(), 1);
        if (shape.size() != 3) {
            LOGE("runMimiEncoder: unexpected output rank %zu", shape.size());
            return false;
        }
        out_embeddings.assign(data, data + numel);
        out_shape = shape;
        LOGI("runMimiEncoder: embeddings [%lld,%lld,%lld]",
             (long long) shape[0], (long long) shape[1], (long long) shape[2]);
        return true;
    }

    // ---- Public: build voice_base_ from a WAV file ----
    bool loadVoiceFromWav(const std::string& wavPath) {
        std::lock_guard<std::mutex> lock(engine_mutex_);
        return loadVoiceFromWavLocked(wavPath);
    }

    bool loadVoiceFromWavLocked(const std::string& wavPath) {
        try {
            std::vector<float> samples;
            int src_sr = 0;
            if (!readWavFile(wavPath, samples, src_sr)) return false;
            if (samples.empty()) { LOGE("loadVoiceFromWav: empty audio"); return false; }

            if (src_sr != bundle_.sample_rate) {
                LOGI("loadVoiceFromWav: resampling %d -> %d",
                     src_sr, bundle_.sample_rate);
                samples = resampleLanczos(samples, src_sr, bundle_.sample_rate);
            }

            // Peak-normalize
            float peak = 0.0f;
            for (float s : samples) peak = std::max(peak, std::abs(s));
            if (peak > 0.0001f) {
                float inv = 1.0f / peak;
                for (auto& s : samples) s *= inv;
                LOGI("loadVoiceFromWav: normalized (peak=%.3f)", peak);
            }

            // Apply audio gate to remove breathing noises/room tone
            applyAudioGate(samples, bundle_.sample_rate);
            LOGI("loadVoiceFromWav: applied audio gate");

            return loadVoiceFromSamplesLocked(samples);
        } catch (const std::exception& e) {
            LOGE("loadVoiceFromWav failed: %s", e.what());
            return false;
        }
    }

    bool loadVoiceFromSamplesLocked(const std::vector<float>& samples) {
        // Encode audio -> embeddings [1, N, conditioning_dim]
        std::vector<float>   emb;
        std::vector<int64_t> emb_shape;
        if (!runMimiEncoder(samples, emb, emb_shape)) return false;

        // Reset LM state and run voice-conditioning prefill, mirroring
        // Python's _condition_with_voice_embeddings. The call is
        //     flow_lm_main({sequence: empty, text_embeddings: voice_emb})
        // with `voice_emb` optionally prefixed by bos_before_voice.
        lm_state_ = initState(bundle_.flow_manifest);

        std::vector<float>   final_emb;
        std::vector<int64_t> final_shape;
        const int64_t cond_dim = (int64_t) bundle_.conditioning_dim;

        if (!bos_before_voice_.empty() && bundle_.insert_bos_before_voice) {
            // Prepend BOS embedding along the sequence dimension.
            int64_t voice_frames = emb_shape[1];
            int64_t total_frames = 1 + voice_frames;
            final_emb.resize((size_t)(total_frames * cond_dim));
            std::memcpy(final_emb.data(),
                        bos_before_voice_.data(),
                        (size_t)(cond_dim * sizeof(float)));
            std::memcpy(final_emb.data() + cond_dim,
                        emb.data(),
                        (size_t)(voice_frames * cond_dim * sizeof(float)));
            final_shape = {1, total_frames, cond_dim};
            LOGI("loadVoiceFromWav: prepended BOS (final shape [1,%lld,%lld])",
                 (long long) total_frames, (long long) cond_dim);
        } else {
            final_emb   = std::move(emb);
            final_shape = emb_shape;
        }

        if (!prefillEmbedding(final_emb.data(),
                              (int64_t) final_emb.size(),
                              final_shape)) {
            LOGE("loadVoiceFromWav: prefill failed");
            return false;
        }

        voice_base_   = cloneState(lm_state_);
        voice_loaded_ = true;
        captureVoiceStepIndices();
        LOGI("Voice loaded from samples: (%lld conditioning frames)",
             (long long) final_shape[1]);
        return true;
    }

    // Helper for batch cloning with speed changes
    bool cloneVoiceBatch(const std::string& wavPath, const std::string& voicesDir,
                        const std::string& voiceBaseName, JNIEnv* env, jobject listener) {
        std::lock_guard<std::mutex> lock(engine_mutex_);

        jclass listenerClass = env->GetObjectClass(listener);
        jmethodID onProgressMethod = env->GetMethodID(listenerClass, "onProgress", "(Ljava/lang/String;)V");

        auto notify = [&](const std::string& msg) {
            jstring jmsg = env->NewStringUTF(msg.c_str());
            env->CallVoidMethod(listener, onProgressMethod, jmsg);
            env->DeleteLocalRef(jmsg);
        };

        notify("Reading source audio...");
        std::vector<float> base_samples;
        int src_sr = 0;
        if (!readWavFile(wavPath, base_samples, src_sr)) return false;

        if (src_sr != bundle_.sample_rate) {
            notify("Resampling to 24kHz...");
            base_samples = resampleLanczos(base_samples, src_sr, bundle_.sample_rate);
        }

        // Peak-normalize
        float peak = 0.0f;
        for (float s : base_samples) peak = std::max(peak, std::abs(s));
        if (peak > 0.0001f) {
            float inv = 1.0f / peak;
            for (auto& s : base_samples) s *= inv;
        }

        applyAudioGate(base_samples, bundle_.sample_rate);

        struct SpeedConfig {
            std::string suffix;
            float speed;
            std::string label;
        };
        std::vector<SpeedConfig> configs = {
            {"_normal", 1.0f, "1st"},
            {"_brisk", 1.15f, "2nd"},
            {"_fast", 1.4f, "3rd"},
            {"_very_fast", 1.8f, "4th"}
        };

        for (const auto& config : configs) {
            notify("Processing " + config.label + " file...");

            std::vector<float> processed_samples;
            if (config.speed == 1.0f) {
                processed_samples = base_samples;
            } else {
                // Use libsonic for speed change
                sonicStream stream = sonicCreateStream(bundle_.sample_rate, 1);
                sonicSetSpeed(stream, config.speed);
                sonicWriteFloatToStream(stream, base_samples.data(), base_samples.size());
                sonicFlushStream(stream);
                int numSamples = sonicSamplesAvailable(stream);
                processed_samples.resize(numSamples);
                sonicReadFloatFromStream(stream, processed_samples.data(), numSamples);
                sonicDestroyStream(stream);
            }

            notify("Cloning"  + config.label + " file...\"");
            if (!loadVoiceFromSamplesLocked(processed_samples)) {
                LOGE("Failed to clone %s version", config.label.c_str());
                return false;
            }

            std::string outPath = voicesDir + "/" + voiceBaseName + config.suffix + ".safetensors";
            if (!saveVoiceAsSafetensors(outPath)) {
                LOGE("Failed to save %s", outPath.c_str());
                return false;
            }
        }

        return true;
    }

    // ---- Serialize voice_base_ to a .safetensors file ----
    // Writes the same layout the Python reference expects:
    //   transformer.layers.<k>.self_attn/cache   F32, sliced to used length
    //   transformer.layers.<k>.self_attn/offset  I64
    //   transformer.layers.<k>.self_attn/step    I64
    // (only keys present in the flow manifest are written)
    bool saveVoiceAsSafetensors(const std::string& outPath) {
        try {
            if (!voice_loaded_) { LOGE("saveVoiceAsSafetensors: no voice loaded"); return false; }

            // Find the current seq-length from any "step" state: that's the
            // number of LM positions filled by BOS + voice, so the cache
            // needs to be saved sliced to that length rather than the full
            // 1000-slot allocation.
            int64_t used_len = 0;
            for (size_t i = 0; i < bundle_.flow_manifest.size(); ++i) {
                const auto& e = bundle_.flow_manifest[i];
                if (e.key == "step" &&
                    voice_base_[i].type == ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64 &&
                    voice_base_[i].numel() >= 1) {
                    int64_t v;
                    std::memcpy(&v, voice_base_[i].data.data(), sizeof(int64_t));
                    used_len = v;
                    break;
                }
            }
            if (used_len == 0) used_len = 126;  // sensible fallback

            // Build the list of tensors to emit. For each cache entry we
            // slice along the seq dim to used_len.
            struct OutTensor {
                std::string          key;       // "module/sub"
                std::string          dtype;     // "F32" | "I64"
                std::vector<int64_t> shape;
                std::vector<uint8_t> data;
            };
            std::vector<OutTensor> outs;
            outs.reserve(bundle_.flow_manifest.size());

            for (size_t i = 0; i < bundle_.flow_manifest.size(); ++i) {
                const auto& e  = bundle_.flow_manifest[i];
                auto&       sb = voice_base_[i];
                OutTensor   t;
                t.key = e.module + "/" + e.key;

                if (sb.type == ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT) {
                    t.dtype = "F32";
                    if (e.key == "cache" && sb.shape.size() == 5) {
                        // [2, 1, 1000, H, D] -> [2, 1, used_len, H, D]
                        int64_t K = sb.shape[0], B = sb.shape[1];
                        int64_t H = sb.shape[3], D = sb.shape[4];
                        int64_t L_full = sb.shape[2];
                        int64_t L      = std::min(used_len, L_full);
                        t.shape = {K, B, L, H, D};

                        size_t bytes = (size_t)(K * B * L * H * D * sizeof(float));
                        t.data.resize(bytes);
                        const float* src = reinterpret_cast<const float*>(sb.data.data());
                        float*       dst = reinterpret_cast<float*>(t.data.data());
                        int64_t inner = H * D;
                        for (int64_t k = 0; k < K; ++k)
                            for (int64_t b = 0; b < B; ++b) {
                                int64_t src_off = ((k * B + b) * L_full) * inner;
                                int64_t dst_off = ((k * B + b) * L)      * inner;
                                std::memcpy(dst + dst_off, src + src_off,
                                            (size_t)(L * inner * sizeof(float)));
                            }
                    } else {
                        t.shape = sb.shape;
                        t.data.assign(sb.data.begin(),
                                      sb.data.begin() + (size_t) sb.byteSize());
                    }
                } else if (sb.type == ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64) {
                    // For "offset" and "step" we write the scalar/vector as-is.
                    // Python's reader tolerates either an int64 vector of len 1
                    // or a scalar — we keep the shape we have.
                    t.dtype = "I64";
                    t.shape = sb.shape;
                    t.data.assign(sb.data.begin(),
                                  sb.data.begin() + (size_t) sb.byteSize());
                } else {
                    // Skip bool/etc. — flow manifest for this bundle only has
                    // F32 and I64 entries anyway.
                    continue;
                }
                outs.push_back(std::move(t));
            }

            // Build the JSON header. Strict ordering: record byte offsets as
            // we compute the cumulative data size.
            std::string header = "{";
            int64_t data_cursor = 0;
            for (size_t i = 0; i < outs.size(); ++i) {
                const auto& t = outs[i];
                if (i) header += ",";
                header += "\"" + t.key + "\":{";
                header += "\"dtype\":\"" + t.dtype + "\",";
                header += "\"shape\":[";
                for (size_t d = 0; d < t.shape.size(); ++d) {
                    if (d) header += ",";
                    header += std::to_string(t.shape[d]);
                }
                header += "],\"data_offsets\":[";
                header += std::to_string(data_cursor) + ",";
                data_cursor += (int64_t) t.data.size();
                header += std::to_string(data_cursor) + "]}";
            }
            header += "}";

            // safetensors spec requires header length to be 8-byte aligned;
            // pad with spaces if necessary.
            while (header.size() % 8 != 0) header.push_back(' ');

            std::ofstream f(outPath, std::ios::binary | std::ios::trunc);
            if (!f) { LOGE("saveVoiceAsSafetensors: cannot create %s", outPath.c_str()); return false; }

            uint64_t hlen = (uint64_t) header.size();
            f.write(reinterpret_cast<const char*>(&hlen), 8);
            f.write(header.data(), header.size());
            for (const auto& t : outs)
                f.write(reinterpret_cast<const char*>(t.data.data()), (std::streamsize) t.data.size());

            if (!f.good()) { LOGE("saveVoiceAsSafetensors: write failed"); return false; }
            LOGI("Saved voice safetensors to %s (%zu tensors, used_len=%lld)",
                 outPath.c_str(), outs.size(), (long long) used_len);
            return true;
        } catch (const std::exception& e) {
            LOGE("saveVoiceAsSafetensors failed: %s", e.what());
            return false;
        }
    }

    bool loadVoice(const std::string& voicePath) {
        std::lock_guard<std::mutex> lock(engine_mutex_);
        try {
            SafetensorsFile sf;
            if (!sf.open(voicePath)) return false;

            std::map<std::string, SafetensorsTensor> voice_tensors;
            for (const auto& k : sf.keys()) {
                voice_tensors[k] = sf.load(k);
                const auto& t = voice_tensors[k];
                std::string shp = "[";
                for (auto d : t.shape) { shp += std::to_string(d); shp += " "; }
                shp += "]";
                LOGI("  voice key: %s  dtype=%s  shape=%s", k.c_str(), t.dtype.c_str(), shp.c_str());
            }

            // Reset LM state to manifest initial fills.
            lm_state_ = initState(bundle_.flow_manifest);

            // Group voice tensors by module for quick lookup below.
            std::map<std::string, std::map<std::string, const SafetensorsTensor*>> by_module;
            for (const auto& kv : voice_tensors) {
                auto slash = kv.first.find('/');
                if (slash == std::string::npos) continue;
                by_module[kv.first.substr(0, slash)][kv.first.substr(slash + 1)] = &kv.second;
            }

            // Direct manifest-driven merge, matching the Python reference's
            // `_state_from_model_state` exactly. For every entry in the flow
            // manifest, look up the matching (module, key) tensor from the
            // safetensors and copy it into the state slot with shape adaptation.
            //
            // v2 safetensors (shipped with pocket-tts 2.0 / english_2026-04)
            // already have BOS K/V baked into position 0 of every `cache`
            // tensor — `insert_bos_before_voice` is a *conditioning-time* flag
            // that only matters when building state from raw audio/embeddings
            // via `_condition_with_voice_embeddings`. When loading from a
            // safetensors file the flag is irrelevant: the author of the
            // safetensors already applied it. Doing it again on our side
            // would double-inject BOS.
            for (size_t i = 0; i < bundle_.flow_manifest.size(); ++i) {
                const auto& e = bundle_.flow_manifest[i];
                const SafetensorsTensor* src = nullptr;
                auto mod_it = by_module.find(e.module);
                if (mod_it != by_module.end()) {
                    auto key_it = mod_it->second.find(e.key);
                    if (key_it != mod_it->second.end()) src = key_it->second;
                    // _derive_step fallbacks (Python pocket_tts_onnx.py:293)
                    if (!src && e.key == "step") {
                        auto off_it = mod_it->second.find("offset");
                        auto ce_it  = mod_it->second.find("current_end");
                        auto eo_it  = mod_it->second.find("end_offset");
                        if (off_it != mod_it->second.end() &&
                            eo_it == mod_it->second.end()) {
                            src = off_it->second;
                        } else if (ce_it != mod_it->second.end()) {
                            int64_t derived = ce_it->second->shape.empty()
                                              ? 0
                                              : ce_it->second->shape[0];
                            if (lm_state_[i].type ==
                                ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64 &&
                                lm_state_[i].numel() >= 1) {
                                std::memcpy(lm_state_[i].data.data(),
                                            &derived, sizeof(int64_t));
                            }
                            continue;
                        }
                    }
                }
                if (!src) continue;
                adaptIntoBuffer(lm_state_[i], *src);
            }

            voice_base_   = cloneState(lm_state_);
            voice_loaded_ = true;
            captureVoiceStepIndices();
            LOGI("Voice loaded: %s (%zu tensors merged into %zu state slots)",
                 voicePath.c_str(), voice_tensors.size(), lm_state_.size());
            return true;
        } catch (const std::exception& e) {
            LOGE("loadVoice failed: %s", e.what());
            return false;
        }
    }

    // Streaming counterpart to synthesize(). emit() is called with PCM samples
    // as soon as 15 latent frames are available (and once more at the end with
    // any remaining frames). emit() returns false to abort generation.
    bool synthesizeStreaming(const std::string& text, float temperature,
                             int lsdSteps,
                             std::function<bool(const int16_t*, size_t)> emit) {
        auto start_time = std::chrono::high_resolution_clock::now();
        std::lock_guard<std::mutex> lock(engine_mutex_);
        try {
            if (!voice_loaded_) { LOGE("streaming synthesize: no voice"); return false; }
            restoreVoiceState();

            std::string processed;
            int frames_after_eos_guess = 3;
            if (!preprocessText(text, processed, frames_after_eos_guess)) return false;

            int effective_frames_after_eos =
                    (bundle_.model_recommended_frames_after_eos >= 0)
                    ? bundle_.model_recommended_frames_after_eos
                    : frames_after_eos_guess;

            std::vector<int> ids;
            sp_processor_.Encode(processed, &ids);
            std::vector<int64_t> tokens(ids.begin(), ids.end());
            int token_count = (int) tokens.size();
            if (tokens.empty()) return false;

            std::vector<int64_t> tokens_shape = {1, (int64_t) tokens.size()};
            Ort::Value tokens_t = Ort::Value::CreateTensor<int64_t>(
                    memory_info_, tokens.data(), tokens.size(),
                    tokens_shape.data(), 2);

            // Text conditioner
            auto cond_outs = conditioner_->Run(
                    Ort::RunOptions{nullptr},
                    cond_in_c_.data(), &tokens_t, 1,
                    cond_out_c_.data(), cond_out_c_.size());
            float*   emb_ptr   = cond_outs[0].GetTensorMutableData<float>();
            auto     emb_shape = cond_outs[0].GetTensorTypeAndShapeInfo().GetShape();
            int64_t  emb_count = cond_outs[0].GetTensorTypeAndShapeInfo().GetElementCount();

            std::vector<float>   emb_3d;
            std::vector<int64_t> emb_3d_shape;
            if (emb_shape.size() == 2) {
                emb_3d_shape = {1, emb_shape[0], emb_shape[1]};
                emb_3d.assign(emb_ptr, emb_ptr + emb_count);
                emb_ptr   = emb_3d.data();
                emb_shape = emb_3d_shape;
            }

            // Text prefill
            {
                std::vector<Ort::Value> ins = buildLmMainInputs(
                        {1, 0, (int64_t) bundle_.latent_dim}, nullptr, 0,
                        emb_shape, emb_ptr, emb_count);
                auto outs = lm_main_->Run(
                        Ort::RunOptions{nullptr},
                        lm_in_names_c_.data(), ins.data(), ins.size(),
                        lm_out_names_c_.data(), lm_out_names_c_.size());
                absorbLmMainStateOutputs(outs);
            }

            // Prepare decoder for streaming. resetDecoderState() must be called
            // exactly once per stream — the dec_state_ buffers are advanced in
            // place by every decodeLatentChunk() call.
            resetDecoderState();
            const int64_t DECODE_CHUNK = 15;
            std::vector<float> pending_latents;
            pending_latents.reserve(DECODE_CHUNK * 4 * (size_t) bundle_.latent_dim);

            std::vector<float> curr_latent(
                    bundle_.latent_dim, std::numeric_limits<float>::quiet_NaN());
            int eos_step = -1;

            double est_seconds   = token_count / 3.0 + 2.0;
            int est_max_frames   = (int) std::ceil(est_seconds * bundle_.frame_rate);
            int hard_max_frames  = std::max(100, est_max_frames * 3);

            std::normal_distribution<float> dist(0.0f, 1.0f);
            std::vector<int64_t> txt_empty_shape = {
                    1, 0, (int64_t) bundle_.conditioning_dim};

            const float EOS_THRESHOLD     = -4.0f;
            const float FALLBACK_EOS_BAND = -6.0f;
            float peak_eos_logit  = -1e9f;
            int   peak_eos_step   = -1;
            int   steps_since_peak = 0;

            bool aborted = false;
            size_t total_pcm_samples = 0;

            auto flush_one_chunk = [&](int64_t frames_to_decode) -> bool {
                auto chunk_pcm =
                        decodeLatentChunk(pending_latents.data(), frames_to_decode);
                total_pcm_samples += chunk_pcm.size();
                bool keep_going = emit(chunk_pcm.data(), chunk_pcm.size());
                size_t consumed =
                        (size_t) frames_to_decode * (size_t) bundle_.latent_dim;
                pending_latents.erase(pending_latents.begin(),
                                      pending_latents.begin() + consumed);
                return keep_going;
            };

            for (int step = 0; step < hard_max_frames; ++step) {
                std::vector<Ort::Value> ins = buildLmMainInputs(
                        {1, 1, (int64_t) bundle_.latent_dim},
                        curr_latent.data(), (int64_t) curr_latent.size(),
                        txt_empty_shape, nullptr, 0);
                auto outs = lm_main_->Run(
                        Ort::RunOptions{nullptr},
                        lm_in_names_c_.data(), ins.data(), ins.size(),
                        lm_out_names_c_.data(), lm_out_names_c_.size());

                auto    cond_shape  = outs[0].GetTensorTypeAndShapeInfo().GetShape();
                int64_t cond_numel  = outs[0].GetTensorTypeAndShapeInfo().GetElementCount();
                float*  conditioning = outs[0].GetTensorMutableData<float>();

                float eos_logit_value = -999.0f;
                int64_t eos_count =
                        outs[1].GetTensorTypeAndShapeInfo().GetElementCount();
                if (eos_count > 0) {
                    float* eos_ptr = outs[1].GetTensorMutableData<float>();
                    if (eos_ptr) eos_logit_value = eos_ptr[eos_count - 1];
                }

                absorbLmMainStateOutputs(outs);

                if (eos_logit_value > EOS_THRESHOLD && eos_step == -1) {
                    eos_step = step;
                    LOGI("EOS detected at step %d (logit=%.4f)",
                         step, eos_logit_value);
                }
                if (eos_step == -1 && eos_logit_value > peak_eos_logit) {
                    peak_eos_logit  = eos_logit_value;
                    peak_eos_step   = step;
                    steps_since_peak = 0;
                } else {
                    ++steps_since_peak;
                }
                if (eos_step == -1 && step > est_max_frames &&
                    peak_eos_logit > FALLBACK_EOS_BAND &&
                    steps_since_peak >= 20) {
                    eos_step = peak_eos_step;
                }
                if (eos_step != -1 &&
                    step >= eos_step + effective_frames_after_eos) break;
                if (eos_step == -1 && step > est_max_frames * 2) break;

                // Flow step — identical to synthesize()
                int lsd_steps_ = lsdSteps;
                std::vector<float> x(bundle_.latent_dim);
                float std_dev = std::sqrt(temperature);
                for (int i = 0; i < bundle_.latent_dim; ++i)
                    x[i] = dist(rng_) * std_dev;

                std::array<int64_t, 2> st_shape{1, 1};
                std::array<int64_t, 2> x_shape{1, bundle_.latent_dim};
                float dt = 1.0f / (float) lsd_steps_;

                for (int j = 0; j < lsd_steps_; ++j) {
                    float s_val = (float) j / (float) lsd_steps_;
                    float t_val = s_val + dt;
                    Ort::Value inputs[] = {
                            Ort::Value::CreateTensor<float>(memory_info_, conditioning,
                                                            cond_numel, cond_shape.data(), cond_shape.size()),
                            Ort::Value::CreateTensor<float>(memory_info_, &s_val, 1,
                                                            st_shape.data(), st_shape.size()),
                            Ort::Value::CreateTensor<float>(memory_info_, &t_val, 1,
                                                            st_shape.data(), st_shape.size()),
                            Ort::Value::CreateTensor<float>(memory_info_, x.data(),
                                                            x.size(), x_shape.data(), x_shape.size())
                    };
                    const char* input_names[]  = {"c", "s", "t", "x"};
                    const char* output_names[] = { flow_output_name_.c_str() };
                    auto outputs = lm_flow_->Run(
                            Ort::RunOptions{nullptr}, input_names, inputs, 4,
                            output_names, 1);
                    float* flow = outputs[0].GetTensorMutableData<float>();
                    for (int i = 0; i < bundle_.latent_dim; ++i)
                        x[i] += flow[i] * dt;
                }

                for (int i = 0; i < bundle_.latent_dim; ++i)
                    curr_latent[i] = x[i];

                pending_latents.insert(pending_latents.end(),
                                       curr_latent.begin(), curr_latent.end());

                // Emit a decoded chunk as soon as we have DECODE_CHUNK frames
                int64_t pending_frames =
                        (int64_t) (pending_latents.size() / (size_t) bundle_.latent_dim);
                if (pending_frames >= DECODE_CHUNK) {
                    if (!flush_one_chunk(DECODE_CHUNK)) { aborted = true; break; }
                }
            }

            // Drain whatever's left after EOS — same trailing-chunk behavior as the
            // non-streaming runDecoder (final chunk may be < 15 frames).
            if (!aborted) {
                while (!pending_latents.empty()) {
                    int64_t frames_left = (int64_t) (
                            pending_latents.size() / (size_t) bundle_.latent_dim);
                    int64_t this_chunk = std::min(DECODE_CHUNK, frames_left);
                    if (this_chunk == 0) break;
                    if (!flush_one_chunk(this_chunk)) { aborted = true; break; }
                }
            }

            auto end_time = std::chrono::high_resolution_clock::now();
            std::chrono::duration<double> diff = end_time - start_time;
            double audio_duration =
                    (double) total_pcm_samples / (double) bundle_.sample_rate;
            double rtf = (audio_duration > 0) ? (diff.count() / audio_duration) : 0;
            LOGI("Streaming synth: %.2fs audio | %.2fs synth | RTF=%.4f%s",
                 audio_duration, diff.count(), rtf, aborted ? " (aborted)" : "");
            return !aborted;
        } catch (const std::exception& e) {
            LOGE("synthesizeStreaming exception: %s", e.what());
            return false;
        }
    }

    std::vector<int16_t> synthesize(const std::string& text, float temperature, int lsdSteps) {
        auto start_time = std::chrono::high_resolution_clock::now();
        std::lock_guard<std::mutex> lock(engine_mutex_);
        try {
            if (!voice_loaded_) { LOGE("synthesize called without a voice"); return {}; }

            // Fast voice-state restore. The previous code did
            //     lm_state_ = cloneState(voice_base_);
            // which deep-copied ~50 MB per sentence (six transformer KV
            // caches at [2,1,1000,16,64] × 4 bytes each). On mid-range
            // hardware that single line accounted for 80-150 ms of the
            // gap between sentences. See restoreVoiceState() comment for
            // a full explanation of why this is correct without copying
            // the cache buffers themselves.
            restoreVoiceState();

            std::string processed;
            int frames_after_eos_guess = 3;
            if (!preprocessText(text, processed, frames_after_eos_guess)) return {};

            int effective_frames_after_eos =
                    (bundle_.model_recommended_frames_after_eos >= 0)
                    ? bundle_.model_recommended_frames_after_eos
                    : frames_after_eos_guess;

            //LOGI("text='%s' frames_after_eos=%d", processed.c_str(), effective_frames_after_eos);

            // 2. Tokenize
            std::vector<int> ids;
            sp_processor_.Encode(processed, &ids);

            // The text_conditioner operates on raw sentencepiece ids. The
            // reference implementation (PocketTTS.cpp tokenize()) does NOT
            // wrap them in BOS/EOS — doing so shifts positional encoding and
            // produces misaligned text conditioning, which in turn prevents
            // the LM from ever emitting EOS.
            std::vector<int64_t> tokens(ids.begin(), ids.end());

            int token_count = (int) tokens.size();
            LOGI("Token count: %d", token_count);
            if (tokens.empty()) return {};

            std::vector<int64_t> tokens_shape = {1, (int64_t) tokens.size()};
            Ort::Value tokens_t = Ort::Value::CreateTensor<int64_t>(
                    memory_info_, tokens.data(), tokens.size(), tokens_shape.data(), 2);

            // 3. Text conditioner
            auto cond_outs = conditioner_->Run(
                    Ort::RunOptions{nullptr},
                    cond_in_c_.data(), &tokens_t, 1,
                    cond_out_c_.data(), cond_out_c_.size());
            float*   emb_ptr   = cond_outs[0].GetTensorMutableData<float>();
            auto     emb_shape = cond_outs[0].GetTensorTypeAndShapeInfo().GetShape();
            int64_t  emb_count = cond_outs[0].GetTensorTypeAndShapeInfo().GetElementCount();

            std::vector<float>   emb_3d;
            std::vector<int64_t> emb_3d_shape;
            if (emb_shape.size() == 2) {
                emb_3d_shape = {1, emb_shape[0], emb_shape[1]};
                emb_3d.assign(emb_ptr, emb_ptr + emb_count);
                emb_ptr   = emb_3d.data();
                emb_shape = emb_3d_shape;
            }

            float emb_sum = 0.0f;
            for (int64_t i = 0; i < emb_count; ++i) emb_sum += emb_ptr[i];
            //LOGI("Text embeddings shape=[%lld,%lld,%lld] count=%lld sum=%.4f",
             //    (long long)emb_shape[0], (long long)emb_shape[1], (long long)emb_shape[2],
              //   (long long)emb_count, emb_sum);

            // 4. Text prefill
            {
                std::vector<Ort::Value> ins = buildLmMainInputs(
                        {1, 0, (int64_t) bundle_.latent_dim}, nullptr, 0,
                        emb_shape, emb_ptr, emb_count);
                auto outs = lm_main_->Run(
                        Ort::RunOptions{nullptr},
                        lm_in_names_c_.data(), ins.data(), ins.size(),
                        lm_out_names_c_.data(), lm_out_names_c_.size());
                //LOGI("Text prefill done. Conditioning shape=%s EOS shape=%s",
                  //   shapeToString(outs[0].GetTensorTypeAndShapeInfo().GetShape()).c_str(),
                  //   shapeToString(outs[1].GetTensorTypeAndShapeInfo().GetShape()).c_str());
                absorbLmMainStateOutputs(outs);
            }

            // 5. Generation loop
            std::vector<float> all_latents;
            // IMPORTANT: curr_latent (= cl_ in the reference) starts as NaN.
            // This is the sentinel the LM expects on step 0 meaning "there is
            // no previous frame". Starting at 0.0f looks like a real silent
            // frame to the model and pushes it out of distribution — which is
            // why eos_logit never crossed the threshold and the loop ran to
            // max_frames.
            std::vector<float> curr_latent(bundle_.latent_dim,
                                           std::numeric_limits<float>::quiet_NaN());
            int eos_step = -1;

            double est_seconds = token_count / 3.0 + 2.0;
            int est_max_frames = (int) std::ceil(est_seconds * bundle_.frame_rate);
            int hard_max_frames = std::max(100, est_max_frames * 3);
            LOGI("Estimated max frames: %d (hard limit: %d)", est_max_frames, hard_max_frames);

            std::normal_distribution<float> dist(0.0f, 1.0f);
            const float std_dev = std::sqrt(temperature);  // from parameter
            std::vector<int64_t> txt_empty_shape = {1, 0, (int64_t) bundle_.conditioning_dim};

            // Primary EOS threshold: matches Python reference (-4.0).
            const float EOS_THRESHOLD = -4.0f;

            // Fallback: if the main threshold is never crossed but the EOS logit
            // has clearly peaked (e.g. stayed in [-6, -4.5] for a while and is now
            // trending down), treat that peak as the EOS point. Guards against
            // runaway generation when the voice/model are slightly misaligned
            // and the logit never quite reaches -4.
            const float FALLBACK_EOS_BAND = -6.0f;
            float peak_eos_logit  = -1e9f;
            int   peak_eos_step   = -1;
            int   steps_since_peak = 0;

            for (int step = 0; step < hard_max_frames; ++step) {
                std::vector<Ort::Value> ins = buildLmMainInputs(
                        {1, 1, (int64_t) bundle_.latent_dim}, curr_latent.data(), (int64_t) curr_latent.size(),
                        txt_empty_shape, nullptr, 0);
                auto outs = lm_main_->Run(
                        Ort::RunOptions{nullptr},
                        lm_in_names_c_.data(), ins.data(), ins.size(),
                        lm_out_names_c_.data(), lm_out_names_c_.size());

                auto   cond_shape  = outs[0].GetTensorTypeAndShapeInfo().GetShape();
                int64_t cond_numel = outs[0].GetTensorTypeAndShapeInfo().GetElementCount();
                float* conditioning = outs[0].GetTensorMutableData<float>();

                float eos_logit_value = -999.0f;
                auto eos_info = outs[1].GetTensorTypeAndShapeInfo();
                int64_t eos_count = eos_info.GetElementCount();
                if (eos_count > 0) {
                    float* eos_ptr = outs[1].GetTensorMutableData<float>();
                    if (eos_ptr) eos_logit_value = eos_ptr[eos_count - 1];
                }

                absorbLmMainStateOutputs(outs);

                if (step % 20 == 0 || eos_logit_value > -10.0f) {
                   // LOGI("Step %d | EOS logit: %.4f | EOS prob: %.4f",
                    //     step, eos_logit_value, 1.0f/(1.0f + std::exp(-eos_logit_value)));
                }

                if (eos_logit_value > EOS_THRESHOLD && eos_step == -1) {
                    eos_step = step;
                    LOGI("EOS detected at step %d (logit=%.4f)", step, eos_logit_value);
                }

                // Peak tracker for the fallback EOS. Only activates after the
                // estimated generation length, so short sentences aren't cut
                // prematurely.
                if (eos_step == -1 && eos_logit_value > peak_eos_logit) {
                    peak_eos_logit   = eos_logit_value;
                    peak_eos_step    = step;
                    steps_since_peak = 0;
                } else {
                    ++steps_since_peak;
                }
                if (eos_step == -1 && step > est_max_frames &&
                    peak_eos_logit > FALLBACK_EOS_BAND &&
                    steps_since_peak >= 20) {
                    eos_step = peak_eos_step;
                    LOGI("EOS fallback: using peak at step %d (logit=%.4f, %d steps since peak)",
                         peak_eos_step, peak_eos_logit, steps_since_peak);
                }
                if (eos_step != -1 && step >= eos_step + effective_frames_after_eos) {
                    LOGI("Stopping after EOS padding at step %d", step);
                    break;
                }

                if (eos_step == -1 && step > est_max_frames * 2) {
                    LOGI("Emergency stop: exceeded 2x estimate at step %d", step);
                    break;
                }

                // Flow step
                int lsd_steps_ = lsdSteps;
                // --- setup noise ---
                std::vector<float> x(bundle_.latent_dim);
                float std_dev = std::sqrt(temperature);
                for (int i = 0; i < bundle_.latent_dim; ++i)
                    x[i] = dist(rng_) * std_dev;

// shapes
                std::array<int64_t, 2> st_shape{1, 1};
                std::array<int64_t, 2> x_shape{1, bundle_.latent_dim};

// LSD integration
                float dt = 1.0f / (float)lsd_steps_;

                for (int j = 0; j < lsd_steps_; ++j) {
                    float s_val = (float)j / (float)lsd_steps_;
                    float t_val = s_val + dt;

                    Ort::Value inputs[] = {
                            Ort::Value::CreateTensor<float>(memory_info_, conditioning, cond_numel, cond_shape.data(), cond_shape.size()),
                            Ort::Value::CreateTensor<float>(memory_info_, &s_val, 1, st_shape.data(), st_shape.size()),
                            Ort::Value::CreateTensor<float>(memory_info_, &t_val, 1, st_shape.data(), st_shape.size()),
                            Ort::Value::CreateTensor<float>(memory_info_, x.data(), x.size(), x_shape.data(), x_shape.size())
                    };

                    const char* input_names[] = {"c", "s", "t", "x"};
                    const char* output_names[] = { flow_output_name_.c_str() };
                    //LOGI("conditioning shape: [%ld, %ld]",
                     //    cond_shape[0], cond_shape[1]);
                    auto outputs = lm_flow_->Run(
                            Ort::RunOptions{nullptr},
                            input_names,
                            inputs,
                            4,
                            output_names,
                            1
                    );

                    float* flow = outputs[0].GetTensorMutableData<float>();

                    for (int i = 0; i < bundle_.latent_dim; ++i) {
                        x[i] += flow[i] * dt;   // THIS is the critical fix
                    }
                }
                float sum = 0.0f;
                for (int i = 0; i < bundle_.latent_dim; ++i)
                    sum += std::abs(curr_latent[i]);

                //LOGI("latent abs sum: %.6f", sum);

                // write final latent
                for (int i = 0; i < bundle_.latent_dim; ++i)
                    curr_latent[i] = x[i];


                all_latents.insert(all_latents.end(), curr_latent.begin(), curr_latent.end());
            }



            LOGI("Generated %zu latents (%lld frames)", all_latents.size(), (long long)all_latents.size() / bundle_.latent_dim);
            if (all_latents.empty()) return {};

            std::vector<int16_t> pcm = runDecoder(all_latents);

            auto end_time = std::chrono::high_resolution_clock::now();
            std::chrono::duration<double> diff = end_time - start_time;
            double synthesis_time = diff.count();
            double audio_duration = (double)pcm.size() / (double)bundle_.sample_rate;
            double rtf = (audio_duration > 0) ? (synthesis_time / audio_duration) : 0;

            LOGI("Synthesis finished. Audio duration: %.2fs | Synthesis time: %.2fs | RTF: %.4f",
                 audio_duration, synthesis_time, rtf);

            return pcm;
        } catch (const std::exception& e) {
            LOGE("Synthesis error: %s", e.what());
            return {};
        }
    }

private:
    Ort::Env                       env_;
    Ort::MemoryInfo                memory_info_{nullptr};
    std::unique_ptr<Ort::Session>  encoder_, decoder_, conditioner_, lm_main_, lm_flow_;
    sentencepiece::SentencePieceProcessor sp_processor_;
    std::mt19937                   rng_;
    std::string                    model_dir_;
    BundleConfig                   bundle_;

    std::string flow_output_name_;
    std::vector<std::string>       cond_in_str_, cond_out_str_;
    std::vector<const char*>       cond_in_c_,   cond_out_c_;

    std::vector<std::string>       lm_in_names_str_, lm_out_names_str_;
    std::vector<const char*>       lm_in_names_c_,   lm_out_names_c_;

    std::vector<std::string>       flow_in_str_, flow_out_str_;
    std::vector<const char*>       flow_in_c_,   flow_out_c_;

    std::vector<std::string>       dec_in_names_str_, dec_out_names_str_;
    std::vector<const char*>       dec_in_names_c_,   dec_out_names_c_;

    std::mutex engine_mutex_;

    std::vector<std::string>       enc_in_str_, enc_out_str_;
    std::vector<const char*>       enc_in_c_,   enc_out_c_;

    std::vector<StateBuffer>       lm_state_;
    std::vector<StateBuffer>       voice_base_;
    bool                           voice_loaded_ = false;

    // Pre-allocated Mimi decoder state buffers, reused across sentences.
    // ~16 MB total — was being reallocated every synthesize() call.
    std::vector<StateBuffer>       dec_state_;

    // Indices into lm_state_ / voice_base_ for slots that change during
    // synthesize() and must be restored before the next call. Populated
    // by captureVoiceStepIndices() after each successful voice load.
    // Layout: every flow_manifest entry whose key is "step" or
    // "current_end". The big `cache` buffers are NOT in this list — see
    // the comment in restoreVoiceState() for why we can leave them alone.
    std::vector<size_t>            voice_restore_indices_;

    // bos_before_voice.npy contents (single 1024-dim embedding in [1,1,cond_dim] layout).
    // Empty if the file was missing or `insert_bos_before_voice` was false in the bundle.
    std::vector<float>             bos_before_voice_;
    std::vector<int64_t>           bos_before_voice_shape_;

    static std::vector<StateBuffer> initState(const std::vector<StateEntry>& manifest) {
        std::vector<StateBuffer> out;
        out.reserve(manifest.size());
        for (const auto& e : manifest) out.push_back(makeInitBuffer(e));
        return out;
    }
    static std::vector<StateBuffer> cloneState(const std::vector<StateBuffer>& s) { return s; }

    static std::string shapeToString(const std::vector<int64_t>& shape) {
        std::string s = "[";
        for (auto d : shape) s += std::to_string(d) + " ";
        s += "]";
        return s;
    }

    // Minimal .npy v1/v2 reader, float32 only.
    // .npy format is simple:
    //   6 bytes: magic \x93NUMPY
    //   1 byte:  major version (1 or 2)
    //   1 byte:  minor version
    //   v1: 2-byte LE uint16 header length ; v2: 4-byte LE uint32 header length
    //   header_length bytes of ASCII Python-dict text, e.g.
    //      "{'descr': '<f4', 'fortran_order': False, 'shape': (1, 1, 1024), }"
    //   followed by the raw tensor data.
    static bool readNpyFloat32(const std::string& path,
                               std::vector<float>& out_data,
                               std::vector<int64_t>& out_shape) {
        std::ifstream f(path, std::ios::binary);
        if (!f) return false;
        char magic[6];
        f.read(magic, 6);
        if (std::memcmp(magic, "\x93NUMPY", 6) != 0) return false;
        uint8_t maj = (uint8_t) f.get();
        uint8_t min = (uint8_t) f.get();
        (void) min;
        uint32_t hlen = 0;
        if (maj == 1) {
            uint8_t b[2]; f.read(reinterpret_cast<char*>(b), 2);
            hlen = (uint32_t) b[0] | ((uint32_t) b[1] << 8);
        } else {
            uint8_t b[4]; f.read(reinterpret_cast<char*>(b), 4);
            hlen = (uint32_t) b[0] | ((uint32_t) b[1] << 8)
                   | ((uint32_t) b[2] << 16) | ((uint32_t) b[3] << 24);
        }
        std::string hdr(hlen, ' ');
        f.read(&hdr[0], hlen);
        if (hdr.find("'<f4'") == std::string::npos &&
            hdr.find("'|f4'") == std::string::npos &&
            hdr.find("'float32'") == std::string::npos) {
            LOGE("readNpyFloat32: only float32 NPYs supported; header=%s", hdr.c_str());
            return false;
        }
        // Parse shape tuple
        auto sp = hdr.find("'shape'");
        if (sp == std::string::npos) return false;
        auto lp = hdr.find('(', sp);
        auto rp = hdr.find(')', lp);
        if (lp == std::string::npos || rp == std::string::npos) return false;
        out_shape.clear();
        std::string nums = hdr.substr(lp + 1, rp - lp - 1);
        int64_t cur = 0; bool has_digit = false;
        for (char c : nums) {
            if (c >= '0' && c <= '9') { cur = cur * 10 + (c - '0'); has_digit = true; }
            else if (has_digit) { out_shape.push_back(cur); cur = 0; has_digit = false; }
        }
        if (has_digit) out_shape.push_back(cur);
        int64_t numel = 1;
        for (int64_t d : out_shape) numel *= d;
        if (numel <= 0) return false;
        out_data.resize((size_t) numel);
        f.read(reinterpret_cast<char*>(out_data.data()), numel * 4);
        return f.good() || f.eof();
    }

    // Load bos_before_voice.npy if the bundle requests it. No-op otherwise.
    void loadBosBeforeVoiceIfRequested() {
        bos_before_voice_.clear();
        bos_before_voice_shape_.clear();
        if (!bundle_.insert_bos_before_voice) {
            LOGI("bos_before_voice: disabled in bundle, skipping");
            return;
        }
        if (bundle_.bos_before_voice_file.empty()) {
            LOGI("bos_before_voice: no file path in bundle, skipping");
            return;
        }
        std::string path = model_dir_ + "/" + bundle_.bos_before_voice_file;
        std::vector<float>   data;
        std::vector<int64_t> shape;
        if (!readNpyFloat32(path, data, shape)) {
            LOGE("bos_before_voice: failed to read %s (continuing without it)", path.c_str());
            return;
        }
        // Normalize to [1, 1, conditioning_dim] shape that the LM's text_embeddings expects.
        int64_t cond_dim = (int64_t) bundle_.conditioning_dim;
        int64_t last = shape.empty() ? 0 : shape.back();
        if (last != cond_dim) {
            LOGE("bos_before_voice: last-dim %lld does not match conditioning_dim %lld",
                 (long long) last, (long long) cond_dim);
            return;
        }
        bos_before_voice_shape_ = {1, 1, cond_dim};
        bos_before_voice_       = std::move(data);
        LOGI("bos_before_voice: loaded [1,1,%lld] from %s",
             (long long) cond_dim, path.c_str());
    }

    // Run a text-prefill pass on lm_main with an arbitrary embedding as text_embeddings.
    // Used to insert bos_before_voice into the LM state. Returns true on success.
    bool prefillEmbedding(const float* emb_data, int64_t emb_count,
                          const std::vector<int64_t>& emb_shape) {
        if (emb_count <= 0 || emb_shape.size() != 3) return false;
        std::vector<Ort::Value> ins = buildLmMainInputs(
                {1, 0, (int64_t) bundle_.latent_dim}, nullptr, 0,
                emb_shape, const_cast<float*>(emb_data), emb_count);
        auto outs = lm_main_->Run(
                Ort::RunOptions{nullptr},
                lm_in_names_c_.data(), ins.data(), ins.size(),
                lm_out_names_c_.data(), lm_out_names_c_.size());
        absorbLmMainStateOutputs(outs);
        return true;
    }

    // Cache the manifest indices that need restoring at the start of each
    // synthesize() call. Called once after each successful voice load
    // (loadVoice / loadVoiceFromWav). Captures positions of `step` and
    // `current_end` slots — these are the only ones that change during
    // autoregressive generation and need restoring between sentences.
    void captureVoiceStepIndices() {
        voice_restore_indices_.clear();
        for (size_t i = 0; i < bundle_.flow_manifest.size(); ++i) {
            const auto& key = bundle_.flow_manifest[i].key;
            if (key == "step" || key == "current_end") {
                voice_restore_indices_.push_back(i);
            }
        }
        LOGI("Captured %zu voice-restore indices (step + current_end slots)",
             voice_restore_indices_.size());
    }

    // Fast voice-state restore. Replaces the previous full state clone
    // (`lm_state_ = cloneState(voice_base_)`) which was the dominant
    // source of between-sentence pauses on mid-range hardware.
    //
    // The full clone copied ~50 MB per sentence: six transformer KV
    // caches at [2,1,1000,16,64] × 4 bytes each (~8 MB), plus offsets
    // and step counters. On a Snapdragon 7 Gen 1-class device this
    // memcpy alone took 80-150 ms — directly visible as a gap between
    // sentences in narrate().
    //
    // What actually CHANGES during synthesize() and must be restored:
    //   * `step`         (int64[1] per layer): the position counter
    //   * `current_end`  (float32, dynamic): the ring-buffer write head
    //
    // What does NOT change in a way that matters:
    //   * `cache` (the big KV buffers). These are write-once during
    //     attention. After voice load, positions [0, voice_step) hold
    //     valid voice K/V; positions [voice_step, 1000) are NaN
    //     sentinel. The autoregressive loop appends new K/V at
    //     position `step` and increments. Once we restore `step` back
    //     to voice_step, anything the previous sentence appended past
    //     that point becomes unreachable: attention masks are derived
    //     from `step`, so the model only attends to positions < step.
    //     Cache content past voice_step is logically dead memory.
    //
    // Net effect: ~50 MB memcpy → ~16 KB memcpy (the dynamic
    // current_end buffers, which max out around a few KB each).
    void restoreVoiceState() {
        for (size_t idx : voice_restore_indices_) {
            const auto& src = voice_base_[idx];
            auto&       dst = lm_state_[idx];

            dst.shape = src.shape;
            dst.type  = src.type;
            size_t need = src.byteSize();
            if (dst.data.size() < std::max((size_t) 1, need)) {
                dst.data.resize(std::max((size_t) 1, need));
            }
            if (need > 0) {
                std::memcpy(dst.data.data(), src.data.data(), need);
            }
        }
    }

    // Reset Mimi decoder state in-place. Used by runDecoder at the start
    // of each call so the decoder doesn't need to re-allocate its 16 MB
    // of state buffers from scratch.
    void resetDecoderState() {
        for (size_t i = 0; i < bundle_.mimi_manifest.size() && i < dec_state_.size(); ++i) {
            resetBufferInPlace(dec_state_[i], bundle_.mimi_manifest[i]);
        }
    }

    void cacheSessionIO() {
        Ort::AllocatorWithDefaultOptions alloc;
        auto pull = [&](Ort::Session& sess,
                        std::vector<std::string>& in_str, std::vector<const char*>& in_c,
                        std::vector<std::string>& out_str, std::vector<const char*>& out_c) {
            in_str.clear(); in_c.clear(); out_str.clear(); out_c.clear();
            for (size_t i = 0; i < sess.GetInputCount(); ++i)
                in_str.push_back(sess.GetInputNameAllocated(i, alloc).get());
            for (size_t i = 0; i < sess.GetOutputCount(); ++i)
                out_str.push_back(sess.GetOutputNameAllocated(i, alloc).get());
            in_c.reserve(in_str.size());
            for (auto& s : in_str) in_c.push_back(s.c_str());
            out_c.reserve(out_str.size());
            for (auto& s : out_str) out_c.push_back(s.c_str());
        };
        pull(*conditioner_, cond_in_str_,    cond_in_c_,    cond_out_str_,   cond_out_c_);
        pull(*lm_main_,     lm_in_names_str_,lm_in_names_c_,lm_out_names_str_,lm_out_names_c_);
        pull(*lm_flow_,     flow_in_str_,    flow_in_c_,    flow_out_str_,   flow_out_c_);
        pull(*decoder_,     dec_in_names_str_,dec_in_names_c_,dec_out_names_str_,dec_out_names_c_);
        pull(*encoder_,     enc_in_str_,     enc_in_c_,     enc_out_str_,    enc_out_c_);
    }

    static void sanityCheckManifestAgainstSession(const std::vector<StateEntry>& manifest,
                                                  Ort::Session& sess, int non_state_inputs) {
        Ort::AllocatorWithDefaultOptions alloc;
        size_t expect_in  = (size_t) non_state_inputs + manifest.size();
        size_t expect_out = (size_t) non_state_inputs + manifest.size();
        if (sess.GetInputCount() != expect_in)
            LOGE("Manifest/session input count mismatch: manifest expects %zu, session has %zu",
                 expect_in, sess.GetInputCount());
        if (sess.GetOutputCount() != expect_out)
            LOGE("Manifest/session output count mismatch: manifest expects %zu, session has %zu",
                 expect_out, sess.GetOutputCount());
        for (size_t i = 0; i < manifest.size(); ++i) {
            auto in_name  = sess.GetInputNameAllocated(non_state_inputs + i, alloc);
            auto out_name = sess.GetOutputNameAllocated(non_state_inputs + i, alloc);
            if (manifest[i].input_name != in_name.get())
                LOGE("state[%zu] input name mismatch: manifest=%s session=%s",
                     i, manifest[i].input_name.c_str(), in_name.get());
            if (manifest[i].output_name != out_name.get())
                LOGE("state[%zu] output name mismatch: manifest=%s session=%s",
                     i, manifest[i].output_name.c_str(), out_name.get());
        }
    }

    std::vector<Ort::Value> buildLmMainInputs(const std::vector<int64_t>& seq_shape,
                                              float* seq_data,  int64_t seq_numel,
                                              const std::vector<int64_t>& txt_shape,
                                              float* txt_data,  int64_t txt_numel) {
        std::vector<Ort::Value> v;
        v.reserve(2 + lm_state_.size());
        static float dummy = 0.0f;
        v.push_back(Ort::Value::CreateTensor<float>(
                memory_info_, seq_numel ? seq_data : &dummy,
                (size_t) seq_numel, seq_shape.data(), seq_shape.size()));
        v.push_back(Ort::Value::CreateTensor<float>(
                memory_info_, txt_numel ? txt_data : &dummy,
                (size_t) txt_numel, txt_shape.data(), txt_shape.size()));
        for (auto& buf : lm_state_) v.push_back(createTensorView(memory_info_, buf));
        return v;
    }

    void absorbLmMainStateOutputs(std::vector<Ort::Value>& outs) {
        for (size_t i = 0; i < lm_state_.size(); ++i) {
            absorbOutputIntoBuffer(lm_state_[i], outs[i + 2]);
        }
    }

    bool preprocessText(const std::string& in_text, std::string& out, int& frames_after_eos_guess) {
        size_t st = in_text.find_first_not_of(" \n\r\t");
        if (st == std::string::npos) return false;
        size_t en = in_text.find_last_not_of(" \n\r\t");
        std::string t = in_text.substr(st, en - st + 1);
        std::string collapsed;
        collapsed.reserve(t.size());
        for (char c : t) {
            if (c == '\n' || c == '\r') c = ' ';
            if (c == ' ' && !collapsed.empty() && collapsed.back() == ' ') continue;
            collapsed.push_back(c);
        }
        t.swap(collapsed);
        if (bundle_.remove_semicolons) {
            for (char& c : t) if (c == ';') c = ',';
        }
        int word_count = 0; bool in_word = false;
        for (char c : t) {
            if (c == ' ') in_word = false;
            else if (!in_word) { ++word_count; in_word = true; }
        }
        // Matches the heuristic in PocketTTS.cpp prepare_text():
        //   eos_extra = cfg_eos_extra >= 0 ? cfg_eos_extra : ((nwords <= 4) ? 5 : 3)
        frames_after_eos_guess = (word_count <= 4) ? 5 : 3;

        if (!t.empty() && std::islower((unsigned char) t[0]))
            t[0] = (char) std::toupper((unsigned char) t[0]);
        if (!t.empty() && std::isalnum((unsigned char) t.back()))
            t.push_back('.');
        if (bundle_.pad_with_spaces_for_short_inputs && word_count < 5) {
            t = std::string(8, ' ') + t;
        }
        out.swap(t);
        return !out.empty();
    }

    // Decode exactly `chunk_frames` consecutive latent frames starting at
// `latents_ptr`. Advances dec_state_ in place. Caller is responsible for
// having called resetDecoderState() once at the start of the stream.
    std::vector<int16_t> decodeLatentChunk(const float* latents_ptr,
                                           int64_t chunk_frames) {
        std::vector<int16_t> pcm;
        pcm.reserve((size_t) chunk_frames * (size_t) bundle_.samples_per_frame);

        std::vector<int64_t> latent_shape = {1, chunk_frames,
                                             (int64_t) bundle_.latent_dim};
        std::vector<Ort::Value> ins;
        ins.reserve(1 + dec_state_.size());

        float* mutable_latent_ptr = const_cast<float*>(latents_ptr);
        int64_t latent_numel = chunk_frames * (int64_t) bundle_.latent_dim;

        ins.push_back(Ort::Value::CreateTensor<float>(
                memory_info_, mutable_latent_ptr, (size_t) latent_numel,
                latent_shape.data(), latent_shape.size()));
        for (auto& buf : dec_state_)
            ins.push_back(createTensorView(memory_info_, buf));

        auto outs = decoder_->Run(
                Ort::RunOptions{nullptr},
                dec_in_names_c_.data(), ins.data(), ins.size(),
                dec_out_names_c_.data(), dec_out_names_c_.size());

        float*  audio  = outs[0].GetTensorMutableData<float>();
        int64_t nsamps = outs[0].GetTensorTypeAndShapeInfo().GetElementCount();
        for (int64_t i = 0; i < nsamps; ++i) {
            float s = std::max(-1.0f, std::min(1.0f, audio[i]));
            pcm.push_back((int16_t) (s * 32767.0f));
        }
        for (size_t i = 0; i < dec_state_.size(); ++i) {
            absorbOutputIntoBuffer(dec_state_[i], outs[i + 1]);
        }
        return pcm;
    }

    std::vector<int16_t> runDecoder(const std::vector<float>& all_latents) {
        const int64_t frames =
                (int64_t) (all_latents.size() / (size_t) bundle_.latent_dim);
        LOGI("decoding %lld latent frames", (long long) frames);
        resetDecoderState();
        std::vector<int16_t> pcm;
        pcm.reserve((size_t) frames * (size_t) bundle_.samples_per_frame);
        const int64_t CHUNK = 15;
        for (int64_t start = 0; start < frames; start += CHUNK) {
            int64_t chunk_frames = std::min(CHUNK, frames - start);
            auto chunk_pcm = decodeLatentChunk(
                    all_latents.data() + start * bundle_.latent_dim, chunk_frames);
            pcm.insert(pcm.end(), chunk_pcm.begin(), chunk_pcm.end());
        }
        return pcm;
    }
};

// ============================================================================
//  JNI bridge
// ============================================================================
static PocketTtsEngine* g_engine = nullptr;
static std::mutex g_engine_mutex;

extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_pocket_1tts_1engine_PocketTtsManager_initEngine(
        JNIEnv* env, jobject /*thiz*/, jstring model_dir, jboolean useInt8,
        jobjectArray providers) {
    const char* path = env->GetStringUTFChars(model_dir, nullptr);
    std::string mPath(path ? path : "");
    env->ReleaseStringUTFChars(model_dir, path);

    std::vector<std::string> eps;
    if (providers != nullptr) {
        jsize n = env->GetArrayLength(providers);
        eps.reserve(static_cast<size_t>(n));
        for (jsize i = 0; i < n; ++i) {
            auto jstr = static_cast<jstring>(env->GetObjectArrayElement(providers, i));
            if (jstr != nullptr) {
                const char* c = env->GetStringUTFChars(jstr, nullptr);
                if (c) {
                    eps.emplace_back(c);
                    env->ReleaseStringUTFChars(jstr, c);
                }
                env->DeleteLocalRef(jstr);
            }
        }
    }

    std::lock_guard<std::mutex> lock(g_engine_mutex);
    if (!g_engine) g_engine = new PocketTtsEngine();
    return g_engine->initialize(mPath, useInt8 == JNI_TRUE, eps) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_pocket_1tts_1engine_PocketTtsManager_loadVoice(
        JNIEnv* env, jobject /*thiz*/, jstring voice_path) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    if (!g_engine) return JNI_FALSE;
    const char* path = env->GetStringUTFChars(voice_path, nullptr);
    std::string vPath(path ? path : "");
    env->ReleaseStringUTFChars(voice_path, path);
    return g_engine->loadVoice(vPath) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_pocket_1tts_1engine_PocketTtsManager_loadVoiceFromWav(
        JNIEnv* env, jobject /*thiz*/, jstring wav_path) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    if (!g_engine) return JNI_FALSE;
    const char* path = env->GetStringUTFChars(wav_path, nullptr);
    std::string wPath(path ? path : "");
    env->ReleaseStringUTFChars(wav_path, path);
    return g_engine->loadVoiceFromWav(wPath) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_pocket_1tts_1engine_PocketTtsManager_saveVoiceAsSafetensors(
        JNIEnv* env, jobject /*thiz*/, jstring out_path) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    if (!g_engine) return JNI_FALSE;
    const char* path = env->GetStringUTFChars(out_path, nullptr);
    std::string oPath(path ? path : "");
    env->ReleaseStringUTFChars(out_path, path);
    return g_engine->saveVoiceAsSafetensors(oPath) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_example_pocket_1tts_1engine_PocketTtsManager_synthesizeAudioChunk(
        JNIEnv* env, jobject /*thiz*/, jstring text, jfloat temperature, jint lsdSteps) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    if (!g_engine) return nullptr;
    const char* c_text = env->GetStringUTFChars(text, nullptr);
    std::string in_text(c_text ? c_text : "");
    env->ReleaseStringUTFChars(text, c_text);

    std::vector<int16_t> audio = g_engine->synthesize(in_text, (float)temperature, (int)lsdSteps);
    if (audio.empty()) return nullptr;

    size_t bytes = audio.size() * sizeof(int16_t);
    jbyteArray arr = env->NewByteArray((jsize) bytes);
    if (!arr) return nullptr;
    env->SetByteArrayRegion(arr, 0, (jsize) bytes, reinterpret_cast<const jbyte*>(audio.data()));
    return arr;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_pocket_1tts_1engine_PocketTtsManager_synthesizeStreaming(
        JNIEnv* env, jobject /*thiz*/, jstring text, jfloat temperature,
        jint lsdSteps, jobject sink) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    if (!g_engine || sink == nullptr) return JNI_FALSE;

    const char* c_text = env->GetStringUTFChars(text, nullptr);
    std::string in_text(c_text ? c_text : "");
    env->ReleaseStringUTFChars(text, c_text);

    jclass sinkClass = env->GetObjectClass(sink);
    jmethodID onChunkMethod = env->GetMethodID(sinkClass, "onChunk", "([B)Z");
    if (!onChunkMethod) {
        env->DeleteLocalRef(sinkClass);
        LOGE("synthesizeStreaming: onChunk([B)Z not found");
        return JNI_FALSE;
    }

    bool ok = g_engine->synthesizeStreaming(
            in_text, (float) temperature, (int) lsdSteps,
            [&](const int16_t* pcm, size_t count) -> bool {
                size_t bytes = count * sizeof(int16_t);
                jbyteArray arr = env->NewByteArray((jsize) bytes);
                if (!arr) return false;
                env->SetByteArrayRegion(arr, 0, (jsize) bytes,
                                        reinterpret_cast<const jbyte*>(pcm));
                jboolean cont = env->CallBooleanMethod(sink, onChunkMethod, arr);
                env->DeleteLocalRef(arr);
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    return false;
                }
                return cont == JNI_TRUE;
            });

    env->DeleteLocalRef(sinkClass);
    return ok ? JNI_TRUE : JNI_FALSE;
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_pocket_1tts_1engine_PocketTtsManager_nativeCloneVoiceBatch(
        JNIEnv* env, jobject /*thiz*/, jstring wav_path, jstring voices_dir,
        jstring voice_base_name, jobject listener) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    if (!g_engine) return JNI_FALSE;
    const char* c_wav = env->GetStringUTFChars(wav_path, nullptr);
    const char* c_dir = env->GetStringUTFChars(voices_dir, nullptr);
    const char* c_name = env->GetStringUTFChars(voice_base_name, nullptr);

    std::string wPath(c_wav ? c_wav : "");
    std::string vDir(c_dir ? c_dir : "");
    std::string vName(c_name ? c_name : "");

    env->ReleaseStringUTFChars(wav_path, c_wav);
    env->ReleaseStringUTFChars(voices_dir, c_dir);
    env->ReleaseStringUTFChars(voice_base_name, c_name);

    return g_engine->cloneVoiceBatch(wPath, vDir, vName, env, listener) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_pocket_1tts_1engine_PocketTtsManager_releaseEngine(
        JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    if (g_engine) { delete g_engine; g_engine = nullptr; }
}