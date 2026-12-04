#include "vk_context.h"
#include "vulkan_helper.h"
#include "request_handler.h"
#include "sysvshared_memory.h"
#include "string_utils.h"
#include "jni_utils.h"

#include <string.h>
#include <time.h>

static void loadJMethods(JMethods* jmethods) {
    JNIEnv* env;
    (*jmethods->jvm)->AttachCurrentThread(jmethods->jvm, &env, NULL);
    jmethods->env = env;

    jclass cls = (*env)->GetObjectClass(env, jmethods->obj);
    jmethods->getWindowWidth = (*env)->GetMethodID(env, cls, "getWindowWidth", "(I)I");
    jmethods->getWindowHeight = (*env)->GetMethodID(env, cls, "getWindowHeight", "(I)I");
    jmethods->getWindowHardwareBuffer = (*env)->GetMethodID(env, cls, "getWindowHardwareBuffer", "(IZ)J");
    jmethods->updateWindowContent = (*env)->GetMethodID(env, cls, "updateWindowContent", "(I)V");
}

static ExtraDataRequest* waitForExtraDataRequest(VkContext* context, uint16_t requestId) {
    ExtraDataRequest* result = NULL;
    uint32_t busyWaitIter = 0;

    while (context->status >= 0) {
        result = NULL;
        pthread_mutex_lock(&context->extraDataRequestsMutex);
        for (int i = 0; i < context->extraDataRequests.size; i++) {
            ExtraDataRequest* extraDataRequest = context->extraDataRequests.elements[i];
            if (extraDataRequest->requestId == requestId) {
                result = extraDataRequest;
                ArrayList_removeAt(&context->extraDataRequests, i);
                break;
            }
        }
        pthread_mutex_unlock(&context->extraDataRequestsMutex);

        if (result) break;
        busyWait(&busyWaitIter);
    }

    return context->status >= 0 ? result : NULL;
}

static void* requestHandlerThread(void* param) {
    VkContext* context = param;
    loadJMethods(&context->jmethods);
    ExtraDataRequest* extraDataRequest = NULL;

    /* 统计：每帧发多少次 vk 调用、哪几种最多、哪几种最耗时。
       次数和耗时分开统计，一次运行就能同时拿到「谁多」和「谁慢」。
       每 5000 次打印一行，开销量级是每调用两次 clock_gettime（~40ns）。 */
    static unsigned long long s_calls = 0;
    static unsigned int s_count[REQUEST_CODE_VK_CALL_COUNT];
    static unsigned long long s_time_ns[REQUEST_CODE_VK_CALL_COUNT];
    static struct timespec s_t0 = {0};
    static int s_have_t0 = 0;

    while (context->status >= 0) {
        int requestCode = vt_recv(context->serverRing, &context->inputBuffer, &context->inputBufferSize, &context->memoryPool);
        if (requestCode < 0) break;

        if (requestCode > INT16_MAX) {
            uint16_t requestId = requestCode & 0xffff;
            requestCode = requestCode >> 16;
            extraDataRequest = waitForExtraDataRequest(context, requestId);
            if (!extraDataRequest) break;
            context->inputBufferSize = extraDataRequest->size;
            context->inputBuffer = extraDataRequest->data;
        }

        int slot = (requestCode >= 0 && requestCode < REQUEST_CODE_VK_CALL_COUNT) ? requestCode : -1;
        struct timespec tStart, tEnd;

        if (slot >= 0) {
            s_count[slot]++;
            s_calls++;
            clock_gettime(CLOCK_MONOTONIC, &tStart);
        }

        {
            HandleRequestFunc handleRequestFunc = getHandleRequestFunc(requestCode);
            if (handleRequestFunc) handleRequestFunc(context);
        }

        if (slot >= 0) {
            clock_gettime(CLOCK_MONOTONIC, &tEnd);
            s_time_ns[slot] += (unsigned long long)(tEnd.tv_sec - tStart.tv_sec) * 1000000000ULL
                             + (unsigned long long)(tEnd.tv_nsec - tStart.tv_nsec);

            if (s_calls % 5000 == 0) {
                struct timespec now;
                clock_gettime(CLOCK_MONOTONIC, &now);
                if (!s_have_t0) { s_t0 = now; s_have_t0 = 1; }
                double dt = (now.tv_sec - s_t0.tv_sec) * 1000.0
                          + (now.tv_nsec - s_t0.tv_nsec) / 1e6;
                if (dt > 0) {
                    int topCount[3] = {-1, -1, -1};
                    int topTime[3] = {-1, -1, -1};
                    for (int t = 0; t < 3; t++) {
                        /* 按次数找最大 */
                        unsigned int bestC = 0;
                        for (int i = 0; i < REQUEST_CODE_VK_CALL_COUNT; i++) {
                            if (s_count[i] > bestC) {
                                int dup = 0;
                                for (int k = 0; k < t; k++) if (topCount[k] == i) { dup = 1; break; }
                                if (!dup) { bestC = s_count[i]; topCount[t] = i; }
                            }
                        }
                        /* 按耗时找最大 */
                        unsigned long long bestT = 0;
                        for (int i = 0; i < REQUEST_CODE_VK_CALL_COUNT; i++) {
                            if (s_time_ns[i] > bestT) {
                                int dup = 0;
                                for (int k = 0; k < t; k++) if (topTime[k] == i) { dup = 1; break; }
                                if (!dup) { bestT = s_time_ns[i]; topTime[t] = i; }
                            }
                        }
                    }
                    println("VTK calls=%llu rate=%.0f/s cnt=%d:%u,%d:%u,%d:%u time_us=%d:%llu,%d:%llu,%d:%llu",
                            s_calls, 5000.0 * 1000.0 / dt,
                            topCount[0], topCount[0] >= 0 ? s_count[topCount[0]] : 0,
                            topCount[1], topCount[1] >= 0 ? s_count[topCount[1]] : 0,
                            topCount[2], topCount[2] >= 0 ? s_count[topCount[2]] : 0,
                            topTime[0], topTime[0] >= 0 ? s_time_ns[topTime[0]] / 1000 : 0LL,
                            topTime[1], topTime[1] >= 0 ? s_time_ns[topTime[1]] / 1000 : 0LL,
                            topTime[2], topTime[2] >= 0 ? s_time_ns[topTime[2]] / 1000 : 0LL);
                }
                s_t0 = now;
                memset(s_count, 0, sizeof(s_count));
                memset(s_time_ns, 0, sizeof(s_time_ns));
            }
        }

#if DEBUG_MODE
        println("handleRequest name=%s size=%d", requestCodeToString(requestCode), context->inputBufferSize);
#endif

        vt_free(&context->memoryPool);

        if (extraDataRequest) {
            MEMFREE(extraDataRequest->data);
            MEMFREE(extraDataRequest);
        }

        context->inputBuffer = NULL;
        context->inputBufferSize = 0;
    }

    (*context->jmethods.jvm)->DetachCurrentThread(context->jmethods.jvm);
    vt_free(&context->memoryPool);
    return NULL;
}

static bool setupRingBuffers(VkContext* context) {
    int shmFds[2];
    shmFds[0] = ashmemCreateRegion("vt-server-ring", RingBuffer_getSHMemSize(SERVER_RING_BUFFER_SIZE));
    shmFds[1] = ashmemCreateRegion("vt-client-ring", RingBuffer_getSHMemSize(CLIENT_RING_BUFFER_SIZE));

    context->serverRing = RingBuffer_create(shmFds[0], SERVER_RING_BUFFER_SIZE);
    if (!context->serverRing) return false;

    context->clientRing = RingBuffer_create(shmFds[1], CLIENT_RING_BUFFER_SIZE);
    if (!context->clientRing) return false;

    int result = send_fds(context->clientFd, shmFds, 2, NULL, 0);
    close(shmFds[0]);
    close(shmFds[1]);

    if (result < 0) return false;

    pthread_create(&context->requestHandlerThread, NULL, requestHandlerThread, context);
    return true;
}

VkContext* createVkContext(JNIEnv* env, jobject obj, int clientFd, jobject options) {
    jobjectArray exposedDeviceExtensions = getJFieldByName(env, options, "exposedDeviceExtensions", JSIGNATURE_ARRAY_STRING).l;

    VkContext* context = calloc(1, sizeof(VkContext));
    context->clientFd = clientFd;
    context->vkMaxVersion = getJFieldByName(env, options, "vkMaxVersion", "I").i;
    context->maxDeviceMemory = getJFieldByName(env, options, "maxDeviceMemory", "S").s;
    context->imageCacheSize = getJFieldByName(env, options, "imageCacheSize", "S").s;
    context->resourceMemoryType = getJFieldByName(env, options, "resourceMemoryType", "B").b;
    context->exposedDeviceExtensions = jstringArrayToCharArray(env, exposedDeviceExtensions);

    pthread_mutex_init(&context->extraDataRequestsMutex, NULL);

    context->memoryPool.data = calloc(MEMORY_POOL_MAX_SIZE, 1);
    context->threadPool = ThreadPool_init(THREAD_POOL_NUM_THREADS);

    (*env)->GetJavaVM(env, &context->jmethods.jvm);
    context->jmethods.obj = (*env)->NewGlobalRef(env, obj);

    if (!setupRingBuffers(context)) {
        destroyVkContext(env, context);
        return NULL;
    }

    return context;
}

void destroyVkContext(JNIEnv* env, VkContext* context) {
    context->status = VK_ERROR_DEVICE_LOST;

    if (context->requestHandlerThread) {
        RingBuffer_setStatus(context->serverRing, RING_STATUS_EXIT);
        RingBuffer_setStatus(context->clientRing, RING_STATUS_EXIT);
        pthread_join(context->requestHandlerThread, NULL);

        ThreadPool_destroy(context->threadPool);
        context->threadPool = NULL;

        context->requestHandlerThread = 0;
        RingBuffer_free(context->serverRing);
        RingBuffer_free(context->clientRing);
    }

    if (context->jmethods.obj) {
        (*env)->DeleteGlobalRef(env, context->jmethods.obj);
        context->jmethods.obj = NULL;
    }

    context->graphicsQueueIndex = 0;

    if (context->textureDecoder) {
        TextureDecoder_destroy(context->textureDecoder);
        context->textureDecoder = NULL;
    }

    ArrayList_free(context->exposedDeviceExtensions, true);
    context->exposedDeviceExtensions = NULL;

    ArrayList_free(context->disabledDeviceExtensions, true);
    context->disabledDeviceExtensions = NULL;

    ArrayList_free(&context->extraDataRequests, true);
    pthread_mutex_destroy(&context->extraDataRequestsMutex);

    MEMFREE(context->memoryPool.data);
    MEMFREE(context->engineName);
    free(context);
}

bool handleExtraDataRequest(VkContext* context, uint16_t requestId, int requestLength) {
    void* data = NULL;
    if (requestLength > 0) {
        data = calloc(requestLength, 1);
        int bytesRead = sock_read(context->clientFd, data, requestLength);
        if (bytesRead != requestLength) return false;
    }

    ExtraDataRequest* extraDataRequest = calloc(1, sizeof(ExtraDataRequest));
    extraDataRequest->requestId = requestId;
    extraDataRequest->size = requestLength;
    extraDataRequest->data = data;

    pthread_mutex_lock(&context->extraDataRequestsMutex);
    ArrayList_add(&context->extraDataRequests, extraDataRequest);
    pthread_mutex_unlock(&context->extraDataRequestsMutex);
    return true;
}