/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

#include <jni.h>
#include <stdint.h>
#include <stdlib.h>

#include "ktor_file_poller.h"

static char *to_utf8(JNIEnv *env, jstring value) {
    if (value == NULL) return NULL;

    jsize length = (*env)->GetStringLength(env, value);
    const jchar *characters = (*env)->GetStringChars(env, value, NULL);
    if (characters == NULL) return NULL;

    char *result = malloc((size_t) length * 4 + 1);
    if (result == NULL) {
        (*env)->ReleaseStringChars(env, value, characters);
        return NULL;
    }

    size_t output = 0;
    for (jsize index = 0; index < length; index++) {
        uint32_t character = characters[index];
        if (character >= 0xd800 && character <= 0xdbff && index + 1 < length) {
            uint32_t next = characters[index + 1];
            if (next >= 0xdc00 && next <= 0xdfff) {
                character = 0x10000 + ((character - 0xd800) << 10) + (next - 0xdc00);
                index++;
            } else {
                character = 0xfffd;
            }
        } else if (character >= 0xdc00 && character <= 0xdfff) {
            character = 0xfffd;
        }

        if (character <= 0x7f) {
            result[output++] = (char) character;
        } else if (character <= 0x7ff) {
            result[output++] = (char) (0xc0 | (character >> 6));
            result[output++] = (char) (0x80 | (character & 0x3f));
        } else if (character <= 0xffff) {
            result[output++] = (char) (0xe0 | (character >> 12));
            result[output++] = (char) (0x80 | ((character >> 6) & 0x3f));
            result[output++] = (char) (0x80 | (character & 0x3f));
        } else {
            result[output++] = (char) (0xf0 | (character >> 18));
            result[output++] = (char) (0x80 | ((character >> 12) & 0x3f));
            result[output++] = (char) (0x80 | ((character >> 6) & 0x3f));
            result[output++] = (char) (0x80 | (character & 0x3f));
        }
    }
    result[output] = '\0';
    (*env)->ReleaseStringChars(env, value, characters);
    return result;
}

JNIEXPORT jlong JNICALL Java_io_ktor_utils_io_files_FilePollerNative_ringCreate(
    JNIEnv *env,
    jobject receiver,
    jint entries
) {
    if (entries <= 0) return -EINVAL;
    return (jlong) ktor_file_poller_create((unsigned) entries);
}

JNIEXPORT void JNICALL Java_io_ktor_utils_io_files_FilePollerNative_ringDestroy(
    JNIEnv *env,
    jobject receiver,
    jlong value
) {
    ktor_file_poller_destroy((uintptr_t) value);
}

JNIEXPORT jint JNICALL Java_io_ktor_utils_io_files_FilePollerNative_submitOpen(
    JNIEnv *env,
    jobject receiver,
    jlong value,
    jstring path,
    jint slot
) {
    char *path_copy = to_utf8(env, path);
    if (path_copy == NULL) return -ENOMEM;
    int result = ktor_file_poller_submit_open((uintptr_t) value, path_copy, slot);
    free(path_copy);
    return result;
}

JNIEXPORT jint JNICALL Java_io_ktor_utils_io_files_FilePollerNative_submitRead(
    JNIEnv *env,
    jobject receiver,
    jlong value,
    jint fd,
    jlong address,
    jint length,
    jlong offset,
    jint slot
) {
    return ktor_file_poller_submit_read((uintptr_t) value, fd, (uintptr_t) address, length, (uint64_t) offset, slot);
}

JNIEXPORT jint JNICALL Java_io_ktor_utils_io_files_FilePollerNative_submitClose(
    JNIEnv *env,
    jobject receiver,
    jlong value,
    jint fd,
    jint slot
) {
    return ktor_file_poller_submit_close((uintptr_t) value, fd, slot);
}

JNIEXPORT jint JNICALL Java_io_ktor_utils_io_files_FilePollerNative_submitCancel(
    JNIEnv *env,
    jobject receiver,
    jlong value,
    jint slot
) {
    return ktor_file_poller_submit_cancel((uintptr_t) value, slot);
}

JNIEXPORT jint JNICALL Java_io_ktor_utils_io_files_FilePollerNative_submitWake(
    JNIEnv *env,
    jobject receiver,
    jlong value
) {
    return ktor_file_poller_submit_wake((uintptr_t) value);
}

JNIEXPORT jint JNICALL Java_io_ktor_utils_io_files_FilePollerNative_waitCompletions(
    JNIEnv *env,
    jobject receiver,
    jlong value,
    jintArray slots,
    jintArray results
) {
    if (slots == NULL || results == NULL || (*env)->GetArrayLength(env, slots) == 0 ||
        (*env)->GetArrayLength(env, results) == 0) return -EINVAL;
    jint *slot_values = (*env)->GetIntArrayElements(env, slots, NULL);
    if (slot_values == NULL) return -ENOMEM;
    jint *result_values = (*env)->GetIntArrayElements(env, results, NULL);
    if (result_values == NULL) {
        (*env)->ReleaseIntArrayElements(env, slots, slot_values, JNI_ABORT);
        return -ENOMEM;
    }
    int count = ktor_file_poller_wait((uintptr_t) value, slot_values, result_values);
    (*env)->ReleaseIntArrayElements(env, slots, slot_values, 0);
    (*env)->ReleaseIntArrayElements(env, results, result_values, 0);
    return count;
}

JNIEXPORT jint JNICALL Java_io_ktor_utils_io_files_FilePollerNative_registerEventFd(
    JNIEnv *env,
    jobject receiver,
    jlong value
) {
    return ktor_file_poller_register_event_fd((uintptr_t) value);
}

JNIEXPORT jint JNICALL Java_io_ktor_utils_io_files_FilePollerNative_drainCompletions(
    JNIEnv *env,
    jobject receiver,
    jlong value,
    jintArray slots,
    jintArray results
) {
    if (slots == NULL || results == NULL) return -EINVAL;
    jsize capacity = (*env)->GetArrayLength(env, slots);
    jsize result_capacity = (*env)->GetArrayLength(env, results);
    if (capacity > result_capacity) capacity = result_capacity;
    if (capacity == 0) return 0;
    jint *slot_values = (*env)->GetIntArrayElements(env, slots, NULL);
    if (slot_values == NULL) return -ENOMEM;
    jint *result_values = (*env)->GetIntArrayElements(env, results, NULL);
    if (result_values == NULL) {
        (*env)->ReleaseIntArrayElements(env, slots, slot_values, JNI_ABORT);
        return -ENOMEM;
    }
    int count = ktor_file_poller_drain((uintptr_t) value, slot_values, result_values, capacity);
    (*env)->ReleaseIntArrayElements(env, slots, slot_values, 0);
    (*env)->ReleaseIntArrayElements(env, results, result_values, 0);
    return count;
}

JNIEXPORT jlong JNICALL Java_io_ktor_utils_io_files_FilePollerNative_bufferAddress(
    JNIEnv *env,
    jobject receiver,
    jobject buffer
) {
    return (jlong) (intptr_t) (*env)->GetDirectBufferAddress(env, buffer);
}