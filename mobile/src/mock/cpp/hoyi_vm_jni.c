#include "hoyi_stm32_board.h"

#include <android/log.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define LOG_TAG "HoyiFirmwareVm"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

typedef struct {
    hoyi_board_t *board;
    JavaVM *jvm;
    jobject callback_global;
    jmethodID on_tx_method;
} jni_vm_ctx_t;

static char g_last_error[256] = {0};

static void jni_on_tx_frame(const uint8_t *frame, size_t len, void *user_data) {
    jni_vm_ctx_t *ctx = (jni_vm_ctx_t *)user_data;
    if (!ctx || !ctx->jvm || !ctx->callback_global || !ctx->on_tx_method) return;

    JNIEnv *env = NULL;
    int detach = 0;
    jint st = (*ctx->jvm)->GetEnv(ctx->jvm, (void **)&env, JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) {
        if ((*ctx->jvm)->AttachCurrentThread(ctx->jvm, &env, NULL) != JNI_OK) return;
        detach = 1;
    } else if (st != JNI_OK) {
        return;
    }

    jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
    if (arr) {
        (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte *)frame);
        (*env)->CallVoidMethod(env, ctx->callback_global, ctx->on_tx_method, arr);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionDescribe(env);
            (*env)->ExceptionClear(env);
        }
        (*env)->DeleteLocalRef(env, arr);
    }

    if (detach) {
        (*ctx->jvm)->DetachCurrentThread(ctx->jvm);
    }
}

JNIEXPORT jlong JNICALL
Java_io_openhoyi_mobile_FirmwareVmNative_nativeCreate(
        JNIEnv *env, jclass clazz,
        jbyteArray j_firmware, jbyteArray j_eeprom,
        jfloat brew_temp_c, jfloat steam_temp_c, jlong unix_time,
        jobject j_callback) {
    (void)clazz;
    g_last_error[0] = '\0';
    if (!j_firmware) {
        snprintf(g_last_error, sizeof(g_last_error), "firmware array is null");
        return 0;
    }

    jni_vm_ctx_t *ctx = (jni_vm_ctx_t *)calloc(1, sizeof(*ctx));
    if (!ctx) {
        snprintf(g_last_error, sizeof(g_last_error), "out of memory");
        return 0;
    }
    (*env)->GetJavaVM(env, &ctx->jvm);

    if (j_callback) {
        ctx->callback_global = (*env)->NewGlobalRef(env, j_callback);
        jclass cb_cls = (*env)->GetObjectClass(env, j_callback);
        ctx->on_tx_method = (*env)->GetMethodID(env, cb_cls, "onTxFrame", "([B)V");
        (*env)->DeleteLocalRef(env, cb_cls);
    }

    jsize fw_len = (*env)->GetArrayLength(env, j_firmware);
    jbyte *fw_ptr = (*env)->GetByteArrayElements(env, j_firmware, NULL);

    jsize ee_len = 0;
    jbyte *ee_ptr = NULL;
    if (j_eeprom) {
        ee_len = (*env)->GetArrayLength(env, j_eeprom);
        ee_ptr = (*env)->GetByteArrayElements(env, j_eeprom, NULL);
    }

    hoyi_board_config_t cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.on_tx_frame = jni_on_tx_frame;
    cfg.user_data = ctx;
    cfg.initial_brew_temp_c = brew_temp_c;
    cfg.initial_steam_temp_c = steam_temp_c;
    cfg.initial_unix_time = (uint32_t)unix_time;
    cfg.initial_eeprom = (const uint8_t *)ee_ptr;
    cfg.initial_eeprom_len = (size_t)(ee_len > 0 ? ee_len : 0);

    ctx->board = hoyi_board_create((const uint8_t *)fw_ptr, (size_t)fw_len,
                                   &cfg, g_last_error, sizeof(g_last_error));

    (*env)->ReleaseByteArrayElements(env, j_firmware, fw_ptr, JNI_ABORT);
    if (ee_ptr) {
        (*env)->ReleaseByteArrayElements(env, j_eeprom, ee_ptr, JNI_ABORT);
    }

    if (!ctx->board) {
        LOGE("hoyi_board_create failed: %s", g_last_error);
        if (ctx->callback_global) (*env)->DeleteGlobalRef(env, ctx->callback_global);
        free(ctx);
        return 0;
    }

    LOGI("Booted HOYI STM32F103 virtual board (%d bytes firmware)", (int)fw_len);
    return (jlong)(uintptr_t)ctx;
}

JNIEXPORT void JNICALL
Java_io_openhoyi_mobile_FirmwareVmNative_nativeDestroy(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    jni_vm_ctx_t *ctx = (jni_vm_ctx_t *)(uintptr_t)handle;
    if (!ctx) return;
    if (ctx->board) {
        hoyi_board_destroy(ctx->board);
        ctx->board = NULL;
    }
    if (ctx->callback_global) {
        (*env)->DeleteGlobalRef(env, ctx->callback_global);
        ctx->callback_global = NULL;
    }
    free(ctx);
}

JNIEXPORT jint JNICALL
Java_io_openhoyi_mobile_FirmwareVmNative_nativeFeedRx(JNIEnv *env, jclass clazz,
                                                      jlong handle, jbyteArray j_data) {
    (void)clazz;
    jni_vm_ctx_t *ctx = (jni_vm_ctx_t *)(uintptr_t)handle;
    if (!ctx || !ctx->board || !j_data) return -1;
    jsize len = (*env)->GetArrayLength(env, j_data);
    jbyte *ptr = (*env)->GetByteArrayElements(env, j_data, NULL);
    int rc = hoyi_board_feed_rx(ctx->board, (const uint8_t *)ptr, (size_t)len);
    (*env)->ReleaseByteArrayElements(env, j_data, ptr, JNI_ABORT);
    return rc;
}

JNIEXPORT jint JNICALL
Java_io_openhoyi_mobile_FirmwareVmNative_nativeStepMs(JNIEnv *env, jclass clazz,
                                                      jlong handle, jint delta_ms) {
    (void)env; (void)clazz;
    jni_vm_ctx_t *ctx = (jni_vm_ctx_t *)(uintptr_t)handle;
    if (!ctx || !ctx->board || delta_ms <= 0) return -1;
    return hoyi_board_step_ms(ctx->board, (uint32_t)delta_ms);
}

JNIEXPORT jbyteArray JNICALL
Java_io_openhoyi_mobile_FirmwareVmNative_nativeReadEeprom(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    jni_vm_ctx_t *ctx = (jni_vm_ctx_t *)(uintptr_t)handle;
    if (!ctx || !ctx->board) return NULL;
    uint8_t buf[2048];
    size_t n = hoyi_board_read_eeprom(ctx->board, buf, sizeof(buf));
    jbyteArray out = (*env)->NewByteArray(env, (jsize)n);
    if (out) {
        (*env)->SetByteArrayRegion(env, out, 0, (jsize)n, (const jbyte *)buf);
    }
    return out;
}

JNIEXPORT void JNICALL
Java_io_openhoyi_mobile_FirmwareVmNative_nativeSetWaterTankOk(JNIEnv *env, jclass clazz,
                                                              jlong handle, jboolean ok) {
    (void)env; (void)clazz;
    jni_vm_ctx_t *ctx = (jni_vm_ctx_t *)(uintptr_t)handle;
    if (!ctx || !ctx->board) return;
    hoyi_board_set_water_tank_ok(ctx->board, ok == JNI_TRUE ? 1 : 0);
}

JNIEXPORT jfloatArray JNICALL
Java_io_openhoyi_mobile_FirmwareVmNative_nativeGetPlant(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    jni_vm_ctx_t *ctx = (jni_vm_ctx_t *)(uintptr_t)handle;
    if (!ctx || !ctx->board) return NULL;
    float bt = 0.0f, st = 0.0f, bp = 0.0f, fl = 0.0f;
    uint64_t vms = 0;
    hoyi_board_get_plant(ctx->board, &bt, &st, &bp, &fl, &vms);
    jfloat vals[5] = { bt, st, bp, fl, (jfloat)vms };
    jfloatArray out = (*env)->NewFloatArray(env, 5);
    if (out) {
        (*env)->SetFloatArrayRegion(env, out, 0, 5, vals);
    }
    return out;
}

JNIEXPORT jstring JNICALL
Java_io_openhoyi_mobile_FirmwareVmNative_nativeLastError(JNIEnv *env, jclass clazz) {
    (void)clazz;
    return (*env)->NewStringUTF(env, g_last_error);
}
