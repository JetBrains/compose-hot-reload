/*
 * Copyright 2024-2026 JetBrains s.r.o. and Compose Hot Reload contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

// JVMTI agent for the Compose Hot Reload Android (ART) runtime.
//
// Purpose: redefine loaded classes' method bodies at runtime via a single
// jvmtiEnv::RedefineClasses call. On ART the replacement `class_bytes` must be
// a DEX file (every class must have its own dex).

#include <jni.h>
#include "jvmti.h"
#include <android/log.h>
#include <cstring>
#include <vector>

#define LOG_TAG "ComposeHotReloadAgent"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static jvmtiEnv *gJvmti = nullptr;

typedef jvmtiError (*StructurallyRedefineClasses)(jvmtiEnv *, jint, const jvmtiClassDefinition *);
static StructurallyRedefineClasses gStructurallyRedefine = nullptr;
static const char *kStructurallyRedefineId = "com.android.art.class.structurally_redefine_classes";

static void DeallocateParams(jvmtiEnv *jvmti, jvmtiParamInfo *params, jint count) {
    for (jint i = 0; i < count; i++) {
        jvmti->Deallocate(reinterpret_cast<unsigned char *>(params[i].name));
    }
    jvmti->Deallocate(reinterpret_cast<unsigned char *>(params));
}

// ART's extension for structural redefinition (added methods and fields, API 30+). The lookup
// follows the Android Studio deploy agent:
// https://android.googlesource.com/platform/tools/base/+/refs/heads/mirror-goog-studio-main/deploy/agent/native/hotswap.cc
static StructurallyRedefineClasses FindStructurallyRedefine(jvmtiEnv *jvmti) {
    jint count = 0;
    jvmtiExtensionFunctionInfo *functions = nullptr;
    if (jvmti->GetExtensionFunctions(&count, &functions) != JVMTI_ERROR_NONE) return nullptr;
    StructurallyRedefineClasses found = nullptr;
    for (jint i = 0; i < count; i++) {
        if (strcmp(functions[i].id, kStructurallyRedefineId) == 0) {
            found = reinterpret_cast<StructurallyRedefineClasses>(functions[i].func);
        }
        jvmti->Deallocate(reinterpret_cast<unsigned char *>(functions[i].id));
        jvmti->Deallocate(reinterpret_cast<unsigned char *>(functions[i].short_description));
        DeallocateParams(jvmti, functions[i].params, functions[i].param_count);
        jvmti->Deallocate(reinterpret_cast<unsigned char *>(functions[i].errors));
    }
    jvmti->Deallocate(reinterpret_cast<unsigned char *>(functions));
    return found;
}

// Called by ART when the agent is attached via Debug.attachJvmtiAgent(...).
extern "C" JNIEXPORT jint JNICALL
Agent_OnAttach(JavaVM *vm, char *options, void *reserved) {
    LOGI("Agent_OnAttach");
    jvmtiEnv *jvmti = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&jvmti), JVMTI_VERSION_1_2) != JNI_OK || jvmti == nullptr) {
        LOGE("GetEnv(JVMTI) failed");
        return JNI_ERR;
    }
    jvmtiCapabilities caps;
    memset(&caps, 0, sizeof(caps));
    caps.can_redefine_classes = 1;
    jvmtiError err = jvmti->AddCapabilities(&caps);
    if (err != JVMTI_ERROR_NONE) {
        LOGE("AddCapabilities(can_redefine_classes) failed: %d", err);
        return JNI_ERR;
    }
    gJvmti = jvmti;
    gStructurallyRedefine = FindStructurallyRedefine(jvmti);
    LOGI("JVMTI ready; can_redefine_classes acquired; structural redefinition %s",
         gStructurallyRedefine != nullptr ? "available" : "unavailable");
    return JNI_OK;
}

// JNI-linked native method for
// org.jetbrains.compose.reload.android.NativeRedefiner.redefine.
// Each `dexes[i]` must be a full DEX file that (re)defines `targets[i]`.
// One JVMTI call redefines the whole batch: all classes or none — the JVMTI
// contract, which ART keeps by validating every definition before installing
// anything.
// `structurally` selects ART's structural redefinition instead of RedefineClasses.
extern "C" JNIEXPORT jint JNICALL
Java_org_jetbrains_compose_reload_android_NativeRedefiner_redefine(
        JNIEnv *env, jobject, jobjectArray targets, jobjectArray dexes, jboolean structurally) {
    if (gJvmti == nullptr) {
        LOGE("redefine called but agent not attached");
        return -1000;
    }
    if (structurally && gStructurallyRedefine == nullptr) {
        LOGE("structural redefinition requested but not available");
        return -1002;
    }
    jsize count = env->GetArrayLength(targets);
    if (count != env->GetArrayLength(dexes)) {
        LOGE("redefine called with %d targets but %d dexes", count,
             env->GetArrayLength(dexes));
        return -1001;
    }
    if (count == 0) {
        return 0;  // JVMTI treats an empty batch as success
    }

    std::vector<jbyteArray> dex_handles(static_cast<size_t>(count));
    std::vector<jbyte *> buffers(static_cast<size_t>(count));
    std::vector<jvmtiClassDefinition> defs(static_cast<size_t>(count));
    for (jsize i = 0; i < count; i++) {
        dex_handles[static_cast<size_t>(i)] =
                static_cast<jbyteArray>(env->GetObjectArrayElement(dexes, i));
        buffers[static_cast<size_t>(i)] =
                env->GetByteArrayElements(dex_handles[static_cast<size_t>(i)], nullptr);
        defs[static_cast<size_t>(i)].klass =
                static_cast<jclass>(env->GetObjectArrayElement(targets, i));
        defs[static_cast<size_t>(i)].class_byte_count =
                env->GetArrayLength(dex_handles[static_cast<size_t>(i)]);
        defs[static_cast<size_t>(i)].class_bytes =
                reinterpret_cast<const unsigned char *>(buffers[static_cast<size_t>(i)]);
    }

    jvmtiError err = structurally
                     ? gStructurallyRedefine(gJvmti, static_cast<jint>(count), defs.data())
                     : gJvmti->RedefineClasses(static_cast<jint>(count), defs.data());
    for (jsize i = 0; i < count; i++) {
        env->ReleaseByteArrayElements(dex_handles[static_cast<size_t>(i)],
                                      buffers[static_cast<size_t>(i)], JNI_ABORT);
    }
    LOGI("%s(%d) returned %d", structurally ? "StructurallyRedefineClasses" : "RedefineClasses",
         count, err);
    return static_cast<jint>(err);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_jetbrains_compose_reload_android_NativeRedefiner_canRedefineStructurally(JNIEnv *, jobject) {
    return gStructurallyRedefine != nullptr ? JNI_TRUE : JNI_FALSE;
}
