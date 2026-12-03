#version 330

#moj_import <minecraft:globals.glsl>

in vec2 texCoord0;
in vec4 vertexColor;

out vec4 fragColor;

const float VIGNETTE_SPREAD = 0.2;
const float VIGNETTE_INTENSITY = 0.8;
const float WAVE_PERIOD = 5.0;
const float WAVE_STRENGTH = 0.28;
const float WAVE_WIDTH = 0.16;
const float HALO_STRENGTH = 0.28;
const float TAU = 6.2831853;

float wave(float d, float phase, float reach) {
    float r = phase * reach;
    float k = d < r ? 2.2 : 1.0;
    float x = (d - r) / (WAVE_WIDTH * k);
    float env = sin(3.14159265 * phase);
    return exp(-x * x) * env * env;
}

vec3 rgbToHsv(vec3 rgb) {
    float value = max(max(rgb.r, rgb.g), rgb.b);
    float delta = value - min(min(rgb.r, rgb.g), rgb.b);
    if (delta < 0.00001) return vec3(0.0, 0.0, value);

    float hue;
    if (value == rgb.r) hue = (rgb.g - rgb.b) / delta;
    else if (value == rgb.g) hue = 2.0 + (rgb.b - rgb.r) / delta;
    else hue = 4.0 + (rgb.r - rgb.g) / delta;
    return vec3(fract(hue / 6.0), delta / value, value);
}

vec3 hsvToRgb(vec3 hsv) {
    vec3 channels = abs(fract(hsv.x + vec3(0.0, 2.0 / 3.0, 1.0 / 3.0)) * 6.0 - 3.0);
    return hsv.z * mix(vec3(1.0), clamp(channels - 1.0, 0.0, 1.0), hsv.y);
}

void main() {
    vec2 fragCoord = gl_FragCoord.xy;
    vec2 uv = clamp(fragCoord / ScreenSize, 0.0, 1.0);
    float aspect = ScreenSize.x / ScreenSize.y;
    float iTime = texCoord0.x;
    float visibility = texCoord0.y;
    float motion = vertexColor.a;

    vec2 vigUV = uv * (1.0 - uv.yx);
    float vig = clamp(pow(vigUV.x * vigUV.y * 15.0, VIGNETTE_SPREAD), 0.0, 1.0);
    float border = smoothstep(0.05, 0.95, 1.0 - vig);

    vec2 p = uv - 0.5;
    vec2 q = sqrt(p * p + 0.0009);
    float d = length((vec2(0.5) - q) * vec2(aspect, 1.0));
    float reach = 0.5 * max(aspect, 1.0) * 0.95;
    float phase0 = fract(iTime / WAVE_PERIOD);
    float phase1 = fract(phase0 + 0.5);
    float w = (wave(d, phase0, reach) + wave(d, phase1, reach)) * pow(border, 1.5) * motion;
    float pulse = (0.5 + 0.5 * sin(TAU * phase0)) * motion;
    float halo = smoothstep(0.025, 0.65, border) * (1.0 - 0.25 * border);
    float haloPulse = halo * pulse;

    vec3 softBlue = vec3(0.08, 0.58, 0.96);
    vec3 edgeGlow = vec3(0.40, 0.86, 1.00);
    vec3 waveTint = vec3(0.70, 0.95, 1.00);
    vec3 color = mix(softBlue, edgeGlow, pow(border, 2.0));
    color = mix(color, waveTint, clamp(0.35 * w + 0.55 * haloPulse, 0.0, 1.0));

    vec3 palette = rgbToHsv(color);
    vec3 marker = rgbToHsv(vertexColor.rgb);
    vec3 reference = rgbToHsv(softBlue);
    palette.x += marker.x - reference.x;
    palette.y = clamp(palette.y * (marker.y / reference.y), 0.0, 1.0);
    color = hsvToRgb(palette);

    float glow = border + w * WAVE_STRENGTH + haloPulse * HALO_STRENGTH;
    float grain = (fract(sin(dot(fragCoord, vec2(12.9898, 78.233))) * 43758.5453) - 0.5) * 0.008;
    float alpha = clamp(glow * VIGNETTE_INTENSITY + grain, 0.0, 1.0) * visibility;
    fragColor = vec4(color * alpha, alpha);
}
