#version 450
layout(set = 0, binding = 0) uniform UBO {
    vec4 col;
    float z;
} u;
layout(location = 0) out vec4 out_col;
void main() {
    out_col = u.col;
}
