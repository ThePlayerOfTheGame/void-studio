/*
 * Void Studio Independent Mali Valhall v9 (Mali-G57) JM Precomp Dispatcher
 *
 * Dispatches libpan precompiled compute kernels on Valhall v9 Job Manager
 * hardware using COMPUTE_JOB -> COMPUTE_PAYLOAD + SHADER_ENVIRONMENT.
 *
 * SPDX-License-Identifier: MIT
 */

#include "genxml/gen_macros.h"

#include "bifrost/bifrost_compile.h"
#include "pan_desc.h"
#include "pan_encoder.h"
#include "panvk_cmd_alloc.h"
#include "panvk_cmd_buffer.h"
#include "panvk_cmd_precomp.h"
#include "panvk_macros.h"
#include "panvk_mempool.h"
#include "panvk_precomp_cache.h"

void
panvk_per_arch(dispatch_precomp)(struct panvk_precomp_ctx *ctx,
                                 struct panlib_precomp_grid grid,
                                 enum panlib_barrier barrier,
                                 enum libpan_shaders_program idx, void *data,
                                 size_t data_size)
{
   ASSERTED enum panlib_barrier supported_barriers =
      PANLIB_BARRIER_JM_BARRIER | PANLIB_BARRIER_JM_SUPPRESS_PREFETCH;
   assert(!(barrier & ~supported_barriers) && "Unsupported barrier flags");

   struct panvk_cmd_buffer *cmdbuf = ctx->cmdbuf;
   if (!cmdbuf->cur_batch)
      panvk_per_arch(cmd_open_batch)(cmdbuf);

   struct panvk_batch *batch = cmdbuf->cur_batch;
   struct panvk_device *dev = to_panvk_device(cmdbuf->vk.base.device);
   const struct panvk_shader_variant *shader =
      panvk_per_arch(precomp_cache_get)(dev->precomp_cache, idx);
   assert(shader);
   assert(batch);

   size_t fau_bytes = BIFROST_PRECOMPILED_KERNEL_SYSVALS_SIZE + data_size;
   struct pan_ptr push_uniforms =
      panvk_cmd_alloc_dev_mem(cmdbuf, desc, fau_bytes, 16);
   assert(push_uniforms.gpu);

   struct bifrost_precompiled_kernel_sysvals sysvals;
   sysvals.num_workgroups.x = grid.count[0];
   sysvals.num_workgroups.y = grid.count[1];
   sysvals.num_workgroups.z = grid.count[2];
   sysvals.printf_buffer_address = dev->printf.bo->addr.dev;

   bifrost_precompiled_kernel_prepare_push_uniforms(push_uniforms.cpu, data,
                                                    data_size, &sysvals);

   struct pan_compute_dim dim = {
      .x = grid.count[0],
      .y = grid.count[1],
      .z = grid.count[2],
   };
   uint64_t tsd =
      panvk_per_arch(cmd_dispatch_prepare_tls)(cmdbuf, shader, &dim, false);
   assert(tsd);

   struct pan_ptr job = panvk_cmd_alloc_desc(cmdbuf, COMPUTE_JOB);
   assert(job.gpu);

   uint32_t fau_count = (uint32_t)DIV_ROUND_UP(fau_bytes, 8);

   pan_section_pack(job.cpu, COMPUTE_JOB, PAYLOAD, cfg) {
      cfg.workgroup_size_x = shader->cs.local_size.x;
      cfg.workgroup_size_y = shader->cs.local_size.y;
      cfg.workgroup_size_z = shader->cs.local_size.z;
      cfg.allow_merging_workgroups = shader->info.cs.allow_merging_workgroups;
      cfg.task_increment = 1;
      cfg.task_axis = MALI_TASK_AXIS_X;
      cfg.workgroup_count_x = grid.count[0];
      cfg.workgroup_count_y = grid.count[1];
      cfg.workgroup_count_z = grid.count[2];
      cfg.offset_x = 0;
      cfg.offset_y = 0;
      cfg.offset_z = 0;
      cfg.compute.attribute_offset = 0;
      cfg.compute.fau_count = fau_count;
      cfg.compute.resources = 0;
      cfg.compute.shader = panvk_priv_mem_dev_addr(shader->spd);
      cfg.compute.thread_storage = tsd;
      cfg.compute.fau = push_uniforms.gpu;
   }

   util_dynarray_append(&batch->jobs, job.cpu);

   bool job_barrier = (barrier & PANLIB_BARRIER_JM_BARRIER) != 0;
   bool suppress_prefetch =
      (barrier & PANLIB_BARRIER_JM_SUPPRESS_PREFETCH) != 0;

   pan_jc_add_job(&batch->vtc_jc, MALI_JOB_TYPE_COMPUTE, job_barrier,
                  suppress_prefetch, grid.jm.local_dep, grid.jm.global_dep,
                  &job, false);
}
