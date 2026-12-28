# Compatibility for existing build presets. Old flags select a capability,
# never a package, executable path or grant. Explicit new options take priority.
function(legacy_option old current type)
  if(DEFINED ${old} AND NOT DEFINED ${current})
    set(${current} "${${old}}" CACHE ${type} "Migrated from ${old}")
  endif()
endfunction()
legacy_option(PHUB_WINDOWS_SEVEN PHUB_WINDOWS_SESSION BOOL)
legacy_option(PHUB_WINDOWS_LYNX_TV PHUB_WINDOWS_STORAGE BOOL)
legacy_option(PHUB_WINDOWS_BILILITE PHUB_WINDOWS_MEDIA_PREVIEW BOOL)
legacy_option(PHUB_SEVEN_BUNDLE PHUB_SESSION_BUNDLE FILEPATH)
legacy_option(PHUB_LYNX_TV_BUNDLE PHUB_STORAGE_BUNDLE FILEPATH)
legacy_option(PHUB_BILI_DIR PHUB_MEDIA_PACKAGE_DIR PATH)
legacy_option(PHUB_ORBIT_PCK PHUB_GODOT_PCK FILEPATH)
