cmake_minimum_required(VERSION 3.22)
project(necesse C CXX)

set(CMAKE_C_STANDARD 17)
set(CMAKE_CXX_STANDARD 20)

add_subdirectory(third_party/adrenotools)

# The GLFW replacement and the JNI bridge are one library so both share state.
add_library(glfw SHARED glfw_shim.c vkload.c nativegl.c bridge.c)
target_include_directories(glfw PRIVATE third_party/glfw)
target_compile_options(glfw PRIVATE -Wall -Wextra -fvisibility=hidden)
target_link_libraries(glfw adrenotools linkernsbypass android log dl)

add_library(cutils SHARED cutils_stub.c)

add_library(steamhost SHARED steamhost.cpp)
target_compile_options(steamhost PRIVATE -Wall -Wextra -fvisibility=hidden)
target_include_directories(steamhost PRIVATE ${CMAKE_SOURCE_DIR}/../../../../downloads/steamsdk165/sdk/public)
target_link_libraries(steamhost log dl)
