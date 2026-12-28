// Logical live storage per trusted game. This counts GL allocations, not driver
// caches, compiled binaries, the default framebuffers or the host's PSS.
enum {
  GL_OBJECT_LIMIT = 1024,
  GL_STORAGE_LIMIT = 96 * 1024 * 1024,
  GL_BUFFER_LIMIT = 64 * 1024 * 1024,
  GL_SOURCE_LIMIT = 256 * 1024,
  GL_LEVELS = 13, // 4096 down to 1
};

typedef enum { KindBuffer, KindTexture, KindRenderbuffer, KindFramebuffer, KindShader, KindProgram } GLKind;

typedef struct {
  GLKind kind;
  GLuint name;
  uint32_t level[GL_LEVELS];
  uint32_t width, height;
} GLAllocation;

typedef struct {
  uint32_t bytes, count;
  GLAllocation live[GL_OBJECT_LIMIT];
} GLBudget;

static JSValue budget_error(JSContext *ctx, const char *resource) {
  return JS_ThrowRangeError(ctx, "WebGL budget exceeded: %s", resource);
}

// GL names overlap between resource kinds. The table is bounded and allocated
// only when the session has requested the WebGL renderer.
static GLAllocation *allocation(GLBudget *budget, GLKind kind, GLuint name) {
  for (unsigned i = 0; i < budget->count; ++i) {
    GLAllocation *item = &budget->live[i];
    if (item->kind == kind && item->name == name) return item;
  }
  return NULL;
}

static GLAllocation *bound_allocation(GLBudget *budget, GLKind kind, GLenum binding) {
  GLint name = 0;
  glGetIntegerv(binding, &name);
  return allocation(budget, kind, name);
}

static JSValue track_name(JSContext *ctx, GLBudget *budget, GLKind kind, GLuint name) {
  if (!name) return JS_ThrowInternalError(ctx, "WebGL object creation failed");
  budget->live[budget->count++] = (GLAllocation){.kind = kind, .name = name};
  return JS_NewInt32(ctx, name);
}

static uint32_t storage(const GLAllocation *item) {
  uint32_t bytes = 0;
  for (unsigned i = 0; i < GL_LEVELS; ++i) bytes += item->level[i];
  return bytes;
}

static void untrack_name(GLBudget *budget, GLKind kind, GLuint name) {
  GLAllocation *item = allocation(budget, kind, name);
  if (!item) return;
  budget->bytes -= storage(item);
  *item = budget->live[--budget->count];
}

static bool fits(GLBudget *budget, const GLAllocation *old, const GLAllocation *next) {
  return storage(next) <= GL_STORAGE_LIMIT - budget->bytes + storage(old);
}

// Only commit a replacement after GLES accepts it. A failed resize must not
// credit back bytes still in use by the previous backing store.
static JSValue commit_storage(JSContext *ctx, GLBudget *budget, GLAllocation *old,
                              const GLAllocation *next) {
  GLenum error = glGetError();
  if (error != GL_NO_ERROR)
    return JS_ThrowInternalError(ctx, "WebGL storage error 0x%x", error);
  budget->bytes = budget->bytes - storage(old) + storage(next);
  *old = *next;
  return JS_UNDEFINED;
}
