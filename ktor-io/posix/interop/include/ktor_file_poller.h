/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

#ifndef KTOR_FILE_POLLER_H
#define KTOR_FILE_POLLER_H

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <errno.h>
#include <stdint.h>

#if defined(__linux__)
#include <fcntl.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>
#include <sys/epoll.h>
#include <sys/eventfd.h>
#include <unistd.h>
#elif defined(__APPLE__)
#include <fcntl.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>
#include <sys/event.h>
#include <sys/time.h>
#include <unistd.h>
#else
#include <stdint.h>
#endif

#if defined(__linux__) || defined(__APPLE__)

#define KTOR_FILE_POLLER_WAKE_SLOT (-2)
#define KTOR_FILE_POLLER_WORKERS 4

enum ktor_file_poller_state {
    KTOR_FILE_POLLER_FREE,
    KTOR_FILE_POLLER_QUEUED,
    KTOR_FILE_POLLER_RUNNING,
    KTOR_FILE_POLLER_COMPLETED
};

enum ktor_file_poller_operation {
    KTOR_FILE_POLLER_OPEN,
    KTOR_FILE_POLLER_READ,
    KTOR_FILE_POLLER_CLOSE
};

struct ktor_file_poller_request {
    enum ktor_file_poller_state state;
    enum ktor_file_poller_operation operation;
    int slot;
    int fd;
    char *path;
    void *address;
    size_t length;
    off_t offset;
    struct ktor_file_poller_request *next;
};

struct ktor_file_poller {
    unsigned entries;
    pthread_mutex_t mutex;
    pthread_cond_t condition;
    pthread_t workers[KTOR_FILE_POLLER_WORKERS];
    unsigned worker_count;
    int stopping;
    struct ktor_file_poller_request *requests;
    struct ktor_file_poller_request *jobs_head;
    struct ktor_file_poller_request *jobs_tail;
    int *completion_slots;
    int *completion_results;
    unsigned completion_capacity;
    unsigned completion_head;
    unsigned completion_count;
#if defined(__linux__)
    int event_fd;
    int poll_fd;
#else
    int poll_fd;
#endif
};

static inline void ktor_file_poller_signal(struct ktor_file_poller *poller) {
#if defined(__linux__)
    uint64_t value = 1;
    ssize_t result;
    do {
        result = write(poller->event_fd, &value, sizeof(value));
    } while (result < 0 && errno == EINTR);
#else
    struct kevent event;
    EV_SET(&event, 1, EVFILT_USER, 0, NOTE_TRIGGER, 0, NULL);
    kevent(poller->poll_fd, &event, 1, NULL, 0, NULL);
#endif
}

static inline void ktor_file_poller_reset_signal(struct ktor_file_poller *poller) {
#if defined(__linux__)
    uint64_t value;
    ssize_t result;
    do {
        result = read(poller->event_fd, &value, sizeof(value));
    } while (result < 0 && errno == EINTR);
#else
    struct kevent event;
    struct timespec timeout = {0, 0};
    kevent(poller->poll_fd, NULL, 0, &event, 1, &timeout);
#endif
}

static inline void ktor_file_poller_complete_locked(
    struct ktor_file_poller *poller,
    int slot,
    int result
) {
    if (poller->completion_count >= poller->completion_capacity) return;
    unsigned index = (poller->completion_head + poller->completion_count) % poller->completion_capacity;
    poller->completion_slots[index] = slot;
    poller->completion_results[index] = result;
    poller->completion_count++;
    ktor_file_poller_signal(poller);
}

static inline int ktor_file_poller_execute(struct ktor_file_poller_request *request) {
    if (request->operation == KTOR_FILE_POLLER_OPEN) {
        int fd = open(request->path, O_RDONLY | O_CLOEXEC);
        return fd < 0 ? -errno : fd;
    }
    if (request->operation == KTOR_FILE_POLLER_READ) {
        ssize_t result;
        do {
            result = pread(request->fd, request->address, request->length, request->offset);
        } while (result < 0 && errno == EINTR);
        return result < 0 ? -errno : (int) result;
    }

    int result = close(request->fd);
    return result < 0 ? -errno : 0;
}

static inline void *ktor_file_poller_worker(void *value) {
    struct ktor_file_poller *poller = value;
    while (1) {
        pthread_mutex_lock(&poller->mutex);
        while (poller->jobs_head == NULL && !poller->stopping) {
            pthread_cond_wait(&poller->condition, &poller->mutex);
        }
        if (poller->stopping) {
            pthread_mutex_unlock(&poller->mutex);
            return NULL;
        }

        struct ktor_file_poller_request *request = poller->jobs_head;
        poller->jobs_head = request->next;
        if (poller->jobs_head == NULL) poller->jobs_tail = NULL;
        request->next = NULL;
        request->state = KTOR_FILE_POLLER_RUNNING;
        pthread_mutex_unlock(&poller->mutex);

        int result = ktor_file_poller_execute(request);

        pthread_mutex_lock(&poller->mutex);
        free(request->path);
        request->path = NULL;
        if (poller->stopping) {
            if (request->operation == KTOR_FILE_POLLER_OPEN && result >= 0) close(result);
            request->state = KTOR_FILE_POLLER_FREE;
        } else {
            request->state = KTOR_FILE_POLLER_COMPLETED;
            ktor_file_poller_complete_locked(poller, request->slot, result);
        }
        pthread_mutex_unlock(&poller->mutex);
    }
}

static inline int64_t ktor_file_poller_create(unsigned entries) {
    if (entries == 0) return -EINVAL;
    struct ktor_file_poller *poller = calloc(1, sizeof(*poller));
    if (poller == NULL) return -ENOMEM;
    poller->entries = entries;
    poller->requests = calloc(entries, sizeof(*poller->requests));
    poller->completion_capacity = entries + 1;
    poller->completion_slots = calloc(poller->completion_capacity, sizeof(*poller->completion_slots));
    poller->completion_results = calloc(poller->completion_capacity, sizeof(*poller->completion_results));
    if (poller->requests == NULL || poller->completion_slots == NULL || poller->completion_results == NULL) {
        free(poller->requests);
        free(poller->completion_slots);
        free(poller->completion_results);
        free(poller);
        return -ENOMEM;
    }

#if defined(__linux__)
    poller->event_fd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    poller->poll_fd = epoll_create1(EPOLL_CLOEXEC);
    if (poller->event_fd < 0 || poller->poll_fd < 0) {
        int error = errno;
        if (poller->event_fd >= 0) close(poller->event_fd);
        if (poller->poll_fd >= 0) close(poller->poll_fd);
        free(poller->requests);
        free(poller->completion_slots);
        free(poller->completion_results);
        free(poller);
        return -error;
    }
    struct epoll_event event = {.events = EPOLLIN, .data.fd = poller->event_fd};
    if (epoll_ctl(poller->poll_fd, EPOLL_CTL_ADD, poller->event_fd, &event) < 0) {
        int error = errno;
        close(poller->event_fd);
        close(poller->poll_fd);
        free(poller->requests);
        free(poller->completion_slots);
        free(poller->completion_results);
        free(poller);
        return -error;
    }
#else
    poller->poll_fd = kqueue();
    if (poller->poll_fd < 0) {
        int error = errno;
        free(poller->requests);
        free(poller->completion_slots);
        free(poller->completion_results);
        free(poller);
        return -error;
    }
    struct kevent event;
    EV_SET(&event, 1, EVFILT_USER, EV_ADD | EV_CLEAR, 0, 0, NULL);
    if (kevent(poller->poll_fd, &event, 1, NULL, 0, NULL) < 0) {
        int error = errno;
        close(poller->poll_fd);
        free(poller->requests);
        free(poller->completion_slots);
        free(poller->completion_results);
        free(poller);
        return -error;
    }
#endif

    int mutex_result = pthread_mutex_init(&poller->mutex, NULL);
    int condition_result = mutex_result == 0 ? pthread_cond_init(&poller->condition, NULL) : mutex_result;
    if (condition_result != 0) {
        if (mutex_result == 0) pthread_mutex_destroy(&poller->mutex);
#if defined(__linux__)
        close(poller->event_fd);
#endif
        close(poller->poll_fd);
        free(poller->requests);
        free(poller->completion_slots);
        free(poller->completion_results);
        free(poller);
        return -ENOMEM;
    }

    unsigned worker_count = entries < KTOR_FILE_POLLER_WORKERS ? entries : KTOR_FILE_POLLER_WORKERS;
    for (unsigned index = 0; index < worker_count; index++) {
        int result = pthread_create(&poller->workers[index], NULL, ktor_file_poller_worker, poller);
        if (result != 0) {
            pthread_mutex_lock(&poller->mutex);
            poller->stopping = 1;
            pthread_cond_broadcast(&poller->condition);
            pthread_mutex_unlock(&poller->mutex);
            for (unsigned worker = 0; worker < poller->worker_count; worker++) {
                pthread_join(poller->workers[worker], NULL);
            }
            pthread_cond_destroy(&poller->condition);
            pthread_mutex_destroy(&poller->mutex);
#if defined(__linux__)
            close(poller->event_fd);
#endif
            close(poller->poll_fd);
            free(poller->requests);
            free(poller->completion_slots);
            free(poller->completion_results);
            free(poller);
            return -result;
        }
        poller->worker_count++;
    }
    return (int64_t) (uintptr_t) poller;
}

static inline void ktor_file_poller_destroy(uint64_t value) {
    struct ktor_file_poller *poller = (struct ktor_file_poller *) (uintptr_t) value;
    if (poller == NULL) return;
    pthread_mutex_lock(&poller->mutex);
    poller->stopping = 1;
    struct ktor_file_poller_request *request = poller->jobs_head;
    while (request != NULL) {
        struct ktor_file_poller_request *next = request->next;
        free(request->path);
        request->path = NULL;
        request->state = KTOR_FILE_POLLER_FREE;
        request->next = NULL;
        request = next;
    }
    poller->jobs_head = NULL;
    poller->jobs_tail = NULL;
    pthread_cond_broadcast(&poller->condition);
    pthread_mutex_unlock(&poller->mutex);

    for (unsigned index = 0; index < poller->worker_count; index++) {
        pthread_join(poller->workers[index], NULL);
    }
    for (unsigned index = 0; index < poller->completion_count; index++) {
        unsigned completion_index = (poller->completion_head + index) % poller->completion_capacity;
        int slot = poller->completion_slots[completion_index];
        int result = poller->completion_results[completion_index];
        if (slot >= 0 && (unsigned) slot < poller->entries &&
            poller->requests[slot].operation == KTOR_FILE_POLLER_OPEN && result >= 0) {
            close(result);
        }
    }
    for (unsigned index = 0; index < poller->entries; index++) free(poller->requests[index].path);
#if defined(__linux__)
    close(poller->event_fd);
#endif
    close(poller->poll_fd);
    pthread_cond_destroy(&poller->condition);
    pthread_mutex_destroy(&poller->mutex);
    free(poller->requests);
    free(poller->completion_slots);
    free(poller->completion_results);
    free(poller);
}

static inline int ktor_file_poller_submit(
    struct ktor_file_poller *poller,
    enum ktor_file_poller_operation operation,
    int fd,
    const char *path,
    void *address,
    size_t length,
    off_t offset,
    int slot
) {
    if (poller == NULL || slot < 0 || (unsigned) slot >= poller->entries) return -EINVAL;
    char *path_copy = path == NULL ? NULL : strdup(path);
    if (path != NULL && path_copy == NULL) return -ENOMEM;

    pthread_mutex_lock(&poller->mutex);
    struct ktor_file_poller_request *request = &poller->requests[slot];
    if (poller->stopping || request->state != KTOR_FILE_POLLER_FREE) {
        int error = poller->stopping ? -ESHUTDOWN : -EALREADY;
        pthread_mutex_unlock(&poller->mutex);
        free(path_copy);
        return error;
    }
    request->state = KTOR_FILE_POLLER_QUEUED;
    request->operation = operation;
    request->slot = slot;
    request->fd = fd;
    request->path = path_copy;
    request->address = address;
    request->length = length;
    request->offset = offset;
    request->next = NULL;
    if (poller->jobs_tail == NULL) {
        poller->jobs_head = request;
    } else {
        poller->jobs_tail->next = request;
    }
    poller->jobs_tail = request;
    pthread_cond_signal(&poller->condition);
    pthread_mutex_unlock(&poller->mutex);
    return 0;
}

static inline int ktor_file_poller_submit_open(uint64_t value, const char *path, int slot) {
    return ktor_file_poller_submit((struct ktor_file_poller *) (uintptr_t) value, KTOR_FILE_POLLER_OPEN, -1, path, NULL, 0, 0, slot);
}

static inline int ktor_file_poller_submit_read(
    uint64_t value,
    int fd,
    uint64_t address,
    int length,
    uint64_t offset,
    int slot
) {
    if (length < 0) return -EINVAL;
    return ktor_file_poller_submit(
        (struct ktor_file_poller *) (uintptr_t) value,
        KTOR_FILE_POLLER_READ,
        fd,
        NULL,
        (void *) (uintptr_t) address,
        (size_t) length,
        (off_t) offset,
        slot
    );
}

static inline int ktor_file_poller_submit_close(uint64_t value, int fd, int slot) {
    return ktor_file_poller_submit((struct ktor_file_poller *) (uintptr_t) value, KTOR_FILE_POLLER_CLOSE, fd, NULL, NULL, 0, 0, slot);
}

static inline int ktor_file_poller_submit_cancel(uint64_t value, int slot) {
    struct ktor_file_poller *poller = (struct ktor_file_poller *) (uintptr_t) value;
    if (poller == NULL || slot < 0 || (unsigned) slot >= poller->entries) return -EINVAL;
    pthread_mutex_lock(&poller->mutex);
    struct ktor_file_poller_request *request = &poller->requests[slot];
    if (request->state == KTOR_FILE_POLLER_QUEUED) {
        struct ktor_file_poller_request *previous = NULL;
        struct ktor_file_poller_request *current = poller->jobs_head;
        while (current != NULL && current != request) {
            previous = current;
            current = current->next;
        }
        if (current != NULL) {
            if (previous == NULL) poller->jobs_head = current->next;
            else previous->next = current->next;
            if (poller->jobs_tail == current) poller->jobs_tail = previous;
            current->next = NULL;
            free(current->path);
            current->path = NULL;
            current->state = KTOR_FILE_POLLER_COMPLETED;
            ktor_file_poller_complete_locked(poller, slot, -ECANCELED);
        }
    }
    pthread_mutex_unlock(&poller->mutex);
    return 0;
}

static inline int ktor_file_poller_submit_wake(uint64_t value) {
    struct ktor_file_poller *poller = (struct ktor_file_poller *) (uintptr_t) value;
    if (poller == NULL) return -EINVAL;
    pthread_mutex_lock(&poller->mutex);
    ktor_file_poller_complete_locked(poller, KTOR_FILE_POLLER_WAKE_SLOT, 0);
    pthread_mutex_unlock(&poller->mutex);
    return 0;
}

static inline int ktor_file_poller_take_completion_locked(
    struct ktor_file_poller *poller,
    int *slot,
    int *result
) {
    if (poller->completion_count == 0) return 0;
    unsigned index = poller->completion_head;
    *slot = poller->completion_slots[index];
    *result = poller->completion_results[index];
    poller->completion_head = (poller->completion_head + 1) % poller->completion_capacity;
    poller->completion_count--;
    if (*slot >= 0 && (unsigned) *slot < poller->entries) {
        poller->requests[*slot].state = KTOR_FILE_POLLER_FREE;
    }
    if (poller->completion_count > 0) ktor_file_poller_signal(poller);
    return 1;
}

static inline int ktor_file_poller_wait(uint64_t value, int *slot, int *result) {
    struct ktor_file_poller *poller = (struct ktor_file_poller *) (uintptr_t) value;
    if (poller == NULL || slot == NULL || result == NULL) return -EINVAL;
    while (1) {
#if defined(__linux__)
        struct epoll_event event;
        int count;
        do {
            count = epoll_wait(poller->poll_fd, &event, 1, -1);
        } while (count < 0 && errno == EINTR);
        if (count < 0) return -errno;
#else
        struct kevent event;
        int count;
        do {
            count = kevent(poller->poll_fd, NULL, 0, &event, 1, NULL);
        } while (count < 0 && errno == EINTR);
        if (count < 0) return -errno;
#endif
        ktor_file_poller_reset_signal(poller);
        pthread_mutex_lock(&poller->mutex);
        int found = ktor_file_poller_take_completion_locked(poller, slot, result);
        pthread_mutex_unlock(&poller->mutex);
        if (found) return 1;
    }
}

static inline int ktor_file_poller_register_event_fd(uint64_t value) {
    struct ktor_file_poller *poller = (struct ktor_file_poller *) (uintptr_t) value;
    if (poller == NULL) return -EINVAL;
#if defined(__linux__)
    return poller->event_fd;
#else
    return poller->poll_fd;
#endif
}

static inline int ktor_file_poller_drain(uint64_t value, int *slots, int *results, int capacity) {
    struct ktor_file_poller *poller = (struct ktor_file_poller *) (uintptr_t) value;
    if (poller == NULL || slots == NULL || results == NULL || capacity < 0) return -EINVAL;
    ktor_file_poller_reset_signal(poller);
    pthread_mutex_lock(&poller->mutex);
    int count = 0;
    while (count < capacity && ktor_file_poller_take_completion_locked(poller, &slots[count], &results[count])) {
        count++;
    }
    pthread_mutex_unlock(&poller->mutex);
    return count;
}

#else

static inline int64_t ktor_file_poller_create(unsigned entries) { return -ENOTSUP; }
static inline void ktor_file_poller_destroy(uint64_t value) {}
static inline int ktor_file_poller_submit_open(uint64_t value, const char *path, int slot) { return -ENOTSUP; }
static inline int ktor_file_poller_submit_read(
    uint64_t value,
    int fd,
    uint64_t address,
    int length,
    uint64_t offset,
    int slot
) { return -ENOTSUP; }
static inline int ktor_file_poller_submit_close(uint64_t value, int fd, int slot) { return -ENOTSUP; }
static inline int ktor_file_poller_submit_cancel(uint64_t value, int slot) { return -ENOTSUP; }
static inline int ktor_file_poller_submit_wake(uint64_t value) { return -ENOTSUP; }
static inline int ktor_file_poller_wait(uint64_t value, int *slot, int *result) { return -ENOTSUP; }
static inline int ktor_file_poller_register_event_fd(uint64_t value) { return -ENOTSUP; }
static inline int ktor_file_poller_drain(uint64_t value, int *slots, int *results, int capacity) { return -ENOTSUP; }

#endif

#endif