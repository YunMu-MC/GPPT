#ifndef GLADIO_ATTRIB_STACK_H
#define GLADIO_ATTRIB_STACK_H

#include "gladio.h"
#include "gl_texture.h"
#include "gl_renderer.h"

typedef struct AttribStack {
    GLbitfield mask;

    GLboolean alphaTest;
    GLint alphaTestFunc;
    GLclampf alphaTestRef;
    GLboolean blend;
    GLint blendSrc;
    GLint blendDst;
    GLfloat clearColor[4];
    GLboolean colorMask[4];

    GLfloat color[4];
    GLfloat normal[3];
    GLfloat texCoord[4];

    GLboolean depthTest;
    GLint depthFunc;
    GLfloat clearDepth;
    GLint depthMask;

    GLboolean cullFace;

    GLboolean fog;
    GLfloat fogColor[4];
    GLfloat fogDensity;
    GLfloat fogStart;
    GLfloat fogEnd;
    GLfloat fogMode;

    GLboolean scissorTest;
    GLfloat scissorBox[4];

    GLboolean stencilTest;
    GLenum stencilFunc;
    GLint stencilRef;
    GLuint stencilMask;
    GLint clearStencil;
    GLenum stencilFail;
    GLenum stencilPassDepthFail;
    GLenum stencilPassDepthPass;

    uint8_t activeTexture;
    uint8_t activeTexCoord;
    GLTexture* boundTexture[MAX_TEXTURES][MAX_TEXTURE_TARGETS];

    // GL_TEXTURE_BIT 按规范还要保存纹理环境与启用状态；原先只存了绑定对象，
    // pop 后 texenv/GL_TEXTURE_2D 保持被污染的值，固定功能管线的纹理批间会互相干扰。
    TexEnv texEnv[MAX_TEXTURES];
    uint8_t enabledTextures[MAX_TEXTURES];
    GLboolean texGenEnabled[MAX_TEXTURES][4];

    GLint viewportSize[4];
    GLfloat depthRange[2];
} AttribStack;

extern void AttribStack_push(GLbitfield mask);
extern void AttribStack_pop();

#endif