/*
 * JNI shim for the Lilyco game kernel.
 *
 * The kernel (liblilyco_game.so) is versioned on its own release cycle, so it is
 * loaded with dlopen at run time instead of being linked in. That keeps a kernel
 * upgrade a file swap, and lets a mismatch be an error code instead of a crash.
 *
 * Every entry point here is a thin forwarder: open/close/abi/probe/count/extract/
 * boot/error. Nothing in this file knows what a game is.
 */
#include <dlfcn.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

typedef uint32_t (*abi_fn)(void);
typedef int32_t (*probe_fn)(const char *);
typedef int32_t (*count_fn)(const char *);
typedef int32_t (*extract_fn)(const char *, const char *);
typedef int32_t (*boot_fn)(const char *, const char *);
typedef int32_t (*error_fn)(char *, uint32_t);

static void *g_library;
static abi_fn g_abi;
static probe_fn g_probe;
static count_fn g_count;
static extract_fn g_extract;
static boot_fn g_boot;
static error_fn g_error;
static char g_message[512];

static void remember(const char *text)
{
    if (text == NULL)
        text = "no detail";
    strncpy(g_message, text, sizeof(g_message) - 1);
    g_message[sizeof(g_message) - 1] = '\0';
}

static void *lookup(void *library, const char *name)
{
    void *symbol = dlsym(library, name);
    if (symbol == NULL) {
        char text[256];
        snprintf(text, sizeof(text), "missing symbol %s: %s", name, dlerror());
        remember(text);
    }
    return symbol;
}

JNIEXPORT jlong JNICALL
Java_com_hatkid_mkxpz_bridge_Kernel_nativeOpen(JNIEnv *env, jclass type, jstring path)
{
    (void)type;
    const char *text = (*env)->GetStringUTFChars(env, path, NULL);
    if (text == NULL) {
        remember("the kernel path is not valid UTF-8");
        return 0;
    }
    void *library = dlopen(text, RTLD_NOW | RTLD_LOCAL);
    if (library == NULL) {
        char detail[256];
        snprintf(detail, sizeof(detail), "dlopen failed: %s", dlerror());
        remember(detail);
        (*env)->ReleaseStringUTFChars(env, path, text);
        return 0;
    }
    g_abi = (abi_fn)lookup(library, "lyco_abi_version");
    g_probe = (probe_fn)lookup(library, "lyco_game_probe");
    g_count = (count_fn)lookup(library, "lyco_game_archive_count");
    g_extract = (extract_fn)lookup(library, "lyco_game_archive_extract");
    g_boot = (boot_fn)lookup(library, "lyco_game_boot");
    g_error = (error_fn)lookup(library, "lyco_game_last_error");
    (*env)->ReleaseStringUTFChars(env, path, text);
    if (g_abi == NULL || g_probe == NULL || g_count == NULL || g_extract == NULL
        || g_boot == NULL || g_error == NULL) {
        dlclose(library);
        return 0;
    }
    g_library = library;
    return (jlong)(intptr_t)library;
}

JNIEXPORT void JNICALL
Java_com_hatkid_mkxpz_bridge_Kernel_nativeClose(JNIEnv *env, jclass type, jlong handle)
{
    (void)env;
    (void)type;
    if (handle == 0)
        return;
    if ((void *)(intptr_t)handle == g_library) {
        g_abi = NULL;
        g_probe = NULL;
        g_count = NULL;
        g_extract = NULL;
        g_boot = NULL;
        g_error = NULL;
        g_library = NULL;
    }
    dlclose((void *)(intptr_t)handle);
}

JNIEXPORT jint JNICALL
Java_com_hatkid_mkxpz_bridge_Kernel_nativeAbi(JNIEnv *env, jclass type, jlong handle)
{
    (void)env;
    (void)type;
    abi_fn abi = (abi_fn)dlsym((void *)(intptr_t)handle, "lyco_abi_version");
    if (abi == NULL) {
        remember("the library has no lyco_abi_version");
        return -1;
    }
    return (jint)abi();
}

JNIEXPORT jint JNICALL
Java_com_hatkid_mkxpz_bridge_Kernel_nativeProbe(JNIEnv *env, jclass type, jlong handle,
                                                jstring game)
{
    (void)type;
    (void)handle;
    if (g_probe == NULL)
        return -1;
    const char *text = (*env)->GetStringUTFChars(env, game, NULL);
    jint result = text == NULL ? -1 : (jint)g_probe(text);
    if (text != NULL)
        (*env)->ReleaseStringUTFChars(env, game, text);
    return result;
}

JNIEXPORT jint JNICALL
Java_com_hatkid_mkxpz_bridge_Kernel_nativeArchiveCount(JNIEnv *env, jclass type,
                                                       jlong handle, jstring archive)
{
    (void)type;
    (void)handle;
    if (g_count == NULL)
        return -1;
    const char *text = (*env)->GetStringUTFChars(env, archive, NULL);
    jint result = text == NULL ? -1 : (jint)g_count(text);
    if (text != NULL)
        (*env)->ReleaseStringUTFChars(env, archive, text);
    return result;
}

JNIEXPORT jint JNICALL
Java_com_hatkid_mkxpz_bridge_Kernel_nativeExtract(JNIEnv *env, jclass type, jlong handle,
                                                  jstring archive, jstring target)
{
    (void)type;
    (void)handle;
    if (g_extract == NULL)
        return -1;
    const char *from = (*env)->GetStringUTFChars(env, archive, NULL);
    const char *to = (*env)->GetStringUTFChars(env, target, NULL);
    jint result = (from == NULL || to == NULL) ? -1 : (jint)g_extract(from, to);
    if (from != NULL)
        (*env)->ReleaseStringUTFChars(env, archive, from);
    if (to != NULL)
        (*env)->ReleaseStringUTFChars(env, target, to);
    return result;
}

JNIEXPORT jint JNICALL
Java_com_hatkid_mkxpz_bridge_Kernel_nativeBoot(JNIEnv *env, jclass type, jlong handle,
                                               jstring game, jstring output)
{
    (void)type;
    (void)handle;
    if (g_boot == NULL)
        return -1;
    const char *from = (*env)->GetStringUTFChars(env, game, NULL);
    const char *to = (*env)->GetStringUTFChars(env, output, NULL);
    jint result = (from == NULL || to == NULL) ? -1 : (jint)g_boot(from, to);
    if (from != NULL)
        (*env)->ReleaseStringUTFChars(env, game, from);
    if (to != NULL)
        (*env)->ReleaseStringUTFChars(env, output, to);
    return result;
}

JNIEXPORT jint JNICALL
Java_com_hatkid_mkxpz_bridge_Kernel_nativeError(JNIEnv *env, jclass type, jbyteArray buffer,
                                                jint capacity)
{
    (void)type;
    if (buffer == NULL) {
        // Caller is asking how long the message is.
        return g_library == NULL && g_message[0] == '\0'
            ? 0
            : (jint)strlen(g_message[0] == '\0' ? "no detail" : g_message);
    }
    if (capacity <= 0)
        return 0;
    char *text = malloc((size_t)capacity);
    if (text == NULL)
        return 0;
    int32_t written = g_error != NULL
        ? g_error(text, (uint32_t)capacity)
        : (int32_t)strlen(g_message);
    if (written < 0)
        written = 0;
    if (written > capacity - 1)
        written = capacity - 1;
    (*env)->SetByteArrayRegion(env, buffer, 0, written, (const jbyte *)text);
    free(text);
    return written;
}
