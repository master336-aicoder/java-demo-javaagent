/*
 * JVMTI native Agent 最小示例：演示 -agentpath 加载的本地 Agent 入口与 capabilities 申请。
 * 编译（Linux，JDK21）：
 *   gcc -shared -fPIC -I$JAVA_HOME/include -I$JAVA_HOME/include/linux \
 *       -o libjvmti_agent.so jvmti_agent.c
 * 运行：
 *   java -agentpath:/abs/path/libjvmti_agent.so=trace -cp . demo.BusinessApp 3
 *
 * 说明：Java Agent（java.lang.instrument）底层由 JPLIS 借助 JVMTI 实现；
 * 本示例不修改字节码，只打印生命周期与能力，帮助理解「Java Agent 之下还有一层」。
 */
#include <jni.h>
#include <jvmti.h>
#include <stdio.h>
#include <string.h>

static void JNICALL on_vm_init(jvmtiEnv *jvmti, JNIEnv *jni, jthread thread) {
    (void)jvmti; (void)jni; (void)thread;
    printf("[JVMTI] VMInit event: JVM reached live phase\n");
    fflush(stdout);
}

static void JNICALL on_vm_death(jvmtiEnv *jvmti, JNIEnv *jni) {
    (void)jvmti; (void)jni;
    printf("[JVMTI] VMDeath event: JVM shutting down\n");
    fflush(stdout);
}

JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM *vm, char *options, void *reserved) {
    (void)reserved;
    jvmtiEnv *jvmti = NULL;
    printf("[JVMTI] Agent_OnLoad called | options=%s\n", options ? options : "(null)");
    fflush(stdout);

    if ((*vm)->GetEnv(vm, (void **)&jvmti, JVMTI_VERSION_1_2) != JNI_OK) {
        fprintf(stderr, "[JVMTI] GetEnv failed\n");
        return JNI_ERR;
    }

    jvmtiCapabilities caps;
    memset(&caps, 0, sizeof(caps));
    caps.can_generate_vm_object_alloc_events = 1;
    jvmtiError err = (*jvmti)->AddCapabilities(jvmti, &caps);
    printf("[JVMTI] AddCapabilities(can_generate_vm_object_alloc_events) = %d\n", (int)err);

    jvmtiEventCallbacks callbacks;
    memset(&callbacks, 0, sizeof(callbacks));
    callbacks.VMInit = &on_vm_init;
    callbacks.VMDeath = &on_vm_death;
    (*jvmti)->SetEventCallbacks(jvmti, &callbacks, sizeof(callbacks));
    (*jvmti)->SetEventNotificationMode(jvmti, JVMTI_ENABLE, JVMTI_EVENT_VM_INIT, NULL);
    (*jvmti)->SetEventNotificationMode(jvmti, JVMTI_ENABLE, JVMTI_EVENT_VM_DEATH, NULL);
    printf("[JVMTI] callbacks registered, returning JNI_OK\n");
    fflush(stdout);
    return JNI_OK;
}

JNIEXPORT void JNICALL Agent_OnUnload(JavaVM *vm) {
    (void)vm;
    printf("[JVMTI] Agent_OnUnload called\n");
    fflush(stdout);
}
