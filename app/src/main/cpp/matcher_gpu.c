#include "matcher.h"
#include <EGL/egl.h>
#include <GLES3/gl31.h>
#include <math.h>
#include <stdlib.h>
#include <string.h>

#define GPU_TOP_K 32

struct GpuContext {
    EGLDisplay display;
    EGLContext context;
    EGLSurface surface;
    GLuint program;
    GLuint tex_src;
    GLuint ssbo;
    size_t ssbo_bytes;
    uint64_t uploaded_seq;
    int uploaded_w, uploaded_h, uploaded_c;
    GLint loc_origin, loc_size, loc_count, loc_flat, loc_channels;
    GLint loc_sample_mean, loc_sample_var, loc_sample_sq;
    GLint loc_sample_pos, loc_sample_val;
    bool broken;
};

static const char *COARSE_SHADER =
    "#version 310 es\n"
    "precision highp float;\n"
    "precision highp int;\n"
    "precision highp sampler2D;\n"
    "layout(local_size_x = 16, local_size_y = 16, local_size_z = 1) in;\n"
    "uniform sampler2D uSrc;\n"
    "uniform ivec2 uOrigin;\n"
    "uniform ivec2 uSize;\n"
    "uniform int uCount;\n"
    "uniform int uFlat;\n"
    "uniform int uChannels;\n"
    "uniform vec3 uSampleMean;\n"
    "uniform float uSampleVar;\n"
    "uniform float uSampleSq;\n"
    "uniform ivec2 uSamplePos[70];\n"
    "uniform vec3 uSampleVal[70];\n"
    "layout(std430, binding = 0) buffer Peaks {\n"
    "    vec4 outPeaks[];\n"
    "};\n"
    "shared float sScore[256];\n"
    "shared uint sCoord[256];\n"
    "void main() {\n"
    "    uint lid = gl_LocalInvocationIndex;\n"
    "    int gx = int(gl_GlobalInvocationID.x);\n"
    "    int gy = int(gl_GlobalInvocationID.y);\n"
    "    float bestVal = -1e30;\n"
    "    uint coord = 0u;\n"
    "    if (gx < uSize.x && gy < uSize.y) {\n"
    "        ivec2 base = uOrigin + ivec2(gx, gy);\n"
    "        vec3 sumP = vec3(0.0);\n"
    "        float sqP = 0.0;\n"
    "        float dotPQ = 0.0;\n"
    "        if (uChannels == 1) {\n"
    "            for (int i = 0; i < uCount; ++i) {\n"
    "                float p = texelFetch(uSrc, base + uSamplePos[i], 0).r;\n"
    "                float q = uSampleVal[i].r;\n"
    "                sumP.r += p;\n"
    "                sqP += p * p;\n"
    "                dotPQ += p * q;\n"
    "            }\n"
    "        } else {\n"
    "            for (int i = 0; i < uCount; ++i) {\n"
    "                vec3 p = texelFetch(uSrc, base + uSamplePos[i], 0).rgb;\n"
    "                vec3 q = uSampleVal[i];\n"
    "                sumP += p;\n"
    "                sqP += dot(p, p);\n"
    "                dotPQ += dot(p, q);\n"
    "            }\n"
    "        }\n"
    "        if (uFlat != 0) {\n"
    "            bestVal = -(sqP + uSampleSq - 2.0 * dotPQ);\n"
    "        } else {\n"
    "            float invN = 1.0 / float(uCount);\n"
    "            float energy = sqP - dot(sumP, sumP) * invN;\n"
    "            if (energy <= 1e-8 || uSampleVar <= 1e-8) {\n"
    "                bestVal = 0.0;\n"
    "            } else {\n"
    "                float cov = dotPQ - dot(sumP, uSampleMean) * invN;\n"
    "                float sq = (cov * cov) / (energy * uSampleVar);\n"
    "                bestVal = cov < 0.0 ? -sq : sq;\n"
    "            }\n"
    "        }\n"
    "        coord = (uint(base.x) << 16u) | uint(base.y);\n"
    "    }\n"
    "    sScore[lid] = bestVal;\n"
    "    sCoord[lid] = coord;\n"
    "    barrier();\n"
    "    for (uint stride = 128u; stride > 0u; stride >>= 1u) {\n"
    "        if (lid < stride && sScore[lid + stride] > sScore[lid]) {\n"
    "            sScore[lid] = sScore[lid + stride];\n"
    "            sCoord[lid] = sCoord[lid + stride];\n"
    "        }\n"
    "        barrier();\n"
    "    }\n"
    "    if (lid == 0u) {\n"
    "        uint wg = gl_WorkGroupID.y * gl_NumWorkGroups.x + gl_WorkGroupID.x;\n"
    "        outPeaks[wg] = vec4(float(sCoord[0] >> 16u), float(sCoord[0] & 0xFFFFu), sScore[0], 0.0);\n"
    "    }\n"
    "}\n";

static GLuint compile_shader(const char *src) {
    GLuint shader = glCreateShader(GL_COMPUTE_SHADER);
    if (!shader) return 0;
    glShaderSource(shader, 1, &src, NULL);
    glCompileShader(shader);
    GLint ok = 0;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        glDeleteShader(shader);
        return 0;
    }
    GLuint prog = glCreateProgram();
    if (!prog) {
        glDeleteShader(shader);
        return 0;
    }
    glAttachShader(prog, shader);
    glLinkProgram(prog);
    glDeleteShader(shader);
    glGetProgramiv(prog, GL_LINK_STATUS, &ok);
    if (!ok) {
        glDeleteProgram(prog);
        return 0;
    }
    return prog;
}

GpuContext *gpu_create(void) {
    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (display == EGL_NO_DISPLAY || !eglInitialize(display, NULL, NULL)) return NULL;

    const EGLint cfg_attr[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_NONE
    };
    EGLConfig config;
    EGLint num = 0;
    if (!eglChooseConfig(display, cfg_attr, &config, 1, &num) || num < 1) {
        eglTerminate(display);
        return NULL;
    }

    const EGLint pbuf_attr[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
    EGLSurface surface = eglCreatePbufferSurface(display, config, pbuf_attr);
    if (surface == EGL_NO_SURFACE) {
        eglTerminate(display);
        return NULL;
    }

    const EGLint ctx_attr[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    EGLContext context = eglCreateContext(display, config, EGL_NO_CONTEXT, ctx_attr);
    if (context == EGL_NO_CONTEXT) {
        eglDestroySurface(display, surface);
        eglTerminate(display);
        return NULL;
    }

    if (!eglMakeCurrent(display, surface, surface, context)) {
        eglDestroyContext(display, context);
        eglDestroySurface(display, surface);
        eglTerminate(display);
        return NULL;
    }

    GLint major = 0, minor = 0;
    glGetIntegerv(GL_MAJOR_VERSION, &major);
    glGetIntegerv(GL_MINOR_VERSION, &minor);
    if (major < 3 || (major == 3 && minor < 1)) {
        eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroyContext(display, context);
        eglDestroySurface(display, surface);
        eglTerminate(display);
        return NULL;
    }

    GLuint prog = compile_shader(COARSE_SHADER);
    if (!prog) {
        eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroyContext(display, context);
        eglDestroySurface(display, surface);
        eglTerminate(display);
        return NULL;
    }

    GpuContext *gpu = calloc(1, sizeof(*gpu));
    if (!gpu) {
        glDeleteProgram(prog);
        eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroyContext(display, context);
        eglDestroySurface(display, surface);
        eglTerminate(display);
        return NULL;
    }
    gpu->display = display;
    gpu->context = context;
    gpu->surface = surface;
    gpu->program = prog;
    glGenTextures(1, &gpu->tex_src);
    glBindTexture(GL_TEXTURE_2D, gpu->tex_src);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glGenBuffers(1, &gpu->ssbo);

    gpu->loc_origin = glGetUniformLocation(prog, "uOrigin");
    gpu->loc_size = glGetUniformLocation(prog, "uSize");
    gpu->loc_count = glGetUniformLocation(prog, "uCount");
    gpu->loc_flat = glGetUniformLocation(prog, "uFlat");
    gpu->loc_channels = glGetUniformLocation(prog, "uChannels");
    gpu->loc_sample_mean = glGetUniformLocation(prog, "uSampleMean");
    gpu->loc_sample_var = glGetUniformLocation(prog, "uSampleVar");
    gpu->loc_sample_sq = glGetUniformLocation(prog, "uSampleSq");
    gpu->loc_sample_pos = glGetUniformLocation(prog, "uSamplePos");
    gpu->loc_sample_val = glGetUniformLocation(prog, "uSampleVal");
    return gpu;
}

void gpu_destroy(GpuContext *gpu) {
    if (!gpu) return;
    if (gpu->display != EGL_NO_DISPLAY) {
        eglMakeCurrent(gpu->display, gpu->surface, gpu->surface, gpu->context);
        if (gpu->tex_src) glDeleteTextures(1, &gpu->tex_src);
        if (gpu->ssbo) glDeleteBuffers(1, &gpu->ssbo);
        if (gpu->program) glDeleteProgram(gpu->program);
        eglMakeCurrent(gpu->display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (gpu->context != EGL_NO_CONTEXT) eglDestroyContext(gpu->display, gpu->context);
        if (gpu->surface != EGL_NO_SURFACE) eglDestroySurface(gpu->display, gpu->surface);
        eglTerminate(gpu->display);
    }
    free(gpu);
}

int gpu_search_coarse(GpuContext *gpu, const Image *src, const Image *target,
                      int left, int top, int w, int h,
                      const Point *points, int count,
                      const Stats *full, double inv_n, double variance,
                      const Stats *sampled, double sample_inv, double sample_var,
                      bool flat, int64_t deadline, Peak *peak) {
    if (!gpu || gpu->broken || count <= 0 || count > SAMPLES || w <= 0 || h <= 0) return -2;
    if (!eglMakeCurrent(gpu->display, gpu->surface, gpu->surface, gpu->context)) {
        gpu->broken = true;
        return -2;
    }

    if (gpu->uploaded_seq != src->seq_id || gpu->uploaded_w != src->w ||
        gpu->uploaded_h != src->h || gpu->uploaded_c != src->c) {
        glBindTexture(GL_TEXTURE_2D, gpu->tex_src);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
        GLenum internal_fmt = src->c == 1 ? GL_R8 : GL_RGB8;
        GLenum fmt = src->c == 1 ? GL_RED : GL_RGB;
        if (gpu->uploaded_w == src->w && gpu->uploaded_h == src->h && gpu->uploaded_c == src->c) {
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, src->w, src->h, fmt, GL_UNSIGNED_BYTE, src->px);
        } else {
            glTexImage2D(GL_TEXTURE_2D, 0, (GLint) internal_fmt, src->w, src->h, 0, fmt, GL_UNSIGNED_BYTE, src->px);
        }
        gpu->uploaded_seq = src->seq_id;
        gpu->uploaded_w = src->w;
        gpu->uploaded_h = src->h;
        gpu->uploaded_c = src->c;
    }

    const GLuint wg_x = (GLuint) ((w + 15) / 16);
    const GLuint wg_y = (GLuint) ((h + 15) / 16);
    const size_t total_wg = (size_t) wg_x * wg_y;
    const size_t needed = total_wg * 4 * sizeof(float);
    glBindBuffer(GL_SHADER_STORAGE_BUFFER, gpu->ssbo);
    if (needed > gpu->ssbo_bytes) {
        glBufferData(GL_SHADER_STORAGE_BUFFER, (GLsizeiptr) needed, NULL, GL_DYNAMIC_READ);
        gpu->ssbo_bytes = needed;
    }
    glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, gpu->ssbo);

    glUseProgram(gpu->program);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, gpu->tex_src);
    glUniform2i(gpu->loc_origin, left, top);
    glUniform2i(gpu->loc_size, w, h);
    glUniform1i(gpu->loc_count, count);
    glUniform1i(gpu->loc_flat, flat ? 1 : 0);
    glUniform1i(gpu->loc_channels, src->c);
    glUniform3f(gpu->loc_sample_mean,
                (float) (sampled->sum[0] / 255.0),
                src->c == 3 ? (float) (sampled->sum[1] / 255.0) : 0.0f,
                src->c == 3 ? (float) (sampled->sum[2] / 255.0) : 0.0f);
    glUniform1f(gpu->loc_sample_var, (float) (sample_var / 65025.0));
    glUniform1f(gpu->loc_sample_sq, (float) (sampled->square / 65025.0));
    (void) sample_inv;

    GLint pos[SAMPLES * 2];
    GLfloat val[SAMPLES * 3];
    for (int i = 0; i < count; ++i) {
        pos[2 * i] = points[i].x;
        pos[2 * i + 1] = points[i].y;
        const uint8_t *p = pixel(target, points[i].x, points[i].y);
        val[3 * i] = (float) p[0] / 255.0f;
        val[3 * i + 1] = src->c == 3 ? (float) p[1] / 255.0f : 0.0f;
        val[3 * i + 2] = src->c == 3 ? (float) p[2] / 255.0f : 0.0f;
    }
    glUniform2iv(gpu->loc_sample_pos, count, pos);
    glUniform3fv(gpu->loc_sample_val, count, val);

    glDispatchCompute(wg_x, wg_y, 1);
    glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);

    if (glGetError() != GL_NO_ERROR) {
        gpu->broken = true;
        return -2;
    }

    const float *mapped = (const float *) glMapBufferRange(
        GL_SHADER_STORAGE_BUFFER, 0, (GLsizeiptr) needed, GL_MAP_READ_BIT);
    if (!mapped) {
        gpu->broken = true;
        return -2;
    }

    Peak top_k[GPU_TOP_K];
    int top_n = 0;
    for (size_t i = 0; i < total_wg; ++i) {
        float sc = mapped[4 * i + 2];
        if (sc <= -1e29f || !isfinite(sc)) continue;
        int x = (int) (mapped[4 * i] + 0.5f);
        int y = (int) (mapped[4 * i + 1] + 0.5f);
        if (x < left || x >= left + w || y < top || y >= top + h) continue;
        if (top_n < GPU_TOP_K) {
            int k = top_n++;
            while (k > 0 && sc > top_k[k - 1].score) { top_k[k] = top_k[k - 1]; --k; }
            top_k[k] = (Peak) {x, y, sc};
        } else if (sc > top_k[GPU_TOP_K - 1].score) {
            int k = GPU_TOP_K - 1;
            while (k > 0 && sc > top_k[k - 1].score) { top_k[k] = top_k[k - 1]; --k; }
            top_k[k] = (Peak) {x, y, sc};
        }
    }
    glUnmapBuffer(GL_SHADER_STORAGE_BUFFER);

    peak->score = -INFINITY;
    for (int k = 0; k < top_n; ++k) {
        if (millis() >= deadline) return -1;
        if (!matcher_verify(src, target, top_k[k].x, top_k[k].y, full, inv_n, variance, flat, deadline, peak)) {
            return -1;
        }
        if (peak->score >= 1.0) break;
    }
    return top_n > 0 || total_wg == 0 ? 1 : 0;
}
