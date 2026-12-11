// JNI functions of com.edgecam.pipelinejni.NativePipeline (M3 spec 5.2): marshalling only, the work is in bridge.h.
// Every body catches everything: no C++ exception reaches the JVM, and the only Java exception thrown here is
// IllegalArgumentException for a frame or destination that is not a direct ByteBuffer. A handle is a bridge::Job*
// (0 = none: prepare could not allocate the job); release deletes it. Strings cross as UTF-16 (GetStringChars /
// NewString), so any Unicode path or JSON text survives (modified UTF-8 would mangle supplementary characters).
#include <jni.h>

#include <cstddef>
#include <cstdint>
#include <memory>
#include <new>
#include <string>
#include <vector>

#include "bridge.h"

namespace {

using edgecam::bridge::Job;

Job* jobOf(jlong handle) { return reinterpret_cast<Job*>(static_cast<intptr_t>(handle)); }

// UTF-16 to UTF-8; unpaired surrogates become U+FFFD.
std::string toUtf8(const jchar* s, jsize n) {
    std::string out;
    out.reserve(size_t(n));
    for (jsize i = 0; i < n; ++i) {
        uint32_t c = s[i];
        if (c >= 0xD800 && c <= 0xDBFF && i + 1 < n && s[i + 1] >= 0xDC00 && s[i + 1] <= 0xDFFF) {
            c = 0x10000 + ((c - 0xD800) << 10) + (uint32_t(s[i + 1]) - 0xDC00);
            ++i;
        } else if (c >= 0xD800 && c <= 0xDFFF) {
            c = 0xFFFD;
        }
        if (c < 0x80) {
            out += char(c);
        } else if (c < 0x800) {
            out += char(0xC0 | (c >> 6));
            out += char(0x80 | (c & 0x3F));
        } else if (c < 0x10000) {
            out += char(0xE0 | (c >> 12));
            out += char(0x80 | ((c >> 6) & 0x3F));
            out += char(0x80 | (c & 0x3F));
        } else {
            out += char(0xF0 | (c >> 18));
            out += char(0x80 | ((c >> 12) & 0x3F));
            out += char(0x80 | ((c >> 6) & 0x3F));
            out += char(0x80 | (c & 0x3F));
        }
    }
    return out;
}

// UTF-8 to UTF-16; malformed sequences become U+FFFD.
std::u16string toUtf16(const std::string& s) {
    std::u16string out;
    out.reserve(s.size());
    const auto* p = reinterpret_cast<const unsigned char*>(s.data());
    const size_t n = s.size();
    for (size_t i = 0; i < n;) {
        const unsigned char b = p[i];
        uint32_t c = 0xFFFD;
        size_t len = 1;
        if (b < 0x80) {
            c = b;
        } else {
            size_t need = (b & 0xE0) == 0xC0 ? 2 : (b & 0xF0) == 0xE0 ? 3 : (b & 0xF8) == 0xF0 ? 4 : 0;
            if (need != 0 && i + need <= n) {
                uint32_t v = b & (0x7F >> need);
                bool ok = true;
                for (size_t k = 1; k < need; ++k) {
                    ok = ok && (p[i + k] & 0xC0) == 0x80;
                    v = (v << 6) | (p[i + k] & 0x3F);
                }
                const uint32_t minimum = need == 2 ? 0x80 : need == 3 ? 0x800 : 0x10000;
                if (ok && v >= minimum && v <= 0x10FFFF && !(v >= 0xD800 && v <= 0xDFFF)) {
                    c = v;
                    len = need;
                }
            }
        }
        if (c >= 0x10000) {
            out += char16_t(0xD800 + ((c - 0x10000) >> 10));
            out += char16_t(0xDC00 + ((c - 0x10000) & 0x3FF));
        } else {
            out += char16_t(c);
        }
        i += len;
    }
    return out;
}

// "" for a null string; throws std::bad_alloc if the JVM cannot give the characters.
std::string fromJava(JNIEnv* env, jstring s) {
    if (s == nullptr) return std::string();
    const jsize n = env->GetStringLength(s);
    const jchar* chars = env->GetStringChars(s, nullptr);
    if (chars == nullptr) throw std::bad_alloc();
    std::string out;
    try {
        out = toUtf8(chars, n);
    } catch (...) {
        env->ReleaseStringChars(s, chars);
        throw;
    }
    env->ReleaseStringChars(s, chars);
    return out;
}

// null if the JVM cannot allocate the string (its OutOfMemoryError is then pending, as the JVM raised it).
jstring toJava(JNIEnv* env, const std::string& s) noexcept {
    try {
        const std::u16string u = toUtf16(s);
        return env->NewString(reinterpret_cast<const jchar*>(u.data()), jsize(u.size()));
    } catch (...) {
        return nullptr;
    }
}

void throwIllegalArgument(JNIEnv* env, const char* message) noexcept {
    if (env->ExceptionCheck()) return;
    jclass cls = env->FindClass("java/lang/IllegalArgumentException");
    if (cls != nullptr) env->ThrowNew(cls, message);
}

// The result JSON of a job that does not exist (handle 0) or of a call that failed outside the job.
std::string failedResultJson(const char* message) {
    Job none;
    none.status = {edgecam::StatusCode::kInternal, message};
    return edgecam::bridge::resultJson(none);
}

jstring failedString(JNIEnv* env, const char* message) noexcept {
    try {
        return toJava(env, message);
    } catch (...) {
        return nullptr;
    }
}

// A direct buffer's address and capacity; false (IllegalArgumentException pending) when it is not a direct buffer.
bool directBuffer(JNIEnv* env, jobject buffer, const char* what, uint8_t** address, size_t* capacity) noexcept {
    void* a = buffer != nullptr ? env->GetDirectBufferAddress(buffer) : nullptr;
    const jlong c = buffer != nullptr ? env->GetDirectBufferCapacity(buffer) : -1;
    if (a == nullptr || c < 0) {
        throwIllegalArgument(env, what);
        return false;
    }
    *address = static_cast<uint8_t*>(a);
    *capacity = size_t(c);
    return true;
}

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL Java_com_edgecam_pipelinejni_NativePipeline_version(JNIEnv* env, jobject) {
    try {
        return toJava(env, edgecam::bridge::version());
    } catch (...) {
        return nullptr;
    }
}

JNIEXPORT jlong JNICALL Java_com_edgecam_pipelinejni_NativePipeline_prepareMemory(JNIEnv* env, jobject, jstring manifestJson,
                                                                                  jstring colorJson, jobjectArray frames,
                                                                                  jlong shutterNs) {
    try {
        const std::string manifest = fromJava(env, manifestJson);
        const std::string color = fromJava(env, colorJson);
        const jsize n = frames != nullptr ? env->GetArrayLength(frames) : 0;
        std::vector<const uint8_t*> pointers;
        std::vector<size_t> sizes;
        pointers.reserve(size_t(n));
        sizes.reserve(size_t(n));
        // Every buffer is checked before anything is copied; the copy happens inside prepareFromMemory, before this
        // returns, and the buffers are not referenced afterwards (the caller may return them to its pool at once).
        for (jsize i = 0; i < n; ++i) {
            jobject buffer = env->GetObjectArrayElement(frames, i);
            if (env->ExceptionCheck()) return 0;
            uint8_t* address = nullptr;
            size_t capacity = 0;
            const std::string what = "frame " + std::to_string(i) + " is not a direct ByteBuffer";
            const bool ok = directBuffer(env, buffer, what.c_str(), &address, &capacity);
            if (buffer != nullptr) env->DeleteLocalRef(buffer);
            if (!ok) return 0;
            pointers.push_back(address);
            sizes.push_back(capacity);
        }
        std::unique_ptr<Job> job = edgecam::bridge::prepareFromMemory(manifest, color, pointers, sizes, int64_t(shutterNs));
        return static_cast<jlong>(reinterpret_cast<intptr_t>(job.release()));
    } catch (...) {
        return 0;
    }
}

JNIEXPORT jlong JNICALL Java_com_edgecam_pipelinejni_NativePipeline_prepareFolder(JNIEnv* env, jobject, jstring folder,
                                                                                  jlong shutterNs) {
    try {
        std::unique_ptr<Job> job = edgecam::bridge::prepareFromFolder(fromJava(env, folder), int64_t(shutterNs));
        return static_cast<jlong>(reinterpret_cast<intptr_t>(job.release()));
    } catch (...) {
        return 0;
    }
}

JNIEXPORT void JNICALL Java_com_edgecam_pipelinejni_NativePipeline_run(JNIEnv* env, jobject, jlong handle,
                                                                       jstring calibrationDir, jstring paramsJson,
                                                                       jint rotationDegrees) {
    Job* job = jobOf(handle);
    if (job == nullptr) return;
    try {
        const std::string cal = fromJava(env, calibrationDir);
        const std::string params = fromJava(env, paramsJson);
        edgecam::bridge::run(*job, cal, params, int(rotationDegrees));
    } catch (...) {
        // Only the string conversions above can throw (out of memory); bridge::run itself never does.
        job->status.code = edgecam::StatusCode::kInternal;
        try {
            job->status.message = "out of memory";
        } catch (...) {
            job->status.message.clear();
        }
    }
}

JNIEXPORT jstring JNICALL Java_com_edgecam_pipelinejni_NativePipeline_resultJson(JNIEnv* env, jobject, jlong handle) {
    try {
        const Job* job = jobOf(handle);
        return toJava(env, job != nullptr ? edgecam::bridge::resultJson(*job) : failedResultJson("no job (out of memory)"));
    } catch (...) {
        return nullptr;
    }
}

JNIEXPORT jstring JNICALL Java_com_edgecam_pipelinejni_NativePipeline_inputSummaryJson(JNIEnv* env, jobject, jlong handle) {
    try {
        const Job* job = jobOf(handle);
        if (job == nullptr) return failedString(env, "{\"frames\": 0, \"longFrames\": 0, \"width\": 0, \"height\": 0, "
                                                     "\"cfa\": null, \"color\": null}");
        return toJava(env, edgecam::bridge::inputSummaryJson(*job));
    } catch (...) {
        return nullptr;
    }
}

JNIEXPORT jboolean JNICALL Java_com_edgecam_pipelinejni_NativePipeline_copyRgba(JNIEnv* env, jobject, jlong handle,
                                                                                jobject dst, jint rowBytes) {
    try {
        uint8_t* address = nullptr;
        size_t capacity = 0;
        if (!directBuffer(env, dst, "destination is not a direct ByteBuffer", &address, &capacity)) return JNI_FALSE;
        const Job* job = jobOf(handle);
        return job != nullptr && edgecam::bridge::copyRgba(*job, address, capacity, int(rowBytes)) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

JNIEXPORT jboolean JNICALL Java_com_edgecam_pipelinejni_NativePipeline_copyGainMap(JNIEnv* env, jobject, jlong handle,
                                                                                   jobject dst, jint rowBytes) {
    try {
        uint8_t* address = nullptr;
        size_t capacity = 0;
        if (!directBuffer(env, dst, "destination is not a direct ByteBuffer", &address, &capacity)) return JNI_FALSE;
        const Job* job = jobOf(handle);
        return job != nullptr && edgecam::bridge::copyGainMap(*job, address, capacity, int(rowBytes)) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

JNIEXPORT jstring JNICALL Java_com_edgecam_pipelinejni_NativePipeline_writeLinearDng(JNIEnv* env, jobject, jlong handle,
                                                                                     jstring path) {
    try {
        const Job* job = jobOf(handle);
        if (job == nullptr) return failedString(env, "no job (out of memory)");
        return toJava(env, edgecam::bridge::writeLinearDng(*job, fromJava(env, path)));
    } catch (const std::bad_alloc&) {
        return failedString(env, "out of memory");
    } catch (...) {
        return failedString(env, "internal error");
    }
}

JNIEXPORT void JNICALL Java_com_edgecam_pipelinejni_NativePipeline_release(JNIEnv*, jobject, jlong handle) {
    delete jobOf(handle);   // Job's destructor does not throw
}

}  // extern "C"
