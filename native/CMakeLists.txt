cmake_minimum_required(VERSION 3.24)
project(dcomp_host LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(dcomp_host SHARED
    src/dcomp_graphics.cpp
    src/dcomp_window.cpp
    src/dcomp_planes.cpp
    src/dcomp_skia_device_proxy.cpp
)

target_include_directories(dcomp_host
    PUBLIC
        ${CMAKE_CURRENT_SOURCE_DIR}/include
    PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/src
)

target_compile_definitions(dcomp_host
    PRIVATE
        DCOMP_HOST_BUILDING_DLL=1
        UNICODE
        _UNICODE
        WIN32_LEAN_AND_MEAN
        NOMINMAX
        _WIN32_WINNT=0x0A00
)

if(MSVC)
    target_compile_options(dcomp_host PRIVATE
        /W4
        /WX
        /permissive-
        /Zc:__cplusplus
        /utf-8
        /EHsc
    )
endif()

target_link_libraries(dcomp_host
    PRIVATE
        d3d12
        dxgi
        dcomp
        dwmapi
        dxguid
        user32
        gdi32
        shell32
        ole32
)

set_target_properties(dcomp_host PROPERTIES
    PREFIX ""
    OUTPUT_NAME "dcomp_host"
)
