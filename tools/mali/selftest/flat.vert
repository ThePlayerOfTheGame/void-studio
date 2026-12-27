#version 450
const vec2 pos[6] = vec2[6](
    vec2(-0.5, -0.5), vec2(0.5, -0.5), vec2(-0.5, 0.5),
    vec2(0.5, -0.5), vec2(0.5, 0.5), vec2(-0.5, 0.5)
);
void main() {
    gl_Position = vec4(pos[gl_VertexIndex], 0.0, 1.0);
}
