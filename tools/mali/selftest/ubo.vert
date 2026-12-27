#version 450
layout(set = 0, binding = 0) uniform UBO {
    vec4 col;
    float z;
} u;
const vec2 pos[6] = vec2[6](
    vec2(-1.0, -1.0), vec2(1.0, -1.0), vec2(-1.0, 1.0),
    vec2(1.0, -1.0), vec2(1.0, 1.0), vec2(-1.0, 1.0)
);
void main() {
    gl_Position = vec4(pos[gl_VertexIndex], u.z, 1.0);
}
