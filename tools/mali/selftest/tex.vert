#version 450
const vec2 pos[6] = vec2[6](
    vec2(-1.0, -1.0), vec2(1.0, -1.0), vec2(-1.0, 1.0),
    vec2(1.0, -1.0), vec2(1.0, 1.0), vec2(-1.0, 1.0)
);
const vec2 uv[6] = vec2[6](
    vec2(0.0, 0.0), vec2(1.0, 0.0), vec2(0.0, 1.0),
    vec2(1.0, 0.0), vec2(1.0, 1.0), vec2(0.0, 1.0)
);
layout(location = 0) out vec2 v_uv;
void main() {
    gl_Position = vec4(pos[gl_VertexIndex], 0.0, 1.0);
    v_uv = uv[gl_VertexIndex];
}
