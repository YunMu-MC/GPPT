#include <unistd.h>
#include <stdio.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <stddef.h>
#include <pthread.h>
#include <sys/mman.h>

#include "ring_buffer.h"
#include "time_utils.h"
#include "events.h"

#include <time.h>
#include <sys/syscall.h>
#include <linux/futex.h>

/* 往返等待策略：
 *   旧方案：自旋 500 次（约 8µs），之后 usleep(100µs)
 *           —— 只要对方干活超过 8µs，每次调用就赔上 100µs 的睡眠粒度
 *   新方案：自旋一小段后 futex 等待，写方更新 tail 时精确唤醒
 *           —— 慢路径的唤醒延迟从 100µs 降到 ~5µs
 * 用 RING_USE_FUTEX=0 可以退回旧行为做 A/B。
 */
#ifndef RING_USE_FUTEX
#define RING_USE_FUTEX 0
#endif
#ifndef RING_FUTEX_SPIN
#define RING_FUTEX_SPIN 200
#endif
#ifndef RING_FUTEX_WAIT_MS
#define RING_FUTEX_WAIT_MS 5
#endif

static inline int rbFutexWait(atomic_uint* addr, uint32_t expectedValue, int timeoutMs) {
    struct timespec ts;
    ts.tv_sec = timeoutMs / 1000;
    ts.tv_nsec = (long)(timeoutMs % 1000) * 1000000L;
    return (int)syscall(__NR_futex, (void*)addr, FUTEX_WAIT, expectedValue, &ts, NULL, 0);
}

static inline void rbFutexWake(atomic_uint* addr) {
    syscall(__NR_futex, (void*)addr, FUTEX_WAKE, 1, NULL, NULL, 0);
}

#define STRUCT_OFFSETS() \
    struct Offsets { \
        uint32_t head; \
        uint32_t tail; \
        uint32_t status; \
        void* buffer; \
    }

#ifdef __ANDROID__
#include <android/log.h>
#define debug_printf(...) __android_log_print(ANDROID_LOG_DEBUG, "System.out", __VA_ARGS__)
#else
#define debug_printf(...) fprintf(stderr, __VA_ARGS__)
#endif

void RingBuffer_setHead(RingBuffer* ring, uint32_t head) {
    atomic_store_explicit(ring->head, head, memory_order_release);
#if RING_USE_FUTEX
    /* 读方腾出空间，唤醒可能在等 freeSpace 的写方 */
    rbFutexWake(ring->head);
#endif
}

uint32_t RingBuffer_getHead(RingBuffer* ring) {
    return atomic_load_explicit(ring->head, memory_order_acquire);
}

void RingBuffer_setTail(RingBuffer* ring, uint32_t tail) {
#if RING_USE_FUTEX
    atomic_store_explicit(ring->tail, tail, memory_order_release);
    /* 写方发布数据，唤醒等数据的读方 */
    rbFutexWake(ring->tail);
#else
    return atomic_store_explicit(ring->tail, tail, memory_order_release);
#endif
}

uint32_t RingBuffer_getTail(RingBuffer* ring) {
    return atomic_load_explicit(ring->tail, memory_order_acquire);
}

void RingBuffer_setStatus(RingBuffer* ring, uint32_t status) {
    atomic_fetch_or_explicit(ring->status, status, memory_order_seq_cst);
}

void RingBuffer_unsetStatus(RingBuffer* ring, uint32_t status) {
    atomic_fetch_and_explicit(ring->status, ~status, memory_order_seq_cst);
}

bool RingBuffer_hasStatus(RingBuffer* ring, uint32_t status) {
    return (atomic_load_explicit(ring->status, memory_order_seq_cst) & status);
}

RingBuffer* RingBuffer_create(int shmFd, uint32_t bufferSize) {
    STRUCT_OFFSETS();

    int shmSize = RingBuffer_getSHMemSize(bufferSize);
    void* sharedData = mmap(NULL, shmSize, PROT_READ | PROT_WRITE, MAP_SHARED, shmFd, 0);
    if (sharedData == MAP_FAILED) return NULL;
    memset(sharedData, 0, shmSize);

    RingBuffer* ring = calloc(1, sizeof(RingBuffer));
    ring->sharedData = sharedData;
    ring->head = sharedData + offsetof(struct Offsets, head);
    ring->tail = sharedData + offsetof(struct Offsets, tail);
    ring->status = sharedData + offsetof(struct Offsets, status);
    ring->buffer = sharedData + offsetof(struct Offsets, buffer);
    ring->bufferSize = bufferSize;

    RingBuffer_setStatus(ring, RING_STATUS_IDLE);
    return ring;
}

uint32_t RingBuffer_size(RingBuffer* ring) {
    return RingBuffer_getTail(ring) - RingBuffer_getHead(ring);
}

uint32_t RingBuffer_freeSpace(RingBuffer* ring) {
    return ring->bufferSize - RingBuffer_size(ring);
}

bool RingBuffer_read(RingBuffer* ring, void* data, uint32_t size) {
    if (size > ring->bufferSize) {
        debug_printf("ring: buffer overflow on read (%d/%d)\n", size, ring->bufferSize);
        return false;
    }

    if (!RingBuffer_waitForRead(ring, size)) return false;
    uint32_t head = RingBuffer_getHead(ring);
    uint32_t offset = head & (ring->bufferSize - 1);

    if ((offset + size) <= ring->bufferSize) {
        memcpy(data, ring->buffer + offset, size);
    }
    else {
        uint32_t start = ring->bufferSize - offset;
        memcpy(data, ring->buffer + offset, start);
        memcpy(data + start, ring->buffer, size - start);
    }

    RingBuffer_setHead(ring, head + size);
    return true;
}

bool RingBuffer_write(RingBuffer* ring, const void* data, uint32_t size) {
    if (size > ring->bufferSize) {
        debug_printf("ring: buffer overflow on write (%d/%d)\n", size, ring->bufferSize);
        return false;
    }

    if (!RingBuffer_waitForWrite(ring, size)) return false;
    uint32_t tail = RingBuffer_getTail(ring);
    uint32_t offset = tail & (ring->bufferSize - 1);

    if ((offset + size) <= ring->bufferSize) {
        memcpy(ring->buffer + offset, data, size);
    }
    else {
        uint32_t start = ring->bufferSize - offset;
        memcpy(ring->buffer + offset, data, start);
        memcpy(ring->buffer, data + start, size - start);
    }

    RingBuffer_setTail(ring, tail + size);
    return true;
}

uint32_t RingBuffer_getSHMemSize(uint32_t bufferSize) {
    STRUCT_OFFSETS();

    return bufferSize + offsetof(struct Offsets, buffer);
}

void RingBuffer_free(RingBuffer* ring) {
    if (!ring) return;

    if (ring->sharedData) {
        RingBuffer_setStatus(ring, RING_STATUS_EXIT);
        munmap(ring->sharedData, RingBuffer_getSHMemSize(ring->bufferSize));
        ring->sharedData = NULL;
    }

    free(ring);
}

bool RingBuffer_waitForRead(RingBuffer* ring, uint32_t size) {
#if RING_USE_FUTEX
    uint32_t spinIter = 0;
    while (1) {
        if (RingBuffer_size(ring) >= size) return true;
        if (RingBuffer_hasStatus(ring, RING_STATUS_EXIT)) return false;
        if (spinIter++ < RING_FUTEX_SPIN) { thrd_yield(); continue; }
        uint32_t observedTail = RingBuffer_getTail(ring);
        if (RingBuffer_size(ring) >= size) return true;
        rbFutexWait(ring->tail, observedTail, RING_FUTEX_WAIT_MS);
    }
#else
    uint32_t busyWaitIter = 0;
    do {
        if (RingBuffer_size(ring) >= size) break;
        busyWait(&busyWaitIter);
        if (RingBuffer_hasStatus(ring, RING_STATUS_EXIT)) return false;
    }
    while (1);
    return true;
#endif
}

bool RingBuffer_waitForWrite(RingBuffer* ring, uint32_t size) {
#if RING_USE_FUTEX
    uint32_t spinIter = 0;
    while (1) {
        if (RingBuffer_freeSpace(ring) >= size) return true;
        if (RingBuffer_hasStatus(ring, RING_STATUS_EXIT)) return false;
        if (spinIter++ < RING_FUTEX_SPIN) { thrd_yield(); continue; }
        uint32_t observedHead = RingBuffer_getHead(ring);
        if (RingBuffer_freeSpace(ring) >= size) return true;
        rbFutexWait(ring->head, observedHead, RING_FUTEX_WAIT_MS);
    }
#else
    uint32_t busyWaitIter = 0;
    do {
        if (RingBuffer_freeSpace(ring) >= size) break;
        busyWait(&busyWaitIter);
        if (RingBuffer_hasStatus(ring, RING_STATUS_EXIT)) return false;
    }
    while (1);
    return true;
#endif
}