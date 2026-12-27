/* Only used by the isolated debug export. The launcher probe submits no work.
 * Failures exit this disposable process directly so a timed-out queue never
 * races destruction of objects that could still be in use. */
#include <unistd.h>
#include "pattern.h"
#include "st_flat_vert_spv.h"
#include "st_flat_frag_spv.h"
#include "st_vb_vert_spv.h"
#include "st_vb_frag_spv.h"
#include "st_tex_vert_spv.h"
#include "st_tex_frag_spv.h"
#include "st_ubo_vert_spv.h"
#include "st_ubo_frag_spv.h"

#define CHECK(call) do { VkResult rc = (call); if (rc != VK_SUCCESS) { \
    dprintf(3, "vk_result %d\n", (int)rc); _exit(20); } } while (0)

#define ST_W 64U
#define ST_H 64U
#define ST_PIXELS (ST_W * ST_H)
#define ST_TEX_W 32U
#define ST_TEX_H 32U

#define GFX_CHECK(stage, call) do { VkResult rc_ = (call); if (rc_ != VK_SUCCESS) { \
    dprintf(3, "gfx_vk_stage %u\ngfx_vk_result %d\n", (unsigned)(stage), (int)rc_); \
    return false; } } while (0)

static uint32_t st_find_mem(const VkPhysicalDeviceMemoryProperties *props,
                            uint32_t bits, VkMemoryPropertyFlags req,
                            bool prefer_cached) {
    uint32_t fallback = UINT32_MAX;
    for (uint32_t i = 0; i < props->memoryTypeCount; ++i) {
        if (!(bits & (1u << i))) continue;
        VkMemoryPropertyFlags f = props->memoryTypes[i].propertyFlags;
        if ((f & req) != req) continue;
        if (fallback == UINT32_MAX) fallback = i;
        if (prefer_cached && (f & VK_MEMORY_PROPERTY_HOST_CACHED_BIT)) return i;
        if (!prefer_cached && (f & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)) return i;
    }
    return fallback;
}

static bool st_rgba_close(uint32_t a, uint32_t b, int tol) {
    for (int s = 0; s < 32; s += 8) {
        int da = (int)((a >> s) & 0xffu) - (int)((b >> s) & 0xffu);
        if (da < -tol || da > tol) return false;
    }
    return true;
}

static uint32_t st_tex_pixel(uint32_t x, uint32_t y) {
    uint32_t r = (x * 8u) & 0xffu;
    uint32_t g = (y * 8u) & 0xffu;
    uint32_t b = ((x ^ y) * 8u) & 0xffu;
    return 0xff000000u | (b << 16) | (g << 8) | r;
}

static bool st_create_buf(VkDevice dev, const VkPhysicalDeviceMemoryProperties *props,
                          VkDeviceSize size, VkBufferUsageFlags usage,
                          VkBuffer *buf, VkDeviceMemory *mem) {
    VkBufferCreateInfo bi = {.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
                             .size = size, .usage = usage};
    GFX_CHECK(1, vkCreateBuffer(dev, &bi, NULL, buf));
    VkMemoryRequirements req;
    vkGetBufferMemoryRequirements(dev, *buf, &req);
    uint32_t type = st_find_mem(props, req.memoryTypeBits,
                                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT, true);
    if (type == UINT32_MAX) return false;
    VkMemoryAllocateInfo ai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                               .allocationSize = req.size, .memoryTypeIndex = type};
    GFX_CHECK(2, vkAllocateMemory(dev, &ai, NULL, mem));
    GFX_CHECK(3, vkBindBufferMemory(dev, *buf, *mem, 0));
    return true;
}

static bool st_upload_buf(VkDevice dev, VkDeviceMemory mem, const void *src, size_t len) {
    void *p = NULL;
    GFX_CHECK(4, vkMapMemory(dev, mem, 0, VK_WHOLE_SIZE, 0, &p));
    memcpy(p, src, len);
    VkMappedMemoryRange r = {.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
                             .memory = mem, .size = VK_WHOLE_SIZE};
    GFX_CHECK(5, vkFlushMappedMemoryRanges(dev, 1, &r));
    vkUnmapMemory(dev, mem);
    return true;
}

static bool st_create_img(VkDevice dev, const VkPhysicalDeviceMemoryProperties *props,
                          uint32_t w, uint32_t h, VkFormat fmt, VkImageTiling tiling,
                          VkImageUsageFlags usage, bool host_vis,
                          VkImageAspectFlags aspect,
                          VkImage *img, VkDeviceMemory *mem, VkImageView *view) {
    VkImageCreateInfo ii = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
        .imageType = VK_IMAGE_TYPE_2D, .format = fmt,
        .extent = {w, h, 1}, .mipLevels = 1, .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = tiling, .usage = usage,
        .initialLayout = host_vis ? VK_IMAGE_LAYOUT_PREINITIALIZED
                                  : VK_IMAGE_LAYOUT_UNDEFINED,
    };
    GFX_CHECK(6, vkCreateImage(dev, &ii, NULL, img));
    VkMemoryRequirements req;
    vkGetImageMemoryRequirements(dev, *img, &req);
    VkMemoryPropertyFlags mflags = host_vis ? VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT
                                            : VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
    uint32_t type = st_find_mem(props, req.memoryTypeBits, mflags, host_vis);
    if (type == UINT32_MAX && !host_vis)
        type = st_find_mem(props, req.memoryTypeBits, 0, false);
    if (type == UINT32_MAX) return false;
    VkMemoryAllocateInfo ai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                               .allocationSize = req.size, .memoryTypeIndex = type};
    GFX_CHECK(7, vkAllocateMemory(dev, &ai, NULL, mem));
    GFX_CHECK(8, vkBindImageMemory(dev, *img, *mem, 0));
    VkImageViewCreateInfo vi = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
        .image = *img, .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = fmt,
        .subresourceRange = {.aspectMask = aspect, .levelCount = 1, .layerCount = 1},
    };
    GFX_CHECK(9, vkCreateImageView(dev, &vi, NULL, view));
    return true;
}

static bool st_create_rp(VkDevice dev, VkAttachmentLoadOp load_op,
                         VkImageLayout init_layout, bool with_depth,
                         VkRenderPass *rp) {
    VkAttachmentDescription atts[2] = {
        {
            .format = VK_FORMAT_R8G8B8A8_UNORM, .samples = VK_SAMPLE_COUNT_1_BIT,
            .loadOp = load_op, .storeOp = VK_ATTACHMENT_STORE_OP_STORE,
            .stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE,
            .stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE,
            .initialLayout = init_layout,
            .finalLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
        },
        {
            .format = VK_FORMAT_D32_SFLOAT, .samples = VK_SAMPLE_COUNT_1_BIT,
            .loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR,
            .storeOp = VK_ATTACHMENT_STORE_OP_DONT_CARE,
            .stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE,
            .stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE,
            .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
            .finalLayout = VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
        },
    };
    VkAttachmentReference col_ref = {0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL};
    VkAttachmentReference dep_ref = {1, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL};
    VkSubpassDescription sub = {
        .pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS,
        .colorAttachmentCount = 1, .pColorAttachments = &col_ref,
        .pDepthStencilAttachment = with_depth ? &dep_ref : NULL,
    };
    VkRenderPassCreateInfo rpci = {
        .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO,
        .attachmentCount = with_depth ? 2u : 1u, .pAttachments = atts,
        .subpassCount = 1, .pSubpasses = &sub,
    };
    GFX_CHECK(10, vkCreateRenderPass(dev, &rpci, NULL, rp));
    return true;
}

static bool st_create_pipe(VkDevice dev, VkRenderPass rp, VkPipelineLayout layout,
                           const uint32_t *vs_code, size_t vs_sz,
                           const uint32_t *fs_code, size_t fs_sz,
                           const VkPipelineVertexInputStateCreateInfo *vi,
                           bool depth_test, VkPipeline *pipe) {
    VkShaderModuleCreateInfo vsm = {.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
                                    .codeSize = vs_sz, .pCode = vs_code};
    VkShaderModuleCreateInfo fsm = {.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
                                    .codeSize = fs_sz, .pCode = fs_code};
    VkShaderModule vs = VK_NULL_HANDLE, fs = VK_NULL_HANDLE;
    GFX_CHECK(11, vkCreateShaderModule(dev, &vsm, NULL, &vs));
    GFX_CHECK(12, vkCreateShaderModule(dev, &fsm, NULL, &fs));
    VkPipelineShaderStageCreateInfo stages[2] = {
        {.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
         .stage = VK_SHADER_STAGE_VERTEX_BIT, .module = vs, .pName = "main"},
        {.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
         .stage = VK_SHADER_STAGE_FRAGMENT_BIT, .module = fs, .pName = "main"},
    };
    VkPipelineVertexInputStateCreateInfo empty_vi = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO};
    VkPipelineInputAssemblyStateCreateInfo ia = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO,
        .topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST};
    VkViewport vp = {0.0f, 0.0f, (float)ST_W, (float)ST_H, 0.0f, 1.0f};
    VkRect2D sc = {{0, 0}, {ST_W, ST_H}};
    VkPipelineViewportStateCreateInfo vps = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO,
        .viewportCount = 1, .pViewports = &vp, .scissorCount = 1, .pScissors = &sc};
    VkPipelineRasterizationStateCreateInfo rs = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO,
        .polygonMode = VK_POLYGON_MODE_FILL, .cullMode = VK_CULL_MODE_NONE,
        .frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE, .lineWidth = 1.0f};
    VkPipelineMultisampleStateCreateInfo ms = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO,
        .rasterizationSamples = VK_SAMPLE_COUNT_1_BIT};
    VkPipelineDepthStencilStateCreateInfo ds = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO,
        .depthTestEnable = depth_test ? VK_TRUE : VK_FALSE,
        .depthWriteEnable = depth_test ? VK_TRUE : VK_FALSE,
        .depthCompareOp = VK_COMPARE_OP_LESS};
    VkPipelineColorBlendAttachmentState cba = {.colorWriteMask = 0xf};
    VkPipelineColorBlendStateCreateInfo cb = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO,
        .attachmentCount = 1, .pAttachments = &cba};
    VkGraphicsPipelineCreateInfo pci = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .stageCount = 2, .pStages = stages,
        .pVertexInputState = vi ? vi : &empty_vi,
        .pInputAssemblyState = &ia, .pViewportState = &vps,
        .pRasterizationState = &rs, .pMultisampleState = &ms,
        .pDepthStencilState = &ds, .pColorBlendState = &cb,
        .layout = layout, .renderPass = rp,
    };
    VkResult rc = vkCreateGraphicsPipelines(dev, VK_NULL_HANDLE, 1, &pci, NULL, pipe);
    vkDestroyShaderModule(dev, vs, NULL);
    vkDestroyShaderModule(dev, fs, NULL);
    if (rc != VK_SUCCESS) {
        dprintf(3, "gfx_vk_stage 13\ngfx_vk_result %d\n", (int)rc);
        return false;
    }
    return true;
}

static bool st_submit_readback(VkDevice dev, VkQueue queue, VkCommandBuffer cmd,
                               VkImage rt_img, VkBuffer rb_buf, VkDeviceMemory rb_mem,
                               uint32_t *out_pixels) {
    VkImageMemoryBarrier to_src = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
        .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT,
        .oldLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
        .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
        .image = rt_img,
        .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1},
    };
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                         VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &to_src);
    VkBufferImageCopy region = {
        .imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
        .imageExtent = {ST_W, ST_H, 1},
    };
    vkCmdCopyImageToBuffer(cmd, rt_img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, rb_buf, 1, &region);
    VkMemoryBarrier to_host = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
        .dstAccessMask = VK_ACCESS_HOST_READ_BIT,
    };
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                         0, 1, &to_host, 0, NULL, 0, NULL);
    GFX_CHECK(14, vkEndCommandBuffer(cmd));

    VkFenceCreateInfo fi = {.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    VkFence fence;
    GFX_CHECK(15, vkCreateFence(dev, &fi, NULL, &fence));
    VkSubmitInfo si = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
                       .commandBufferCount = 1, .pCommandBuffers = &cmd};
    GFX_CHECK(16, vkQueueSubmit(queue, 1, &si, fence));
    GFX_CHECK(17, vkWaitForFences(dev, 1, &fence, VK_TRUE, 2000000000ULL));
    vkDestroyFence(dev, fence, NULL);

    void *p = NULL;
    GFX_CHECK(18, vkMapMemory(dev, rb_mem, 0, VK_WHOLE_SIZE, 0, &p));
    VkMappedMemoryRange r = {.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
                             .memory = rb_mem, .size = VK_WHOLE_SIZE};
    GFX_CHECK(19, vkInvalidateMappedMemoryRanges(dev, 1, &r));
    memcpy(out_pixels, p, ST_PIXELS * sizeof(uint32_t));
    vkUnmapMemory(dev, rb_mem);
    return true;
}

static bool selftest_graphics(VkDevice dev, VkQueue queue,
                              const VkPhysicalDeviceMemoryProperties *props) {
    bool all_ok = true;
    uint32_t pixels[ST_PIXELS];

    VkCommandPoolCreateInfo cpci = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT};
    VkCommandPool pool;
    GFX_CHECK(20, vkCreateCommandPool(dev, &cpci, NULL, &pool));
    VkCommandBufferAllocateInfo cbai = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = pool, .commandBufferCount = 1};
    VkCommandBuffer cmd;
    GFX_CHECK(21, vkAllocateCommandBuffers(dev, &cbai, &cmd));

    VkImage rt_img, depth_img;
    VkDeviceMemory rt_mem, depth_mem;
    VkImageView rt_view, depth_view;
    if (!st_create_img(dev, props, ST_W, ST_H, VK_FORMAT_R8G8B8A8_UNORM,
                       VK_IMAGE_TILING_OPTIMAL,
                       VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                       false, VK_IMAGE_ASPECT_COLOR_BIT, &rt_img, &rt_mem, &rt_view))
        return false;
    if (!st_create_img(dev, props, ST_W, ST_H, VK_FORMAT_D32_SFLOAT,
                       VK_IMAGE_TILING_OPTIMAL, VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT,
                       false, VK_IMAGE_ASPECT_DEPTH_BIT, &depth_img, &depth_mem, &depth_view))
        return false;

    VkBuffer rb_buf;
    VkDeviceMemory rb_mem;
    if (!st_create_buf(dev, props, ST_PIXELS * sizeof(uint32_t),
                       VK_BUFFER_USAGE_TRANSFER_DST_BIT, &rb_buf, &rb_mem))
        return false;

    VkRenderPass rp_clear, rp_load, rp_depth;
    if (!st_create_rp(dev, VK_ATTACHMENT_LOAD_OP_CLEAR, VK_IMAGE_LAYOUT_UNDEFINED,
                      false, &rp_clear) ||
        !st_create_rp(dev, VK_ATTACHMENT_LOAD_OP_LOAD, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                      false, &rp_load) ||
        !st_create_rp(dev, VK_ATTACHMENT_LOAD_OP_CLEAR, VK_IMAGE_LAYOUT_UNDEFINED,
                      true, &rp_depth))
        return false;

    VkFramebuffer fb_clear, fb_load, fb_depth;
    VkImageView fb_views[2] = {rt_view, depth_view};
    VkFramebufferCreateInfo fbci = {
        .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO,
        .renderPass = rp_clear, .attachmentCount = 1, .pAttachments = &rt_view,
        .width = ST_W, .height = ST_H, .layers = 1};
    GFX_CHECK(22, vkCreateFramebuffer(dev, &fbci, NULL, &fb_clear));
    fbci.renderPass = rp_load;
    GFX_CHECK(23, vkCreateFramebuffer(dev, &fbci, NULL, &fb_load));
    fbci.renderPass = rp_depth;
    fbci.attachmentCount = 2;
    fbci.pAttachments = fb_views;
    GFX_CHECK(24, vkCreateFramebuffer(dev, &fbci, NULL, &fb_depth));

    VkPipelineLayout empty_layout;
    VkPipelineLayoutCreateInfo plci = {.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
    GFX_CHECK(25, vkCreatePipelineLayout(dev, &plci, NULL, &empty_layout));

    /* Test 2: Clear + flat solid quad (no vertex buffer, no varyings) */
    VkPipeline pipe_flat;
    if (!st_create_pipe(dev, rp_clear, empty_layout,
                        st_flat_vert_spv, sizeof(st_flat_vert_spv),
                        st_flat_frag_spv, sizeof(st_flat_frag_spv),
                        NULL, false, &pipe_flat))
        return false;
    {
        VkCommandBufferBeginInfo bi = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        GFX_CHECK(26, vkResetCommandBuffer(cmd, 0));
        GFX_CHECK(27, vkBeginCommandBuffer(cmd, &bi));
        VkClearValue cv = {.color = {.float32 = {16.0f/255.0f, 32.0f/255.0f, 128.0f/255.0f, 1.0f}}};
        VkRenderPassBeginInfo rpbi = {
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
            .renderPass = rp_clear, .framebuffer = fb_clear,
            .renderArea = {{0, 0}, {ST_W, ST_H}}, .clearValueCount = 1, .pClearValues = &cv};
        vkCmdBeginRenderPass(cmd, &rpbi, VK_SUBPASS_CONTENTS_INLINE);
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe_flat);
        vkCmdDraw(cmd, 6, 1, 0, 0);
        vkCmdEndRenderPass(cmd);
        if (!st_submit_readback(dev, queue, cmd, rt_img, rb_buf, rb_mem, pixels))
            return false;

        unsigned clear_ok = 0, flat_ok = 0;
        uint32_t bad_xy = 0, bad_got = 0, bad_exp = 0;
        bool has_bad = false;
        const uint32_t exp_bg = 0xff802010u, exp_fg = 0xff4030e0u;
        for (uint32_t y = 0; y < ST_H; y++) {
            for (uint32_t x = 0; x < ST_W; x++) {
                bool inside = (x >= 16 && x < 48 && y >= 16 && y < 48);
                uint32_t exp = inside ? exp_fg : exp_bg;
                uint32_t got = pixels[y * ST_W + x];
                if (st_rgba_close(got, exp, 1)) {
                    if (inside) flat_ok++; else clear_ok++;
                } else if (!has_bad) {
                    has_bad = true; bad_xy = (x << 16) | y; bad_got = got; bad_exp = exp;
                }
            }
        }
        dprintf(3, "gfx_clear_ok %u\ngfx_flat_ok %u\n", clear_ok, flat_ok);
        if (has_bad) {
            all_ok = false;
            dprintf(3, "gfx_flat_xy %u\ngfx_flat_got %u\ngfx_flat_exp %u\n",
                    bad_xy, bad_got, bad_exp);
        }
    }

    /* Test 3: Vertex buffer + uint16 index buffer + vec4 varying interpolation */
    {
        struct { float x, y, r, g, b, a; } verts[4] = {
            {-1.0f, -1.0f, 0.0f, 0.0f, 1.0f, 1.0f},
            { 1.0f, -1.0f, 1.0f, 0.0f, 0.0f, 1.0f},
            {-1.0f,  1.0f, 0.0f, 1.0f, 0.0f, 1.0f},
            { 1.0f,  1.0f, 1.0f, 1.0f, 1.0f, 1.0f},
        };
        uint16_t indices[6] = {0, 1, 2, 1, 3, 2};
        VkBuffer vb, ib;
        VkDeviceMemory vb_mem, ib_mem;
        if (!st_create_buf(dev, props, sizeof(verts), VK_BUFFER_USAGE_VERTEX_BUFFER_BIT, &vb, &vb_mem) ||
            !st_create_buf(dev, props, sizeof(indices), VK_BUFFER_USAGE_INDEX_BUFFER_BIT, &ib, &ib_mem) ||
            !st_upload_buf(dev, vb_mem, verts, sizeof(verts)) ||
            !st_upload_buf(dev, ib_mem, indices, sizeof(indices)))
            return false;

        VkVertexInputBindingDescription vbd = {0, sizeof(verts[0]), VK_VERTEX_INPUT_RATE_VERTEX};
        VkVertexInputAttributeDescription vad[2] = {
            {0, 0, VK_FORMAT_R32G32_SFLOAT, 0},
            {1, 0, VK_FORMAT_R32G32B32A32_SFLOAT, 8},
        };
        VkPipelineVertexInputStateCreateInfo vi = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
            .vertexBindingDescriptionCount = 1, .pVertexBindingDescriptions = &vbd,
            .vertexAttributeDescriptionCount = 2, .pVertexAttributeDescriptions = vad,
        };
        VkPipeline pipe_vb;
        if (!st_create_pipe(dev, rp_clear, empty_layout,
                            st_vb_vert_spv, sizeof(st_vb_vert_spv),
                            st_vb_frag_spv, sizeof(st_vb_frag_spv),
                            &vi, false, &pipe_vb))
            return false;

        VkCommandBufferBeginInfo bi = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        GFX_CHECK(28, vkResetCommandBuffer(cmd, 0));
        GFX_CHECK(29, vkBeginCommandBuffer(cmd, &bi));
        VkClearValue cv = {.color = {.float32 = {0, 0, 0, 1}}};
        VkRenderPassBeginInfo rpbi = {
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
            .renderPass = rp_clear, .framebuffer = fb_clear,
            .renderArea = {{0, 0}, {ST_W, ST_H}}, .clearValueCount = 1, .pClearValues = &cv};
        vkCmdBeginRenderPass(cmd, &rpbi, VK_SUBPASS_CONTENTS_INLINE);
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe_vb);
        VkDeviceSize off = 0;
        vkCmdBindVertexBuffers(cmd, 0, 1, &vb, &off);
        vkCmdBindIndexBuffer(cmd, ib, 0, VK_INDEX_TYPE_UINT16);
        vkCmdDrawIndexed(cmd, 6, 1, 0, 0, 0);
        vkCmdEndRenderPass(cmd);
        if (!st_submit_readback(dev, queue, cmd, rt_img, rb_buf, rb_mem, pixels))
            return false;

        unsigned vb_ok = 0;
        uint32_t bad_xy = 0, bad_got = 0, bad_exp = 0;
        bool has_bad = false;
        for (uint32_t y = 0; y < ST_H; y++) {
            float fy = ((float)y + 0.5f) / (float)ST_H;
            for (uint32_t x = 0; x < ST_W; x++) {
                float fx = ((float)x + 0.5f) / (float)ST_W;
                /* Barycentric across the 2 triangles (0,1,2) and (1,3,2):
                 * R = fx, G = fy, B = (fx + fy <= 1) ? (1 - fx - fy) : (fx + fy - 1) */
                float fb = (fx + fy <= 1.0f) ? (1.0f - fx - fy) : (fx + fy - 1.0f);
                uint32_t er = (uint32_t)(fx * 255.0f + 0.5f);
                uint32_t eg = (uint32_t)(fy * 255.0f + 0.5f);
                uint32_t eb = (uint32_t)(fb * 255.0f + 0.5f);
                uint32_t exp = 0xff000000u | (eb << 16) | (eg << 8) | er;
                uint32_t got = pixels[y * ST_W + x];
                if (st_rgba_close(got, exp, 4)) {
                    vb_ok++;
                } else if (!has_bad) {
                    has_bad = true; bad_xy = (x << 16) | y; bad_got = got; bad_exp = exp;
                }
            }
        }
        dprintf(3, "gfx_vb_ok %u\n", vb_ok);
        if (has_bad) {
            all_ok = false;
            dprintf(3, "gfx_vb_xy %u\ngfx_vb_got %u\ngfx_vb_exp %u\n",
                    bad_xy, bad_got, bad_exp);
        }
        vkDestroyPipeline(dev, pipe_vb, NULL);
        vkDestroyBuffer(dev, vb, NULL); vkFreeMemory(dev, vb_mem, NULL);
        vkDestroyBuffer(dev, ib, NULL); vkFreeMemory(dev, ib_mem, NULL);
    }

    /* Tests 4 & 5: Linear vs Optimal (U-interleaved) 32x32 texture sampling */
    {
        VkDescriptorSetLayoutBinding dlb = {
            .binding = 0, .descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
            .descriptorCount = 1, .stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT};
        VkDescriptorSetLayoutCreateInfo dlci = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
            .bindingCount = 1, .pBindings = &dlb};
        VkDescriptorSetLayout dsl;
        GFX_CHECK(30, vkCreateDescriptorSetLayout(dev, &dlci, NULL, &dsl));
        VkPipelineLayoutCreateInfo tplci = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
            .setLayoutCount = 1, .pSetLayouts = &dsl};
        VkPipelineLayout tex_layout;
        GFX_CHECK(31, vkCreatePipelineLayout(dev, &tplci, NULL, &tex_layout));
        VkPipeline pipe_tex;
        if (!st_create_pipe(dev, rp_clear, tex_layout,
                            st_tex_vert_spv, sizeof(st_tex_vert_spv),
                            st_tex_frag_spv, sizeof(st_tex_frag_spv),
                            NULL, false, &pipe_tex))
            return false;

        VkSamplerCreateInfo sci = {
            .sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO,
            .magFilter = VK_FILTER_NEAREST, .minFilter = VK_FILTER_NEAREST,
            .addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
            .addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
            .addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE};
        VkSampler sampler;
        GFX_CHECK(32, vkCreateSampler(dev, &sci, NULL, &sampler));

        VkDescriptorPoolSize dps = {VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 2};
        VkDescriptorPoolCreateInfo dpci = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
            .maxSets = 2, .poolSizeCount = 1, .pPoolSizes = &dps};
        VkDescriptorPool dpool;
        GFX_CHECK(33, vkCreateDescriptorPool(dev, &dpci, NULL, &dpool));
        VkDescriptorSetLayout dsls[2] = {dsl, dsl};
        VkDescriptorSet dsets[2];
        VkDescriptorSetAllocateInfo dsai = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
            .descriptorPool = dpool, .descriptorSetCount = 2, .pSetLayouts = dsls};
        GFX_CHECK(34, vkAllocateDescriptorSets(dev, &dsai, dsets));

        /* Test 4: Linear texture */
        VkImage lin_img; VkDeviceMemory lin_mem; VkImageView lin_view;
        if (!st_create_img(dev, props, ST_TEX_W, ST_TEX_H, VK_FORMAT_R8G8B8A8_UNORM,
                           VK_IMAGE_TILING_LINEAR, VK_IMAGE_USAGE_SAMPLED_BIT, true,
                           VK_IMAGE_ASPECT_COLOR_BIT, &lin_img, &lin_mem, &lin_view))
            return false;
        VkImageSubresource subr = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0};
        VkSubresourceLayout srl;
        vkGetImageSubresourceLayout(dev, lin_img, &subr, &srl);
        void *lp = NULL;
        GFX_CHECK(35, vkMapMemory(dev, lin_mem, 0, VK_WHOLE_SIZE, 0, &lp));
        for (uint32_t y = 0; y < ST_TEX_H; y++) {
            uint32_t *row = (uint32_t *)((uint8_t *)lp + srl.offset + y * srl.rowPitch);
            for (uint32_t x = 0; x < ST_TEX_W; x++)
                row[x] = st_tex_pixel(x, y);
        }
        VkMappedMemoryRange lrange = {.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
                                      .memory = lin_mem, .size = VK_WHOLE_SIZE};
        GFX_CHECK(36, vkFlushMappedMemoryRanges(dev, 1, &lrange));
        vkUnmapMemory(dev, lin_mem);

        VkDescriptorImageInfo dii_lin = {sampler, lin_view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
        VkWriteDescriptorSet wds_lin = {
            .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = dsets[0],
            .descriptorCount = 1, .descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
            .pImageInfo = &dii_lin};
        vkUpdateDescriptorSets(dev, 1, &wds_lin, 0, NULL);

        VkCommandBufferBeginInfo bi = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        GFX_CHECK(37, vkResetCommandBuffer(cmd, 0));
        GFX_CHECK(38, vkBeginCommandBuffer(cmd, &bi));
        VkImageMemoryBarrier to_ro = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            .srcAccessMask = VK_ACCESS_HOST_WRITE_BIT,
            .dstAccessMask = VK_ACCESS_SHADER_READ_BIT,
            .oldLayout = VK_IMAGE_LAYOUT_PREINITIALIZED,
            .newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            .image = lin_img, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}};
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_HOST_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                             0, 0, NULL, 0, NULL, 1, &to_ro);
        VkClearValue cv = {.color = {.float32 = {0, 0, 0, 1}}};
        VkRenderPassBeginInfo rpbi = {
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
            .renderPass = rp_clear, .framebuffer = fb_clear,
            .renderArea = {{0, 0}, {ST_W, ST_H}}, .clearValueCount = 1, .pClearValues = &cv};
        vkCmdBeginRenderPass(cmd, &rpbi, VK_SUBPASS_CONTENTS_INLINE);
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe_tex);
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, tex_layout, 0, 1, &dsets[0], 0, NULL);
        vkCmdDraw(cmd, 6, 1, 0, 0);
        vkCmdEndRenderPass(cmd);
        if (!st_submit_readback(dev, queue, cmd, rt_img, rb_buf, rb_mem, pixels))
            return false;

        unsigned lin_ok = 0;
        uint32_t bad_xy = 0, bad_got = 0, bad_exp = 0;
        bool has_bad = false;
        for (uint32_t y = 0; y < ST_H; y++) {
            for (uint32_t x = 0; x < ST_W; x++) {
                uint32_t exp = st_tex_pixel(x / 2, y / 2);
                uint32_t got = pixels[y * ST_W + x];
                if (st_rgba_close(got, exp, 1)) lin_ok++;
                else if (!has_bad) { has_bad = true; bad_xy = (x << 16) | y; bad_got = got; bad_exp = exp; }
            }
        }
        dprintf(3, "gfx_tex_lin_ok %u\n", lin_ok);
        if (has_bad) {
            all_ok = false;
            dprintf(3, "gfx_tex_lin_xy %u\ngfx_tex_lin_got %u\ngfx_tex_lin_exp %u\n",
                    bad_xy, bad_got, bad_exp);
        }

        /* Test 5: Optimal (U-interleaved) texture uploaded via vkCmdCopyBufferToImage */
        uint32_t stage_data[ST_TEX_W * ST_TEX_H];
        for (uint32_t y = 0; y < ST_TEX_H; y++)
            for (uint32_t x = 0; x < ST_TEX_W; x++)
                stage_data[y * ST_TEX_W + x] = st_tex_pixel(x, y);
        VkBuffer stg_buf; VkDeviceMemory stg_mem;
        if (!st_create_buf(dev, props, sizeof(stage_data), VK_BUFFER_USAGE_TRANSFER_SRC_BIT, &stg_buf, &stg_mem) ||
            !st_upload_buf(dev, stg_mem, stage_data, sizeof(stage_data)))
            return false;

        VkImage opt_img; VkDeviceMemory opt_mem; VkImageView opt_view;
        if (!st_create_img(dev, props, ST_TEX_W, ST_TEX_H, VK_FORMAT_R8G8B8A8_UNORM,
                           VK_IMAGE_TILING_OPTIMAL,
                           VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                           false, VK_IMAGE_ASPECT_COLOR_BIT, &opt_img, &opt_mem, &opt_view))
            return false;

        VkDescriptorImageInfo dii_opt = {sampler, opt_view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
        VkWriteDescriptorSet wds_opt = {
            .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = dsets[1],
            .descriptorCount = 1, .descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
            .pImageInfo = &dii_opt};
        vkUpdateDescriptorSets(dev, 1, &wds_opt, 0, NULL);

        GFX_CHECK(39, vkResetCommandBuffer(cmd, 0));
        GFX_CHECK(40, vkBeginCommandBuffer(cmd, &bi));
        VkImageMemoryBarrier to_dst = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
            .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
            .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            .image = opt_img, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}};
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                             0, 0, NULL, 0, NULL, 1, &to_dst);
        VkBufferImageCopy up = {
            .imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
            .imageExtent = {ST_TEX_W, ST_TEX_H, 1}};
        vkCmdCopyBufferToImage(cmd, stg_buf, opt_img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &up);
        VkImageMemoryBarrier opt_ro = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
            .dstAccessMask = VK_ACCESS_SHADER_READ_BIT,
            .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            .newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            .image = opt_img, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}};
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                             0, 0, NULL, 0, NULL, 1, &opt_ro);
        vkCmdBeginRenderPass(cmd, &rpbi, VK_SUBPASS_CONTENTS_INLINE);
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe_tex);
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, tex_layout, 0, 1, &dsets[1], 0, NULL);
        vkCmdDraw(cmd, 6, 1, 0, 0);
        vkCmdEndRenderPass(cmd);
        if (!st_submit_readback(dev, queue, cmd, rt_img, rb_buf, rb_mem, pixels))
            return false;

        unsigned opt_ok = 0;
        bad_xy = 0; bad_got = 0; bad_exp = 0; has_bad = false;
        for (uint32_t y = 0; y < ST_H; y++) {
            for (uint32_t x = 0; x < ST_W; x++) {
                uint32_t exp = st_tex_pixel(x / 2, y / 2);
                uint32_t got = pixels[y * ST_W + x];
                if (st_rgba_close(got, exp, 1)) opt_ok++;
                else if (!has_bad) { has_bad = true; bad_xy = (x << 16) | y; bad_got = got; bad_exp = exp; }
            }
        }
        dprintf(3, "gfx_tex_opt_ok %u\n", opt_ok);
        if (has_bad) {
            all_ok = false;
            dprintf(3, "gfx_tex_opt_xy %u\ngfx_tex_opt_got %u\ngfx_tex_opt_exp %u\n",
                    bad_xy, bad_got, bad_exp);
        }

        vkDestroyImageView(dev, opt_view, NULL); vkDestroyImage(dev, opt_img, NULL); vkFreeMemory(dev, opt_mem, NULL);
        vkDestroyBuffer(dev, stg_buf, NULL); vkFreeMemory(dev, stg_mem, NULL);
        vkDestroyImageView(dev, lin_view, NULL); vkDestroyImage(dev, lin_img, NULL); vkFreeMemory(dev, lin_mem, NULL);
        vkDestroyDescriptorPool(dev, dpool, NULL);
        vkDestroySampler(dev, sampler, NULL);
        vkDestroyPipeline(dev, pipe_tex, NULL);
        vkDestroyPipelineLayout(dev, tex_layout, NULL);
        vkDestroyDescriptorSetLayout(dev, dsl, NULL);
    }

    /* Test 6: Multi-pass LOAD_OP_LOAD color preload */
    {
        VkPipeline pipe_load;
        if (!st_create_pipe(dev, rp_load, empty_layout,
                            st_flat_vert_spv, sizeof(st_flat_vert_spv),
                            st_flat_frag_spv, sizeof(st_flat_frag_spv),
                            NULL, false, &pipe_load))
            return false;
        VkCommandBufferBeginInfo bi = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        GFX_CHECK(41, vkResetCommandBuffer(cmd, 0));
        GFX_CHECK(42, vkBeginCommandBuffer(cmd, &bi));
        /* Pass 1: clear to green */
        VkClearValue cv = {.color = {.float32 = {32.0f/255.0f, 192.0f/255.0f, 48.0f/255.0f, 1.0f}}};
        VkRenderPassBeginInfo rp1 = {
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
            .renderPass = rp_clear, .framebuffer = fb_clear,
            .renderArea = {{0, 0}, {ST_W, ST_H}}, .clearValueCount = 1, .pClearValues = &cv};
        vkCmdBeginRenderPass(cmd, &rp1, VK_SUBPASS_CONTENTS_INLINE);
        vkCmdEndRenderPass(cmd);
        VkImageMemoryBarrier between = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            .srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
            .dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
            .oldLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
            .newLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
            .image = rt_img, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}};
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                             VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                             0, 0, NULL, 0, NULL, 1, &between);
        /* Pass 2: LOAD_OP_LOAD + draw center red quad */
        VkRenderPassBeginInfo rp2 = {
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
            .renderPass = rp_load, .framebuffer = fb_load,
            .renderArea = {{0, 0}, {ST_W, ST_H}}};
        vkCmdBeginRenderPass(cmd, &rp2, VK_SUBPASS_CONTENTS_INLINE);
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe_load);
        vkCmdDraw(cmd, 6, 1, 0, 0);
        vkCmdEndRenderPass(cmd);
        if (!st_submit_readback(dev, queue, cmd, rt_img, rb_buf, rb_mem, pixels))
            return false;

        unsigned bg_ok = 0, fg_ok = 0;
        uint32_t bad_xy = 0, bad_got = 0, bad_exp = 0;
        bool has_bad = false;
        const uint32_t exp_bg = 0xff30c020u, exp_fg = 0xff4030e0u;
        for (uint32_t y = 0; y < ST_H; y++) {
            for (uint32_t x = 0; x < ST_W; x++) {
                bool inside = (x >= 16 && x < 48 && y >= 16 && y < 48);
                uint32_t exp = inside ? exp_fg : exp_bg;
                uint32_t got = pixels[y * ST_W + x];
                if (st_rgba_close(got, exp, 1)) {
                    if (inside) fg_ok++; else bg_ok++;
                } else if (!has_bad) {
                    has_bad = true; bad_xy = (x << 16) | y; bad_got = got; bad_exp = exp;
                }
            }
        }
        dprintf(3, "gfx_load_bg_ok %u\ngfx_load_fg_ok %u\n", bg_ok, fg_ok);
        if (has_bad) {
            all_ok = false;
            dprintf(3, "gfx_load_xy %u\ngfx_load_got %u\ngfx_load_exp %u\n",
                    bad_xy, bad_got, bad_exp);
        }
        vkDestroyPipeline(dev, pipe_load, NULL);
    }

    /* Test 7: UBO + D32_SFLOAT depth test (near draw at z=0.5 must beat far draw at z=0.8) */
    {
        struct { float r, g, b, a, z, pad[3]; } u_near = {64.0f/255.0f, 128.0f/255.0f, 192.0f/255.0f, 1.0f, 0.5f, {0}};
        struct { float r, g, b, a, z, pad[3]; } u_far  = {240.0f/255.0f, 16.0f/255.0f, 240.0f/255.0f, 1.0f, 0.8f, {0}};
        VkBuffer ub0, ub1; VkDeviceMemory um0, um1;
        if (!st_create_buf(dev, props, sizeof(u_near), VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, &ub0, &um0) ||
            !st_create_buf(dev, props, sizeof(u_far),  VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, &ub1, &um1) ||
            !st_upload_buf(dev, um0, &u_near, sizeof(u_near)) ||
            !st_upload_buf(dev, um1, &u_far,  sizeof(u_far)))
            return false;

        VkDescriptorSetLayoutBinding dlb = {
            .binding = 0, .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
            .descriptorCount = 1,
            .stageFlags = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT};
        VkDescriptorSetLayoutCreateInfo dlci = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
            .bindingCount = 1, .pBindings = &dlb};
        VkDescriptorSetLayout dsl;
        GFX_CHECK(43, vkCreateDescriptorSetLayout(dev, &dlci, NULL, &dsl));
        VkPipelineLayoutCreateInfo uplci = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
            .setLayoutCount = 1, .pSetLayouts = &dsl};
        VkPipelineLayout ubo_layout;
        GFX_CHECK(44, vkCreatePipelineLayout(dev, &uplci, NULL, &ubo_layout));
        VkPipeline pipe_ubo;
        if (!st_create_pipe(dev, rp_depth, ubo_layout,
                            st_ubo_vert_spv, sizeof(st_ubo_vert_spv),
                            st_ubo_frag_spv, sizeof(st_ubo_frag_spv),
                            NULL, true, &pipe_ubo))
            return false;

        VkDescriptorPoolSize dps = {VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 2};
        VkDescriptorPoolCreateInfo dpci = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
            .maxSets = 2, .poolSizeCount = 1, .pPoolSizes = &dps};
        VkDescriptorPool dpool;
        GFX_CHECK(45, vkCreateDescriptorPool(dev, &dpci, NULL, &dpool));
        VkDescriptorSetLayout dsls[2] = {dsl, dsl};
        VkDescriptorSet dsets[2];
        VkDescriptorSetAllocateInfo dsai = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
            .descriptorPool = dpool, .descriptorSetCount = 2, .pSetLayouts = dsls};
        GFX_CHECK(46, vkAllocateDescriptorSets(dev, &dsai, dsets));

        VkDescriptorBufferInfo dbis[2] = {{ub0, 0, sizeof(u_near)}, {ub1, 0, sizeof(u_far)}};
        VkWriteDescriptorSet wds[2] = {
            {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = dsets[0],
             .descriptorCount = 1, .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, .pBufferInfo = &dbis[0]},
            {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = dsets[1],
             .descriptorCount = 1, .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, .pBufferInfo = &dbis[1]},
        };
        vkUpdateDescriptorSets(dev, 2, wds, 0, NULL);

        VkCommandBufferBeginInfo bi = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        GFX_CHECK(47, vkResetCommandBuffer(cmd, 0));
        GFX_CHECK(48, vkBeginCommandBuffer(cmd, &bi));
        VkClearValue cvs[2] = {
            {.color = {.float32 = {0, 0, 0, 1}}},
            {.depthStencil = {1.0f, 0}},
        };
        VkRenderPassBeginInfo rpbi = {
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
            .renderPass = rp_depth, .framebuffer = fb_depth,
            .renderArea = {{0, 0}, {ST_W, ST_H}}, .clearValueCount = 2, .pClearValues = cvs};
        vkCmdBeginRenderPass(cmd, &rpbi, VK_SUBPASS_CONTENTS_INLINE);
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe_ubo);
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, ubo_layout, 0, 1, &dsets[0], 0, NULL);
        vkCmdDraw(cmd, 6, 1, 0, 0);
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, ubo_layout, 0, 1, &dsets[1], 0, NULL);
        vkCmdDraw(cmd, 6, 1, 0, 0);
        vkCmdEndRenderPass(cmd);
        if (!st_submit_readback(dev, queue, cmd, rt_img, rb_buf, rb_mem, pixels))
            return false;

        unsigned ubo_ok = 0;
        uint32_t bad_xy = 0, bad_got = 0, bad_exp = 0;
        bool has_bad = false;
        const uint32_t exp = 0xffc08040u;
        for (uint32_t y = 0; y < ST_H; y++) {
            for (uint32_t x = 0; x < ST_W; x++) {
                uint32_t got = pixels[y * ST_W + x];
                if (st_rgba_close(got, exp, 1)) ubo_ok++;
                else if (!has_bad) { has_bad = true; bad_xy = (x << 16) | y; bad_got = got; bad_exp = exp; }
            }
        }
        dprintf(3, "gfx_ubo_depth_ok %u\n", ubo_ok);
        if (has_bad) {
            all_ok = false;
            dprintf(3, "gfx_ubo_xy %u\ngfx_ubo_got %u\ngfx_ubo_exp %u\n",
                    bad_xy, bad_got, bad_exp);
        }

        vkDestroyDescriptorPool(dev, dpool, NULL);
        vkDestroyPipeline(dev, pipe_ubo, NULL);
        vkDestroyPipelineLayout(dev, ubo_layout, NULL);
        vkDestroyDescriptorSetLayout(dev, dsl, NULL);
        vkDestroyBuffer(dev, ub0, NULL); vkFreeMemory(dev, um0, NULL);
        vkDestroyBuffer(dev, ub1, NULL); vkFreeMemory(dev, um1, NULL);
    }

    vkDestroyPipeline(dev, pipe_flat, NULL);
    vkDestroyPipelineLayout(dev, empty_layout, NULL);
    vkDestroyFramebuffer(dev, fb_depth, NULL);
    vkDestroyFramebuffer(dev, fb_load, NULL);
    vkDestroyFramebuffer(dev, fb_clear, NULL);
    vkDestroyRenderPass(dev, rp_depth, NULL);
    vkDestroyRenderPass(dev, rp_load, NULL);
    vkDestroyRenderPass(dev, rp_clear, NULL);
    vkDestroyBuffer(dev, rb_buf, NULL); vkFreeMemory(dev, rb_mem, NULL);
    vkDestroyImageView(dev, depth_view, NULL); vkDestroyImage(dev, depth_img, NULL); vkFreeMemory(dev, depth_mem, NULL);
    vkDestroyImageView(dev, rt_view, NULL); vkDestroyImage(dev, rt_img, NULL); vkFreeMemory(dev, rt_mem, NULL);
    vkDestroyCommandPool(dev, pool, NULL);
    return all_ok;
}

static void selftest(VkPhysicalDevice gpu, VkDevice dev) {
    VkPhysicalDeviceMemoryProperties props;
    vkGetPhysicalDeviceMemoryProperties(gpu, &props);
    dprintf(3, "memory_types %u\n", props.memoryTypeCount);
    VkBufferCreateInfo bi = {.sType=VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size=256, .usage=VK_BUFFER_USAGE_STORAGE_BUFFER_BIT};
    VkBuffer buffer;
    CHECK(vkCreateBuffer(dev, &bi, NULL, &buffer));
    VkMemoryRequirements req;
    vkGetBufferMemoryRequirements(dev, buffer, &req);
    uint32_t type = UINT32_MAX;
    for (uint32_t i=0; i<props.memoryTypeCount; ++i) {
        VkMemoryPropertyFlags flags = props.memoryTypes[i].propertyFlags;
        if (!(req.memoryTypeBits & (1u << i)) || !(flags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT))
            continue;
        type = i;
        if (flags & VK_MEMORY_PROPERTY_HOST_CACHED_BIT) break;
    }
    if (type == UINT32_MAX || req.size > 16384) _exit(21);
    dprintf(3, "memory_flags %u\n", props.memoryTypes[type].propertyFlags);
    VkMemoryAllocateInfo ai = {.sType=VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize=16384, .memoryTypeIndex=type};
    VkDeviceMemory blocks[80];
    for (unsigned i=0; i<80; i++) {
        VkResult rc = vkAllocateMemory(dev, &ai, NULL, &blocks[i]);
        if (rc != VK_SUCCESS) {
            dprintf(3, "buffers %u\nvk_result %d\n", i, (int)rc);
            _exit(22);
        }
    }
    dprintf(3, "buffers 80\n");
    for (unsigned i=1; i<80; i++) vkFreeMemory(dev, blocks[i], NULL);
    CHECK(vkBindBufferMemory(dev, buffer, blocks[0], 0));
    void *mapped;
    CHECK(vkMapMemory(dev, blocks[0], 0, VK_WHOLE_SIZE, 0, &mapped));
    memset(mapped, 0, 256);
    VkMappedMemoryRange range = {.sType=VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
        .memory=blocks[0], .size=VK_WHOLE_SIZE};
    CHECK(vkFlushMappedMemoryRanges(dev, 1, &range));
    dprintf(3, "mapped 1\n");

    VkDescriptorSetLayoutBinding binding = {.descriptorType=VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
        .descriptorCount=1, .stageFlags=VK_SHADER_STAGE_COMPUTE_BIT};
    VkDescriptorSetLayoutCreateInfo li = {.sType=VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
        .bindingCount=1, .pBindings=&binding};
    VkDescriptorSetLayout layout;
    CHECK(vkCreateDescriptorSetLayout(dev, &li, NULL, &layout));
    VkDescriptorPoolSize size = {VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1};
    VkDescriptorPoolCreateInfo pi = {.sType=VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
        .maxSets=1, .poolSizeCount=1, .pPoolSizes=&size};
    VkDescriptorPool pool;
    CHECK(vkCreateDescriptorPool(dev, &pi, NULL, &pool));
    VkDescriptorSetAllocateInfo si = {.sType=VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
        .descriptorPool=pool, .descriptorSetCount=1, .pSetLayouts=&layout};
    VkDescriptorSet set;
    CHECK(vkAllocateDescriptorSets(dev, &si, &set));
    VkDescriptorBufferInfo data = {buffer, 0, 256};
    VkWriteDescriptorSet write = {.sType=VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet=set,
        .descriptorCount=1, .descriptorType=VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo=&data};
    vkUpdateDescriptorSets(dev, 1, &write, 0, NULL);
    VkPipelineLayoutCreateInfo pl = {.sType=VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
        .setLayoutCount=1, .pSetLayouts=&layout};
    VkPipelineLayout pipeline_layout;
    CHECK(vkCreatePipelineLayout(dev, &pl, NULL, &pipeline_layout));
    VkShaderModuleCreateInfo sm = {.sType=VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize=sizeof(pattern_spv), .pCode=pattern_spv};
    VkShaderModule shader;
    CHECK(vkCreateShaderModule(dev, &sm, NULL, &shader));
    VkComputePipelineCreateInfo ci = {.sType=VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,
        .layout=pipeline_layout, .stage={.sType=VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
        .stage=VK_SHADER_STAGE_COMPUTE_BIT, .module=shader, .pName="main"}};
    VkPipeline pipeline;
    CHECK(vkCreateComputePipelines(dev, VK_NULL_HANDLE, 1, &ci, NULL, &pipeline));
    dprintf(3, "compiled 1\n");
    VkCommandPoolCreateInfo cp = {.sType=VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    VkCommandPool cmds;
    CHECK(vkCreateCommandPool(dev, &cp, NULL, &cmds));
    VkCommandBufferAllocateInfo ca = {.sType=VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool=cmds, .commandBufferCount=1};
    VkCommandBuffer cmd;
    CHECK(vkAllocateCommandBuffers(dev, &ca, &cmd));
    VkCommandBufferBeginInfo begin = {.sType=VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    CHECK(vkBeginCommandBuffer(cmd, &begin));
    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
    vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline_layout, 0, 1, &set, 0, NULL);
    vkCmdDispatch(cmd, 1, 1, 1);
    VkMemoryBarrier barrier = {.sType=VK_STRUCTURE_TYPE_MEMORY_BARRIER,
        .srcAccessMask=VK_ACCESS_SHADER_WRITE_BIT, .dstAccessMask=VK_ACCESS_HOST_READ_BIT};
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                         0, 1, &barrier, 0, NULL, 0, NULL);
    CHECK(vkEndCommandBuffer(cmd));
    VkQueue queue;
    vkGetDeviceQueue(dev, 0, 0, &queue);
    VkFenceCreateInfo fi = {.sType=VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    VkFence fence;
    CHECK(vkCreateFence(dev, &fi, NULL, &fence));
    VkSubmitInfo submit = {.sType=VK_STRUCTURE_TYPE_SUBMIT_INFO,
        .commandBufferCount=1, .pCommandBuffers=&cmd};
    CHECK(vkQueueSubmit(queue, 1, &submit, fence));
    dprintf(3, "submitted 1\n");
    CHECK(vkWaitForFences(dev, 1, &fence, VK_TRUE, 2000000000ULL));
    dprintf(3, "completed 1\n");
    CHECK(vkInvalidateMappedMemoryRanges(dev, 1, &range));
    unsigned matches = 0;
    for (unsigned i=0; i<64; i++)
        matches += ((uint32_t *)mapped)[i] == (0xff000000u | (i * 0x010101u));
    dprintf(3, "matching_pixels %u\n", matches);
    vkDestroyFence(dev, fence, NULL);
    vkDestroyCommandPool(dev, cmds, NULL);
    vkDestroyPipeline(dev, pipeline, NULL);
    vkDestroyShaderModule(dev, shader, NULL);
    vkDestroyPipelineLayout(dev, pipeline_layout, NULL);
    vkDestroyDescriptorPool(dev, pool, NULL);
    vkDestroyDescriptorSetLayout(dev, layout, NULL);
    vkUnmapMemory(dev, blocks[0]);
    vkDestroyBuffer(dev, buffer, NULL);
    vkFreeMemory(dev, blocks[0], NULL);

    bool gfx_ok = selftest_graphics(dev, queue, &props);
    if (matches != 64) _exit(23);
    if (!gfx_ok) _exit(24);
}
#undef GFX_CHECK
#undef CHECK
