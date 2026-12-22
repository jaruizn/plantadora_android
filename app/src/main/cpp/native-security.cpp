#include <jni.h>
#include <sys/system_properties.h>
#include <cstdio>
#include <cstring>
#include <cstdlib>
#include <cctype>
#include <cstdint>
#include <string>

namespace {

int readTracerPid() {
    FILE* f = std::fopen("/proc/self/status", "r");
    if (!f) return 0;
    char line[256];
    int tracerPid = 0;
    while (std::fgets(line, sizeof(line), f)) {
        if (std::strncmp(line, "TracerPid:", 10) == 0) {
            tracerPid = std::atoi(line + 10);
            break;
        }
    }
    std::fclose(f);
    return tracerPid;
}

bool containsIgnoreCase(const char* haystack, const char* needle) {
    if (!haystack || !needle) return false;
    size_t nlen = std::strlen(needle);
    for (const char* p = haystack; *p; ++p) {
        size_t i = 0;
        while (i < nlen && p[i] &&
               std::tolower(static_cast<unsigned char>(p[i])) ==
               std::tolower(static_cast<unsigned char>(needle[i]))) {
            ++i;
        }
        if (i == nlen) return true;
    }
    return false;
}

bool hasHookFrameworkInMaps() {
    FILE* f = std::fopen("/proc/self/maps", "r");
    if (!f) return false;
    char line[512];
    bool detected = false;
    while (std::fgets(line, sizeof(line), f)) {
        if (containsIgnoreCase(line, "frida") ||
            containsIgnoreCase(line, "gum-js-loop") ||
            containsIgnoreCase(line, "xposed") ||
            containsIgnoreCase(line, "lsposed") ||
            containsIgnoreCase(line, "substrate")) {
            detected = true;
            break;
        }
    }
    std::fclose(f);
    return detected;
}

int validateEnvironmentInternal(bool allowDebugger) {
    if (!allowDebugger) {
        if (readTracerPid() != 0) {
            return -1;
        }
    }
    if (hasHookFrameworkInMaps()) {
        return -2;
    }
    return 0;
}

std::string readSystemProperty(const char* name) {
    char value[PROP_VALUE_MAX] = {0};
    int len = __system_property_get(name, value);
    if (len > 0) {
        return std::string(value, static_cast<size_t>(len));
    }
    return "";
}

std::string readSerialNumber() {
    std::string serial = readSystemProperty("ro.serialno");
    if (serial.empty()) {
        serial = readSystemProperty("ro.boot.serialno");
    }
    return serial;
}

std::string readAndroidIdViaJni(JNIEnv* env, jobject context) {
    if (!context) return "unknown_device";
    jclass ctxClass = env->GetObjectClass(context);
    if (!ctxClass) return "unknown_device";
    jmethodID getCr = env->GetMethodID(ctxClass, "getContentResolver", "()Landroid/content/ContentResolver;");
    if (!getCr) return "unknown_device";
    jobject cr = env->CallObjectMethod(context, getCr);
    if (env->ExceptionCheck() || !cr) {
        env->ExceptionClear();
        return "unknown_device";
    }

    jclass secureClass = env->FindClass("android/provider/Settings$Secure");
    if (env->ExceptionCheck() || !secureClass) {
        env->ExceptionClear();
        return "unknown_device";
    }
    jmethodID getString = env->GetStaticMethodID(
        secureClass,
        "getString",
        "(Landroid/content/ContentResolver;Ljava/lang/String;)Ljava/lang/String;"
    );
    if (!getString) return "unknown_device";

    jstring key = env->NewStringUTF("android_id");
    jstring val = static_cast<jstring>(env->CallStaticObjectMethod(secureClass, getString, cr, key));
    env->DeleteLocalRef(key);
    if (env->ExceptionCheck() || !val) {
        env->ExceptionClear();
        return "unknown_device";
    }
    const char* utf = env->GetStringUTFChars(val, nullptr);
    std::string result = utf ? std::string(utf) : "unknown_device";
    if (utf) env->ReleaseStringUTFChars(val, utf);
    env->DeleteLocalRef(val);
    return result.empty() ? "unknown_device" : result;
}

inline uint32_t rotr(uint32_t x, uint32_t n) {
    return (x >> n) | (x << (32 - n));
}

std::string sha256Hex(const std::string& input) {
    static const uint32_t k[64] = {
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
        0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
        0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
    };

    uint32_t h[8] = {
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
        0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19
    };

    std::string padded = input;
    uint64_t bitLen = static_cast<uint64_t>(input.size()) * 8ULL;
    padded.push_back(static_cast<char>(0x80));
    while ((padded.size() % 64) != 56) {
        padded.push_back(0);
    }
    for (int i = 7; i >= 0; --i) {
        padded.push_back(static_cast<char>((bitLen >> (i * 8)) & 0xFF));
    }

    for (size_t offset = 0; offset < padded.size(); offset += 64) {
        uint32_t w[64];
        for (int i = 0; i < 16; ++i) {
            size_t idx = offset + static_cast<size_t>(i * 4);
            w[i] = (static_cast<uint32_t>(static_cast<uint8_t>(padded[idx])) << 24) |
                   (static_cast<uint32_t>(static_cast<uint8_t>(padded[idx + 1])) << 16) |
                   (static_cast<uint32_t>(static_cast<uint8_t>(padded[idx + 2])) << 8) |
                   static_cast<uint32_t>(static_cast<uint8_t>(padded[idx + 3]));
        }
        for (int i = 16; i < 64; ++i) {
            uint32_t s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
            uint32_t s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }

        uint32_t a = h[0], b = h[1], c = h[2], d = h[3];
        uint32_t e = h[4], f = h[5], g = h[6], hh = h[7];

        for (int i = 0; i < 64; ++i) {
            uint32_t S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
            uint32_t ch = (e & f) ^ ((~e) & g);
            uint32_t temp1 = hh + S1 + ch + k[i] + w[i];
            uint32_t S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
            uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            uint32_t temp2 = S0 + maj;

            hh = g;
            g = f;
            f = e;
            e = d + temp1;
            d = c;
            c = b;
            b = a;
            a = temp1 + temp2;
        }

        h[0] += a; h[1] += b; h[2] += c; h[3] += d;
        h[4] += e; h[5] += f; h[6] += g; h[7] += hh;
    }

    static const char hex[] = "0123456789abcdef";
    std::string out;
    out.reserve(64);
    for (int i = 0; i < 8; ++i) {
        for (int shift = 28; shift >= 0; shift -= 4) {
            out.push_back(hex[(h[i] >> shift) & 0xF]);
        }
    }
    return out;
}

} // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_agrocontrol_plantadora_security_NativeSecureBridge_validateSecurityEnvironment(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jboolean allowDebugger
) {
    return static_cast<jint>(validateEnvironmentInternal(allowDebugger == JNI_TRUE));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_agrocontrol_plantadora_security_NativeSecureBridge_getNativeSerialNumber(
    JNIEnv* env,
    jobject /* thiz */,
    jboolean allowDebugger
) {
    if (validateEnvironmentInternal(allowDebugger == JNI_TRUE) != 0) {
        return env->NewStringUTF("");
    }
    return env->NewStringUTF(readSerialNumber().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_agrocontrol_plantadora_security_NativeSecureBridge_getNativeHostId(
    JNIEnv* env,
    jobject /* thiz */,
    jboolean allowDebugger
) {
    if (validateEnvironmentInternal(allowDebugger == JNI_TRUE) != 0) {
        return env->NewStringUTF("");
    }
    std::string serial = readSerialNumber();
    if (serial.empty()) {
        return env->NewStringUTF("");
    }
    std::string hardware = readSystemProperty("ro.hardware");
    std::string board = readSystemProperty("ro.product.board");
    std::string raw = serial + "#" + hardware + "#" + board + "#PLANTADORA_HOST_V1";
    std::string digest = sha256Hex(raw).substr(0, 16);
    for (char& ch : digest) {
        ch = static_cast<char>(std::toupper(static_cast<unsigned char>(ch)));
    }
    return env->NewStringUTF(digest.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_agrocontrol_plantadora_security_NativeSecureBridge_getNativeDeviceFingerprint(
    JNIEnv* env,
    jobject /* thiz */,
    jobject context,
    jboolean allowDebugger
) {
    if (validateEnvironmentInternal(allowDebugger == JNI_TRUE) != 0) {
        return env->NewStringUTF("");
    }
    std::string brand = readSystemProperty("ro.product.brand");
    std::string device = readSystemProperty("ro.product.device");
    std::string model = readSystemProperty("ro.product.model");
    std::string hardware = readSystemProperty("ro.hardware");
    std::string androidId = readAndroidIdViaJni(env, context);
    std::string hostId = readSerialNumber();
    if (hostId.empty()) hostId = "UNKNOWN";

    std::string hwInfo = brand + "#" + device + "#" + model + "#" + hardware + "#" + androidId + "#" + hostId;
    return env->NewStringUTF(sha256Hex(hwInfo).c_str());
}
