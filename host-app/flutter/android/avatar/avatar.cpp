// Single GL owner thread. The model and its drawable pointers never cross JNI.
#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <EGL/egl.h>
#include <GLES2/gl2.h>
#include <algorithm>
#include <cmath>
#include <memory>
#include <vector>
#include <string>
#include "ayatsuri.h"

namespace {
#define INFO(...) __android_log_print(ANDROID_LOG_INFO,"PhubAvatar",__VA_ARGS__)
#define API(method) extern "C" JNIEXPORT jlong JNICALL Java_com_mydeepdesign_phub_Rig_##method
const char *vertex = R"(
attribute vec2 xy, uv;
uniform vec4 mapping;
varying vec2 tex, screen;
void main(){
  vec2 p=xy*mapping.xy+mapping.zw;
  gl_Position=vec4(p,0.,1.);
  screen=p*0.5+0.5;
  tex=uv;
})";
const char *fragment = R"(
precision mediump float;
uniform sampler2D page, clip;
uniform int mode;
uniform float opacity;
varying vec2 tex, screen;
void main(){
  vec4 pixel=texture2D(page,tex);
  float a=1.0;
  if(mode!=0) {
    a=texture2D(clip,screen).a;
    if(mode==2) a=1.0-a;
  }
  gl_FragColor=pixel*(opacity*a);
})";

GLuint compile(GLenum kind,const char* source) {
    GLuint shader=glCreateShader(kind);
    glShaderSource(shader,1,&source,nullptr);
    glCompileShader(shader);
    GLint ok=0;
    glGetShaderiv(shader,GL_COMPILE_STATUS,&ok);
    if(!ok) { char log[512]={}; glGetShaderInfoLog(shader,sizeof(log),nullptr,log); INFO("%s",log); return 0; }
    return shader;
}

struct Player {
    EGLDisplay display=EGL_NO_DISPLAY;
    EGLContext context=EGL_NO_CONTEXT;
    EGLSurface surface=EGL_NO_SURFACE;
    ANativeWindow *window=nullptr;
    ay2d_model *model=nullptr;
    GLuint mask=0, fbo=0, program=0;
    GLint opacity=0, mode=0;
    int width=0,height=0;
    std::vector<GLuint> pages;
    std::vector<ay2d_drawable> meshes;
    std::vector<float> pose,base;
    float time=0;
    int frames=0, mouthIndex=-1;
    ~Player(){
        if(model) ay2d_free(model);
        if(display!=EGL_NO_DISPLAY){
            eglMakeCurrent(display,EGL_NO_SURFACE,EGL_NO_SURFACE,EGL_NO_CONTEXT);
            if(surface!=EGL_NO_SURFACE) eglDestroySurface(display,surface);
            if(context!=EGL_NO_CONTEXT) eglDestroyContext(display,context);
            eglTerminate(display);
            eglReleaseThread();
        }
        if(window) ANativeWindow_release(window);
    }
    static void texture(GLuint id,int w,int h,void *pixels) {
        glBindTexture(GL_TEXTURE_2D,id);
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
        glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA,w,h,0,GL_RGBA,GL_UNSIGNED_BYTE,pixels);
    }
    bool init(JNIEnv *env,jobject view) {
        window=ANativeWindow_fromSurface(env,view);
        display=eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if(!window || !eglInitialize(display,nullptr,nullptr)) return false;
        EGLint cfg[]={EGL_RENDERABLE_TYPE,EGL_OPENGL_ES2_BIT,EGL_SURFACE_TYPE,EGL_WINDOW_BIT,
            EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_ALPHA_SIZE,8,EGL_NONE};
        EGLint attrs[]={EGL_CONTEXT_CLIENT_VERSION,2,EGL_NONE};
        EGLConfig config;
        EGLint count=0;
        if(!eglChooseConfig(display,cfg,&config,1,&count)||!count) return false;
        context=eglCreateContext(display,config,EGL_NO_CONTEXT,attrs);
        surface=eglCreateWindowSurface(display,config,window,nullptr);
        if(context==EGL_NO_CONTEXT||surface==EGL_NO_SURFACE||!eglMakeCurrent(display,surface,surface,context))return false;
        eglQuerySurface(display,surface,EGL_WIDTH,&width);
        eglQuerySurface(display,surface,EGL_HEIGHT,&height);
        INFO("EGL %dx%d %s",width,height,glGetString(GL_RENDERER));
        program=glCreateProgram();
        glAttachShader(program,compile(GL_VERTEX_SHADER,vertex));
        glAttachShader(program,compile(GL_FRAGMENT_SHADER,fragment));
        glBindAttribLocation(program,0,"xy");glBindAttribLocation(program,1,"uv");
        glLinkProgram(program);
        GLint linked=0; glGetProgramiv(program,GL_LINK_STATUS,&linked);
        if(!linked)return false;
        glUseProgram(program);
        glEnableVertexAttribArray(0);glEnableVertexAttribArray(1);
        glEnable(GL_BLEND);
        glUniform1i(glGetUniformLocation(program,"page"),0);
        glUniform1i(glGetUniformLocation(program,"clip"),1);
        mode=glGetUniformLocation(program,"mode");
        opacity=glGetUniformLocation(program,"opacity");
        ay2d_canvas_info c{};
        if(ay2d_canvas(model,&c)!=AY2D_STATUS_OK||c.width<=0||c.height<=0)return false;
        float scale=std::min(width/c.width,height/c.height);
        glUniform4f(glGetUniformLocation(program,"mapping"),2*scale*c.pixels_per_unit/width,
            -2*scale*c.pixels_per_unit/height,(2*c.origin_x-c.width)*scale/width,(c.height-2*c.origin_y)*scale/height);
        glGenTextures(1,&mask);texture(mask,width,height,nullptr);
        glGenFramebuffers(1,&fbo);glBindFramebuffer(GL_FRAMEBUFFER,fbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_TEXTURE_2D,mask,0);
        if(glCheckFramebufferStatus(GL_FRAMEBUFFER)!=GL_FRAMEBUFFER_COMPLETE)return false;
        glBindFramebuffer(GL_FRAMEBUFFER,0);
        pages.resize(ay2d_texture_count(model));
        glGenTextures(pages.size(),pages.data());
        meshes.resize(ay2d_mesh_count(model));
        base.resize(ay2d_parameter_count(model));
        mouthIndex=ay2d_parameter_index(model,"ParamMouthOpenY");
        pose=base;
        return ay2d_get_parameters(model,base.data(),base.size())==0 && glGetError()==GL_NO_ERROR;
    }
    void draw(const ay2d_drawable &d,int clip) {
        if(d.texture>=pages.size())return;
        glBindTexture(GL_TEXTURE_2D,pages[d.texture]);
        glUniform1i(mode,clip<0?0:clip);
        glUniform1f(opacity,clip<0?1.f:d.opacity);
        if(clip>=0&&(d.flags&AY2D_FLAG_ADDITIVE))glBlendFuncSeparate(GL_ONE,GL_ONE,GL_ZERO,GL_ONE);
        else if(clip>=0&&(d.flags&AY2D_FLAG_MULTIPLICATIVE))glBlendFuncSeparate(GL_DST_COLOR,GL_ONE_MINUS_SRC_ALPHA,GL_ZERO,GL_ONE);
        else glBlendFunc(GL_ONE,GL_ONE_MINUS_SRC_ALPHA);
        glVertexAttribPointer(0,2,GL_FLOAT,GL_FALSE,0,d.positions);
        glVertexAttribPointer(1,2,GL_FLOAT,GL_FALSE,0,d.uvs);
        glDrawElements(GL_TRIANGLES,d.index_count,GL_UNSIGNED_SHORT,d.indices);
    }
    void set(const char* name,float v){
        int i=ay2d_parameter_index(model,name);
        if(i>=0)pose[i]=v;
    }
    bool frame(float dt,int expression,int motion,bool physics,float mouth,float form,float amplitude,float preview){
        if(expression>=0)ay2d_expression_set(model,expression,0.15f);
        if(expression==-1)ay2d_expression_clear(model,0.16f);
        if(motion>=0)ay2d_motion_play(model,motion,0,0.05f);
        ay2d_set_physics(model,physics);
        time+=dt;
        pose=base;
        set("ParamAngleX",amplitude*16*sin(time*1.8));
        set("ParamBodyAngleX",amplitude*4*sin(time*1.8-0.3));
        if(preview>0 && preview<1){
            // One left/right tilt and nod. Start and finish at the idle pose.
            const float phase = preview*6.2831853f;
            const float tilt = amplitude*sin(phase);
            set("ParamAngleZ",30*tilt);
            set("ParamBodyAngleZ",10*tilt);
            set("ParamAngleY",-24*amplitude*sin(phase)*sin(phase));
        }
        set("ParamBreath",0.5+0.45*sin(time*2.5));
        set("ParamEyeBallX",0.48*sin(time*2.7));
        float blink=std::min(1.f,12.f*fabsf(fmodf(time,3.8f)-2.5f));
        set("ParamEyeLOpen",blink);set("ParamEyeROpen",blink);
        if(form!=0.f)set("ParamMouthForm",form);
        if(mouthIndex>=0)pose[mouthIndex]=mouth;
        if(ay2d_set_all_parameters(model,pose.data(),pose.size())||ay2d_update(model,dt))return false;
        auto n=ay2d_drawables(model,meshes.data(),meshes.size());
        if(n==0||n>meshes.size())return false;
        // TextureView can restore its layout-sized buffers on resume without
        // recreating EGL. Keep the model and mask, but follow the actual surface.
        EGLint surfaceWidth, surfaceHeight;
        if(!eglQuerySurface(display,surface,EGL_WIDTH,&surfaceWidth) ||
           !eglQuerySurface(display,surface,EGL_HEIGHT,&surfaceHeight))return false;
        glViewport(0,0,surfaceWidth,surfaceHeight);
        glClearColor(0,0,0,0);
        glClear(GL_COLOR_BUFFER_BIT);
        const ay2d_drawable *last=nullptr;
        int clipped=0;
        for(unsigned i=0;i<n;i++){
            auto &d=meshes[i];
            if(d.mask_count){
                clipped++;
                if(!last||last->mask_count!=d.mask_count||!std::equal(d.masks,d.masks+d.mask_count,last->masks)){
                    glActiveTexture(GL_TEXTURE1);glBindTexture(GL_TEXTURE_2D,0);glActiveTexture(GL_TEXTURE0);
                    glBindFramebuffer(GL_FRAMEBUFFER,fbo);
                    glViewport(0,0,width,height);
                    glClear(GL_COLOR_BUFFER_BIT);
                    for(unsigned k=0;k<d.mask_count;k++){
                        ay2d_drawable g{};
                        if(!ay2d_mesh_geometry(model,d.masks[k],&g))draw(g,-1);
                    }
                    glBindFramebuffer(GL_FRAMEBUFFER,0);
                    glViewport(0,0,surfaceWidth,surfaceHeight);
                    glActiveTexture(GL_TEXTURE1);glBindTexture(GL_TEXTURE_2D,mask);glActiveTexture(GL_TEXTURE0);
                    last=&d;
                }
            }
            draw(d,d.mask_count?((d.flags&AY2D_FLAG_INVERTED_MASK)?2:1):0);
        }
        if(ay2d_get_parameters(model,pose.data(),pose.size()))return false;
        if(frames++%30==0||motion>=0||expression!=-2){
            int p=ay2d_parameter_index(model,"ParamEyeLShinesPhysicsX");
            INFO("frame=%d visible=%u masked=%d physics=%d sway=%.4f exp=%d motion=%d",frames,n,clipped,physics,
                p<0?0:pose[p],ay2d_expression_shown(model),ay2d_motion_playing(model));
        }
        return glGetError()==GL_NO_ERROR && eglSwapBuffers(display,surface);
    }
};
std::vector<uint8_t> bytes(JNIEnv* env,jbyteArray b){
    std::vector<uint8_t> v(env->GetArrayLength(b));
    if (!v.empty()) env->GetByteArrayRegion(b,0,v.size(),reinterpret_cast<jbyte*>(v.data()));
    return v;
}
}
API(open)(JNIEnv* e,jobject,jobject surface,jbyteArray moc,jbyteArray physics,jobjectArray motions,jobjectArray expressions){
    auto p=std::make_unique<Player>();
    auto m=bytes(e,moc),ph=bytes(e,physics);
    if(ay2d_abi_version()!=AY2D_ABI_VERSION)return 0;
    p->model=ay2d_load(m.data(),m.size());
    if(!p->model||(!ph.empty() && ay2d_add_physics3(p->model,ph.data(),ph.size()))){
        INFO("load failed %s",ay2d_last_error());return 0;
    }
    for(int i=0;i<e->GetArrayLength(motions);i++){
        auto b=static_cast<jbyteArray>(e->GetObjectArrayElement(motions,i));
        auto data=bytes(e,b);
        e->DeleteLocalRef(b);
        std::string name="motion"+std::to_string(i);
        if(ay2d_add_motion3(p->model,name.c_str(),data.data(),data.size())!=i)return 0;
    }
    for(int i=0;i<e->GetArrayLength(expressions);i++){
        auto b=static_cast<jbyteArray>(e->GetObjectArrayElement(expressions,i));
        auto data=bytes(e,b);
        e->DeleteLocalRef(b);
        std::string name="face"+std::to_string(i);
        if(ay2d_add_expression3(p->model,name.c_str(),data.data(),data.size())!=i)return 0;
    }
    if(!p->init(e,surface))return 0;
    INFO("Ayatsuri %s meshes=%zu pages=%zu physics=%d",ay2d_version(),p->meshes.size(),p->pages.size(),ay2d_has_physics(p->model));
    return reinterpret_cast<jlong>(p.release());
}
API(upload)(JNIEnv* env,jobject,jlong h,jint i,jobject image){
    auto p=reinterpret_cast<Player*>(h);
    AndroidBitmapInfo info{};
    void* pixels=nullptr;
    if(i<0||size_t(i)>=p->pages.size()||AndroidBitmap_getInfo(env,image,&info)||
       info.format!=ANDROID_BITMAP_FORMAT_RGBA_8888||info.stride!=info.width*4||AndroidBitmap_lockPixels(env,image,&pixels))return 0;
    p->texture(p->pages[i],info.width,info.height,pixels);
    AndroidBitmap_unlockPixels(env,image);
    return glGetError()==GL_NO_ERROR;
}
extern "C" JNIEXPORT jfloat JNICALL Java_com_mydeepdesign_phub_Rig_renderFrame(JNIEnv*,jobject,jlong h,jfloat dt,jint exp,jint motion,jboolean physics,jfloat mouth,jfloat form,jfloat amplitude,jfloat preview){
    auto p=reinterpret_cast<Player*>(h);
    if(!p->frame(dt,exp,motion,physics,mouth,form,amplitude,preview))return NAN;
    // Report the evaluated parameter, not the requested audio level.
    return p->mouthIndex<0 ? 0.f : p->pose[p->mouthIndex];
}
API(close)(JNIEnv*,jobject,jlong h){
    delete reinterpret_cast<Player*>(h);
    return 0;
}
