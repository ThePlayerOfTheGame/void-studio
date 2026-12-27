/*
 * Void Studio Independent Mali kbase Backend — Job Manager Dispatcher
 *
 * Translates PanVK JM job-chain submissions into ARM mali_kbase
 * struct base_jd_atom_v2 packets via KBASE_IOCTL_JOB_SUBMIT, chains
 * intra-context atom dependencies via hardware pre_dep slots, and runs a
 * background event reader thread consuming struct base_jd_event_v2 completions
 * from /dev/mali0.
 *
 * SPDX-License-Identifier: MIT
 */

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "void_kbase_internal.h"

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <sys/stat.h>
#include <unistd.h>

#ifndef PANFROST_JD_REQ_FS
#define PANFROST_JD_REQ_FS (1U << 0)
#endif

/* In both 64-byte formats, byte 16 lies within the opaque user data.
 * A dependency-only atom with that word set has no chain, deps, buffers,
 * or hardware requirements in either interpretation. Slot 0 is reserved
 * by our dispatcher. The completion echoes the tag in a different word
 * for the MT6789 padded layout and the upstream seq_nr-prefixed layout. */
#define VOID_JM_TAG UINT64_C(0x564f49444a4d)
_Static_assert(offsetof(struct base_jd_atom_v2, udata) == 8, "JM echo offset");

static uint64_t
monotonic_ms(void)
{
   struct timespec ts;
   clock_gettime(CLOCK_MONOTONIC, &ts);
   return (uint64_t)ts.tv_sec * 1000U + (uint64_t)ts.tv_nsec / 1000000U;
}

static int
submit_locked(struct void_kbase_jm *jm, const struct base_jd_atom_v2 *atom)
{
   uint64_t wide[8] = {0};
   struct kbase_ioctl_job_submit arg = {
      .addr = (uintptr_t)atom, .nr_atoms = 1, .stride = sizeof(*atom),
   };
   if (jm->layout == VOID_JM_V2) {
      int rc = jm->io->ioctl_fn(jm->fd, KBASE_IOCTL_JOB_SUBMIT, &arg);
      /* A rejected stride fails before dispatch. Never replay an accepted
       * job, a later failure, or a GPU fault. */
      if (rc == 0 || errno != EINVAL || !jm->allow_wide || jm->total_submitted)
         return rc;

      jm->layout = VOID_JM_CHECKING;
      wide[2] = VOID_JM_TAG;
      arg.addr = (uintptr_t)wide;
      arg.stride = sizeof(wide);
      if (jm->io->ioctl_fn(jm->fd, KBASE_IOCTL_JOB_SUBMIT, &arg) != 0) {
         jm->layout = VOID_JM_REJECTED;
         return -1;
      }
      struct timespec deadline;
      clock_gettime(CLOCK_MONOTONIC, &deadline);
      deadline.tv_sec++;
      while (jm->layout == VOID_JM_CHECKING && !jm->stopping) {
         int err = pthread_cond_timedwait(&jm->slot_cond, &jm->lock, &deadline);
         if (err && jm->layout == VOID_JM_CHECKING) {
            jm->layout = VOID_JM_REJECTED;
            pthread_cond_broadcast(&jm->slot_cond);
            errno = err;
            return -1;
         }
      }
      wide[2] = 0;
   }
   if (jm->stopping || (jm->layout != VOID_JM_PADDED && jm->layout != VOID_JM_PREFIXED)) {
      errno = jm->stopping ? ESHUTDOWN : EPROTO;
      return -1;
   }
   bool prefix = jm->layout == VOID_JM_PREFIXED;
   if (prefix)
      wide[0] = atom->udata.blob[0];
   memcpy(wide + (prefix ? 1 : 0), atom, sizeof(*atom));
   arg.addr = (uintptr_t)wide;
   arg.stride = sizeof(wide);
   return jm->io->ioctl_fn(jm->fd, KBASE_IOCTL_JOB_SUBMIT, &arg);
}

static void
complete_slot_locked(struct void_kbase_jm *jm, struct void_kbase_atom_slot *slot,
                     uint32_t event_code, uint32_t *out_sync_out,
                     int *fault_out, void ***bos_out, uint32_t *nr_bos_out)
{
   int fault = 0;
   if (event_code != BASE_JD_EVENT_DONE) {
      fault = (int)event_code;
      if (event_code >= BASE_JD_EVENT_JOB_CONFIG_FAULT &&
          event_code != BASE_JD_EVENT_DRV_TERMINATED) {
         jm->last_fault_code = event_code;
         jm->total_faults++;
      }
   }

   slot->event_code = event_code;
   slot->active = false;
   if (slot->seqno > jm->completed_seqno)
      jm->completed_seqno = slot->seqno;
   jm->total_completed++;

   *out_sync_out = slot->out_sync;
   *fault_out = fault;
   *bos_out = slot->bos;
   *nr_bos_out = slot->nr_bos;

   slot->out_sync = 0;
   slot->bos = NULL;
   slot->nr_bos = 0;
}

static void *
jm_event_thread_main(void *arg)
{
   struct void_kbase_jm *jm = (struct void_kbase_jm *)arg;

   for (;;) {
      struct pollfd pfds[2];
      pfds[0].fd = jm->fd;
      pfds[0].events = POLLIN;
      pfds[0].revents = 0;
      pfds[1].fd = jm->wake_pipe[0];
      pfds[1].events = POLLIN;
      pfds[1].revents = 0;

      int prc = jm->io->poll_fn(pfds, 2, -1);
      if (prc < 0) {
         if (errno == EINTR)
            continue;
         pthread_mutex_lock(&jm->lock);
         bool stop = jm->stopping;
         pthread_mutex_unlock(&jm->lock);
         if (!stop)
            void_kbase_diag_note_jm_event_eof();
         break;
      }

      if (pfds[1].revents & POLLIN) {
         uint8_t drain[16];
         (void)read(jm->wake_pipe[0], drain, sizeof(drain));
         pthread_mutex_lock(&jm->lock);
         bool stop = jm->stopping;
         pthread_mutex_unlock(&jm->lock);
         if (stop)
            break;
      }

      if (pfds[0].revents & (POLLIN | POLLERR | POLLHUP)) {
         struct base_jd_event_v2 ev;
         memset(&ev, 0, sizeof(ev));
         ssize_t n = jm->io->read_fn(jm->fd, &ev, sizeof(ev));
         if (n != (ssize_t)sizeof(ev)) {
            pthread_mutex_lock(&jm->lock);
            bool stop = jm->stopping;
            pthread_mutex_unlock(&jm->lock);
            if (stop || n <= 0) {
               if (!stop)
                  void_kbase_diag_note_jm_event_eof();
               break;
            }
            continue;
         }

         if (ev.event_code == BASE_JD_EVENT_DRV_TERMINATED) {
            pthread_mutex_lock(&jm->lock);
            bool stop = jm->stopping;
            pthread_mutex_unlock(&jm->lock);
            if (!stop)
               void_kbase_diag_note_jm_event_eof();
            break;
         }

         uint32_t out_sync = 0;
         int fault = 0;
         void **bos = NULL;
         uint32_t nr_bos = 0;
         bool matched = false;
         bool fragment = false;
         uint64_t jc = 0, submit_ms = 0;

         pthread_mutex_lock(&jm->lock);
         if (ev.atom_number == 0 && jm->layout == VOID_JM_CHECKING) {
            jm->layout = VOID_JM_REJECTED;
            if (ev.event_code == BASE_JD_EVENT_DONE) {
               if (ev.udata.blob[0] == 0 && ev.udata.blob[1] == VOID_JM_TAG)
                  jm->layout = VOID_JM_PADDED;
               else if (ev.udata.blob[0] == VOID_JM_TAG && ev.udata.blob[1] == 0)
                  jm->layout = VOID_JM_PREFIXED;
            }
            pthread_cond_broadcast(&jm->slot_cond);
         } else if (ev.atom_number >= 1 && ev.atom_number <= VOID_KBASE_MAX_ATOMS) {
            struct void_kbase_atom_slot *slot = &jm->slots[ev.atom_number];
            if (slot->active && slot->seqno == ev.udata.blob[0]) {
               fragment = slot->fragment;
               jc = slot->jc;
               submit_ms = slot->submit_ms;
               complete_slot_locked(jm, slot, ev.event_code, &out_sync, &fault,
                                    &bos, &nr_bos);
               matched = true;
               pthread_cond_broadcast(&jm->slot_cond);
            }
         }
         pthread_mutex_unlock(&jm->lock);

         if (matched) {
            if (fault && jm->fault_cb)
               jm->fault_cb(jm->bo_cb_ctx, jc, (uint32_t)fault,
                            monotonic_ms() - submit_ms);
            void_kbase_diag_inc_jm_complete((uint32_t)fault, fragment, ev.udata.blob[0]);
            if (out_sync && jm->sync)
               void_kbase_sync_complete_atom(jm->sync, out_sync, ev.udata.blob[0], fault);
            if (bos) {
               if (jm->bo_release_cb) {
                  for (uint32_t i = 0; i < nr_bos; i++)
                     jm->bo_release_cb(bos[i], jm->bo_cb_ctx);
               }
               free(bos);
            }
         }
      }
   }

   /* Unblock any lingering waiters if the context terminated unexpectedly. */
   pthread_mutex_lock(&jm->lock);
   for (uint32_t i = 1; i <= VOID_KBASE_MAX_ATOMS; i++) {
      if (jm->slots[i].active) {
         uint32_t out_sync = 0;
         int fault = 0;
         void **bos = NULL;
         uint32_t nr_bos = 0;
         uint64_t seqno = jm->slots[i].seqno;
         complete_slot_locked(jm, &jm->slots[i], BASE_JD_EVENT_TERMINATED,
                              &out_sync, &fault, &bos, &nr_bos);
         pthread_mutex_unlock(&jm->lock);
         if (out_sync && jm->sync)
            void_kbase_sync_complete_atom(jm->sync, out_sync, seqno, fault);
         if (bos) {
            if (jm->bo_release_cb) {
               for (uint32_t b = 0; b < nr_bos; b++)
                  jm->bo_release_cb(bos[b], jm->bo_cb_ctx);
            }
            free(bos);
         }
         pthread_mutex_lock(&jm->lock);
      }
   }
   pthread_cond_broadcast(&jm->slot_cond);
   pthread_mutex_unlock(&jm->lock);

   return NULL;
}

int
void_kbase_jm_init(struct void_kbase_jm *jm, int fd,
                   const struct void_kbase_io_ops *io,
                   struct util_sync_provider *sync)
{
   if (!jm || !io || fd < 0) {
      errno = EINVAL;
      return -1;
   }

   memset(jm, 0, sizeof(*jm));
   jm->fd = fd;
   jm->io = io;
   jm->sync = sync;
   jm->wake_pipe[0] = -1;
   jm->wake_pipe[1] = -1;
   jm->next_atom_cursor = 1;
   jm->next_seqno = 1;

   if (pipe(jm->wake_pipe) != 0)
      return -1;
   fcntl(jm->wake_pipe[0], F_SETFL, O_NONBLOCK);
   fcntl(jm->wake_pipe[1], F_SETFL, O_NONBLOCK);
   fcntl(jm->wake_pipe[0], F_SETFD, FD_CLOEXEC);
   fcntl(jm->wake_pipe[1], F_SETFD, FD_CLOEXEC);

   if (pthread_mutex_init(&jm->lock, NULL) != 0) {
      close(jm->wake_pipe[0]);
      close(jm->wake_pipe[1]);
      return -1;
   }

   pthread_condattr_t cattr;
   pthread_condattr_init(&cattr);
   pthread_condattr_setclock(&cattr, CLOCK_MONOTONIC);
   if (pthread_cond_init(&jm->slot_cond, &cattr) != 0) {
      pthread_condattr_destroy(&cattr);
      pthread_mutex_destroy(&jm->lock);
      close(jm->wake_pipe[0]);
      close(jm->wake_pipe[1]);
      return -1;
   }
   pthread_condattr_destroy(&cattr);

   if (pthread_create(&jm->event_thread, NULL, jm_event_thread_main, jm) != 0) {
      pthread_cond_destroy(&jm->slot_cond);
      pthread_mutex_destroy(&jm->lock);
      close(jm->wake_pipe[0]);
      close(jm->wake_pipe[1]);
      return -1;
   }

   jm->thread_started = true;
   return 0;
}

void
void_kbase_jm_finish(struct void_kbase_jm *jm)
{
   if (!jm)
      return;

   if (jm->thread_started) {
      pthread_mutex_lock(&jm->lock);
      jm->stopping = true;
      pthread_mutex_unlock(&jm->lock);

      /* KBASE_IOCTL_POST_TERM is omitted (-ENOTTY) on newer MediaTek JM builds
       * (e.g. MT6789 r54p1); always signal wake_pipe so the event thread exits
       * promptly regardless of POST_TERM support. */
      (void)jm->io->ioctl_fn(jm->fd, KBASE_IOCTL_POST_TERM, NULL);
      uint8_t byte = 1;
      (void)write(jm->wake_pipe[1], &byte, 1);

      pthread_join(jm->event_thread, NULL);
      jm->thread_started = false;
   }

   if (jm->wake_pipe[0] >= 0) {
      close(jm->wake_pipe[0]);
      jm->wake_pipe[0] = -1;
   }
   if (jm->wake_pipe[1] >= 0) {
      close(jm->wake_pipe[1]);
      jm->wake_pipe[1] = -1;
   }

   pthread_cond_destroy(&jm->slot_cond);
   pthread_mutex_destroy(&jm->lock);
}

static uint8_t
alloc_atom_slot_locked(struct void_kbase_jm *jm)
{
   for (;;) {
      for (uint32_t tried = 0; tried < VOID_KBASE_MAX_ATOMS; tried++) {
         uint8_t id = jm->next_atom_cursor;
         jm->next_atom_cursor =
            (id == VOID_KBASE_MAX_ATOMS) ? 1U : (uint8_t)(id + 1U);
         if (!jm->slots[id].active)
            return id;
      }
      if (jm->stopping)
         return 0;
      pthread_cond_wait(&jm->slot_cond, &jm->lock);
   }
}

int
void_kbase_jm_submit(struct void_kbase_jm *jm,
                     const struct void_kbase_submit_desc *desc)
{
   if (!jm || !desc || desc->jc == 0) {
      errno = EINVAL;
      return -1;
   }

   /* Partition incoming syncs into up to 2 in-flight kbase hardware pre_deps
    * and any external/overflow syncs that must be waited on before submit. */
   struct base_dependency pre_deps[2];
   uint64_t pre_dep_seq[2] = { 0, 0 };
   memset(pre_deps, 0, sizeof(pre_deps));
   uint32_t nr_pre_deps = 0;

   uint32_t *cpu_waits = NULL;
   uint32_t nr_cpu_waits = 0;

   if (desc->in_sync_count > 0 && desc->in_syncs && jm->sync) {
      cpu_waits = (uint32_t *)malloc(desc->in_sync_count * sizeof(uint32_t));
      if (!cpu_waits) {
         errno = ENOMEM;
         return -1;
      }

      for (uint32_t i = 0; i < desc->in_sync_count; i++) {
         uint8_t dep_atom = 0;
         uint64_t dep_seq = 0;
         bool can_hw_chain = false;

         if (nr_pre_deps < 2 &&
             void_kbase_sync_peek_atom(jm->sync, desc->in_syncs[i], &dep_atom,
                                       &dep_seq)) {
            pthread_mutex_lock(&jm->lock);
            if (dep_atom >= 1 && dep_atom <= VOID_KBASE_MAX_ATOMS &&
                jm->slots[dep_atom].active &&
                jm->slots[dep_atom].seqno == dep_seq) {
               can_hw_chain = true;
            }
            pthread_mutex_unlock(&jm->lock);
         }

         if (can_hw_chain) {
            bool dup = (nr_pre_deps == 1 && pre_deps[0].atom_id == dep_atom);
            if (!dup) {
               pre_deps[nr_pre_deps].atom_id = dep_atom;
               pre_deps[nr_pre_deps].dependency_type = BASE_JD_DEP_TYPE_DATA;
               pre_dep_seq[nr_pre_deps] = dep_seq;
               nr_pre_deps++;
            }
         } else {
            cpu_waits[nr_cpu_waits++] = desc->in_syncs[i];
         }
      }

      if (nr_cpu_waits > 0) {
         int wrc = jm->serial
            ? void_kbase_sync_wait_job(jm->sync, cpu_waits, nr_cpu_waits)
            : void_kbase_sync_wait_binary(jm->sync, cpu_waits, nr_cpu_waits,
                                          INT64_MAX, true);
         if (wrc != 0) {
            if (jm->serial)
               void_kbase_diag_note_error(VOID_DIAG_ERR_WAIT_INPUT, errno);
            free(cpu_waits);
            return -1;
         }
      }
      free(cpu_waits);
   }

   /* Prepare external resource array if DMA-BUF/UMM BOs are referenced. */
   struct base_external_resource *extres = NULL;
   if (desc->nr_extres > UINT16_MAX) {
      errno = EINVAL;
      return -1;
   }
   if (desc->nr_extres > 0 && desc->extres_vas) {
      extres = (struct base_external_resource *)calloc(
         desc->nr_extres, sizeof(*extres));
      if (!extres) {
         errno = ENOMEM;
         return -1;
      }
      for (uint32_t i = 0; i < desc->nr_extres; i++) {
         extres[i].ext_resource =
            (desc->extres_vas[i] & ~3ULL) | BASE_EXT_RES_ACCESS_EXCLUSIVE;
      }
   }

   void **bos_copy = NULL;
   if (desc->nr_bos > 0 && desc->bos) {
      bos_copy = (void **)malloc(desc->nr_bos * sizeof(void *));
      if (!bos_copy) {
         free(extres);
         errno = ENOMEM;
         return -1;
      }
      memcpy(bos_copy, desc->bos, desc->nr_bos * sizeof(void *));
   }

   pthread_mutex_lock(&jm->lock);
   while (jm->layout == VOID_JM_CHECKING && !jm->stopping)
      pthread_cond_wait(&jm->slot_cond, &jm->lock);
   uint8_t atom_id = jm->stopping ? 0 : alloc_atom_slot_locked(jm);
   if (atom_id == 0) {
      pthread_mutex_unlock(&jm->lock);
      free(bos_copy);
      free(extres);
      errno = ESHUTDOWN;
      return -1;
   }

   uint64_t seqno = jm->next_seqno++;
   struct void_kbase_atom_slot *slot = &jm->slots[atom_id];
   slot->active = true;
   slot->fragment = (desc->requirements & PANFROST_JD_REQ_FS) != 0;
   slot->atom_id = atom_id;
   slot->seqno = seqno;
   slot->out_sync = desc->out_sync;
   slot->event_code = BASE_JD_EVENT_NOT_STARTED;
   slot->jc = desc->jc;
   slot->submit_ms = monotonic_ms();
   slot->bos = bos_copy;
   slot->nr_bos = bos_copy ? desc->nr_bos : 0;

   /* Re-validate pre_deps under jm->lock after slot allocation so an atom that
    * completed (or whose slot was just recycled for atom_id) is never passed
    * as a stale or self-dependency to KBASE_IOCTL_JOB_SUBMIT. */
   struct base_dependency validated_deps[2];
   memset(validated_deps, 0, sizeof(validated_deps));
   uint32_t nr_valid_deps = 0;
   for (uint32_t k = 0; k < nr_pre_deps; k++) {
      uint8_t dep_id = pre_deps[k].atom_id;
      if (dep_id >= 1 && dep_id <= VOID_KBASE_MAX_ATOMS &&
          dep_id != atom_id &&
          jm->slots[dep_id].active &&
          jm->slots[dep_id].seqno == pre_dep_seq[k]) {
         validated_deps[nr_valid_deps++] = pre_deps[k];
      }
   }

   if (desc->out_sync && jm->sync)
      void_kbase_sync_attach_atom(jm->sync, desc->out_sync, atom_id, seqno);

   struct base_jd_atom_v2 atom;
   memset(&atom, 0, sizeof(atom));
   atom.jc = desc->jc;
   atom.udata.blob[0] = seqno;
   atom.udata.blob[1] = (uint64_t)desc->out_sync;
   atom.atom_number = atom_id;
   atom.prio = BASE_JD_PRIO_MEDIUM;
   atom.pre_dep[0] = validated_deps[0];
   atom.pre_dep[1] = validated_deps[1];

   if (desc->requirements & PANFROST_JD_REQ_FS)
      atom.core_req = BASE_JD_REQ_FS;
   else
      atom.core_req = BASE_JD_REQ_CS | BASE_JD_REQ_T;

   if (extres && desc->nr_extres > 0) {
      atom.core_req |= BASE_JD_REQ_EXTERNAL_RESOURCES;
      atom.extres_list = (uintptr_t)extres;
      atom.nr_extres = (uint16_t)desc->nr_extres;
   }

   int rc = submit_locked(jm, &atom);
   enum void_jm_layout layout = jm->layout;
   if (rc != 0) {
      int saved = errno;
      slot->active = false;
      slot->bos = NULL;
      slot->nr_bos = 0;
      pthread_cond_broadcast(&jm->slot_cond);
      pthread_mutex_unlock(&jm->lock);

      void_kbase_diag_inc_jm_submit(false, (uint32_t)saved, layout);
      if (desc->out_sync && jm->sync)
         void_kbase_sync_complete_atom(jm->sync, desc->out_sync, seqno, -saved);
      free(bos_copy);
      free(extres);
      errno = saved;
      return -1;
   }

   jm->total_submitted++;
   pthread_mutex_unlock(&jm->lock);
   void_kbase_diag_inc_jm_submit(true, 0, layout);
   free(extres);
   return 0;
}

int
void_kbase_jm_wait_idle(struct void_kbase_jm *jm, int64_t timeout_ns)
{
   if (!jm) {
      errno = EINVAL;
      return -1;
   }

   struct timespec deadline;
   bool expired = false;
   bool infinite = (timeout_ns == INT64_MAX);
   if (!infinite && timeout_ns > 0) {
      clock_gettime(CLOCK_MONOTONIC, &deadline);
      int64_t total_ns = (int64_t)deadline.tv_nsec + timeout_ns;
      deadline.tv_sec += total_ns / 1000000000LL;
      deadline.tv_nsec = (long)(total_ns % 1000000000LL);
   }

   pthread_mutex_lock(&jm->lock);
   for (;;) {
      bool any_active = false;
      for (uint32_t i = 1; i <= VOID_KBASE_MAX_ATOMS; i++) {
         if (jm->slots[i].active) {
            any_active = true;
            break;
         }
      }
      if (!any_active) {
         pthread_mutex_unlock(&jm->lock);
         return 0;
      }
      if (timeout_ns <= 0 || expired) {
         pthread_mutex_unlock(&jm->lock);
         errno = ETIMEDOUT;
         return -1;
      }
      int rc = infinite ? pthread_cond_wait(&jm->slot_cond, &jm->lock)
                        : pthread_cond_timedwait(&jm->slot_cond, &jm->lock,
                                                 &deadline);
      /* Recheck: jobs may have finished while this thread was stopped. */
      if (rc == ETIMEDOUT)
         expired = true;
   }
}

bool
void_kbase_jm_has_fault(struct void_kbase_jm *jm, uint32_t *last_fault_out)
{
   if (!jm)
      return false;

   pthread_mutex_lock(&jm->lock);
   bool faulted = jm->total_faults > 0;
   if (last_fault_out)
      *last_fault_out = jm->last_fault_code;
   pthread_mutex_unlock(&jm->lock);
   return faulted;
}

/* ============================================================================
 * Opt-in bounded, non-sensitive numeric runtime breadcrumbs (VOID_MALI_DIAG_PATH)
 * ============================================================================ */

struct void_kbase_diag_state {
   uint32_t stage;
   uint32_t kbase_major;
   uint32_t kbase_minor;
   uint32_t gpu_prod;
   uint64_t exec_va_pages;
   uint64_t bo_allocs;
   uint64_t bo_frees;
   uint64_t bo_alloc_live_pages;
   uint64_t bo_alloc_peak_pages;
   uint64_t bo_alloc_exec_ok;
   uint64_t bo_alloc_fails;
   uint32_t bo_alloc_errno;
   uint64_t bo_alloc_fail_va_pages;
   uint64_t bo_alloc_fail_commit_pages;
   uint32_t bo_alloc_fail_pan_flags;
   uint64_t bo_alloc_fail_kbase_flags;
   uint32_t bo_alloc_fail_retry;
   uint64_t same_va_mmaps;
   uint64_t same_va_mmap_fails;
   uint32_t same_va_mmap_errno;
   uint64_t bo_mmap_fails;
   uint32_t bo_mmap_errno;
   uint32_t dmabuf_source;
   uint32_t dmabuf_open_errno;
   uint64_t umm_imports;
   uint64_t umm_import_fails;
   uint32_t umm_import_errno;
   uint64_t user_buf_imports;
   uint64_t user_buf_import_fails;
   uint32_t user_buf_import_errno;
   uint64_t sticky_ok;
   uint64_t sticky_fails;
   uint32_t sticky_errno;
   uint64_t bo_exports;
   uint64_t bo_export_fails;
   uint64_t mem_sync_clean_ok;
   uint64_t mem_sync_inv_ok;
   uint64_t mem_sync_fails;
   uint32_t mem_sync_errno;
   uint64_t jm_submits;
   uint32_t jm_layout;
   uint64_t jm_submit_fails;
   uint32_t jm_submit_errno;
   uint64_t jm_completes;
   uint64_t jm_faults;
   uint32_t jm_last_fault;
   uint32_t jm_first_hw_fault;
   uint32_t jm_first_hw_fragment;
   uint64_t jm_first_hw_seqno;
   uint64_t jm_frag_ok;
   uint32_t jm_event_eof;
   uint64_t indirect_draws;
   uint64_t indirect_dispatches;
   uint64_t draws_total;
   uint64_t draws_indexed;
   uint64_t draws_instanced;
   uint32_t draws_varying_max;
   uint32_t draws_prim_mask;
   uint64_t rp_total;
   uint64_t rp_color_load;
   uint64_t rp_color_clear;
   uint64_t rp_layered;
   uint32_t last_err_op;
   uint32_t last_err_code;
   uint64_t last_present_ms;
   uint64_t last_complete_ms;
   struct void_kbase_fault_info fault;
};

static pthread_mutex_t g_diag_lock = PTHREAD_MUTEX_INITIALIZER;
static struct void_kbase_diag_state g_diag;

/* Launcher-owned log, separate from the isolated probe and the replaceable
 * runtime counters. Each complete event survives a later interrupted write. */
void
void_kbase_init_event(const char *stage, unsigned value)
{
   int saved = errno;
   const char *path = getenv("VOID_MALI_INIT_PATH");
   if (path && *path && !getenv("SD_PANVK_PROBE")) {
      int fd = open(path, O_WRONLY | O_APPEND | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
      if (fd >= 0) {
         char line[64];
         struct stat st;
         int len = snprintf(line, sizeof(line), "%s=%u\n", stage, value);
         if (len > 0 && (size_t)len < sizeof(line) && !fstat(fd, &st) &&
             S_ISREG(st.st_mode) && st.st_size <= 4096 - len) {
            ssize_t written;
            do {
               written = write(fd, line, (size_t)len);
            } while (written < 0 && errno == EINTR);
         }
         close(fd);
      }
   }
   errno = saved;
}

/* Bounded X11 present-attempt trace: counters update in memory per attempt;
 * only the first twelve power-of-two milestones per counter and the first
 * failure's result/stage reach the init trace. */
#define VOID_KBASE_PRESENT_MILESTONES 12U

struct void_kbase_present_diag_state {
   uint32_t ok_count;
   uint32_t fail_count;
   uint32_t ok_writes;
   uint32_t fail_writes;
   bool fail_recorded;
   uint32_t swapchain_errors;
};

static struct void_kbase_present_diag_state g_present_diag;

/* While work continues, refresh the snapshot this often, so the last one left
 * by a killed session dates its final frame. */
#define VOID_KBASE_DIAG_HEARTBEAT_MS 5000U
static uint64_t g_diag_written_ms;

static uint64_t
diag_clock_ms(clockid_t clock)
{
   struct timespec ts;
   clock_gettime(clock, &ts);
   return (uint64_t)ts.tv_sec * 1000U + (uint64_t)ts.tv_nsec / 1000000U;
}

static bool
diag_heartbeat_due_locked(void)
{
   return diag_clock_ms(CLOCK_MONOTONIC) - g_diag_written_ms >=
          VOID_KBASE_DIAG_HEARTBEAT_MS;
}

static void diag_write_locked(void);

void
void_kbase_note_x11_present(bool ok, int result, unsigned stage)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   uint32_t *count = ok ? &g_present_diag.ok_count : &g_present_diag.fail_count;
   uint32_t *writes = ok ? &g_present_diag.ok_writes : &g_present_diag.fail_writes;
   uint32_t current = ++*count;
   bool milestone = current == 1 || (current & (current - 1U)) == 0U;
   if (milestone && *writes < VOID_KBASE_PRESENT_MILESTONES) {
      (*writes)++;
      void_kbase_init_event(ok ? "x11_present_ok" : "x11_present_fail", current);
   }
   if (!ok && !g_present_diag.fail_recorded) {
      g_present_diag.fail_recorded = true;
      /* Preserve the complete VkResult bit pattern as unsigned decimal. */
      void_kbase_init_event("x11_present_fail_result", (unsigned)(uint32_t)result);
      void_kbase_init_event("x11_present_fail_stage", stage);
   }
   if (ok) {
      g_diag.last_present_ms = diag_clock_ms(CLOCK_REALTIME);
      if (diag_heartbeat_due_locked())
         diag_write_locked();
   }
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

/* The first few swapchain errors: creation failures and the statuses that
 * make a swapchain unusable, such as OUT_OF_DATE after a resize. */
void
void_kbase_note_x11_swapchain_error(int result)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   if (g_present_diag.swapchain_errors < 8) {
      g_present_diag.swapchain_errors++;
      void_kbase_init_event("x11_swapchain_error", (unsigned)(uint32_t)result);
   }
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

static void
diag_write_locked(void)
{
   const char *path = getenv("VOID_MALI_DIAG_PATH");
   if (!path || path[0] == '\0')
      return;

   g_diag_written_ms = diag_clock_ms(CLOCK_MONOTONIC);
   char buf[4096];
   int n = snprintf(
      buf, sizeof(buf),
      "schema=1\n"
      "stage=%u\n"
      "kbase_major=%u\n"
      "kbase_minor=%u\n"
      "gpu_prod=%u\n"
      "exec_va_pages=%llu\n"
      "bo_allocs=%llu\n"
      "bo_frees=%llu\n"
      "bo_alloc_live_pages=%llu\n"
      "bo_alloc_peak_pages=%llu\n"
      "bo_alloc_exec_ok=%llu\n"
      "bo_alloc_fails=%llu\n"
      "bo_alloc_errno=%u\n"
      "bo_alloc_fail_va_pages=%llu\n"
      "bo_alloc_fail_commit_pages=%llu\n"
      "bo_alloc_fail_pan_flags=%u\n"
      "bo_alloc_fail_kbase_flags=%llu\n"
      "bo_alloc_fail_retry=%u\n"
      "same_va_mmaps=%llu\n"
      "same_va_mmap_fails=%llu\n"
      "same_va_mmap_errno=%u\n"
      "bo_mmap_fails=%llu\n"
      "bo_mmap_errno=%u\n"
      "dmabuf_source=%u\n"
      "dmabuf_open_errno=%u\n"
      "umm_imports=%llu\n"
      "umm_import_fails=%llu\n"
      "umm_import_errno=%u\n"
      "user_buf_imports=%llu\n"
      "user_buf_import_fails=%llu\n"
      "user_buf_import_errno=%u\n"
      "sticky_ok=%llu\n"
      "sticky_fails=%llu\n"
      "sticky_errno=%u\n"
      "bo_exports=%llu\n"
      "bo_export_fails=%llu\n"
      "mem_sync_clean_ok=%llu\n"
      "mem_sync_inv_ok=%llu\n"
      "mem_sync_fails=%llu\n"
      "mem_sync_errno=%u\n"
      "jm_submits=%llu\n"
      "jm_layout=%u\n"
      "jm_submit_fails=%llu\n"
      "jm_submit_errno=%u\n"
      "jm_completes=%llu\n"
      "jm_faults=%llu\n"
      "jm_last_fault=%u\n"
      "jm_first_hw_fault=%u\n"
      "jm_first_hw_fragment=%u\n"
      "jm_first_hw_seqno=%llu\n"
      "jm_frag_ok=%llu\n"
      "jm_event_eof=%u\n"
      "indirect_draws=%llu\n"
      "indirect_dispatches=%llu\n"
      "draws_total=%llu\n"
      "draws_indexed=%llu\n"
      "draws_instanced=%llu\n"
      "draws_varying_max=%u\n"
      "draws_prim_mask=%u\n"
      "rp_total=%llu\n"
      "rp_color_load=%llu\n"
      "rp_color_clear=%llu\n"
      "rp_layered=%llu\n"
      "last_err_op=%u\n"
      "last_err_code=%u\n"
      "presents=%u\n"
      "last_present_ms=%llu\n"
      "last_complete_ms=%llu\n"
      "snapshot_ms=%llu\n",
      g_diag.stage,
      g_diag.kbase_major,
      g_diag.kbase_minor,
      g_diag.gpu_prod,
      (unsigned long long)g_diag.exec_va_pages,
      (unsigned long long)g_diag.bo_allocs,
      (unsigned long long)g_diag.bo_frees,
      (unsigned long long)g_diag.bo_alloc_live_pages,
      (unsigned long long)g_diag.bo_alloc_peak_pages,
      (unsigned long long)g_diag.bo_alloc_exec_ok,
      (unsigned long long)g_diag.bo_alloc_fails,
      g_diag.bo_alloc_errno,
      (unsigned long long)g_diag.bo_alloc_fail_va_pages,
      (unsigned long long)g_diag.bo_alloc_fail_commit_pages,
      g_diag.bo_alloc_fail_pan_flags,
      (unsigned long long)g_diag.bo_alloc_fail_kbase_flags,
      g_diag.bo_alloc_fail_retry,
      (unsigned long long)g_diag.same_va_mmaps,
      (unsigned long long)g_diag.same_va_mmap_fails,
      g_diag.same_va_mmap_errno,
      (unsigned long long)g_diag.bo_mmap_fails,
      g_diag.bo_mmap_errno,
      g_diag.dmabuf_source,
      g_diag.dmabuf_open_errno,
      (unsigned long long)g_diag.umm_imports,
      (unsigned long long)g_diag.umm_import_fails,
      g_diag.umm_import_errno,
      (unsigned long long)g_diag.user_buf_imports,
      (unsigned long long)g_diag.user_buf_import_fails,
      g_diag.user_buf_import_errno,
      (unsigned long long)g_diag.sticky_ok,
      (unsigned long long)g_diag.sticky_fails,
      g_diag.sticky_errno,
      (unsigned long long)g_diag.bo_exports,
      (unsigned long long)g_diag.bo_export_fails,
      (unsigned long long)g_diag.mem_sync_clean_ok,
      (unsigned long long)g_diag.mem_sync_inv_ok,
      (unsigned long long)g_diag.mem_sync_fails,
      g_diag.mem_sync_errno,
      (unsigned long long)g_diag.jm_submits,
      g_diag.jm_layout,
      (unsigned long long)g_diag.jm_submit_fails,
      g_diag.jm_submit_errno,
      (unsigned long long)g_diag.jm_completes,
      (unsigned long long)g_diag.jm_faults,
      g_diag.jm_last_fault,
      g_diag.jm_first_hw_fault,
      g_diag.jm_first_hw_fragment,
      (unsigned long long)g_diag.jm_first_hw_seqno,
      (unsigned long long)g_diag.jm_frag_ok,
      g_diag.jm_event_eof,
      (unsigned long long)g_diag.indirect_draws,
      (unsigned long long)g_diag.indirect_dispatches,
      (unsigned long long)g_diag.draws_total,
      (unsigned long long)g_diag.draws_indexed,
      (unsigned long long)g_diag.draws_instanced,
      g_diag.draws_varying_max,
      g_diag.draws_prim_mask,
      (unsigned long long)g_diag.rp_total,
      (unsigned long long)g_diag.rp_color_load,
      (unsigned long long)g_diag.rp_color_clear,
      (unsigned long long)g_diag.rp_layered,
      g_diag.last_err_op,
      g_diag.last_err_code,
      g_present_diag.ok_count,
      (unsigned long long)g_diag.last_present_ms,
      (unsigned long long)g_diag.last_complete_ms,
      (unsigned long long)diag_clock_ms(CLOCK_REALTIME));
   if (n <= 0 || (size_t)n >= sizeof(buf))
      return;
   const struct void_kbase_fault_info *f = &g_diag.fault;
   if (f->code) {
      int extra = snprintf(
         buf + n, sizeof(buf) - (size_t)n,
         "fault_num=%u\nfault_ms=%u\nfault_job_state=%u\nfault_job_type=%u\n"
         "fault_job_status=%u\nfault_job_task=%u\nfault_job_position=%u\n"
         "fault_jobs_done=%u\nfault_jobs_total=%u\nfault_addr_where=%u\n"
         "fault_addr_buffer=%u\nfault_addr_page=%llu\n"
         "fault_addr_buffer_pages=%llu\nfault_heap_pages=%llu\n"
         "fault_heap_max_pages=%llu\nfault_free_ram_mb=%u\n"
         "fault_draw_mode=%u\nfault_draw_vertices=%u\nfault_draw_instances=%u\n"
         "fault_draw_index_type=%u\nfault_draw_varying_bytes=%u\n"
         "fault_draw_flags0=%u\nfault_draw_flags1=%u\nfault_draw_blends=%u\n"
         "fault_draw_width=%u\nfault_draw_height=%u\n",
         f->code, f->elapsed_ms, f->job_state, f->job_type, f->job_status,
         f->job_task, f->job_position, f->jobs_done, f->jobs_total,
         f->addr_where, f->addr_buffer, (unsigned long long)f->addr_page,
         (unsigned long long)f->addr_buffer_pages,
         (unsigned long long)f->heap_pages,
         (unsigned long long)f->heap_max_pages, f->free_ram_mb, f->draw_mode,
         f->draw_vertices, f->draw_instances, f->draw_index_type,
         f->draw_varying_bytes, f->draw_flags0, f->draw_flags1, f->draw_blends,
         f->draw_width, f->draw_height);
      if (extra > 0 && (size_t)extra < sizeof(buf) - (size_t)n)
         n += extra;
   }

   /* Publish a whole snapshot or leave the preceding one intact. */
   char tmp[4096];
   int len = snprintf(tmp, sizeof(tmp), "%s.XXXXXX", path);
   if (len < 0 || (size_t)len >= sizeof(tmp))
      return;
   int fd = mkostemp(tmp, O_CLOEXEC);
   if (fd < 0) {
      void_kbase_init_event("snapshot_errno", errno);
      return;
   }
   int error = 0;
   ssize_t off = 0;
   while (off < n) {
      ssize_t w = write(fd, buf + off, (size_t)(n - off));
      if (w < 0 && errno == EINTR)
         continue;
      if (w <= 0) {
         error = w < 0 ? errno : EIO;
         break;
      }
      off += w;
   }
   if (close(fd) && !error)
      error = errno;
   if (!error && rename(tmp, path))
      error = errno;
   if (error) {
      unlink(tmp);
      void_kbase_init_event("snapshot_errno", error);
   }
}

void
void_kbase_diag_set_stage(enum void_kbase_diag_stage stage)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   if ((uint32_t)stage > g_diag.stage) {
      g_diag.stage = (uint32_t)stage;
      diag_write_locked();
   }
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_set_dev_info(uint32_t major, uint32_t minor, uint32_t gpu_prod,
                             uint64_t exec_va_pages)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   g_diag.kbase_major = major;
   g_diag.kbase_minor = minor;
   g_diag.gpu_prod = gpu_prod;
   g_diag.exec_va_pages = exec_va_pages;
   diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_note_error(enum void_kbase_diag_err_op op, uint32_t code)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   bool changed = (g_diag.last_err_op != (uint32_t)op ||
                   g_diag.last_err_code != code);
   g_diag.last_err_op = (uint32_t)op;
   g_diag.last_err_code = code;
   if (changed)
      diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_inc_bo_alloc(bool ok, uint32_t err)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   bool flush = false;
   if (ok) {
      g_diag.bo_allocs++;
      if (g_diag.stage < VOID_DIAG_STAGE_BO_ALLOC) {
         g_diag.stage = VOID_DIAG_STAGE_BO_ALLOC;
         flush = true;
      }
   } else {
      g_diag.bo_alloc_fails++;
      g_diag.bo_alloc_errno = err;
      g_diag.last_err_op = VOID_DIAG_ERR_MEM_ALLOC;
      g_diag.last_err_code = err;
      flush = (g_diag.bo_alloc_fails <= 4);
   }
   if (flush)
      diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_inc_bo_alloc_exec(void)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   g_diag.bo_alloc_exec_ok++;
   if (g_diag.bo_alloc_exec_ok == 1)
      diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_note_bo_alloc_pages(uint64_t commit_pages)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   g_diag.bo_alloc_live_pages += commit_pages;
   if (g_diag.bo_alloc_live_pages > g_diag.bo_alloc_peak_pages)
      g_diag.bo_alloc_peak_pages = g_diag.bo_alloc_live_pages;
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_inc_bo_free(uint64_t commit_pages)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   g_diag.bo_frees++;
   if (commit_pages >= g_diag.bo_alloc_live_pages)
      g_diag.bo_alloc_live_pages = 0;
   else
      g_diag.bo_alloc_live_pages -= commit_pages;
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_inc_same_va_mmap(void)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   g_diag.same_va_mmaps++;
   if (g_diag.same_va_mmaps == 1)
      diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_note_bo_alloc_fail(uint64_t va_pages, uint64_t commit_pages,
                                   uint32_t pan_flags, uint64_t kbase_flags,
                                   uint32_t err, bool retried)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   g_diag.bo_alloc_fails++;
   g_diag.bo_alloc_errno = err;
   g_diag.bo_alloc_fail_va_pages = va_pages;
   g_diag.bo_alloc_fail_commit_pages = commit_pages;
   g_diag.bo_alloc_fail_pan_flags = pan_flags;
   g_diag.bo_alloc_fail_kbase_flags = kbase_flags;
   g_diag.bo_alloc_fail_retry = retried ? 1U : 0U;
   g_diag.last_err_op = VOID_DIAG_ERR_MEM_ALLOC;
   g_diag.last_err_code = err;
   if (g_diag.bo_alloc_fails <= 4)
      diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_note_same_va_mmap_fail(uint32_t err)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   g_diag.same_va_mmap_fails++;
   g_diag.same_va_mmap_errno = err;
   g_diag.last_err_op = VOID_DIAG_ERR_SAME_VA_MMAP;
   g_diag.last_err_code = err;
   if (g_diag.same_va_mmap_fails <= 4)
      diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_note_bo_mmap_fail(uint32_t err)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   g_diag.bo_mmap_fails++;
   g_diag.bo_mmap_errno = err;
   g_diag.last_err_op = VOID_DIAG_ERR_BO_MMAP;
   g_diag.last_err_code = err;
   if (g_diag.bo_mmap_fails <= 4)
      diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_note_dmabuf(enum void_kbase_dmabuf_source src, uint32_t err)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   bool flush = false;
   if (src != VOID_DMABUF_SRC_NONE) {
      if (g_diag.dmabuf_source != (uint32_t)src) {
         g_diag.dmabuf_source = (uint32_t)src;
         flush = true;
      }
      if (g_diag.stage < VOID_DIAG_STAGE_EXPORTABLE_BO) {
         g_diag.stage = VOID_DIAG_STAGE_EXPORTABLE_BO;
         flush = true;
      }
   }
   if (err != 0) {
      if (g_diag.dmabuf_open_errno != err) {
         g_diag.dmabuf_open_errno = err;
         flush = true;
      }
      if (src == VOID_DMABUF_SRC_NONE) {
         g_diag.last_err_op = VOID_DIAG_ERR_DMABUF_ALLOC;
         g_diag.last_err_code = err;
         flush = true;
      }
   }
   if (flush)
      diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_inc_umm_import(bool ok, uint32_t err)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   bool flush = false;
   if (ok) {
      g_diag.umm_imports++;
      if (g_diag.umm_imports == 1)
         flush = true;
   } else {
      g_diag.umm_import_fails++;
      g_diag.umm_import_errno = err;
      g_diag.last_err_op = VOID_DIAG_ERR_MEM_IMPORT_UMM;
      g_diag.last_err_code = err;
      flush = (g_diag.umm_import_fails <= 4);
   }
   if (flush)
      diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_inc_user_buf_import(bool ok, uint32_t err)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   bool flush = false;
   if (ok) {
      g_diag.user_buf_imports++;
      if (g_diag.user_buf_imports == 1)
         flush = true;
   } else {
      g_diag.user_buf_import_fails++;
      g_diag.user_buf_import_errno = err;
      g_diag.last_err_op = VOID_DIAG_ERR_MEM_IMPORT_USER_BUF;
      g_diag.last_err_code = err;
      flush = (g_diag.user_buf_import_fails <= 4);
   }
   if (flush)
      diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_inc_sticky(bool ok, uint32_t err)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   bool flush = false;
   if (ok) {
      g_diag.sticky_ok++;
      if (g_diag.sticky_ok == 1)
         flush = true;
   } else {
      g_diag.sticky_fails++;
      g_diag.sticky_errno = err;
      flush = (g_diag.sticky_fails <= 4);
   }
   if (flush)
      diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_inc_bo_export(bool ok)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   bool flush = false;
   if (ok) {
      g_diag.bo_exports++;
      if (g_diag.bo_exports == 1)
         flush = true;
   } else {
      g_diag.bo_export_fails++;
      g_diag.last_err_op = VOID_DIAG_ERR_BO_EXPORT;
      g_diag.last_err_code = (uint32_t)saved;
      flush = (g_diag.bo_export_fails <= 4);
   }
   if (flush)
      diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_note_mem_sync_ok(uint8_t op)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   if (op == BASE_SYNCSET_OP_MSYNC)
      g_diag.mem_sync_clean_ok++;
   else if (op == BASE_SYNCSET_OP_CSYNC)
      g_diag.mem_sync_inv_ok++;
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_note_mem_sync_fail(uint32_t err)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   g_diag.mem_sync_fails++;
   g_diag.mem_sync_errno = err;
   g_diag.last_err_op = VOID_DIAG_ERR_MEM_SYNC;
   g_diag.last_err_code = err;
   if (g_diag.mem_sync_fails <= 4)
      diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_note_draw(bool indexed, bool instanced,
                          uint32_t varying_bytes, uint32_t prim_mode)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   g_diag.draws_total++;
   if (indexed)
      g_diag.draws_indexed++;
   if (instanced)
      g_diag.draws_instanced++;
   if (varying_bytes > g_diag.draws_varying_max)
      g_diag.draws_varying_max = varying_bytes;
   if (prim_mode < 32U)
      g_diag.draws_prim_mask |= (1U << prim_mode);
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_note_render_pass(bool color_load, bool color_clear,
                                 bool layered)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   g_diag.rp_total++;
   if (color_load)
      g_diag.rp_color_load++;
   if (color_clear)
      g_diag.rp_color_clear++;
   if (layered)
      g_diag.rp_layered++;
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_inc_jm_submit(bool ok, uint32_t err, enum void_jm_layout layout)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   g_diag.jm_layout = layout;
   bool flush = false;
   if (ok) {
      if (++g_diag.jm_submits == 1)
         void_kbase_init_event("first_submit", 1);
      if (g_diag.stage < VOID_DIAG_STAGE_FIRST_SUBMIT) {
         g_diag.stage = VOID_DIAG_STAGE_FIRST_SUBMIT;
         flush = true;
      }
      /* Also here: a job which never completes must still be counted. */
      if (diag_heartbeat_due_locked())
         flush = true;
   } else {
      g_diag.jm_submit_fails++;
      g_diag.jm_submit_errno = err;
      g_diag.last_err_op = VOID_DIAG_ERR_JOB_SUBMIT;
      g_diag.last_err_code = err;
      flush = (g_diag.jm_submit_fails <= 4);
   }
   if (flush)
      diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_inc_jm_complete(uint32_t fault_code, bool fragment, uint64_t seqno)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   bool flush = false;
   g_diag.jm_completes++;
   g_diag.last_complete_ms = diag_clock_ms(CLOCK_REALTIME);
   if (diag_heartbeat_due_locked())
      flush = true;
   /* Snapshot progress beyond the first fragment with logarithmic I/O. */
   if (g_diag.jm_completes >= 256 &&
       !(g_diag.jm_completes & (g_diag.jm_completes - 1)))
      flush = true;
   if (g_diag.jm_completes == 1)
      void_kbase_init_event("first_completion_fault", fault_code);
   if (!fault_code && fragment && ++g_diag.jm_frag_ok == 1) {
      void_kbase_init_event("first_fragment", 1);
      flush = true;
   }
   /* Preserve the first hardware exception even if later jobs are cancelled. */
   if (fault_code >= 0x40 && fault_code <= 0xff && !g_diag.jm_first_hw_fault) {
      g_diag.jm_first_hw_fault = fault_code;
      g_diag.jm_first_hw_fragment = fragment;
      g_diag.jm_first_hw_seqno = seqno;
      flush = true;
   }
   if (g_diag.stage < VOID_DIAG_STAGE_FIRST_COMPLETE) {
      g_diag.stage = VOID_DIAG_STAGE_FIRST_COMPLETE;
      flush = true;
   }
   if (fault_code != 0) {
      g_diag.jm_faults++;
      g_diag.jm_last_fault = fault_code;
      g_diag.last_err_op = VOID_DIAG_ERR_GPU_FAULT;
      g_diag.last_err_code = fault_code;
      if (g_diag.jm_faults <= 4)
         flush = true;
   }
   if (flush)
      diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

/* Keep the first failure. A real hardware error replaces an earlier job which
 * was only stopped: the kernel stops others after one bad memory access. */
void
void_kbase_diag_note_fault(const struct void_kbase_fault_info *info)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   uint32_t old = g_diag.fault.code;
   bool hardware = info->code >= 0x40 && info->code <= 0xff;
   if (!old || (hardware && !(old >= 0x40 && old <= 0xff)))
      g_diag.fault = *info;
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_note_jm_event_eof(void)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   g_diag.jm_event_eof++;
   g_diag.last_err_op = VOID_DIAG_ERR_EVENT_EOF;
   g_diag.last_err_code = 1;
   diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_inc_indirect_draw(void)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   g_diag.indirect_draws++;
   if (g_diag.indirect_draws == 1)
      diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_inc_indirect_dispatch(void)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   g_diag.indirect_dispatches++;
   if (g_diag.indirect_dispatches == 1)
      diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}

void
void_kbase_diag_flush(void)
{
   int saved = errno;
   pthread_mutex_lock(&g_diag_lock);
   diag_write_locked();
   pthread_mutex_unlock(&g_diag_lock);
   errno = saved;
}
