// SPDX-License-Identifier: GPL-3.0-or-later
//! The GL state the engine touches, kept and put back: for a caller that draws
//! with the same context (the phone's own compositor) and must find it as it
//! left it. OpenGL ES 3.1 and up.
//!
//! Kept: the program, the vertex array, both framebuffers, the viewport, the
//! active texture, the 2D and 2D-array textures and the samplers of units 0 to 8,
//! the storage buffer binding, and blending, scissor, depth, stencil, culling, dithering,
//! discarding and the colour mask (off while the engine works). Left empty
//! afterwards: image units 0 to 3 and storage blocks 0 to 2. Never touched: buffers
//! for vertices, pixels and uniforms, external textures, the clear colour.

use glow::HasContext;

const UNITS: u32 = 9;
const OFF: [u32; 9] = [
    glow::BLEND,
    glow::SCISSOR_TEST,
    glow::DEPTH_TEST,
    glow::STENCIL_TEST,
    glow::CULL_FACE,
    glow::DITHER,
    glow::RASTERIZER_DISCARD,
    glow::SAMPLE_ALPHA_TO_COVERAGE,
    glow::SAMPLE_COVERAGE,
];

pub struct Keep {
    program: Option<glow::Program>,
    array: Option<glow::VertexArray>,
    draw: Option<glow::Framebuffer>,
    read: Option<glow::Framebuffer>,
    storage: Option<glow::Buffer>,
    viewport: [i32; 4],
    active: i32,
    units: [(Option<glow::Texture>, Option<glow::Texture>, Option<glow::Sampler>); UNITS as usize],
    on: [bool; OFF.len()],
    mask: [bool; 4],
}

fn name(v: i32) -> Option<std::num::NonZeroU32> {
    std::num::NonZeroU32::new(v as u32)
}

impl Keep {
    /// Remember it, and set what the engine wants.
    pub unsafe fn take(gl: &glow::Context) -> Self {
        unsafe {
            let i = |p| gl.get_parameter_i32(p);
            let mut viewport = [0; 4];
            gl.get_parameter_i32_slice(glow::VIEWPORT, &mut viewport);
            let active = i(glow::ACTIVE_TEXTURE);
            let units = std::array::from_fn(|u| {
                gl.active_texture(glow::TEXTURE0 + u as u32);
                (
                    name(i(glow::TEXTURE_BINDING_2D)).map(glow::NativeTexture),
                    name(i(glow::TEXTURE_BINDING_2D_ARRAY)).map(glow::NativeTexture),
                    name(i(glow::SAMPLER_BINDING)).map(glow::NativeSampler),
                )
            });
            let mask = gl.get_parameter_bool_array::<4>(glow::COLOR_WRITEMASK);
            let k = Self {
                program: name(i(glow::CURRENT_PROGRAM)).map(glow::NativeProgram),
                array: name(i(glow::VERTEX_ARRAY_BINDING)).map(glow::NativeVertexArray),
                draw: name(i(glow::DRAW_FRAMEBUFFER_BINDING)).map(glow::NativeFramebuffer),
                read: name(i(glow::READ_FRAMEBUFFER_BINDING)).map(glow::NativeFramebuffer),
                storage: name(i(glow::SHADER_STORAGE_BUFFER_BINDING)).map(glow::NativeBuffer),
                viewport,
                active,
                units,
                on: OFF.map(|c| gl.is_enabled(c)),
                mask,
            };
            for c in OFF {
                gl.disable(c);
            }
            gl.color_mask(true, true, true, true);
            k
        }
    }

    pub unsafe fn put_back(self, gl: &glow::Context) {
        unsafe {
            for u in 0..4 {
                gl.bind_image_texture(u, None, 0, false, 0, glow::READ_ONLY, glow::RGBA8);
            }
            for b in 0..3 {
                gl.bind_buffer_base(glow::SHADER_STORAGE_BUFFER, b, None);
            }
            gl.bind_buffer(glow::SHADER_STORAGE_BUFFER, self.storage);
            for (u, (t, a, s)) in self.units.into_iter().enumerate() {
                gl.active_texture(glow::TEXTURE0 + u as u32);
                gl.bind_texture(glow::TEXTURE_2D, t);
                gl.bind_texture(glow::TEXTURE_2D_ARRAY, a);
                gl.bind_sampler(u as u32, s);
            }
            gl.active_texture(self.active as u32);
            for (c, on) in OFF.into_iter().zip(self.on) {
                if on { gl.enable(c) } else { gl.disable(c) }
            }
            let [r, g, b, a] = self.mask;
            gl.color_mask(r, g, b, a);
            gl.viewport(self.viewport[0], self.viewport[1], self.viewport[2], self.viewport[3]);
            gl.bind_framebuffer(glow::DRAW_FRAMEBUFFER, self.draw);
            gl.bind_framebuffer(glow::READ_FRAMEBUFFER, self.read);
            gl.bind_vertex_array(self.array);
            gl.use_program(self.program);
        }
    }
}
