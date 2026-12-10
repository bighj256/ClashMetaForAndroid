#include "jni_helper.h"

#include <malloc.h>
#include <pthread.h>
#include <string.h>

static JavaVM *global_vm;
static pthread_key_t jni_thread_key;

static jclass c_string;
static jmethodID m_new_string;
static jmethodID m_get_bytes;

static void jni_thread_destructor(void *value) {
    if (value != NULL && global_vm != NULL) {
        (*global_vm)->DetachCurrentThread(global_vm);
    }
}

void initialize_jni(JavaVM *vm, JNIEnv *env) {
    global_vm = vm;
    pthread_key_create(&jni_thread_key, jni_thread_destructor);

    c_string = (jclass) new_global(find_class("java/lang/String"));
    m_new_string = find_method(c_string, "<init>", "([B)V");
    m_get_bytes = find_method(c_string, "getBytes", "()[B");
}

JavaVM *global_java_vm() {
    return global_vm;
}

char *jni_get_string(JNIEnv *env, jstring str) {
    jbyteArray array = (*env)->CallObjectMethod(env, str, m_get_bytes);
    int length = (*env)->GetArrayLength(env, array);

    char *content = (char *) malloc(length + 1);

    (*env)->GetByteArrayRegion(env, array, 0, length, (jbyte *) content);

    content[length] = 0;

    (*env)->DeleteLocalRef(env, array);

    return content;
}

jstring jni_new_string(JNIEnv *env, const char *str) {
    int length = strlen(str);
    jbyteArray array = (*env)->NewByteArray(env, length);

    (*env)->SetByteArrayRegion(env, array, 0, length, (const jbyte *) str);

    jstring result = (jstring) (*env)->NewObject(env, c_string, m_new_string, array);

    (*env)->DeleteLocalRef(env, array);

    return result;
}

int jni_catch_exception(JNIEnv *env) {
    int result = (*env)->ExceptionCheck(env);

    if (result) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }

    return result;
}

void jni_attach_thread(struct _scoped_jni *jni) {
    JavaVM *vm = global_java_vm();

    if ((*vm)->GetEnv(vm, (void **) &jni->env, JNI_VERSION_1_6) == JNI_OK) {
        jni->require_release = ((*jni->env)->PushLocalFrame(jni->env, 32) == 0) ? 1 : 0;
        return;
    }

    if ((*vm)->AttachCurrentThread(vm, &jni->env, NULL) != JNI_OK) {
        abort();
    }

    pthread_setspecific(jni_thread_key, jni->env);
    jni->require_release = ((*jni->env)->PushLocalFrame(jni->env, 32) == 0) ? 1 : 0;
}

void jni_detach_thread(struct _scoped_jni *jni) {
    if (jni->env != NULL && jni->require_release) {
        (*jni->env)->PopLocalFrame(jni->env, NULL);
    }
}

void release_string(char **str) {
    free(*str);
}
