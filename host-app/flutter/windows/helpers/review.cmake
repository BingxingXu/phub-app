include("${CMAKE_CURRENT_LIST_DIR}/legacy_options.cmake")
find_package(Python3 REQUIRED COMPONENTS Interpreter)
set(distribution "${CMAKE_CURRENT_LIST_DIR}/../../native/distribution")
set(generator "${CMAKE_CURRENT_LIST_DIR}/review.py")
set(review_dir "${CMAKE_BINARY_DIR}/reviewed")
execute_process(COMMAND "${Python3_EXECUTABLE}" -B "${generator}" "${review_dir}"
                RESULT_VARIABLE result)
if(NOT "${result}" STREQUAL "0")
  message(FATAL_ERROR "Invalid Windows package review")
endif()
if(NOT CMAKE_SCRIPT_MODE_FILE)
  set(inputs "$ENV{PHUB_DISTRIBUTION_DIR}")
  if(inputs)
    file(TO_CMAKE_PATH "${inputs}" inputs)
    file(GLOB desktop_review CONFIGURE_DEPENDS "${inputs}/replays/*.json" "${inputs}/desktop.json"
         "${inputs}/game-migrations.json" "${inputs}/windows.json")
    file(GLOB service_inputs CONFIGURE_DEPENDS "${inputs}/services.json"
         "${inputs}/services/*/service.js" "${inputs}/services/*/api.json")
  endif()
  set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS
    "${CMAKE_CURRENT_LIST_DIR}/services.py" "${CMAKE_CURRENT_LIST_DIR}/business/score_js.c" ${service_inputs}
    "${generator}" "${distribution}/review.py" ${desktop_review})
  include_directories("${review_dir}")
endif()
include("${review_dir}/reviewed.cmake")
