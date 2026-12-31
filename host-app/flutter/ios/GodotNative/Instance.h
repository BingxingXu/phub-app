#pragma once
#include "libgodot.h"
#include <cstdint>

// Pinned libgodot / SwiftGodotKit v4.7.3.1, 64-bit, single-precision.
// Method binds and the extension table belong to a single engine lifetime.
struct Instance {
    using Bind = GDExtensionMethodBindPtr;
    GDExtensionInterfaceGetProcAddress get{};
    GDExtensionInterfaceObjectMethodBindPtrcall call{};
    GDExtensionObjectPtr engine{};
    Bind start{}, started{}, iteration{}, focusIn{}, focusOut{}, pause{}, resume{};

    Bind method(const char *type, const char *name, int64_t hash) const {
        auto create = (GDExtensionInterfaceStringNameNewWithUtf8Chars)get("string_name_new_with_utf8_chars");
        auto destructor = (GDExtensionInterfaceVariantGetPtrDestructor)get("variant_get_ptr_destructor");
        auto find = (GDExtensionInterfaceClassdbGetMethodBind)get("classdb_get_method_bind");
        if (!create || !destructor || !find) return nullptr;
        auto destroy = destructor(GDEXTENSION_VARIANT_TYPE_STRING_NAME);
        if (!destroy) return nullptr;
        uintptr_t target{}, selector{};
        create(&target, type);
        create(&selector, name);
        auto binding = find(&target, &selector, hash);
        destroy(&selector);
        destroy(&target);
        return binding;
    }

    bool bind() {
        if (!engine || !get) return false;
        auto version = (GDExtensionInterfaceGetGodotVersion)get("get_godot_version");
        call = (GDExtensionInterfaceObjectMethodBindPtrcall)get("object_method_bind_ptrcall");
        if (!version || !call) return false;
        GDExtensionGodotVersion v{};
        version(&v);
        if (v.major != 4 || v.minor != 7 || v.patch != 3) return false;
        start = method("GodotInstance", "start", 2240911060);
        started = method("GodotInstance", "is_started", 2240911060);
        iteration = method("GodotInstance", "iteration", 2240911060);
        focusIn = method("GodotInstance", "focus_in", 3218959716);
        focusOut = method("GodotInstance", "focus_out", 3218959716);
        pause = method("GodotInstance", "pause", 3218959716);
        resume = method("GodotInstance", "resume", 3218959716);
        return start && started && iteration && focusIn && focusOut && pause && resume;
    }

    bool run(Bind binding) const {
        GDExtensionBool value = 0;
        call(binding, engine, nullptr, &value);
        return value != 0;
    }
    void visible(bool show) const {
        call(show ? focusIn : focusOut, engine, nullptr, nullptr);
        call(show ? resume : pause, engine, nullptr, nullptr);
    }
    void destroy() {
        if (engine) libgodot_destroy_godot_instance(engine);
        *this = {};
    }
};
