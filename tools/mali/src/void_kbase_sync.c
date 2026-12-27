/*
 * Void Studio Independent Mali kbase Backend — Userspace Syncobj Provider
 *
 * Implements Mesa's struct util_sync_provider in userspace without DRM
 * syncobj kernel ioctls, supporting both binary and timeline semaphores/fences,
 * GPU fault propagation, and eventfd-backed export/import handles.
 *
 * SPDX-License-Identifier: MIT
 */

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "void_kbase_internal.h"

#include <errno.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <time.h>
#include <unistd.h>

#define SYNC_INITIAL_CAP 128U

struct void_sync_follower {
   uint32_t handle;
   uint64_t src_seqno;
   uint64_t dst_gen;
   uint64_t src_point;
   uint64_t dst_point;
};

struct void_sync_slot {
   bool in_use;
   bool signaled;
   uint64_t generation;
   uint64_t value;
   int fault_status;
   bool has_atom;
   uint8_t atom_id;
   uint64_t atom_seqno;
   uint32_t nr_followers;
   uint32_t cap_followers;
   struct void_sync_follower *followers;
};

struct void_kbase_sync_provider {
   struct util_sync_provider base;
   pthread_mutex_t lock;
   pthread_cond_t cond;
   uint32_t refcnt;
   uint32_t cap;
   uint64_t next_gen;
   struct void_sync_slot *slots;
};

static inline struct void_kbase_sync_provider *
to_void_sync(struct util_sync_provider *p)
{
   return (struct void_kbase_sync_provider *)p;
}

static struct void_sync_slot *
lookup_slot_locked(struct void_kbase_sync_provider *sp, uint32_t handle)
{
   if (handle == 0 || handle >= sp->cap)
      return NULL;
   if (!sp->slots[handle].in_use)
      return NULL;
   return &sp->slots[handle];
}

static int
init_monotonic_cond(pthread_cond_t *cond)
{
   pthread_condattr_t attr;
   if (pthread_condattr_init(&attr) != 0)
      return -1;
   pthread_condattr_setclock(&attr, CLOCK_MONOTONIC);
   int rc = pthread_cond_init(cond, &attr);
   pthread_condattr_destroy(&attr);
   return rc;
}

static void
abs_nsec_to_timespec(int64_t abs_nsec, struct timespec *ts)
{
   if (abs_nsec <= 0) {
      ts->tv_sec = 0;
      ts->tv_nsec = 0;
      return;
   }
   ts->tv_sec = (time_t)(abs_nsec / 1000000000LL);
   ts->tv_nsec = (long)(abs_nsec % 1000000000LL);
}

static int64_t
now_monotonic_ns(void)
{
   struct timespec ts;
   clock_gettime(CLOCK_MONOTONIC, &ts);
   return (int64_t)ts.tv_sec * 1000000000LL + (int64_t)ts.tv_nsec;
}

static int
sync_create(struct util_sync_provider *p, uint32_t flags, uint32_t *handle)
{
   struct void_kbase_sync_provider *sp = to_void_sync(p);
   if (!handle) {
      errno = EINVAL;
      return -1;
   }

   pthread_mutex_lock(&sp->lock);

   uint32_t chosen = 0;
   for (uint32_t i = 1; i < sp->cap; i++) {
      if (!sp->slots[i].in_use) {
         chosen = i;
         break;
      }
   }

   if (chosen == 0) {
      uint32_t new_cap = sp->cap * 2U;
      struct void_sync_slot *grown = (struct void_sync_slot *)realloc(
         sp->slots, new_cap * sizeof(struct void_sync_slot));
      if (!grown) {
         pthread_mutex_unlock(&sp->lock);
         errno = ENOMEM;
         return -1;
      }
      memset(grown + sp->cap, 0,
             (new_cap - sp->cap) * sizeof(struct void_sync_slot));
      chosen = sp->cap;
      sp->slots = grown;
      sp->cap = new_cap;
   }

   struct void_sync_slot *s = &sp->slots[chosen];
   struct void_sync_follower *old_followers = s->followers;
   uint32_t old_cap = s->cap_followers;
   memset(s, 0, sizeof(*s));
   s->followers = old_followers;
   s->cap_followers = old_cap;
   s->in_use = true;
   s->generation = ++sp->next_gen;
   s->signaled = (flags & DRM_SYNCOBJ_CREATE_SIGNALED) != 0;
   s->value = s->signaled ? 1ULL : 0ULL;

   *handle = chosen;
   pthread_mutex_unlock(&sp->lock);
   return 0;
}

static int
sync_destroy(struct util_sync_provider *p, uint32_t handle)
{
   struct void_kbase_sync_provider *sp = to_void_sync(p);
   pthread_mutex_lock(&sp->lock);
   struct void_sync_slot *s = lookup_slot_locked(sp, handle);
   if (!s) {
      pthread_mutex_unlock(&sp->lock);
      errno = ENOENT;
      return -1;
   }
   free(s->followers);
   memset(s, 0, sizeof(*s));
   pthread_cond_broadcast(&sp->cond);
   pthread_mutex_unlock(&sp->lock);
   return 0;
}

static int
sync_reset(struct util_sync_provider *p, const uint32_t *handles,
           uint32_t handle_count)
{
   struct void_kbase_sync_provider *sp = to_void_sync(p);
   pthread_mutex_lock(&sp->lock);
   for (uint32_t i = 0; i < handle_count; i++) {
      struct void_sync_slot *s = lookup_slot_locked(sp, handles[i]);
      if (!s) {
         pthread_mutex_unlock(&sp->lock);
         errno = ENOENT;
         return -1;
      }
      s->signaled = false;
      s->value = 0;
      s->fault_status = 0;
      s->has_atom = false;
   }
   pthread_mutex_unlock(&sp->lock);
   return 0;
}

static void
signal_slot_locked(struct void_kbase_sync_provider *sp,
                   struct void_sync_slot *s, uint64_t point, int fault_status,
                   int depth, uint64_t seqno)
{
   if (depth > 8)
      return;
   /* PanVK reuses queue->sync for every vertex and fragment submission.
    * An older completion may still own exported fences, but must never
    * release the resources or clear the dependency of a later submission. */
   bool current = !seqno || (s->has_atom && s->atom_seqno == seqno);
   if (current) {
      if (point > s->value)
         s->value = point;
      else if (!point && !s->value)
         s->value = 1;
      s->signaled = true;
      s->fault_status = fault_status;
      s->has_atom = false;
   }

   if (s->nr_followers == 0)
      return;

   /* Partition ready followers from timeline followers waiting on a higher point. */
   uint32_t nf = s->nr_followers;
   struct void_sync_follower *ready =
      (struct void_sync_follower *)malloc(nf * sizeof(*ready));
   if (!ready)
      return;
   uint32_t nready = 0;
   uint32_t nkeep = 0;
   for (uint32_t i = 0; i < nf; i++) {
      struct void_sync_follower f = s->followers[i];
      bool owns = f.src_seqno ? f.src_seqno == seqno : current;
      if (owns && (f.src_point == 0 || s->value >= f.src_point))
         ready[nready++] = f;
      else
         s->followers[nkeep++] = f;
   }
   s->nr_followers = nkeep;

   for (uint32_t i = 0; i < nready; i++) {
      struct void_sync_slot *dst = lookup_slot_locked(sp, ready[i].handle);
      if (dst && dst->generation == ready[i].dst_gen)
         signal_slot_locked(sp, dst, ready[i].dst_point, fault_status,
                            depth + 1, ready[i].dst_point ? 0 : ready[i].src_seqno);
   }
   free(ready);
}

static int
sync_signal(struct util_sync_provider *p, const uint32_t *handles,
            uint32_t handle_count)
{
   struct void_kbase_sync_provider *sp = to_void_sync(p);
   pthread_mutex_lock(&sp->lock);
   for (uint32_t i = 0; i < handle_count; i++) {
      struct void_sync_slot *s = lookup_slot_locked(sp, handles[i]);
      if (!s) {
         pthread_mutex_unlock(&sp->lock);
         errno = ENOENT;
         return -1;
      }
      signal_slot_locked(sp, s, 0, 0, 0, 0);
   }
   pthread_cond_broadcast(&sp->cond);
   pthread_mutex_unlock(&sp->lock);
   return 0;
}

static int
sync_timeline_signal(struct util_sync_provider *p, const uint32_t *handles,
                     uint64_t *points, uint32_t handle_count)
{
   struct void_kbase_sync_provider *sp = to_void_sync(p);
   pthread_mutex_lock(&sp->lock);
   for (uint32_t i = 0; i < handle_count; i++) {
      struct void_sync_slot *s = lookup_slot_locked(sp, handles[i]);
      if (!s) {
         pthread_mutex_unlock(&sp->lock);
         errno = ENOENT;
         return -1;
      }
      signal_slot_locked(sp, s, points[i], 0, 0, 0);
   }
   pthread_cond_broadcast(&sp->cond);
   pthread_mutex_unlock(&sp->lock);
   return 0;
}

static int
sync_wait_common(struct util_sync_provider *p, uint32_t *handles,
                 uint64_t *points, unsigned num_handles, int64_t timeout_nsec,
                 unsigned flags, uint32_t *first_signaled)
{
   struct void_kbase_sync_provider *sp = to_void_sync(p);
   if (num_handles == 0)
      return 0;
   if (!handles) {
      errno = EINVAL;
      return -1;
   }

   bool wait_all = (flags & DRM_SYNCOBJ_WAIT_FLAGS_WAIT_ALL) != 0;
   bool infinite = (timeout_nsec == INT64_MAX);
   bool expired = false;
   struct timespec deadline;
   if (!infinite && timeout_nsec > 0)
      abs_nsec_to_timespec(timeout_nsec, &deadline);

   pthread_mutex_lock(&sp->lock);
   for (;;) {
      uint32_t ready_count = 0;
      uint32_t first_idx = UINT32_MAX;

      for (unsigned i = 0; i < num_handles; i++) {
         struct void_sync_slot *s = lookup_slot_locked(sp, handles[i]);
         if (!s) {
            pthread_mutex_unlock(&sp->lock);
            errno = ENOENT;
            return -1;
         }

         bool ready;
         if (points && points[i] > 0)
            ready = (s->value >= points[i]);
         else
            ready = s->signaled ||
                    ((flags & DRM_SYNCOBJ_WAIT_FLAGS_WAIT_AVAILABLE) && s->has_atom);

         if (ready) {
            ready_count++;
            if (first_idx == UINT32_MAX)
               first_idx = i;
         }
      }

      if ((wait_all && ready_count == num_handles) ||
          (!wait_all && ready_count > 0)) {
         if (first_signaled)
            *first_signaled = (first_idx == UINT32_MAX) ? 0 : first_idx;
         pthread_mutex_unlock(&sp->lock);
         return 0;
      }

      if (timeout_nsec <= 0 || expired) {
         pthread_mutex_unlock(&sp->lock);
         errno = ETIME;
         return -1;
      }

      int rc;
      if (infinite) {
         rc = pthread_cond_wait(&sp->cond, &sp->lock);
      } else {
         if (now_monotonic_ns() >= timeout_nsec) {
            pthread_mutex_unlock(&sp->lock);
            errno = ETIME;
            return -1;
         }
         rc = pthread_cond_timedwait(&sp->cond, &sp->lock, &deadline);
      }

      /* The fence may have signaled while this thread was stopped past its
       * deadline. Check once more before reporting a timeout. */
      if (rc == ETIMEDOUT)
         expired = true;
   }
}

static int
sync_wait(struct util_sync_provider *p, uint32_t *handles, unsigned num_handles,
          int64_t timeout_nsec, unsigned flags, uint32_t *first_signaled)
{
   return sync_wait_common(p, handles, NULL, num_handles, timeout_nsec, flags,
                           first_signaled);
}

static int
sync_timeline_wait(struct util_sync_provider *p, uint32_t *handles,
                   uint64_t *points, unsigned num_handles, int64_t timeout_nsec,
                   unsigned flags, uint32_t *first_signaled)
{
   return sync_wait_common(p, handles, points, num_handles, timeout_nsec, flags,
                           first_signaled);
}

static int
sync_query(struct util_sync_provider *p, uint32_t *handles, uint64_t *points,
           uint32_t handle_count, uint32_t flags)
{
   (void)flags;
   struct void_kbase_sync_provider *sp = to_void_sync(p);
   pthread_mutex_lock(&sp->lock);
   for (uint32_t i = 0; i < handle_count; i++) {
      struct void_sync_slot *s = lookup_slot_locked(sp, handles[i]);
      if (!s) {
         pthread_mutex_unlock(&sp->lock);
         errno = ENOENT;
         return -1;
      }
      points[i] = s->value;
   }
   pthread_mutex_unlock(&sp->lock);
   return 0;
}

static int
sync_transfer(struct util_sync_provider *p, uint32_t dst_handle,
              uint64_t dst_point, uint32_t src_handle, uint64_t src_point,
              uint32_t flags)
{
   (void)flags;
   struct void_kbase_sync_provider *sp = to_void_sync(p);
   pthread_mutex_lock(&sp->lock);
   struct void_sync_slot *src = lookup_slot_locked(sp, src_handle);
   struct void_sync_slot *dst = lookup_slot_locked(sp, dst_handle);
   if (!src || !dst) {
      pthread_mutex_unlock(&sp->lock);
      errno = ENOENT;
      return -1;
   }

   bool src_ready = src_point ? (src->value >= src_point) : src->signaled;
   if (src_ready) {
      signal_slot_locked(sp, dst, dst_point, src->fault_status, 0, 0);
   } else {
      if (!dst_point) {
         dst->signaled = false;
         dst->value = 0;
      }
      dst->fault_status = 0;
      dst->has_atom = src->has_atom;
      dst->atom_id = src->atom_id;
      dst->atom_seqno = src->atom_seqno;
      if (src != dst) {
         if (src->nr_followers == src->cap_followers) {
            uint32_t new_cap = src->cap_followers ? (src->cap_followers * 2U) : 16U;
            struct void_sync_follower *grown = (struct void_sync_follower *)realloc(
               src->followers, new_cap * sizeof(*grown));
            if (!grown) {
               pthread_mutex_unlock(&sp->lock);
               errno = ENOMEM;
               return -1;
            }
            src->followers = grown;
            src->cap_followers = new_cap;
         }
         src->followers[src->nr_followers].handle = dst_handle;
         src->followers[src->nr_followers].src_seqno =
            src->has_atom && !src_point ? src->atom_seqno : 0;
         src->followers[src->nr_followers].dst_gen = dst->generation;
         src->followers[src->nr_followers].src_point = src_point;
         src->followers[src->nr_followers].dst_point = dst_point;
         src->nr_followers++;
      }
   }
   pthread_cond_broadcast(&sp->cond);
   pthread_mutex_unlock(&sp->lock);
   return 0;
}

static int
sync_export_sync_file(struct util_sync_provider *p, uint32_t handle,
                      int *out_sync_file_fd)
{
   if (!out_sync_file_fd) {
      errno = EINVAL;
      return -1;
   }

   /* An empty binary syncobj has no payload to export. Never block the
    * caller that may itself be responsible for submitting the first job. */
   struct void_kbase_sync_provider *sp = to_void_sync(p);
   pthread_mutex_lock(&sp->lock);
   struct void_sync_slot *slot = lookup_slot_locked(sp, handle);
   int error = !slot ? ENOENT : (!slot->signaled && !slot->has_atom ? EINVAL : 0);
   pthread_mutex_unlock(&sp->lock);
   if (error) {
      errno = error;
      return -1;
   }

   /* Wait for completion and return -1 (Vulkan / Mesa SYNC_FD representation of
    * an already-signaled fence). Returning -1 avoids passing non-sync_file fds
    * (like eventfd) into kernel SYNC_IOC_MERGE (-ENOTTY) in
    * vk_drm_copy_sync_file_payloads(). */
   if (sync_wait_common(p, &handle, NULL, 1, INT64_MAX,
                        DRM_SYNCOBJ_WAIT_FLAGS_WAIT_ALL, NULL) != 0)
      return -1;

   *out_sync_file_fd = -1;
   return 0;
}

static int
sync_import_sync_file(struct util_sync_provider *p, uint32_t handle,
                      int sync_file_fd)
{
   if (sync_file_fd >= 0) {
      struct pollfd pfd = { .fd = sync_file_fd, .events = POLLIN };
      int prc;
      do {
         prc = poll(&pfd, 1, -1);
      } while (prc < 0 && errno == EINTR);
   }
   return sync_signal(p, &handle, 1);
}

static int
sync_handle_to_fd(struct util_sync_provider *p, uint32_t handle, int *out_fd)
{
   if (!out_fd) {
      errno = EINVAL;
      return -1;
   }
   if (sync_wait_common(p, &handle, NULL, 1, INT64_MAX,
                        DRM_SYNCOBJ_WAIT_FLAGS_WAIT_ALL, NULL) != 0)
      return -1;

   int efd = eventfd(1, EFD_CLOEXEC | EFD_NONBLOCK);
   if (efd < 0)
      return -1;
   *out_fd = efd;
   return 0;
}

static int
sync_fd_to_handle(struct util_sync_provider *p, int obj_fd, uint32_t *handle)
{
   if (!handle) {
      errno = EINVAL;
      return -1;
   }
   uint32_t h = 0;
   if (sync_create(p, 0, &h) != 0)
      return -1;
   if (sync_import_sync_file(p, h, obj_fd) != 0) {
      sync_destroy(p, h);
      return -1;
   }
   *handle = h;
   return 0;
}

static struct util_sync_provider *
sync_clone(struct util_sync_provider *p)
{
   struct void_kbase_sync_provider *sp = to_void_sync(p);
   pthread_mutex_lock(&sp->lock);
   sp->refcnt++;
   pthread_mutex_unlock(&sp->lock);
   return p;
}

static void
sync_finalize(struct util_sync_provider *p)
{
   struct void_kbase_sync_provider *sp = to_void_sync(p);
   pthread_mutex_lock(&sp->lock);
   uint32_t rem = --sp->refcnt;
   pthread_mutex_unlock(&sp->lock);
   if (rem > 0)
      return;

   pthread_cond_destroy(&sp->cond);
   pthread_mutex_destroy(&sp->lock);
   for (uint32_t i = 0; i < sp->cap; i++)
      free(sp->slots[i].followers);
   free(sp->slots);
   free(sp);
}

struct util_sync_provider *
void_kbase_sync_provider_create(void)
{
   struct void_kbase_sync_provider *sp =
      (struct void_kbase_sync_provider *)calloc(1, sizeof(*sp));
   if (!sp)
      return NULL;

   sp->slots = (struct void_sync_slot *)calloc(
      SYNC_INITIAL_CAP, sizeof(struct void_sync_slot));
   if (!sp->slots) {
      free(sp);
      return NULL;
   }

   if (pthread_mutex_init(&sp->lock, NULL) != 0) {
      free(sp->slots);
      free(sp);
      return NULL;
   }
   if (init_monotonic_cond(&sp->cond) != 0) {
      pthread_mutex_destroy(&sp->lock);
      free(sp->slots);
      free(sp);
      return NULL;
   }

   sp->cap = SYNC_INITIAL_CAP;
   sp->refcnt = 1;

   sp->base.create = sync_create;
   sp->base.destroy = sync_destroy;
   sp->base.handle_to_fd = sync_handle_to_fd;
   sp->base.fd_to_handle = sync_fd_to_handle;
   sp->base.import_sync_file = sync_import_sync_file;
   sp->base.export_sync_file = sync_export_sync_file;
   sp->base.wait = sync_wait;
   sp->base.reset = sync_reset;
   sp->base.signal = sync_signal;
   sp->base.timeline_signal = sync_timeline_signal;
   sp->base.timeline_wait = sync_timeline_wait;
   sp->base.query = sync_query;
   sp->base.transfer = sync_transfer;
   sp->base.finalize = sync_finalize;
   sp->base.clone = sync_clone;
   sp->base.binary_wait_available = 1;

   return &sp->base;
}

int
void_kbase_sync_complete_atom(struct util_sync_provider *p, uint32_t handle,
                              uint64_t seqno, int fault_status)
{
   struct void_kbase_sync_provider *sp = to_void_sync(p);
   pthread_mutex_lock(&sp->lock);
   struct void_sync_slot *s = lookup_slot_locked(sp, handle);
   if (!s) {
      pthread_mutex_unlock(&sp->lock);
      errno = ENOENT;
      return -1;
   }
   signal_slot_locked(sp, s, 0, fault_status, 0, seqno);
   pthread_cond_broadcast(&sp->cond);
   pthread_mutex_unlock(&sp->lock);
   return 0;
}

int
void_kbase_sync_reset_binary(struct util_sync_provider *p, uint32_t handle)
{
   return sync_reset(p, &handle, 1);
}

int
void_kbase_sync_wait_binary(struct util_sync_provider *p,
                            const uint32_t *handles, uint32_t count,
                            int64_t timeout_ns, bool wait_all)
{
   if (count == 0)
      return 0;
   uint32_t *copy = (uint32_t *)malloc(count * sizeof(uint32_t));
   if (!copy) {
      errno = ENOMEM;
      return -1;
   }
   memcpy(copy, handles, count * sizeof(uint32_t));
   int64_t abs_deadline =
      (timeout_ns == INT64_MAX) ? INT64_MAX
      : (timeout_ns <= 0)       ? 0
                                : now_monotonic_ns() + timeout_ns;
   int rc = sync_wait_common(p, copy, NULL, count, abs_deadline,
                             wait_all ? DRM_SYNCOBJ_WAIT_FLAGS_WAIT_ALL : 0,
                             NULL);
   free(copy);
   return rc;
}

int
void_kbase_sync_wait_job(struct util_sync_provider *p,
                         const uint32_t *handles, uint32_t count)
{
   /* Count only slices in which this process was really running. Android can
    * freeze the whole app for longer than the timeout, and the event thread
    * needs time to collect the finished job after it thaws. */
   int64_t left = VOID_JM_COMPAT_TIMEOUT_NS;
   while (left > 0) {
      int64_t start = now_monotonic_ns();
      if (void_kbase_sync_wait_binary(p, handles, count,
                                      VOID_JM_COMPAT_SLICE_NS, true) == 0)
         return 0;
      if (errno != ETIME)
         return -1;
      if (now_monotonic_ns() - start < 3 * VOID_JM_COMPAT_SLICE_NS)
         left -= VOID_JM_COMPAT_SLICE_NS;
   }
   errno = ETIME;
   return -1;
}

int
void_kbase_sync_get_fault(struct util_sync_provider *p, uint32_t handle)
{
   struct void_kbase_sync_provider *sp = to_void_sync(p);
   pthread_mutex_lock(&sp->lock);
   struct void_sync_slot *s = lookup_slot_locked(sp, handle);
   int fault = s ? s->fault_status : 0;
   pthread_mutex_unlock(&sp->lock);
   return fault;
}

void
void_kbase_sync_attach_atom(struct util_sync_provider *p, uint32_t handle,
                            uint8_t atom_id, uint64_t seqno)
{
   struct void_kbase_sync_provider *sp = to_void_sync(p);
   pthread_mutex_lock(&sp->lock);
   struct void_sync_slot *s = lookup_slot_locked(sp, handle);
   if (s) {
      s->signaled = false;
      s->value = 0;
      s->fault_status = 0;
      s->has_atom = true;
      s->atom_id = atom_id;
      s->atom_seqno = seqno;
      pthread_cond_broadcast(&sp->cond);
   }
   pthread_mutex_unlock(&sp->lock);
}

bool
void_kbase_sync_peek_atom(struct util_sync_provider *p, uint32_t handle,
                          uint8_t *atom_id_out, uint64_t *seqno_out)
{
   struct void_kbase_sync_provider *sp = to_void_sync(p);
   pthread_mutex_lock(&sp->lock);
   struct void_sync_slot *s = lookup_slot_locked(sp, handle);
   bool ok = (s && !s->signaled && s->has_atom);
   if (ok) {
      if (atom_id_out)
         *atom_id_out = s->atom_id;
      if (seqno_out)
         *seqno_out = s->atom_seqno;
   }
   pthread_mutex_unlock(&sp->lock);
   return ok;
}
