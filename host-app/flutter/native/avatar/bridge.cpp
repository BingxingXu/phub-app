// Link only the host's reviewed Ayatsuri2D SDK. Flutter consumes copies of
// indexed triangles. SDK pointers never cross the frame boundary.
#ifdef PHUB_AYATSURI
#include <ayatsuri.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

#ifdef _WIN32
#define AVATAR_API extern "C" __declspec(dllexport)
#else
#define AVATAR_API extern "C" __attribute__((visibility("default"),used))
#endif

namespace {
void Check(bool condition) {
  if (!condition) throw std::runtime_error("invalid avatar");
}

struct Avatar {
  ay2d_model* model = nullptr;
  ay2d_canvas_info canvas{};
  std::vector<float> base, pose, frame;
  std::vector<ay2d_drawable> visible;
  double time = 0;
  int motions = 0, faces = 0;
  bool started = false;
  ~Avatar() { if (model) ay2d_free(model); }

  void Set(const char* name, float value) {
    const int i = ay2d_parameter_index(model,name);
    if (i >= 0 && static_cast<size_t>(i) < pose.size()) pose[i] = value;
  }
  void Mesh(const ay2d_drawable& d,bool mask) {
    Check(d.texture < ay2d_texture_count(model) && d.indices && d.positions && d.uvs);
    Check(d.index_count > 0 && d.index_count % 3 == 0 && d.index_count <= 524288);
    const size_t vertices = d.vertex_count;
    Check(vertices && *std::max_element(d.indices,d.indices+d.index_count) < vertices);
    Check(vertices <= 65536 && frame.size()+vertices*4+d.index_count < 4194304);
    int blend = !mask && (d.flags & AY2D_FLAG_ADDITIVE) ? 1 :
                !mask && (d.flags & AY2D_FLAG_MULTIPLICATIVE) ? 2 : 0;
    frame.insert(frame.end(),{float(d.texture),mask ? 1.f : float(d.opacity),
                              float(blend),float(vertices),float(d.index_count)});
    for (size_t i=0; i<vertices; ++i) {
      frame.push_back((d.positions[i*2]*canvas.pixels_per_unit+canvas.origin_x)/canvas.width);
      frame.push_back((d.positions[i*2+1]*canvas.pixels_per_unit+canvas.origin_y)/canvas.height);
      frame.push_back(d.uvs[i*2]);
      frame.push_back(d.uvs[i*2+1]);
    }
    for (size_t i=0; i<d.index_count; ++i) frame.push_back(float(d.indices[i]));
  }
  void Render(float dt, float amplitude, float nod, float mouth) {
    started = true;
    time += std::clamp(dt,0.f,.1f);
    pose = base;
    Set("ParamAngleX",float(amplitude*16*std::sin(time*1.8)));
    Set("ParamBodyAngleX",float(amplitude*4*std::sin(time*1.8-.3)));
    Set("ParamBreath",float(.5+.45*std::sin(time*2.5)));
    Set("ParamEyeBallX",float(.48*std::sin(time*2.7)));
    float blink = std::min(1.f,float(12*std::abs(std::fmod(time,3.8)-2.5)));
    Set("ParamEyeLOpen",blink);
    Set("ParamEyeROpen",blink);
    Set("ParamMouthOpenY",mouth);
    if (nod > 0 && nod < 1) {
      float s = std::sin(nod*6.2831853f);
      Set("ParamAngleZ",30*amplitude*s);
      Set("ParamBodyAngleZ",10*amplitude*s);
      Set("ParamAngleY",-24*amplitude*s*s);
    }
    ay2d_set_physics(model,true);
    Check(!ay2d_set_all_parameters(model,pose.data(),pose.size()) && !ay2d_update(model,dt));
    auto count = ay2d_drawables(model,visible.data(),visible.size());
    Check(count > 0 && count <= visible.size());
    frame.clear();
    frame.push_back(canvas.width/canvas.height);
    for (size_t i=0;i<count;++i) {
      const auto& d = visible[i];
      if (!d.index_count) continue;
      Check(d.mask_count <= 128 && (!d.mask_count || d.masks));
      frame.push_back((d.flags & AY2D_FLAG_INVERTED_MASK) ? -float(d.mask_count) : float(d.mask_count));
      Mesh(d,false);
      for (size_t j=0;j<d.mask_count;++j) {
        ay2d_drawable mask{};
        Check(!ay2d_mesh_geometry(model,d.masks[j],&mask));
        Mesh(mask,true);
      }
    }
    for (float f : frame) Check(std::isfinite(f));
  }
};
}

AVATAR_API int phub_avatar_version() {
  return ay2d_abi_version() == AY2D_ABI_VERSION ? 1 : 0;
}

AVATAR_API void* phub_avatar_open(const uint8_t* moc, int size, int pages) {
  try {
    Check(phub_avatar_version() && moc && size > 0 && pages >= 1 && pages <= 4);
    auto actor = std::make_unique<Avatar>();
    auto model = actor->model = ay2d_load(moc,size);
    Check(model && int(ay2d_texture_count(model)) == pages && ay2d_mesh_count(model) <= 8192 &&
          ay2d_parameter_count(model) <= 65536);
    auto& c = actor->canvas;
    Check(ay2d_canvas(model,&c) == AY2D_STATUS_OK && c.width > 0 && c.height > 0 && c.width/c.height > .001f && c.width/c.height < 1000 && c.pixels_per_unit > 0);
    actor->base.resize(ay2d_parameter_count(model));
    actor->visible.resize(ay2d_mesh_count(model));
    Check(!ay2d_get_parameters(model,actor->base.data(),actor->base.size()));
    return actor.release();
  } catch (...) { return nullptr; }
}

AVATAR_API int phub_avatar_add(void* handle,int kind,const uint8_t* bytes,int size) {
  auto a = static_cast<Avatar*>(handle);
  if (!a || a->started || !bytes || size <= 0) return 0;
  try {
    if (!kind) return !ay2d_add_physics3(a->model,bytes,size);
    if (kind == 1 && a->motions < 60) {
      int i = a->motions++;
      return ay2d_add_motion3(a->model,("motion"+std::to_string(i)).c_str(),bytes,size) == i;
    }
    if (kind == 2 && a->faces < 64) {
      int i = a->faces++;
      return ay2d_add_expression3(a->model,("face"+std::to_string(i)).c_str(),bytes,size) == i;
    }
  } catch (...) {}
  return 0;
}

AVATAR_API int phub_avatar_frame(void* handle,float dt,float amp,float nod,float mouth,
                                 int motion,int face,const float** output) {
  auto a = static_cast<Avatar*>(handle);
  try {
    Check(a && output && dt >= 0 && dt <= .1f && amp >= .25f && amp <= 1);
    if (motion >= 0 && motion < a->motions) ay2d_motion_play(a->model,motion,0,.05f);
    if (face >= 0 && face < a->faces) ay2d_expression_set(a->model,face,.15f);
    if (face == -1) ay2d_expression_clear(a->model,.16f);
    a->Render(dt,amp,nod,mouth);
    *output = a->frame.data();
    return static_cast<int>(a->frame.size());
  } catch (...) { return 0; }
}

AVATAR_API void phub_avatar_close(void* handle) { delete static_cast<Avatar*>(handle); }
#endif
