#include <cinttypes>
#include <climits>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <iterator>
#include <jni.h>
#include <openssl/curve25519.h>
#include <openssl/evp.h>
#include <openssl/hkdf.h>
#include "adb_pairing.h"

#define LOG_TAG "AdbPairClient"

#include "logging.h"

// ---------------------------------------------------------

static constexpr spake2_role_t kClientRole = spake2_role_alice;
static constexpr spake2_role_t kServerRole = spake2_role_bob;

static constexpr uint8_t kClientName[] = "adb pair client";
static constexpr uint8_t kServerName[] = "adb pair server";

static constexpr size_t kHkdfKeyLength = 16;

static void secure_zero(void *ptr, size_t len) noexcept {
    if (ptr == nullptr || len == 0) return;
    auto *p = reinterpret_cast<volatile uint8_t *>(ptr);
    while (len-- > 0) {
        *p++ = 0;
    }
}

namespace {

class ScopedCryptoBuffer final {
public:
    explicit ScopedCryptoBuffer(size_t size, bool wipe_on_free = false) noexcept
        : data_(static_cast<uint8_t *>(malloc(size > 0 ? size : 1))),
          size_(size),
          wipe_(wipe_on_free) {}

    ~ScopedCryptoBuffer() noexcept {
        if (data_ != nullptr) {
            if (wipe_ && size_ > 0) {
                secure_zero(data_, size_);
            }
            free(data_);
        }
    }

    ScopedCryptoBuffer(const ScopedCryptoBuffer &) = delete;
    ScopedCryptoBuffer &operator=(const ScopedCryptoBuffer &) = delete;

    [[nodiscard]] uint8_t *get() const noexcept { return data_; }
    explicit operator bool() const noexcept { return data_ != nullptr; }

private:
    uint8_t *data_;
    size_t size_;
    bool wipe_;
};

class ScopedJByteArrayElements final {
public:
    ScopedJByteArrayElements(JNIEnv *env, jbyteArray array) noexcept
        : env_(env), array_(array), data_(env->GetByteArrayElements(array, nullptr)) {}

    ~ScopedJByteArrayElements() noexcept {
        if (data_ != nullptr) {
            env_->ReleaseByteArrayElements(array_, data_, JNI_ABORT);
        }
    }

    ScopedJByteArrayElements(const ScopedJByteArrayElements &) = delete;
    ScopedJByteArrayElements &operator=(const ScopedJByteArrayElements &) = delete;

    [[nodiscard]] const uint8_t *bytes() const noexcept {
        return reinterpret_cast<const uint8_t *>(data_);
    }

    explicit operator bool() const noexcept { return data_ != nullptr; }

private:
    JNIEnv *env_;
    jbyteArray array_;
    jbyte *data_;
};

} // namespace

struct PairingContextNative {
    SPAKE2_CTX *spake2_ctx;
    uint8_t key[SPAKE2_MAX_MSG_SIZE];
    size_t key_size;

    EVP_AEAD_CTX *aes_ctx;
    uint64_t dec_sequence;
    uint64_t enc_sequence;
};

static PairingContextNative *fromHandle(jlong ptr) noexcept {
    return reinterpret_cast<PairingContextNative *>(static_cast<uintptr_t>(ptr));
}

static jlong PairingContext_Constructor(JNIEnv *env, jclass /*clazz*/, jboolean isClient, jbyteArray jPassword) {
    if (jPassword == nullptr) {
        return 0;
    }

    const spake2_role_t spake_role = isClient ? kClientRole : kServerRole;
    const uint8_t *my_name = isClient ? kClientName : kServerName;
    const uint8_t *their_name = isClient ? kServerName : kClientName;
    const size_t my_len = isClient ? sizeof(kClientName) : sizeof(kServerName);
    const size_t their_len = isClient ? sizeof(kServerName) : sizeof(kClientName);

    SPAKE2_CTX *spake2_ctx = SPAKE2_CTX_new(spake_role, my_name, my_len, their_name, their_len);
    if (spake2_ctx == nullptr) {
        LOGE("Unable to create a SPAKE2 context.");
        return 0;
    }

    const jsize pswd_size = env->GetArrayLength(jPassword);
    if (pswd_size < 0) {
        SPAKE2_CTX_free(spake2_ctx);
        return 0;
    }

    size_t key_size = 0;
    uint8_t key[SPAKE2_MAX_MSG_SIZE];
    int status = 0;
    {
        ScopedJByteArrayElements pswd(env, jPassword);
        if (!pswd) {
            SPAKE2_CTX_free(spake2_ctx);
            return 0;
        }
        status = SPAKE2_generate_msg(spake2_ctx, key, &key_size, SPAKE2_MAX_MSG_SIZE,
                                     pswd.bytes(), static_cast<size_t>(pswd_size));
    }

    if (status != 1 || key_size == 0 || key_size > SPAKE2_MAX_MSG_SIZE) {
        LOGE("Unable to generate the SPAKE2 public key.");
        secure_zero(key, sizeof(key));
        SPAKE2_CTX_free(spake2_ctx);
        return 0;
    }

    auto *ctx = static_cast<PairingContextNative *>(calloc(1, sizeof(PairingContextNative)));
    if (ctx == nullptr) {
        secure_zero(key, sizeof(key));
        SPAKE2_CTX_free(spake2_ctx);
        return 0;
    }
    ctx->spake2_ctx = spake2_ctx;
    memcpy(ctx->key, key, key_size);
    ctx->key_size = key_size;
    secure_zero(key, sizeof(key));
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(ctx));
}

static jbyteArray PairingContext_Msg(JNIEnv *env, jobject /*obj*/, jlong ptr) {
    auto *ctx = fromHandle(ptr);
    if (ctx == nullptr) {
        return nullptr;
    }
    jbyteArray our_msg = env->NewByteArray(static_cast<jsize>(ctx->key_size));
    if (our_msg == nullptr) {
        return nullptr;
    }
    env->SetByteArrayRegion(our_msg, 0, static_cast<jsize>(ctx->key_size),
                            reinterpret_cast<const jbyte *>(ctx->key));
    return our_msg;
}

static jboolean PairingContext_InitCipher(JNIEnv *env, jobject /*obj*/, jlong ptr, jbyteArray jTheirMsg) {
    auto *ctx = fromHandle(ptr);
    if (ctx == nullptr || ctx->spake2_ctx == nullptr || jTheirMsg == nullptr) {
        return JNI_FALSE;
    }

    const jsize their_msg_size = env->GetArrayLength(jTheirMsg);
    if (their_msg_size < 0 || their_msg_size > SPAKE2_MAX_MSG_SIZE) {
        LOGE("their_msg size [%d] greater then max size [%d].", their_msg_size, SPAKE2_MAX_MSG_SIZE);
        return JNI_FALSE;
    }

    size_t key_material_len = 0;
    uint8_t key_material[SPAKE2_MAX_KEY_SIZE];
    int status = 0;
    {
        ScopedJByteArrayElements their_msg(env, jTheirMsg);
        if (!their_msg) {
            return JNI_FALSE;
        }
        status = SPAKE2_process_msg(ctx->spake2_ctx, key_material, &key_material_len,
                                    sizeof(key_material), their_msg.bytes(),
                                    static_cast<size_t>(their_msg_size));
    }

    if (status != 1) {
        LOGE("Unable to process their public key");
        secure_zero(key_material, sizeof(key_material));
        return JNI_FALSE;
    }

    uint8_t key[kHkdfKeyLength];
    static constexpr uint8_t kInfo[] = "adb pairing_auth aes-128-gcm key";

    status = HKDF(key, sizeof(key), EVP_sha256(), key_material, key_material_len, nullptr, 0,
                  kInfo, sizeof(kInfo) - 1);
    secure_zero(key_material, sizeof(key_material));
    if (status != 1) {
        LOGE("HKDF");
        secure_zero(key, sizeof(key));
        return JNI_FALSE;
    }

    if (ctx->aes_ctx != nullptr) {
        EVP_AEAD_CTX_free(ctx->aes_ctx);
        ctx->aes_ctx = nullptr;
    }

    ctx->aes_ctx = EVP_AEAD_CTX_new(EVP_aead_aes_128_gcm(), key, sizeof(key),
                                    EVP_AEAD_DEFAULT_TAG_LENGTH);
    secure_zero(key, sizeof(key));

    if (ctx->aes_ctx == nullptr) {
        LOGE("EVP_AEAD_CTX_new");
        return JNI_FALSE;
    }

    ctx->dec_sequence = 0;
    ctx->enc_sequence = 0;
    return JNI_TRUE;
}

static jbyteArray PairingContext_Encrypt(JNIEnv *env, jobject /*obj*/, jlong ptr, jbyteArray jIn) {
    auto *ctx = fromHandle(ptr);
    if (ctx == nullptr || ctx->aes_ctx == nullptr || jIn == nullptr) {
        return nullptr;
    }
    EVP_AEAD_CTX *aes_ctx = ctx->aes_ctx;

    const jsize in_size = env->GetArrayLength(jIn);
    if (in_size < 0 || ctx->enc_sequence == UINT64_MAX) {
        return nullptr;
    }

    const size_t nonce_size = EVP_AEAD_nonce_length(EVP_AEAD_CTX_aead(aes_ctx));
    uint8_t nonce[64];
    if (nonce_size > sizeof(nonce) || nonce_size < sizeof(ctx->enc_sequence)) {
        return nullptr;
    }
    memset(nonce, 0, nonce_size);
    memcpy(nonce, &ctx->enc_sequence, sizeof(ctx->enc_sequence));

    const size_t max_overhead = EVP_AEAD_max_overhead(EVP_AEAD_CTX_aead(aes_ctx));
    if (static_cast<size_t>(in_size) > static_cast<size_t>(INT32_MAX) - max_overhead) {
        return nullptr;
    }
    const size_t out_size = static_cast<size_t>(in_size) + max_overhead;
    ScopedCryptoBuffer out(out_size);
    if (!out) {
        return nullptr;
    }

    size_t written_sz = 0;
    int status = 0;
    {
        ScopedJByteArrayElements in(env, jIn);
        if (!in) {
            return nullptr;
        }
        status = EVP_AEAD_CTX_seal(aes_ctx, out.get(), &written_sz, out_size, nonce, nonce_size,
                                   in.bytes(), static_cast<size_t>(in_size), nullptr, 0);
    }

    if (!status || written_sz > static_cast<size_t>(INT32_MAX)) {
        LOGE("Failed to encrypt (in_len=%d, out_len=%zu, out_len_needed=%d)",
             in_size, out_size, in_size);
        return nullptr;
    }
    ++ctx->enc_sequence;

    jbyteArray jOut = env->NewByteArray(static_cast<jsize>(written_sz));
    if (jOut != nullptr && written_sz > 0) {
        env->SetByteArrayRegion(jOut, 0, static_cast<jsize>(written_sz),
                                reinterpret_cast<const jbyte *>(out.get()));
    }
    return jOut;
}

static jbyteArray PairingContext_Decrypt(JNIEnv *env, jobject /*obj*/, jlong ptr, jbyteArray jIn) {
    auto *ctx = fromHandle(ptr);
    if (ctx == nullptr || ctx->aes_ctx == nullptr || jIn == nullptr) {
        return nullptr;
    }
    EVP_AEAD_CTX *aes_ctx = ctx->aes_ctx;

    const jsize in_size = env->GetArrayLength(jIn);
    if (in_size < 0 || ctx->dec_sequence == UINT64_MAX) {
        return nullptr;
    }

    const size_t nonce_size = EVP_AEAD_nonce_length(EVP_AEAD_CTX_aead(aes_ctx));
    uint8_t nonce[64];
    if (nonce_size > sizeof(nonce) || nonce_size < sizeof(ctx->dec_sequence)) {
        return nullptr;
    }
    memset(nonce, 0, nonce_size);
    memcpy(nonce, &ctx->dec_sequence, sizeof(ctx->dec_sequence));

    const size_t out_size = static_cast<size_t>(in_size);
    ScopedCryptoBuffer out(out_size, /*wipe_on_free=*/true);
    if (!out) {
        return nullptr;
    }

    size_t written_sz = 0;
    int status = 0;
    {
        ScopedJByteArrayElements in(env, jIn);
        if (!in) {
            return nullptr;
        }
        status = EVP_AEAD_CTX_open(aes_ctx, out.get(), &written_sz, out_size, nonce, nonce_size,
                                   in.bytes(), static_cast<size_t>(in_size), nullptr, 0);
    }

    if (!status || written_sz > static_cast<size_t>(INT32_MAX)) {
        LOGE("Failed to decrypt (in_len=%d, out_len=%zu, out_len_needed=%d)",
             in_size, out_size, in_size);
        return nullptr;
    }
    ++ctx->dec_sequence;

    jbyteArray jOut = env->NewByteArray(static_cast<jsize>(written_sz));
    if (jOut != nullptr && written_sz > 0) {
        env->SetByteArrayRegion(jOut, 0, static_cast<jsize>(written_sz),
                                reinterpret_cast<const jbyte *>(out.get()));
    }
    return jOut;
}

static void PairingContext_Destroy(JNIEnv * /*env*/, jobject /*obj*/, jlong ptr) {
    auto *ctx = fromHandle(ptr);
    if (ctx == nullptr) {
        return;
    }
    if (ctx->spake2_ctx != nullptr) SPAKE2_CTX_free(ctx->spake2_ctx);
    if (ctx->aes_ctx != nullptr) EVP_AEAD_CTX_free(ctx->aes_ctx);
    secure_zero(ctx, sizeof(PairingContextNative));
    free(ctx);
}

// ---------------------------------------------------------

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void * /*reserved*/) {
    JNIEnv *env = nullptr;

    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return -1;
    }

    const JNINativeMethod methods_PairingContext[] = {
            {"nativeConstructor", "(Z[B)J",  reinterpret_cast<void *>(PairingContext_Constructor)},
            {"nativeMsg",         "(J)[B",   reinterpret_cast<void *>(PairingContext_Msg)},
            {"nativeInitCipher",  "(J[B)Z",  reinterpret_cast<void *>(PairingContext_InitCipher)},
            {"nativeEncrypt",     "(J[B)[B", reinterpret_cast<void *>(PairingContext_Encrypt)},
            {"nativeDecrypt",     "(J[B)[B", reinterpret_cast<void *>(PairingContext_Decrypt)},
            {"nativeDestroy",     "(J)V",    reinterpret_cast<void *>(PairingContext_Destroy)},
    };

    jclass clazz = env->FindClass("moe/shizuku/manager/adb/PairingContext");
    if (clazz == nullptr) {
        return -1;
    }
    const jint reg_result = env->RegisterNatives(
            clazz, methods_PairingContext, static_cast<jint>(std::size(methods_PairingContext)));
    env->DeleteLocalRef(clazz);
    if (reg_result < 0) {
        return -1;
    }

    return JNI_VERSION_1_6;
}
