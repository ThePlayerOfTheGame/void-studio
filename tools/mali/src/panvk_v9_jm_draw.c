/*
 * Void Studio Independent Mali Valhall v9 (Mali-G57) JM Graphics Draw Emitter
 *
 * Emits Valhall v9 MALLOC_VERTEX_JOB (IDVS2) descriptors into JM job chains
 * (vtc_jc) paired with upstream Mesa's JM framebuffer/tiler/fragment batch
 * lifecycle. Targets Mali-G57 MC2 (arch v9, Job Manager) on /dev/mali0.
 *
 * SPDX-License-Identifier: MIT
 */

#include "genxml/gen_macros.h"

#include "panvk_blend.h"
#include "panvk_buffer.h"
#include "panvk_cmd_alloc.h"
#include "panvk_cmd_buffer.h"
#include "panvk_cmd_desc_state.h"
#include "panvk_cmd_draw.h"
#include "panvk_cmd_meta.h"
#include "panvk_cmd_precomp.h"
#include "panvk_cmd_push_constant.h"
#include "kmod/void_kbase/void_kbase_internal.h"
#include "panvk_device.h"
#include "panvk_entrypoints.h"
#include "panvk_image.h"
#include "panvk_image_view.h"
#include "panvk_instance.h"
#include "panvk_meta.h"
#include "panvk_priv_bo.h"
#include "panvk_shader.h"

#include "pan_desc.h"
#include "pan_earlyzs.h"
#include "pan_encoder.h"
#include "pan_format.h"
#include "pan_jc.h"
#include "pan_props.h"
#include "pan_shader.h"

#include "vk_format.h"
#include "vk_meta.h"
#include "vk_pipeline_layout.h"

static bool
has_depth_att(struct panvk_cmd_buffer *cmdbuf)
{
   return (cmdbuf->state.gfx.render.bound_attachments &
           MESA_VK_RP_ATTACHMENT_DEPTH_BIT) != 0;
}

static bool
has_stencil_att(struct panvk_cmd_buffer *cmdbuf)
{
   return (cmdbuf->state.gfx.render.bound_attachments &
           MESA_VK_RP_ATTACHMENT_STENCIL_BIT) != 0;
}

static bool
writes_depth(struct panvk_cmd_buffer *cmdbuf)
{
   const struct vk_depth_stencil_state *ds =
      &cmdbuf->vk.dynamic_graphics_state.ds;
   return has_depth_att(cmdbuf) && ds->depth.test_enable &&
          ds->depth.write_enable && ds->depth.compare_op != VK_COMPARE_OP_NEVER;
}

static bool
writes_stencil(struct panvk_cmd_buffer *cmdbuf)
{
   const struct vk_depth_stencil_state *ds =
      &cmdbuf->vk.dynamic_graphics_state.ds;
   return has_stencil_att(cmdbuf) && ds->stencil.test_enable &&
          ((ds->stencil.front.write_mask &&
            (ds->stencil.front.op.fail != VK_STENCIL_OP_KEEP ||
             ds->stencil.front.op.pass != VK_STENCIL_OP_KEEP ||
             ds->stencil.front.op.depth_fail != VK_STENCIL_OP_KEEP)) ||
           (ds->stencil.back.write_mask &&
            (ds->stencil.back.op.fail != VK_STENCIL_OP_KEEP ||
             ds->stencil.back.op.pass != VK_STENCIL_OP_KEEP ||
             ds->stencil.back.op.depth_fail != VK_STENCIL_OP_KEEP)));
}

static bool
ds_test_always_passes(struct panvk_cmd_buffer *cmdbuf)
{
   const struct vk_depth_stencil_state *ds =
      &cmdbuf->vk.dynamic_graphics_state.ds;

   if (!has_depth_att(cmdbuf))
      return true;
   if (ds->depth.test_enable && ds->depth.compare_op != VK_COMPARE_OP_ALWAYS)
      return false;
   if (ds->stencil.test_enable &&
       (ds->stencil.front.op.compare != VK_COMPARE_OP_ALWAYS ||
        ds->stencil.back.op.compare != VK_COMPARE_OP_ALWAYS))
      return false;
   return true;
}

static inline enum mali_func
v9_compare_func(VkCompareOp comp)
{
   STATIC_ASSERT(VK_COMPARE_OP_NEVER == (VkCompareOp)MALI_FUNC_NEVER);
   STATIC_ASSERT(VK_COMPARE_OP_LESS == (VkCompareOp)MALI_FUNC_LESS);
   STATIC_ASSERT(VK_COMPARE_OP_EQUAL == (VkCompareOp)MALI_FUNC_EQUAL);
   STATIC_ASSERT(VK_COMPARE_OP_LESS_OR_EQUAL == (VkCompareOp)MALI_FUNC_LEQUAL);
   STATIC_ASSERT(VK_COMPARE_OP_GREATER == (VkCompareOp)MALI_FUNC_GREATER);
   STATIC_ASSERT(VK_COMPARE_OP_NOT_EQUAL == (VkCompareOp)MALI_FUNC_NOT_EQUAL);
   STATIC_ASSERT(VK_COMPARE_OP_GREATER_OR_EQUAL == (VkCompareOp)MALI_FUNC_GEQUAL);
   STATIC_ASSERT(VK_COMPARE_OP_ALWAYS == (VkCompareOp)MALI_FUNC_ALWAYS);
   return (enum mali_func)comp;
}

static inline enum mali_stencil_op
v9_stencil_op(VkStencilOp in)
{
   switch (in) {
   case VK_STENCIL_OP_KEEP:                return MALI_STENCIL_OP_KEEP;
   case VK_STENCIL_OP_ZERO:                return MALI_STENCIL_OP_ZERO;
   case VK_STENCIL_OP_REPLACE:             return MALI_STENCIL_OP_REPLACE;
   case VK_STENCIL_OP_INCREMENT_AND_CLAMP: return MALI_STENCIL_OP_INCR_SAT;
   case VK_STENCIL_OP_DECREMENT_AND_CLAMP: return MALI_STENCIL_OP_DECR_SAT;
   case VK_STENCIL_OP_INCREMENT_AND_WRAP:  return MALI_STENCIL_OP_INCR_WRAP;
   case VK_STENCIL_OP_DECREMENT_AND_WRAP:  return MALI_STENCIL_OP_DECR_WRAP;
   case VK_STENCIL_OP_INVERT:              return MALI_STENCIL_OP_INVERT;
   default:                                return MALI_STENCIL_OP_KEEP;
   }
}

static enum mali_draw_mode
v9_draw_mode(enum mesa_prim prim)
{
   switch (prim) {
   case MESA_PRIM_POINTS:                   return MALI_DRAW_MODE_POINTS;
   case MESA_PRIM_LINES:                    return MALI_DRAW_MODE_LINES;
   case MESA_PRIM_LINE_STRIP:               return MALI_DRAW_MODE_LINE_STRIP;
   case MESA_PRIM_TRIANGLES:                return MALI_DRAW_MODE_TRIANGLES;
   case MESA_PRIM_TRIANGLE_STRIP:           return MALI_DRAW_MODE_TRIANGLE_STRIP;
   case MESA_PRIM_TRIANGLE_FAN:             return MALI_DRAW_MODE_TRIANGLE_FAN;
   case MESA_PRIM_LINES_ADJACENCY:          return MALI_DRAW_MODE_LINES_ADJACENCY;
   case MESA_PRIM_LINE_STRIP_ADJACENCY:     return MALI_DRAW_MODE_LINE_STRIP_ADJACENCY;
   case MESA_PRIM_TRIANGLES_ADJACENCY:      return MALI_DRAW_MODE_TRIANGLES_ADJACENCY;
   case MESA_PRIM_TRIANGLE_STRIP_ADJACENCY: return MALI_DRAW_MODE_TRIANGLE_STRIP_ADJACENCY;
   default:                                 return MALI_DRAW_MODE_TRIANGLES;
   }
}

static const struct panvk_shader *
v9_get_fs(const struct panvk_cmd_buffer *cmdbuf)
{
   return cmdbuf->state.gfx.fs.required ? cmdbuf->state.gfx.fs.shader : NULL;
}

static bool
v9_fs_required(const struct panvk_cmd_graphics_state *state,
               const struct vk_dynamic_graphics_state *dyns)
{
   if (dyns->rs.rasterizer_discard_enable)
      return false;

   const struct panvk_shader_variant *fs =
      panvk_shader_only_variant(state->fs.shader);
   if (!fs)
      return false;

   if (fs->info.fs.sidefx || fs->info.fs.writes_depth ||
       fs->info.fs.writes_stencil || fs->info.fs.writes_coverage)
      return true;

   for (unsigned i = 0; i < MAX_RTS; i++) {
      if ((state->render.bound_attachments & MESA_VK_RP_ATTACHMENT_COLOR_BIT(i)) &&
          dyns->cb.attachments[i].write_mask != 0)
         return true;
   }

   return false;
}

static void
v9_emit_vs_attrib(struct panvk_cmd_buffer *cmdbuf, uint32_t attrib_idx,
                  uint32_t vb_desc_offset, int32_t base_instance,
                  struct mali_attribute_packed *desc)
{
   const struct vk_dynamic_graphics_state *dyns =
      &cmdbuf->vk.dynamic_graphics_state;
   const struct vk_vertex_input_state *vi = dyns->vi;
   const struct vk_vertex_attribute_state *attr = &vi->attributes[attrib_idx];
   const struct vk_vertex_binding_state *bind = &vi->bindings[attr->binding];
   const uint32_t stride = dyns->vi_binding_strides[attr->binding];
   bool per_instance = bind->input_rate == VK_VERTEX_INPUT_RATE_INSTANCE;
   enum pipe_format f = vk_format_to_pipe_format(attr->format);

   pan_pack(desc, ATTRIBUTE, cfg) {
      cfg.offset = attr->offset;
      if (per_instance)
         cfg.offset += (int32_t)(base_instance * stride);
      cfg.format = GENX(pan_format_from_pipe_format)(f)->hw;
      cfg.table = 0;
      cfg.buffer_index = vb_desc_offset + attr->binding;
      cfg.stride = stride;
      if (!per_instance) {
         cfg.attribute_type = MALI_ATTRIBUTE_TYPE_1D;
         cfg.frequency = MALI_ATTRIBUTE_FREQUENCY_VERTEX;
         cfg.offset_enable = true;
      } else if (bind->divisor == 1) {
         cfg.attribute_type = MALI_ATTRIBUTE_TYPE_1D;
         cfg.frequency = MALI_ATTRIBUTE_FREQUENCY_INSTANCE;
      } else if (bind->divisor == 0) {
         cfg.attribute_type = MALI_ATTRIBUTE_TYPE_1D;
         cfg.frequency = MALI_ATTRIBUTE_FREQUENCY_INSTANCE;
         cfg.stride = 0;
      } else if (util_is_power_of_two_or_zero(bind->divisor)) {
         cfg.attribute_type = MALI_ATTRIBUTE_TYPE_1D_POT_DIVISOR;
         cfg.frequency = MALI_ATTRIBUTE_FREQUENCY_INSTANCE;
         cfg.divisor_r = __builtin_ctz(bind->divisor);
      } else {
         cfg.attribute_type = MALI_ATTRIBUTE_TYPE_1D_NPOT_DIVISOR;
         cfg.frequency = MALI_ATTRIBUTE_FREQUENCY_INSTANCE;
         cfg.divisor_d = pan_compute_npot_divisor(bind->divisor, &cfg.divisor_r,
                                                  &cfg.divisor_e);
      }
   }
}

static VkResult
v9_prepare_vs_desc(struct panvk_cmd_buffer *cmdbuf, int32_t base_instance,
                   uint32_t *per_instance_mask_out,
                   uint64_t *attrib_base_offsets_gpu_out)
{
   const struct panvk_shader_desc_info *vs_desc_info =
      &cmdbuf->state.gfx.vs.shader->desc_info;
   const struct panvk_descriptor_state *desc_state =
      &cmdbuf->state.gfx.desc_state;
   struct panvk_shader_desc_state *vs_desc_state = &cmdbuf->state.gfx.vs.desc;
   const struct vk_vertex_input_state *vi =
      cmdbuf->vk.dynamic_graphics_state.vi;

   uint32_t vb_count = 0;
   uint32_t per_instance_mask = 0;
   if (vi) {
      u_foreach_bit(i, vi->attributes_valid) {
         vb_count = MAX2(vi->attributes[i].binding + 1, vb_count);
         const struct vk_vertex_binding_state *bind =
            &vi->bindings[vi->attributes[i].binding];
         if (bind->input_rate == VK_VERTEX_INPUT_RATE_INSTANCE &&
             cmdbuf->vk.dynamic_graphics_state
                   .vi_binding_strides[vi->attributes[i].binding] != 0) {
            per_instance_mask |= BITFIELD_BIT(i);
         }
      }
   }

   uint32_t vb_offset = vs_desc_info->dyn_bufs.count + MAX_VS_ATTRIBS + 1;
   uint32_t desc_count = vb_offset + vb_count;

   struct pan_ptr driver_set = panvk_cmd_alloc_dev_mem(
      cmdbuf, desc, desc_count * PANVK_DESCRIPTOR_SIZE, PANVK_DESCRIPTOR_SIZE);
   if (!driver_set.gpu)
      return VK_ERROR_OUT_OF_DEVICE_MEMORY;

   struct panvk_opaque_desc *descs = driver_set.cpu;
   for (uint32_t i = 0; i < MAX_VS_ATTRIBS; i++) {
      if (vi && (vi->attributes_valid & BITFIELD_BIT(i))) {
         v9_emit_vs_attrib(cmdbuf, i, vb_offset, base_instance,
                           (struct mali_attribute_packed *)(&descs[i]));
      } else {
         pan_cast_and_pack(&descs[i], ATTRIBUTE, cfg) {
            cfg.table = 17;
            cfg.format = (MALI_R16F << 12) | MALI_RGB_COMPONENT_ORDER_RGBA;
         }
      }
   }

   if (per_instance_mask_out)
      *per_instance_mask_out = per_instance_mask;
   if (attrib_base_offsets_gpu_out) {
      *attrib_base_offsets_gpu_out = 0;
      if (vi && per_instance_mask != 0) {
         struct pan_ptr base_offs = panvk_cmd_alloc_dev_mem(
            cmdbuf, desc, MAX_VS_ATTRIBS * sizeof(uint32_t), 16);
         if (!base_offs.gpu)
            return VK_ERROR_OUT_OF_DEVICE_MEMORY;
         uint32_t *offs = base_offs.cpu;
         memset(offs, 0, MAX_VS_ATTRIBS * sizeof(uint32_t));
         u_foreach_bit(i, per_instance_mask)
            offs[i] = vi->attributes[i].offset;
         *attrib_base_offsets_gpu_out = base_offs.gpu;
      }
   }

   pan_cast_and_pack(&descs[MAX_VS_ATTRIBS], SAMPLER, cfg) {
      cfg.clamp_integer_array_indices = false;
   }

   panvk_per_arch(cmd_fill_dyn_bufs)(
      desc_state, vs_desc_info,
      (struct mali_buffer_packed *)(&descs[MAX_VS_ATTRIBS + 1]));

   for (uint32_t i = 0; i < vb_count; i++) {
      const struct panvk_attrib_buf *vb = &cmdbuf->state.gfx.vb.bufs[i];
      bool nulldesc = (vb->address == 0 && vb->size == 0);
      if (vi && (vi->bindings_valid & BITFIELD_BIT(i)) && !nulldesc) {
         pan_cast_and_pack(&descs[vb_offset + i], BUFFER, cfg) {
            cfg.address = vb->address;
            cfg.size = vb->size;
         }
      } else {
         pan_cast_and_pack(&descs[vb_offset + i], NULL_DESCRIPTOR, cfg)
            ;
      }
   }

   vs_desc_state->driver_set.dev_addr = driver_set.gpu;
   vs_desc_state->driver_set.size = desc_count * PANVK_DESCRIPTOR_SIZE;

   return panvk_per_arch(cmd_prepare_shader_res_table)(
      cmdbuf, desc_state, vs_desc_info, vs_desc_state, 1);
}

static void
v9_emit_varying_descs(const struct panvk_cmd_buffer *cmdbuf,
                      struct mali_attribute_packed *descs)
{
   const struct panvk_shader_variant *vs =
      panvk_shader_hw_variant(cmdbuf->state.gfx.vs.shader);
   const struct panvk_shader_variant *fs =
      panvk_shader_only_variant(v9_get_fs(cmdbuf));

   const struct pan_varying_layout *vs_layout = &vs->info.varyings.formats;
   const struct pan_varying_layout *fs_format = &fs->info.varyings.formats;
   pan_varying_layout_require_layout(vs_layout);
   pan_varying_layout_require_format(fs_format);

   for (uint32_t i = 0; i < fs_format->count; i++) {
      const struct pan_varying_slot *fs_slot =
         pan_varying_layout_slot_at(fs_format, i);
      if (!fs_slot || fs_slot->section != PAN_VARYING_SECTION_GENERIC)
         continue;

      unsigned offset = 0;
      enum pipe_format format = PIPE_FORMAT_NONE;
      const struct pan_varying_slot *vs_slot =
         pan_varying_layout_find_slot(vs_layout, fs_slot->location);
      if (vs_slot) {
         nir_alu_type base_type = nir_alu_type_get_base_type(fs_slot->alu_type);
         nir_alu_type bit_size = nir_alu_type_get_type_size(vs_slot->alu_type);
         offset = vs_slot->offset;
         format = pan_varying_format(base_type | bit_size, vs_slot->ncomps);
      }

      pan_pack(&descs[i], ATTRIBUTE, cfg) {
         cfg.attribute_type = MALI_ATTRIBUTE_TYPE_VERTEX_PACKET;
         cfg.offset_enable = false;
         cfg.format = GENX(pan_format_from_pipe_format)(format)->hw;
         cfg.table = 61;
         cfg.frequency = MALI_ATTRIBUTE_FREQUENCY_VERTEX;
         cfg.offset = 1024 + offset;
         cfg.buffer_index = 0;
         cfg.attribute_stride = vs_layout->generic_size_B;
         cfg.packet_stride = vs_layout->generic_size_B + 16;
      }
   }
}

static VkResult
v9_prepare_fs_desc(struct panvk_cmd_buffer *cmdbuf)
{
   const struct panvk_shader *fs_shader = v9_get_fs(cmdbuf);
   if (!fs_shader)
      return VK_SUCCESS;

   const struct panvk_shader_desc_info *fs_desc_info = &fs_shader->desc_info;
   const struct panvk_descriptor_state *desc_state =
      &cmdbuf->state.gfx.desc_state;
   struct panvk_shader_desc_state *fs_desc_state = &cmdbuf->state.gfx.fs.desc;

   uint32_t desc_count =
      fs_desc_info->fs_varying_attr_desc_count + fs_desc_info->dyn_bufs.count + 1;
   struct pan_ptr driver_set = panvk_cmd_alloc_dev_mem(
      cmdbuf, desc, desc_count * PANVK_DESCRIPTOR_SIZE, PANVK_DESCRIPTOR_SIZE);
   if (desc_count && !driver_set.gpu)
      return VK_ERROR_OUT_OF_DEVICE_MEMORY;

   struct panvk_opaque_desc *descs = driver_set.cpu;
   if (fs_desc_info->fs_varying_attr_desc_count > 0)
      v9_emit_varying_descs(cmdbuf, (struct mali_attribute_packed *)(&descs[0]));

   uint32_t sampler_idx = fs_desc_info->fs_varying_attr_desc_count;
   pan_cast_and_pack(&descs[sampler_idx], SAMPLER, cfg) {
      cfg.clamp_integer_array_indices = false;
   }

   panvk_per_arch(cmd_fill_dyn_bufs)(
      desc_state, fs_desc_info,
      (struct mali_buffer_packed *)(&descs[sampler_idx + 1]));

   fs_desc_state->driver_set.dev_addr = driver_set.gpu;
   fs_desc_state->driver_set.size = desc_count * PANVK_DESCRIPTOR_SIZE;

   return panvk_per_arch(cmd_prepare_shader_res_table)(
      cmdbuf, desc_state, fs_desc_info, fs_desc_state, 1);
}

static VkResult
v9_emit_zsd(struct panvk_cmd_buffer *cmdbuf, uint64_t *zsd_gpu)
{
   const struct vk_dynamic_graphics_state *dyns =
      &cmdbuf->vk.dynamic_graphics_state;
   const struct vk_depth_stencil_state *ds = &dyns->ds;
   const struct vk_rasterization_state *rs = &dyns->rs;
   const struct panvk_shader_variant *fs =
      panvk_shader_only_variant(v9_get_fs(cmdbuf));
   bool test_s = has_stencil_att(cmdbuf) && ds->stencil.test_enable;
   bool test_z = has_depth_att(cmdbuf) && ds->depth.test_enable;

   struct pan_ptr zsd = panvk_cmd_alloc_desc(cmdbuf, DEPTH_STENCIL);
   if (!zsd.gpu)
      return VK_ERROR_OUT_OF_DEVICE_MEMORY;

   pan_cast_and_pack(zsd.cpu, DEPTH_STENCIL, cfg) {
      cfg.stencil_test_enable = test_s;
      if (test_s) {
         cfg.front_compare_function = v9_compare_func(ds->stencil.front.op.compare);
         cfg.front_stencil_fail = v9_stencil_op(ds->stencil.front.op.fail);
         cfg.front_depth_fail = v9_stencil_op(ds->stencil.front.op.depth_fail);
         cfg.front_depth_pass = v9_stencil_op(ds->stencil.front.op.pass);
         cfg.back_compare_function = v9_compare_func(ds->stencil.back.op.compare);
         cfg.back_stencil_fail = v9_stencil_op(ds->stencil.back.op.fail);
         cfg.back_depth_fail = v9_stencil_op(ds->stencil.back.op.depth_fail);
         cfg.back_depth_pass = v9_stencil_op(ds->stencil.back.op.pass);
      }
      cfg.stencil_from_shader = fs ? fs->info.fs.writes_stencil : false;
      cfg.front_write_mask = ds->stencil.front.write_mask;
      cfg.back_write_mask = ds->stencil.back.write_mask;
      cfg.front_value_mask = ds->stencil.front.compare_mask;
      cfg.back_value_mask = ds->stencil.back.compare_mask;
      cfg.front_reference_value = ds->stencil.front.reference;
      cfg.back_reference_value = ds->stencil.back.reference;
      cfg.depth_cull_enable = vk_rasterization_state_depth_clip_enable(rs);
      if (rs->depth_clamp_enable)
         cfg.depth_clamp_mode = MALI_DEPTH_CLAMP_MODE_BOUNDS;
      if (fs)
         cfg.depth_source = pan_depth_source(&fs->info);
      cfg.depth_write_enable = test_z && ds->depth.write_enable;
      cfg.depth_bias_enable = rs->depth_bias.enable;
      cfg.depth_function =
         test_z ? v9_compare_func(ds->depth.compare_op) : MALI_FUNC_ALWAYS;
      cfg.depth_units = rs->depth_bias.constant_factor;
      cfg.depth_factor = rs->depth_bias.slope_factor;
      cfg.depth_bias_clamp = rs->depth_bias.clamp;
   }

   *zsd_gpu = zsd.gpu;
   return VK_SUCCESS;
}

static bool
v9_compute_scissor(const struct panvk_cmd_buffer *cmdbuf,
                   struct mali_scissor_packed *out)
{
   const struct vk_viewport_state *vp = &cmdbuf->vk.dynamic_graphics_state.vp;
   const VkViewport *v = &vp->viewports[0];
   const VkRect2D *sc = &vp->scissors[0];
   const struct pan_fb_layout *fb = &cmdbuf->state.gfx.render.fb.layout;

   if (fb->width_px == 0 || fb->height_px == 0 ||
       sc->extent.width == 0 || sc->extent.height == 0)
      return false;

   float vx0 = MIN2(v->x, v->x + v->width);
   float vx1 = MAX2(v->x, v->x + v->width);
   float vy0 = MIN2(v->y, v->y + v->height);
   float vy1 = MAX2(v->y, v->y + v->height);

   int minx = MAX2((int)floorf(vx0), sc->offset.x);
   int miny = MAX2((int)floorf(vy0), sc->offset.y);
   int maxx = MIN2((int)ceilf(vx1) - 1, sc->offset.x + (int)sc->extent.width - 1);
   int maxy = MIN2((int)ceilf(vy1) - 1, sc->offset.y + (int)sc->extent.height - 1);

   minx = MAX2(minx, 0);
   miny = MAX2(miny, 0);
   maxx = MIN2(maxx, (int)fb->width_px - 1);
   maxy = MIN2(maxy, (int)fb->height_px - 1);

   if (minx > maxx || miny > maxy)
      return false;

   pan_pack(out, SCISSOR, cfg) {
      cfg.scissor_minimum_x = minx;
      cfg.scissor_minimum_y = miny;
      cfg.scissor_maximum_x = maxx;
      cfg.scissor_maximum_y = maxy;
   }
   return true;
}

static void
v9_emit_draw(struct panvk_cmd_buffer *cmdbuf, const struct panvk_draw_info *info)
{
   const struct panvk_shader_variant *vs =
      panvk_shader_hw_variant(cmdbuf->state.gfx.vs.shader);
   if (!vs || !panvk_priv_mem_check_alloc(vs->spds.pos_triangles))
      return;

   struct mali_scissor_packed scissor;
   if (!v9_compute_scissor(cmdbuf, &scissor)) {
      gfx_state_clear_all_dirty(cmdbuf);
      vk_dynamic_graphics_state_clear_dirty(&cmdbuf->vk.dynamic_graphics_state);
      return;
   }

   bool is_indirect = info->indirect.buffer_dev_addr != 0;

   cmdbuf->state.gfx.fs.required =
      v9_fs_required(&cmdbuf->state.gfx, &cmdbuf->vk.dynamic_graphics_state);
   const struct panvk_shader *fs_shader = v9_get_fs(cmdbuf);
   const struct panvk_shader_variant *fs = panvk_shader_only_variant(fs_shader);

   uint32_t view_mask = cmdbuf->state.gfx.render.view_mask;
   uint32_t enabled_layers =
      view_mask ? util_bitcount(view_mask) : cmdbuf->state.gfx.render.layer_count;
   enabled_layers = MAX2(enabled_layers, 1);

   struct panvk_batch *batch = cmdbuf->cur_batch;
   if (!batch)
      batch = panvk_per_arch(cmd_open_batch)(cmdbuf);

   /* JM job IDs are 16-bit; split the batch cleanly before wrapping. */
   if (batch->vtc_jc.job_index + (4 * enabled_layers) >= UINT16_MAX) {
      panvk_per_arch(cmd_close_batch)(cmdbuf);
      batch = panvk_per_arch(cmd_open_batch)(cmdbuf);
   }

   panvk_per_arch(cmd_alloc_fb_desc)(cmdbuf);
   panvk_per_arch(cmd_select_tile_size)(cmdbuf);
   panvk_per_arch(cmd_alloc_tls_desc)(cmdbuf, true);

   uint32_t tls_size = vs->info.tls_size;
   if (fs)
      tls_size = MAX2(tls_size, fs->info.tls_size);
   batch->tlsinfo.tls.size = MAX2(batch->tlsinfo.tls.size, tls_size);

   uint32_t used_sets = cmdbuf->state.gfx.vs.shader->desc_info.used_set_mask;
   if (fs_shader)
      used_sets |= fs_shader->desc_info.used_set_mask;

   VkResult result = panvk_per_arch(cmd_prepare_push_descs)(
      cmdbuf, &cmdbuf->state.gfx.desc_state, used_sets);
   if (result != VK_SUCCESS)
      return;

   uint32_t per_instance_mask = 0;
   uint64_t attrib_base_offsets_gpu = 0;
   result = v9_prepare_vs_desc(
      cmdbuf, is_indirect ? 0 : info->instance.base,
      is_indirect ? &per_instance_mask : NULL,
      is_indirect ? &attrib_base_offsets_gpu : NULL);
   if (result != VK_SUCCESS)
      return;

   result = v9_prepare_fs_desc(cmdbuf);
   if (result != VK_SUCCESS)
      return;

   /* Emit blend descriptors only when a fragment shader is active. */
   unsigned rt_count = MAX2(cmdbuf->state.gfx.render.fb.layout.rt_count, 1);
   struct pan_ptr bds = {0};
   if (fs) {
      bds = panvk_cmd_alloc_desc_array(cmdbuf, rt_count, BLEND);
      if (!bds.gpu)
         return;
      struct mali_blend_packed *bd_cpu = bds.cpu;
      memset(bd_cpu, 0, rt_count * sizeof(*bd_cpu));
      result = panvk_per_arch(blend_emit_descs)(cmdbuf, bd_cpu);
      if (result != VK_SUCCESS)
         return;
   }

   panvk_per_arch(cmd_prepare_draw_sysvals)(cmdbuf, info, fs);

   struct pan_ptr fs_fau = {0};
   if (fs) {
      result = panvk_per_arch(cmd_prepare_gfx_push_uniforms)(cmdbuf, fs, &fs_fau, 1);
      if (result != VK_SUCCESS)
         return;
      cmdbuf->state.gfx.fs.push_uniforms = fs_fau.gpu;
   }

   uint64_t zsd_gpu = 0;
   result = v9_emit_zsd(cmdbuf, &zsd_gpu);
   if (result != VK_SUCCESS)
      return;

   const struct vk_dynamic_graphics_state *dyns =
      &cmdbuf->vk.dynamic_graphics_state;
   const struct vk_rasterization_state *rs = &dyns->rs;
   const struct vk_viewport_state *vp = &dyns->vp;
   const VkViewport *viewport = &vp->viewports[0];

   bool has_oq =
      cmdbuf->state.gfx.occlusion_query.mode != MALI_OCCLUSION_MODE_DISABLED;
   struct pan_earlyzs_state earlyzs = {
      .kill = MALI_PIXEL_KILL_FORCE_EARLY,
      .update = MALI_PIXEL_KILL_FORCE_EARLY,
   };
   uint8_t rt_written = 0;
   bool can_kill = false;
   if (fs) {
      /* A draw may only discard the pixels under it when it replaces every
       * bound colour attachment and reads none of them back. Blending reads
       * them (blend_emit_descs() above has just set any_dest_read). Same rule
       * as the upstream v7 JM and CSF paths. */
      uint8_t rt_mask = cmdbuf->state.gfx.render.bound_attachments &
                        MESA_VK_RP_ATTACHMENT_ANY_COLOR_BITS;
      rt_written = color_attachment_written_mask(fs, &dyns->cal);
      uint8_t rt_read = color_attachment_read_mask(fs, &dyns->ial, rt_mask);
      can_kill = fs->info.fs.can_fpk && !(rt_mask & ~rt_written) &&
                 !(rt_read & rt_written) &&
                 !dyns->ms.alpha_to_coverage_enable &&
                 !cmdbuf->state.gfx.cb.info.any_dest_read &&
                 !writes_depth(cmdbuf);
      earlyzs = pan_earlyzs_get(
         fs->fs.earlyzs_lut,
         writes_depth(cmdbuf) || writes_stencil(cmdbuf) || has_oq,
         dyns->ms.alpha_to_coverage_enable,
         ds_test_always_passes(cmdbuf),
         (z_attachment_read(fs, &dyns->ial) || s_attachment_read(fs, &dyns->ial))
            ? PAN_EARLYZS_ZS_TILEBUF_READ_NO_OPT
            : PAN_EARLYZS_ZS_TILEBUF_NOT_READ);
   }

   enum mesa_prim reduced_prim = u_reduced_prim(info->prim);
   bool is_points = (info->prim == MESA_PRIM_POINTS);
   bool non_polygon = (reduced_prim != MESA_PRIM_TRIANGLES);
   bool secondary_shader =
      vs->info.vs.secondary_enable && fs != NULL &&
      panvk_priv_mem_check_alloc(vs->spds.var);

   for (uint32_t i = 0; i < enabled_layers; i++) {
      uint32_t layer = view_mask ? (uint32_t)u_bit_scan(&view_mask) : i;
      if (cmdbuf->state.gfx.sysvals.layer_id != (int32_t)layer) {
         cmdbuf->state.gfx.sysvals.layer_id = (int32_t)layer;
         gfx_state_set_dirty(cmdbuf, VS_PUSH_UNIFORMS);
      }

      /* Indirect draws patch VS push uniforms in place per draw, so allocate a
       * fresh push uniform block whenever indirect or layer changes. */
      if (is_indirect || i == 0 || gfx_state_dirty(cmdbuf, VS_PUSH_UNIFORMS)) {
         gfx_state_set_dirty(cmdbuf, VS_PUSH_UNIFORMS);
         struct pan_ptr vs_fau = {0};
         result =
            panvk_per_arch(cmd_prepare_gfx_push_uniforms)(cmdbuf, vs, &vs_fau, 1);
         if (result != VK_SUCCESS)
            return;
         cmdbuf->state.gfx.vs.push_uniforms = vs_fau.gpu;
      }

      result = panvk_per_arch(cmd_prepare_tiler_context)(cmdbuf, layer);
      if (result != VK_SUCCESS)
         return;

      struct pan_ptr job = panvk_cmd_alloc_desc(cmdbuf, MALLOC_VERTEX_JOB);
      if (!job.gpu)
         return;
      util_dynarray_append(&batch->jobs, job.cpu);

      pan_section_pack(job.cpu, MALLOC_VERTEX_JOB, PRIMITIVE, cfg) {
         cfg.draw_mode = v9_draw_mode(info->prim);
         if (info->index.index_size == 4)
            cfg.index_type = MALI_INDEX_TYPE_UINT32;
         else if (info->index.index_size == 2)
            cfg.index_type = MALI_INDEX_TYPE_UINT16;
         else if (info->index.index_size == 1)
            cfg.index_type = MALI_INDEX_TYPE_UINT8;
         else
            cfg.index_type = MALI_INDEX_TYPE_NONE;

         if (is_points && vs->info.vs.writes_point_size)
            cfg.point_size_array_format = MALI_POINT_SIZE_ARRAY_FORMAT_FP16;
         cfg.primitive_restart = info->index.restart_enable;
         cfg.low_depth_cull = vk_rasterization_state_depth_clip_enable(rs);
         cfg.high_depth_cull = cfg.low_depth_cull;
         cfg.secondary_shader = secondary_shader;
         cfg.base_vertex_offset = is_indirect ? 0 : info->vertex.base;
         /* Per-instance attribute offsets already include base_instance * stride
          * (matching upstream CSF panvk_vX_cmd_draw.c), so keep instance_offset 0
          * to avoid double-applying firstInstance. */
         cfg.instance_offset = 0;
         cfg.index_count = is_indirect ? 1 : info->vertex.count;
      }

      pan_section_pack(job.cpu, MALLOC_VERTEX_JOB, INSTANCE_COUNT, cfg) {
         cfg.count = is_indirect ? 1 : info->instance.count;
      }

      pan_section_pack(job.cpu, MALLOC_VERTEX_JOB, ALLOCATION, cfg) {
         if (secondary_shader) {
            unsigned sz = vs->info.varyings.formats.generic_size_B;
            cfg.vertex_packet_stride = sz + 16;
            cfg.vertex_attribute_stride = sz;
         } else {
            /* Valhall v9 IDVS2 hardware requirement for "no varyings". */
            cfg.vertex_packet_stride = 16;
            cfg.vertex_attribute_stride = 0;
         }
      }

      pan_section_pack(job.cpu, MALLOC_VERTEX_JOB, TILER, cfg) {
         cfg.address = batch->tiler.ctx.valhall.desc;
      }

      memcpy(pan_section_ptr(job.cpu, MALLOC_VERTEX_JOB, SCISSOR), &scissor,
             sizeof(scissor));

      pan_section_pack(job.cpu, MALLOC_VERTEX_JOB, PRIMITIVE_SIZE, cfg) {
         cfg.fixed_sized = rs->line.width;
      }

      pan_section_pack(job.cpu, MALLOC_VERTEX_JOB, INDICES, cfg) {
         cfg.address =
            (!is_indirect && info->index.index_size)
               ? info->index.buffer_dev_addr +
                    (uint64_t)info->index.offset * info->index.index_size
               : 0;
      }

      pan_section_pack(job.cpu, MALLOC_VERTEX_JOB, DRAW, cfg) {
         /* Valhall v9 IDVS2 requires vertex_array.packet = true so the
          * hardware allocates vertex packets in the tiler heap. */
         cfg.vertex_array.packet = true;

         cfg.flags_0.front_face_ccw =
            rs->front_face == VK_FRONT_FACE_COUNTER_CLOCKWISE;
         cfg.flags_0.cull_front_face =
            !non_polygon && (rs->cull_mode & VK_CULL_MODE_FRONT_BIT) != 0;
         cfg.flags_0.cull_back_face =
            !non_polygon && (rs->cull_mode & VK_CULL_MODE_BACK_BIT) != 0;
         cfg.flags_0.multisample_enable =
            cmdbuf->state.gfx.render.fb.nr_samples > 1;
         cfg.flags_0.occlusion_query = cmdbuf->state.gfx.occlusion_query.mode;
         cfg.flags_0.scissor_to_bounding_box = true;

         cfg.flags_1.sample_mask =
            (cmdbuf->state.gfx.render.fb.nr_samples > 1)
               ? (dyns->ms.sample_mask & 0xFFFFU)
               : 0xFFFFU;

         cfg.minimum_z = MIN2(viewport->minDepth, viewport->maxDepth);
         cfg.maximum_z = MAX2(viewport->minDepth, viewport->maxDepth);
         cfg.depth_stencil = zsd_gpu;
         cfg.occlusion = cmdbuf->state.gfx.occlusion_query.ptr;

         if (fs) {
            cfg.flags_0.pixel_kill_operation = earlyzs.kill;
            cfg.flags_0.zs_update_operation = earlyzs.update;
            cfg.flags_0.allow_forward_pixel_to_kill = can_kill;
            cfg.flags_0.allow_forward_pixel_to_be_killed =
               !fs->info.writes_global;
            cfg.flags_0.alpha_to_coverage = dyns->ms.alpha_to_coverage_enable;
            cfg.flags_0.shader_modifies_coverage =
               fs->info.fs.writes_coverage || fs->info.fs.can_discard ||
               dyns->ms.alpha_to_coverage_enable;
            cfg.flags_0.evaluate_per_sample =
               (fs->info.fs.sample_shading ||
                cmdbuf->state.gfx.cb.info.needs_shader) &&
               (dyns->ms.rasterization_samples > 1);
            /* overdraw_alpha0/1 stay off, as upstream: they promise that alpha
             * 0 changes nothing and alpha 1 replaces the pixel, which depends
             * on the blend equation. */

            cfg.flags_1.render_target_mask =
               (uint8_t)(BITFIELD_MASK(cmdbuf->state.gfx.render.fb.layout.rt_count) &
                         rt_written);

            cfg.blend_count = rt_count;
            cfg.blend = bds.gpu;

            cfg.shader.attribute_offset = 0;
            cfg.shader.fau_count = fs->fau.total_count;
            cfg.shader.resources = cmdbuf->state.gfx.fs.desc.res_table;
            cfg.shader.shader = panvk_priv_mem_dev_addr(fs->spd);
            cfg.shader.thread_storage = batch->tls.gpu;
            cfg.shader.fau = cmdbuf->state.gfx.fs.push_uniforms;
         } else {
            cfg.flags_0.pixel_kill_operation = MALI_PIXEL_KILL_FORCE_EARLY;
            cfg.flags_0.zs_update_operation = MALI_PIXEL_KILL_FORCE_EARLY;
            cfg.flags_0.allow_forward_pixel_to_kill = true;
            cfg.flags_0.allow_forward_pixel_to_be_killed = true;
            cfg.flags_0.overdraw_alpha0 = true;
            cfg.flags_0.overdraw_alpha1 = true;
            cfg.flags_1.render_target_mask = 0;
            cfg.blend_count = 0;
            cfg.blend = 0;
         }
      }

      uint64_t pos_spd =
         is_points ? panvk_priv_mem_dev_addr(vs->spds.pos_points)
                   : panvk_priv_mem_dev_addr(vs->spds.pos_triangles);

      pan_section_pack(job.cpu, MALLOC_VERTEX_JOB, POSITION, cfg) {
         cfg.attribute_offset = 0;
         cfg.fau_count = vs->fau.total_count;
         cfg.resources = cmdbuf->state.gfx.vs.desc.res_table;
         cfg.shader = pos_spd;
         cfg.thread_storage = batch->tls.gpu;
         cfg.fau = cmdbuf->state.gfx.vs.push_uniforms;
      }

      pan_section_pack(job.cpu, MALLOC_VERTEX_JOB, VARYING, cfg) {
         if (secondary_shader) {
            cfg.attribute_offset = 0;
            cfg.fau_count = vs->fau.total_count;
            cfg.resources = cmdbuf->state.gfx.vs.desc.res_table;
            cfg.shader = panvk_priv_mem_dev_addr(vs->spds.var);
            cfg.thread_storage = batch->tls.gpu;
            cfg.fau = cmdbuf->state.gfx.vs.push_uniforms;
         }
      }

      unsigned indirect_dep = 0;
      if (is_indirect) {
         uint64_t first_vertex_sysval = 0;
         uint64_t base_instance_sysval = 0;
         if (shader_uses_sysval(vs, graphics, vs.first_vertex)) {
            first_vertex_sysval =
               cmdbuf->state.gfx.vs.push_uniforms +
               shader_remapped_sysval_offset(
                  vs, sysval_offset(graphics, vs.first_vertex));
         }
         if (shader_uses_sysval(vs, graphics, vs.base_instance)) {
            base_instance_sysval =
               cmdbuf->state.gfx.vs.push_uniforms +
               shader_remapped_sysval_offset(
                  vs, sysval_offset(graphics, vs.base_instance));
         }

         struct panvk_precomp_ctx precomp_ctx = panvk_per_arch(precomp_cs)(cmdbuf);
         panlib_v9_indirect_draw(
            &precomp_ctx, panlib_1d(1), PANLIB_BARRIER_JM_SUPPRESS_PREFETCH,
            info->indirect.buffer_dev_addr,
            info->index.index_size != 0 ? 1U : 0U,
            info->index.buffer_dev_addr, info->index.index_size, job.gpu,
            cmdbuf->state.gfx.vs.desc.driver_set.dev_addr,
            attrib_base_offsets_gpu, per_instance_mask,
            first_vertex_sysval, base_instance_sysval);
         indirect_dep = batch->vtc_jc.job_index;
      }

      pan_jc_add_job(&batch->vtc_jc, MALI_JOB_TYPE_MALLOC_VERTEX, false, false,
                     indirect_dep, 0, &job, false);
   }

   void_kbase_diag_note_draw(
      info->index.index_size != 0, info->instance.count > 1,
      vs->info.varyings.formats.generic_size_B,
      (uint32_t)v9_draw_mode(info->prim));

   gfx_state_clear_all_dirty(cmdbuf);
   vk_dynamic_graphics_state_clear_dirty(&cmdbuf->vk.dynamic_graphics_state);
}

VKAPI_ATTR void VKAPI_CALL
panvk_per_arch(CmdDraw)(VkCommandBuffer commandBuffer, uint32_t vertexCount,
                        uint32_t instanceCount, uint32_t firstVertex,
                        uint32_t firstInstance)
{
   VK_FROM_HANDLE(panvk_cmd_buffer, cmdbuf, commandBuffer);
   if (instanceCount == 0 || vertexCount == 0)
      return;

   struct panvk_draw_info info = {
      .vertex = { .base = (int32_t)firstVertex, .count = vertexCount },
      .instance = { .base = (int32_t)firstInstance, .count = instanceCount },
      .prim = panvk_get_client_prim(cmdbuf),
   };
   v9_emit_draw(cmdbuf, &info);
}

VKAPI_ATTR void VKAPI_CALL
panvk_per_arch(CmdDrawIndexed)(VkCommandBuffer commandBuffer,
                               uint32_t indexCount, uint32_t instanceCount,
                               uint32_t firstIndex, int32_t vertexOffset,
                               uint32_t firstInstance)
{
   VK_FROM_HANDLE(panvk_cmd_buffer, cmdbuf, commandBuffer);
   if (instanceCount == 0 || indexCount == 0)
      return;

   struct panvk_draw_info info = {
      .index = panvk_draw_info_index(cmdbuf, firstIndex),
      .vertex = { .base = vertexOffset, .count = indexCount },
      .instance = { .base = (int32_t)firstInstance, .count = instanceCount },
      .prim = panvk_get_client_prim(cmdbuf),
   };
   v9_emit_draw(cmdbuf, &info);
}

VKAPI_ATTR void VKAPI_CALL
panvk_per_arch(CmdDrawIndirect)(VkCommandBuffer commandBuffer, VkBuffer _buffer,
                                VkDeviceSize offset, uint32_t drawCount,
                                uint32_t stride)
{
   VK_FROM_HANDLE(panvk_cmd_buffer, cmdbuf, commandBuffer);
   VK_FROM_HANDLE(panvk_buffer, buffer, _buffer);
   if (drawCount == 0)
      return;

   void_kbase_diag_inc_indirect_draw();
   for (uint32_t d = 0; d < drawCount; d++) {
      struct panvk_draw_info info = {
         .indirect = {
            .buffer_dev_addr = panvk_buffer_gpu_ptr(buffer, offset + (uint64_t)d * stride),
            .draw_count = 1,
            .stride = stride,
         },
         .prim = panvk_get_client_prim(cmdbuf),
      };
      v9_emit_draw(cmdbuf, &info);
   }
}

VKAPI_ATTR void VKAPI_CALL
panvk_per_arch(CmdDrawIndexedIndirect)(VkCommandBuffer commandBuffer,
                                       VkBuffer _buffer, VkDeviceSize offset,
                                       uint32_t drawCount, uint32_t stride)
{
   VK_FROM_HANDLE(panvk_cmd_buffer, cmdbuf, commandBuffer);
   VK_FROM_HANDLE(panvk_buffer, buffer, _buffer);
   if (drawCount == 0)
      return;

   void_kbase_diag_inc_indirect_draw();
   for (uint32_t d = 0; d < drawCount; d++) {
      struct panvk_draw_info info = {
         .index = panvk_draw_info_index(cmdbuf, 0),
         .indirect = {
            .buffer_dev_addr = panvk_buffer_gpu_ptr(buffer, offset + (uint64_t)d * stride),
            .draw_count = 1,
            .stride = stride,
         },
         .prim = panvk_get_client_prim(cmdbuf),
      };
      v9_emit_draw(cmdbuf, &info);
   }
}

VKAPI_ATTR void VKAPI_CALL
panvk_per_arch(CmdBeginRendering)(VkCommandBuffer commandBuffer,
                                  const VkRenderingInfo *pRenderingInfo)
{
   VK_FROM_HANDLE(panvk_cmd_buffer, cmdbuf, commandBuffer);
   struct panvk_cmd_graphics_state *state = &cmdbuf->state.gfx;
   bool resuming = (pRenderingInfo->flags & VK_RENDERING_RESUMING_BIT) != 0;

   if (resuming && cmdbuf->cur_batch) {
      state->render.flags = pRenderingInfo->flags;
   } else {
      if (cmdbuf->cur_batch)
         panvk_per_arch(cmd_close_batch)(cmdbuf);

      panvk_per_arch(cmd_init_render_state)(cmdbuf, pRenderingInfo);
      cmdbuf->state.gfx.render.fb.needs_load = !resuming;

      bool color_load = false;
      bool color_clear = false;
      for (uint32_t i = 0; i < pRenderingInfo->colorAttachmentCount; i++) {
         const VkRenderingAttachmentInfo *att =
            &pRenderingInfo->pColorAttachments[i];
         if (att->imageView == VK_NULL_HANDLE)
            continue;
         if (att->loadOp == VK_ATTACHMENT_LOAD_OP_LOAD)
            color_load = true;
         else if (att->loadOp == VK_ATTACHMENT_LOAD_OP_CLEAR)
            color_clear = true;
      }
      void_kbase_diag_note_render_pass(
         color_load, color_clear, pRenderingInfo->layerCount > 1);
   }

   if (!cmdbuf->cur_batch)
      panvk_per_arch(cmd_open_batch)(cmdbuf);
}

VKAPI_ATTR void VKAPI_CALL
panvk_per_arch(CmdEndRendering2KHR)(
   VkCommandBuffer commandBuffer,
   UNUSED const VkRenderingEndInfoKHR *pRenderingEndInfo)
{
   VK_FROM_HANDLE(panvk_cmd_buffer, cmdbuf, commandBuffer);

   if (!(cmdbuf->state.gfx.render.flags & VK_RENDERING_SUSPENDING_BIT)) {
      const struct pan_fb_load *fb_load = &cmdbuf->state.gfx.render.fb.load;
      bool always_load = fb_load->z.always || fb_load->s.always;
      for (unsigned rt = 0; rt < PAN_MAX_RTS; rt++) {
         if (fb_load->rts[rt].always)
            always_load = true;
      }

      if (always_load)
         panvk_per_arch(cmd_alloc_fb_desc)(cmdbuf);

      cmdbuf->state.gfx.render.fb.needs_store = true;

      panvk_per_arch(cmd_close_batch)(cmdbuf);
      cmdbuf->cur_batch = NULL;
      panvk_per_arch(cmd_meta_resolve_attachments)(cmdbuf);
   }
}
