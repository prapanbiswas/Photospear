package app.spherecam.viewer.gl

object ShaderSources {

    const val VERTEX_SHADER = """#version 300 es
out vec2 vNdc;

void main() {
    vec2 pos = vec2(
        float((gl_VertexID & 1) << 2) - 1.0,
        float((gl_VertexID & 2) << 1) - 1.0
    );
    vNdc = pos;
    gl_Position = vec4(pos, 0.0, 1.0);
}
"""

    const val FRAGMENT_SHADER = """#version 300 es
precision highp float;

in vec2 vNdc;
out vec4 fragColor;

uniform sampler2D uTex;
uniform mat3 uView;
uniform int uProjection;
uniform float uFovYRad;
uniform float uAspect;
uniform vec2 uCropOrigin;
uniform vec2 uCropScale;
uniform vec3 uBackground;
uniform int uHasTexture;

const float PI = 3.14159265358979323846;
const float TWO_PI = 6.28318530717958647692;
const float CENTER_EPS = 1e-6;

void main() {
    if (uHasTexture == 0) {
        fragColor = vec4(uBackground, 1.0);
        return;
    }

    vec2 pn = vec2(vNdc.x * uAspect, vNdc.y);
    float r = length(pn);
    float theta = 0.0;
    vec3 dirCam = vec3(0.0, 0.0, 1.0);

    if (r > CENTER_EPS) {
        if (uProjection == 1) {
            theta = 2.0 * atan(r * tan(0.25 * uFovYRad));
        } else if (uProjection == 2) {
            theta = r * (0.5 * uFovYRad);
        } else {
            theta = atan(r * tan(0.5 * uFovYRad));
        }
        float clampedTheta = min(theta, PI);
        float sinT = sin(clampedTheta);
        dirCam = vec3(sinT * (pn / r), cos(clampedTheta));
    }

    vec3 d = normalize(uView * dirCam);

    float u = atan(d.x, d.z) / TWO_PI + 0.5;
    float v = 0.5 - asin(clamp(d.y, -1.0, 1.0)) / PI;

    vec2 uv = vec2(u, v);
    vec2 uvWrapped = vec2(fract(u + 0.5), v);

    vec2 dx1 = dFdx(uv);
    vec2 dy1 = dFdy(uv);
    vec2 dx2 = dFdx(uvWrapped);
    vec2 dy2 = dFdy(uvWrapped);

    float span1 = abs(dx1.x) + abs(dy1.x);
    float span2 = abs(dx2.x) + abs(dy2.x);
    vec2 dx = (span1 <= span2) ? dx1 : dx2;
    vec2 dy = (span1 <= span2) ? dy1 : dy2;

    if (theta > PI) {
        fragColor = vec4(uBackground, 1.0);
        return;
    }

    vec2 texUv = (uv - uCropOrigin) / uCropScale;
    if (texUv.x < 0.0 || texUv.x > 1.0 || texUv.y < 0.0 || texUv.y > 1.0) {
        fragColor = vec4(uBackground, 1.0);
        return;
    }

    fragColor = textureGrad(uTex, texUv, dx / uCropScale, dy / uCropScale);
}
"""
}
