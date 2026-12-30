package com.aether.core.designsystem.matter

/**
 * AGSL programs of the matter engine (API 33+).
 *
 * Every surface is a real relief: the program derives a surface normal per pixel, reflects the view ray into one
 * shared [STUDIO] and colours that reflection with thin-film interference. Nothing here is a painted highlight, so
 * moving the light moves every reflection in the app together. `MatterRaster` is the software twin of these programs
 * and must be changed with them.
 */
internal object MatterShaders {
    /** Thin-film interference, the folded flow field that varies film thickness, and the lit room being reflected. */
    private const val OPTICS = """
uniform float2 uSize;
uniform float2 uTilt;
uniform float uLightZ;
uniform float uThickness;
uniform float uSeed;
uniform float uTime;
uniform float3 uTouch;

// Colour of light reflected by a film `d` micrometres thick seen at angle cosine `c`.
float3 film(float d, float c) {
    float ct = sqrt(1.0 - (1.0 - c * c) / 1.7689);
    float opd = 2.66 * d * ct;
    float3 phase = opd * float3(9.8175, 11.7443, 13.9626);
    float3 damp = exp(-opd * opd * float3(0.11, 0.15, 0.20));
    float3 c0 = 0.5 - 0.5 * cos(phase) * damp;
    return float3(
        dot(c0, float3(0.80, 0.16, 0.04)),
        dot(c0, float3(0.13, 0.76, 0.11)),
        dot(c0, float3(0.05, 0.13, 0.82)));
}

// Folded sines: a cheap turbulent flow with the long curls of a draining soap film.
float flow(float3 n, float t, float seed) {
    float3 q = n * 1.35 + float3(seed, seed * 1.7, seed * 0.6);
    q += 0.62 * sin(q.yzx * 1.9 + float3(t * 0.31, t * 0.23, -t * 0.27));
    q += 0.34 * sin(q.zxy * 3.3 + float3(-t * 0.37, t * 0.29, t * 0.41));
    q += 0.17 * sin(q.yzx * 6.1 + float3(t * 0.53, -t * 0.47, t * 0.35));
    return 0.5 + 0.5 * sin(q.x * 1.3 + q.y * 2.1 + q.z * 0.9);
}

float pane(float2 p, float2 b, float s) {
    float2 q = abs(p) - b;
    float d = length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0);
    return 1.0 - smoothstep(-s, s, d);
}

float3 keyLight() {
    return normalize(float3(-0.52 + uTilt.x * 0.55, -0.60 + uTilt.y * 0.55, uLightZ));
}

// The room every surface reflects: one tall arched window, one dim strip, a pale floor and a cool ceiling. Only
// bubbles are large and round enough to show the window itself; on a control its hard edges would look like a scratch,
// so there it is a soft light.
float3 studio(float3 d, float panes) {
    float3 L = keyLight();
    float3 T = normalize(float3(L.z, 0.0, -L.x));
    float3 B = cross(L, T);
    float3 c = float3(0.018);
    float k = dot(d, L);
    if (k > 0.02) {
        float2 w = float2(dot(d, T), dot(d, B)) / k;
        float body = pane(w - float2(0.0, 0.10), float2(0.34, 0.42), 0.02);
        float2 a = w - float2(0.0, -0.30);
        float arch = (1.0 - smoothstep(0.32, 0.36, length(a))) * step(a.y, 0.02);
        float bars = smoothstep(0.012, 0.028, abs(w.x)) *
            smoothstep(0.012, 0.028, abs(w.y + 0.28)) *
            smoothstep(0.012, 0.028, abs(w.y - 0.12));
        float far = pane(w - float2(0.0, -0.08), float2(0.22, 0.46), 0.20);
        float sky = mix(1.25, 0.75, clamp(w.y * 0.9 + 0.5, 0.0, 1.0));
        c += float3(1.5, 1.4775, 1.44) * (mix(far, max(body, arch) * bars, panes) * sky);
    }
    float3 L2 = normalize(float3(0.86 + uTilt.x * 0.4, 0.10, 0.10));
    float k2 = dot(d, L2);
    if (k2 > 0.02) {
        float3 T2 = normalize(float3(L2.z, 0.0, -L2.x));
        float3 B2 = cross(L2, T2);
        float2 w2 = float2(dot(d, T2), dot(d, B2)) / k2;
        c += float3(0.44, 0.495, 0.55) * pane(w2, float2(0.10, 0.85), 0.08);
    }
    c += float3(0.1235, 0.1209, 0.1196) * smoothstep(0.0, 1.0, d.y);
    c += float3(0.075, 0.082, 0.095) * smoothstep(0.2, 1.0, -d.y);
    return c;
}
"""

    /** Shading shared by pillows and glyph relief: opaque lacquer, nacre, smoked glass, gel, and hollows. */
    private const val BODY = """
layout(color) uniform half4 uAlbedo;
uniform float uNacre;
uniform float uGloss;
uniform float uGel;
uniform float uHollow;

half4 shade(float3 N, float s, float2 local, float2 px, float mask) {
    float nz = N.z;
    float3 R = 2.0 * nz * N - float3(0.0, 0.0, 1.0);
    float3 L = keyLight();
    float fr = pow(max(1.0 - nz, 0.0), 2.2);
    float ndl = dot(N, L);
    float w = flow(float3(px / 150.0, 0.3), uTime, uSeed);
    float3 f = film(uThickness * (0.62 + 0.5 * w + 0.25 * local.y), nz);
    float3 e = studio(R, 0.0);
    float3 albedo = float3(uAlbedo.rgb);
    float lum = dot(albedo, float3(0.3333));
    float3 body;
    float3 shine;
    if (uHollow > 0.5) {
        body = albedo * (0.38 + 0.80 * smoothstep(-0.75, 1.0, ndl));
        // In the dark a hollow is only seen by the light its far lip catches.
        float lip = (1.0 - nz) * smoothstep(0.1, 0.9, ndl) * 0.34 * (1.0 - lum);
        shine = e * (0.03 + 0.30 * fr) * (0.35 + lum) + float3(lip);
    } else if (uGel > 0.5) {
        float2 lit = normalize(L.xy);
        float back = clamp(0.5 - 0.5 * dot(N.xy, lit), 0.0, 1.0);
        float glow = clamp(pow(back, 1.4) * 0.95 + 0.12 * local.y, 0.0, 1.0);
        float3 deep = albedo * float3(0.42, 0.34, 0.36);
        float3 hot = albedo * 1.10 + float3(0.05, 0.02, 0.02);
        body = mix(deep, hot, glow);
        shine = e * (0.06 + 0.62 * fr);
    } else {
        float diffuse = mix(0.62 + 0.62 * smoothstep(-0.7, 1.0, ndl), 0.70 + 0.34 * smoothstep(-0.7, 1.0, ndl), lum);
        float3 pearl = mix(float3(1.0), 0.62 + 0.62 * f, uNacre * (0.10 + 0.62 * fr));
        float seat = mix(1.0, mix(0.80, 1.0, smoothstep(0.0, 0.35, s + 0.25 * ndl)), lum);
        body = albedo * diffuse * pearl * seat;
        shine = (e * (uGloss * (1.0 - 0.55 * lum) * (0.085 + 0.62 * fr)) + f * fr * 0.20 * (1.0 - lum)) * seat;
    }
    // Reflections stay solid on translucent matter, as they do on tinted glass.
    float a = clamp(float(uAlbedo.a) + dot(shine, float3(0.33)), 0.0, 1.0);
    float3 col = clamp(body, 0.0, 1.0) * float(uAlbedo.a) + shine;
    return half4(half3(clamp(col, 0.0, a) * mask), half(a * mask));
}
"""

    /**
     * An inflated, hollowed or gel pillow with one radius per corner. Corners follow a superellipse so reflections
     * turn them without a kink; `uTouch` presses a dent into the surface.
     */
    const val PILLOW: String = OPTICS + BODY + """
uniform float4 uRadii;
uniform float uEdge;
uniform float uPower;
uniform float uDensity;
uniform float2 uOrigin;

half4 main(float2 frag) {
    float2 h = uSize * 0.5;
    float2 p = frag - uOrigin - h;
    float2 sg = float2(p.x < 0.0 ? -1.0 : 1.0, p.y < 0.0 ? -1.0 : 1.0);
    float r = p.x < 0.0 ? (p.y < 0.0 ? uRadii.x : uRadii.w) : (p.y < 0.0 ? uRadii.y : uRadii.z);
    float2 q = abs(p) - h + r;
    float2 g;
    float d;
    if (q.x > 0.0 && q.y > 0.0) {
        float l = pow(pow(q.x, uPower) + pow(q.y, uPower), 1.0 / uPower);
        g = sg * normalize(float2(pow(q.x / l, uPower - 1.0), pow(q.y / l, uPower - 1.0)));
        d = l - r;
    } else if (q.x > q.y) {
        g = float2(sg.x, 0.0);
        d = q.x - r;
    } else {
        g = float2(0.0, sg.y);
        d = q.y - r;
    }
    float mask = 1.0 - smoothstep(-0.75, 0.75, d);
    if (mask <= 0.0) return half4(0.0);
    float s = clamp(-d / uEdge, 0.0, 1.0);
    float sn = min(pow(1.0 - s, 1.55), 0.995);
    float2 nxy = g * sn * (uHollow > 0.5 ? -0.9 : 1.0);
    if (uTouch.z != 0.0) {
        float rho = 34.0 * uDensity;
        float2 v = (uTouch.xy - p) / rho;
        nxy += v * exp(-dot(v, v)) * 1.5 * uTouch.z;
    }
    float len = length(nxy);
    if (len > 0.995) nxy *= 0.995 / len;
    float3 N = float3(nxy, sqrt(max(1.0 - dot(nxy, nxy), 0.0)));
    return shade(N, s, p / max(h, float2(1.0)), p / uDensity, mask);
}
"""

    /** Inflated lettering: `uRelief` carries the balloon normals (rg) and coverage (b) of the glyphs. */
    const val RELIEF: String = OPTICS + BODY + """
uniform shader uRelief;
uniform float uDensity;
uniform float2 uOrigin;
uniform float2 uReliefScale;

half4 main(float2 frag) {
    float2 at = frag - uOrigin;
    float4 m = float4(uRelief.eval(at * uReliefScale));
    if (m.b <= 0.003) return half4(0.0);
    float2 p = at - uSize * 0.5;
    float2 nxy = m.rg * 2.0 - 1.0;
    if (uTouch.z != 0.0) {
        float rho = 30.0 * uDensity;
        float2 v = (uTouch.xy - p) / rho;
        nxy += v * exp(-dot(v, v)) * 1.3 * uTouch.z;
    }
    float len = length(nxy);
    if (len > 0.995) nxy *= 0.995 / len;
    float3 N = float3(nxy, sqrt(max(1.0 - dot(nxy, nxy), 0.0)));
    return shade(N, 1.0 - len, p / max(uSize * 0.5, float2(1.0)), p / uDensity, m.b);
}
"""

    /**
     * A soap bubble. Both walls of the film reflect the room, so the window appears upright at the top and inverted
     * at the bottom, as on a real one. With `uFilled` it becomes the lens over a picture drawn beneath it. `uWobble`
     * deforms the outline, `uPop` tears the film open from a point.
     */
    const val BUBBLE: String = OPTICS + """
uniform float2 uOrigin;
uniform float uFilled;
uniform float uDaylight;
uniform float4 uWobble;
uniform float3 uPop;

half4 main(float2 frag) {
    float2 h = uSize * 0.5;
    float R = min(h.x, h.y);
    float2 q = (frag - uOrigin - h) / R;
    float len = max(length(q), 0.0001);
    float2 u = q / len;
    float c2 = u.x * u.x - u.y * u.y;
    float s2 = 2.0 * u.x * u.y;
    float c3 = u.x * (u.x * u.x - 3.0 * u.y * u.y);
    float s3 = u.y * (3.0 * u.x * u.x - u.y * u.y);
    float shape = 1.0 - abs(uWobble.x) - abs(uWobble.y) - abs(uWobble.z) - abs(uWobble.w) +
        uWobble.x * c2 + uWobble.y * s2 + uWobble.z * c3 + uWobble.w * s3;
    q /= max(shape, 0.2);
    float r2 = dot(q, q);
    float r = sqrt(r2);
    float mask = 1.0 - smoothstep(1.0 - 1.5 / R, 1.0 + 0.5 / R, r);
    if (mask <= 0.0) return half4(0.0);
    float tear = 0.0;
    if (uPop.z > 0.0) {
        float gap = length(q - uPop.xy) - uPop.z * 2.3;
        mask *= smoothstep(0.0, 0.05, gap);
        tear = 1.0 - smoothstep(0.02, 0.14, gap);
        if (mask <= 0.0) return half4(0.0);
    }
    float nz = sqrt(max(1.0 - r2, 0.0));
    float3 N = float3(q, nz);
    float ring = 0.0;
    if (uTouch.z != 0.0) {
        float2 v = (uTouch.xy - q) / 0.55;
        float g = exp(-dot(v, v));
        N = normalize(float3(N.xy + v * g * 0.9 * uTouch.z, max(nz, 0.02)));
        ring = g * uTouch.z;
    }
    float3 back = float3(-q, nz);
    float3 r1 = 2.0 * N.z * N - float3(0.0, 0.0, 1.0);
    float3 r2b = 2.0 * nz * back - float3(0.0, 0.0, 1.0);
    float fr = pow(max(1.0 - nz, 0.0), 2.6);
    float drain = q.y * 0.5 + 0.5;
    float t1 = uThickness * (0.34 + 1.05 * drain + 0.50 * (flow(N, uTime, uSeed) - 0.5) + 0.35 * ring);
    float t2 = uThickness * (0.40 + 0.95 * drain + 0.44 * (flow(float3(q, -nz), uTime, uSeed + 3.1) - 0.5));
    float3 f1 = film(t1, nz);
    float3 f2 = film(t2, nz);
    float3 e1 = studio(r1, 1.0);
    float3 e2 = studio(r2b, 1.0);
    float3 col;
    float a;
    if (uFilled > 0.5) {
        float keep = mix(1.0, 0.22, smoothstep(0.74, 1.02, r));
        col = e1 * mix(0.42, 1.0, fr) * mix(float3(1.0), f1 * 1.7, 0.6) * 0.9 +
            f1 * (0.02 + 0.95 * pow(max(1.0 - nz, 0.0), 1.7)) + e2 * f2 * 0.10;
        a = 1.0 - keep;
    } else {
        float3 refl = e1 * mix(0.55, 1.0, fr) * mix(float3(1.0), f1 * 1.7, 0.55) + e2 * f2 * 0.67;
        col = refl + f1 * (0.055 + 0.95 * fr) + f2 * (0.03 + 0.35 * fr);
        a = clamp(0.10 + 0.5 * fr + dot(refl, float3(0.33)), 0.0, 1.0);
        if (uDaylight > 0.5) {
            // Against a bright room a film mostly takes light away: keep its hue, darken towards the rim.
            float rim = pow(max(1.0 - nz, 0.0), 1.5);
            a = clamp(0.10 + 0.72 * rim + dot(refl, float3(0.30)), 0.0, 1.0);
            col = (f1 * 0.62 + 0.30) * (0.10 + 0.62 * rim) + refl * 0.80;
        }
    }
    col += float3(1.0) * tear * 0.6;
    a = max(a, tear * 0.6);
    return half4(half3(min(col, float3(1.0)) * mask), half(clamp(a, 0.0, 1.0) * mask));
}
"""

    /**
     * Macro photograph of a draining film, held just above the canvas so text stays the brightest thing on screen.
     * One grain of noise per pixel keeps the dark bands from stepping.
     */
    const val SHEET: String = OPTICS + """
layout(color) uniform half4 uCanvas;
uniform float uStrength;
uniform float uDaylight;

half4 main(float2 frag) {
    float2 p = (frag - uSize * 0.5) / uSize.y * 2.0;
    float broad = flow(float3(p * 0.95, 0.2), 0.0, uSeed);
    float fine = flow(float3(p * 2.2 + 3.0, 0.7), 0.0, uSeed * 1.7);
    float drain = p.y * 0.5 + 0.5;
    float3 f = film(uThickness * (0.40 + 0.80 * drain + 0.62 * (broad - 0.5) + 0.16 * (fine - 0.5)), 1.0);
    float3 base = float3(uCanvas.rgb);
    float3 col = uDaylight > 0.5 ? base * (1.0 - uStrength * (1.0 - f)) : base + f * uStrength;
    float grain = fract(sin(dot(frag, float2(12.9898, 78.233))) * 43758.5453) - 0.5;
    return half4(half3(clamp(col + grain / 170.0, 0.0, 1.0)), 1.0);
}
"""
}
