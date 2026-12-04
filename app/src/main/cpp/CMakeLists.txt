cmake_minimum_required(VERSION 3.22.1)

add_subdirectory(winlator)
add_subdirectory(vortekrenderer)
add_subdirectory(virglrenderer)
add_subdirectory(midihandler)
add_subdirectory(libadrenotools)
add_subdirectory(gladiorenderer)
add_subdirectory(execcompat)

add_library(gptsec SHARED gptsec/gptsec.c)
target_link_libraries(gptsec log)

set_target_properties(gptsec PROPERTIES LINK_FLAGS "-Wl,--strip-all")
target_compile_options(gptsec PRIVATE -fvisibility=hidden -O2)

