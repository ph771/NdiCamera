# CMakeLists.txt
# Configuracao do Android NDK para compilar a ponte JNI otimizada com NEON e vincular ao libndi.so
# Local no Android Studio: app/src/main/cpp/CMakeLists.txt

cmake_minimum_required(VERSION 3.22.1)
project("ndicamera")

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
add_compile_options(-O3 -fvisibility=hidden -funroll-loops)

# Caminho dos headers do NDI SDK (Processing.NDI.Lib.h)
include_directories(${CMAKE_CURRENT_SOURCE_DIR}/include)

# Importa a biblioteca pre-compilada libndi.so extraida do NDI SDK for Android
add_library(ndi SHARED IMPORTED)
set_target_properties(
    ndi
    PROPERTIES IMPORTED_LOCATION
    ${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libndi.so
)

# Compila a ponte C++ (ndi_bridge.cpp)
add_library(
    ndi_bridge
    SHARED
    ndi_bridge.cpp
)

find_library(
    log-lib
    log
)

target_link_libraries(
    ndi_bridge
    ndi
    ${log-lib}
)
